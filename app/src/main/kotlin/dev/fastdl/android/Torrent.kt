package dev.fastdl.android

import android.content.Context
import com.yausername.aria2c.Aria2c
import dev.fastdl.engine.Info
import dev.fastdl.engine.Status
import dev.fastdl.engine.Task
import java.io.File

/** A magnet link, or a link to a .torrent file. */
fun isTorrent(link: String): Boolean =
    link.startsWith("magnet:?", ignoreCase = true) ||
        link.substringBefore('?').substringBefore('#').endsWith(".torrent", ignoreCase = true)

private const val MAX_TORRENT = 20L shl 20

/**
 * One torrent (magnet link or .torrent file) through aria2c, the torrent program that comes with youtubedl-android.
 * It stops when the download is complete (no seeding: phones are often on metered data). Pausing stops aria2c; starting
 * again continues from its own control files. The finished file, or folder of files, goes to Downloads/FastDL.
 */
class TorrentJob(override val id: String, override val url: String, private val dir: File, private val context: Context) : Task {
    @Volatile override var status = Status.QUEUED; private set
    @Volatile private var done = 0L
    @Volatile private var size: Long? = null
    @Volatile private var peers = 0
    @Volatile private var error: String? = null
    @Volatile private var stopped = false
    @Volatile private var discarded = false
    @Volatile private var process: Process? = null
    /** The finished file, or the torrent's folder. */
    @Volatile var result: File? = null; private set

    private val work get() = File(dir, "torrent-$id")

    /** A name to show before aria2c has the torrent's own: a magnet's "dn", else the .torrent file's name. */
    private val guessName: String
        get() = Regex("""[?&]dn=([^&]+)""").find(url)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            ?: url.substringBefore('?').substringAfterLast('/').removeSuffix(".torrent").ifEmpty { "Torrent" }

    @Volatile private var name: String? = null

    override val retryable: Boolean get() = status == Status.ERROR

    override fun snapshot() = Info(
        id, url, result?.name ?: name ?: guessName, size, done, status, error, result?.takeIf { it.isFile },
        size?.takeIf { it > 0 }?.let { listOf((done.toFloat() / it).coerceIn(0f, 1f)) } ?: emptyList(), peers,
    )

    override fun pause() {
        stopped = true
        process?.destroy()
    }

    override fun discard() {
        discarded = true
        pause()
        if (status != Status.DOWNLOADING) work.deleteRecursively()
    }

    override fun run() {
        if (discarded) return
        stopped = false
        error = null
        status = Status.DOWNLOADING
        try {
            work.mkdirs()
            val exit = aria2c(context)
            when {
                stopped -> status = Status.PAUSED
                exit != 0 -> throw IllegalStateException(lastProblem ?: "aria2c stopped (code $exit)")
                else -> {
                    result = finished() ?: throw IllegalStateException("The torrent finished but left no file")
                    done = size ?: done
                    status = Status.DONE
                }
            }
        } catch (e: Exception) {
            if (stopped) {
                status = Status.PAUSED
            } else {
                android.util.Log.w("FastDL", "torrent $id failed: ${e.message}")
                error = e.message ?: "The torrent couldn't be downloaded"
                status = Status.ERROR
            }
        } finally {
            process = null
            if (discarded) work.deleteRecursively()
        }
    }

    @Volatile private var lastProblem: String? = null

    /** What aria2c gets: the magnet, or the .torrent file. FastDL fetches that file itself over https, because aria2c
     *  can't check certificates: on a hostile Wi-Fi it could be swapped for another torrent, hashes and all. */
    private fun source(): String {
        if (!url.startsWith("https://", ignoreCase = true)) return url
        val file = File(work, "link.torrent")
        if (file.length() > 0) return file.absolutePath // a resume
        val request = okhttp3.Request.Builder().url(url).header("User-Agent", dev.fastdl.engine.USER_AGENT).build()
        val data = Downloads.client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("The .torrent file couldn't be fetched (HTTP ${r.code})")
            r.body!!.source().apply { request(MAX_TORRENT + 1) }.buffer.let { b -> b.readByteArray(minOf(b.size, MAX_TORRENT + 1)) }
        }
        if (data.size > MAX_TORRENT || data.firstOrNull() != 'd'.code.toByte()) throw java.io.IOException("This link didn't give a .torrent file")
        file.writeBytes(data)
        return file.absolutePath
    }

    private fun aria2c(context: Context): Int {
        Aria2c.init(context) // unpacks aria2c's libraries once
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaria2c.so")
        val source = source()
        if (stopped) return 0
        val cmd = listOf(
            binary.absolutePath,
            "--dir=${work.absolutePath}",
            "--seed-time=0",                  // done = stop; no uploading afterwards
            "--continue=true",                // pause and resume: carry on from aria2c's .aria2 files
            "--bt-save-metadata=true",        // a magnet's torrent info is kept, so a resume needn't fetch it again
            "--bt-load-saved-metadata=true",
            "--follow-torrent=mem",           // a link to a .torrent: download what it describes, not the file itself
            "--enable-dht=true", "--enable-dht6=false",
            "--dht-file-path=${File(work, "dht.dat").absolutePath}",
            "--dht-entry-point=router.bittorrent.com:6881",
            "--bt-enable-lpd=true", "--enable-peer-exchange=true",
            "--bt-max-peers=80",
            "--file-allocation=none",         // no minutes of zero-filling on a phone
            "--summary-interval=1", "--console-log-level=warn", "--show-console-readout=true",
            // aria2c here has no certificate store. Only trackers and mirrors are asked this way: whatever they send is
            // checked against the torrent's hashes, and the torrent itself was fetched by FastDL (source)
            "--check-certificate=false",
            "--user-agent=${dev.fastdl.engine.USER_AGENT}",
            source,
        )
        val pb = ProcessBuilder(cmd).directory(work).redirectErrorStream(true)
        // aria2c needs libraries from all three packages (libz from Python's, for one), as when yt-dlp runs it
        pb.environment()["LD_LIBRARY_PATH"] = listOf("aria2c", "python", "ffmpeg").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
        val p = pb.start()
        process = p
        if (stopped) p.destroy()
        p.inputStream.bufferedReader().forEachLine { line -> read(line) }
        return p.waitFor()
    }

    /** "[#2089b0 12MiB/1.2GiB(1%) CN:44 SD:12 DL:1.2MiB ETA:16m]" -> progress; "ERROR ..." -> the reason. */
    private fun read(line: String) {
        if (line.isNotBlank() && !line.startsWith("[#") && !line.startsWith(" ") && !line.startsWith("FILE:") && !line.startsWith("===") && !line.startsWith("---")) android.util.Log.i("FastDL", "aria2c: ${line.take(200)}")
        Regex("""\[#\w+ (?:SEED\S* )?([\d.]+)(\w*)/([\d.]+)(\w*)(?:\(\d+%\))? CN:(\d+)""").find(line)?.let { m ->
            val (d, du, t, tu, cn) = m.destructured
            val total = bytes(t, tu)
            // the magnet's metadata comes first (a few KB): only the real download's figures are shown
            if (total > 64 * 1024 || size == null) {
                done = bytes(d, du)
                size = total.takeIf { it > 0 }
            }
            peers = cn.toInt()
        }
        Regex("""\[METADATA\]|Download complete: (.+)""").find(line)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }?.let {
            name = File(it).name
        }
        if ("ERROR" in line || "errorCode" in line) lastProblem = line.substringAfter("ERROR").trim(' ', '-', ']').take(200)
    }

    private fun bytes(n: String, unit: String): Long {
        val v = n.toDoubleOrNull() ?: return 0
        return (v * when (unit) { "KiB" -> 1024.0; "MiB" -> 1024.0 * 1024; "GiB" -> 1024.0 * 1024 * 1024; "TiB" -> 1024.0 * 1024 * 1024 * 1024; else -> 1.0 }).toLong()
    }

    /** What the torrent left: one file, or its top folder (aria2c's own files and the DHT cache don't count). */
    private fun finished(): File? = work.listFiles().orEmpty()
        .filter { !it.name.endsWith(".aria2") && !it.name.endsWith(".torrent") && it.name != "dht.dat" }
        .maxByOrNull { if (it.isDirectory) it.walk().sumOf { f -> f.length() } else it.length() }
}

/** Copies a finished torrent into Downloads/FastDL (a folder keeps its layout). Returns what the list shows. */
fun publishTorrent(context: Context, result: File): Saved {
    if (result.isFile) return publishToDownloads(context, result).also { result.parentFile?.deleteRecursively() }
    var biggest: Saved? = null
    var biggestSize = -1L
    for (f in result.walk().filter { it.isFile && !it.name.endsWith(".aria2") }) {
        val size = f.length()
        val sub = f.parentFile!!.relativeTo(result.parentFile!!).path.replace(File.separatorChar, '/')
        val saved = publishToDownloads(context, f, sub)
        if (size > biggestSize) {
            biggest = saved
            biggestSize = size
        }
    }
    result.parentFile?.deleteRecursively() // the torrent's working folder: aria2c's control files, the DHT cache
    return Saved("Downloads/FastDL/${result.name}/", biggest?.uri, biggest?.mime ?: "application/octet-stream")
}
