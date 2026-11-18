package dev.fastdl.engine

import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

const val MIN_SPLIT = 1L shl 20  // the first split never makes pieces below 1 MB
const val TAIL_SPLIT = 1L shl 18 // the last pieces may be split down to 256 KB: one slow connection can't hold up the end

enum class Status { QUEUED, DOWNLOADING, PAUSED, DONE, ERROR }

/** What the app shows for a download. */
data class Info(
    val id: String, val url: String, val name: String?, val size: Long?, val done: Long,
    val status: Status, val error: String?, val file: File?,
)

/** Anything the download list can run: a file ([Download]) or, in the app, a video. */
interface Task {
    val id: String
    val url: String
    val status: Status
    fun run()
    fun pause()
    fun discard()
    fun snapshot(): Info
}

/** A piece still to download: [start] is the next byte, [end] the last. Another connection can take its back half. */
class Seg(@Volatile var start: Long, @Volatile var end: Long)

/**
 * One file over several connections, the same way FastDL for Windows does it: a 1-byte probe, then pieces; a connection
 * that finishes takes half of the biggest piece still left, so none sits idle. The progress is saved every second
 * (`.fdl` next to the `.part` file), so a paused or killed download continues where it stopped, unless the server's
 * file changed meanwhile (its ETag / Last-Modified), which starts it over instead of mixing two versions.
 *
 * [run] blocks; call it on a worker thread. [pause] can be called from any thread.
 */
class Download(
    override val id: String,
    override val url: String,
    private val dir: File,
    private val client: OkHttpClient,
    var connections: Int = 8,
    private val headers: Map<String, String> = emptyMap(),
    /** Save under this name instead of the server's (a video's stream parts need the names yt-dlp expects). */
    private val fileName: String? = null,
) : Task {
    @Volatile override var status = Status.QUEUED; private set
    /** Most bytes one request asks for (null = the whole piece). */
    @Volatile var rangeCap: Long? = null
    @Volatile var name: String? = null; private set
    @Volatile var size: Long? = null; private set
    @Volatile var error: String? = null; private set
    @Volatile var file: File? = null; private set

    @Volatile private var dest: File? = null
    @Volatile private var discarded = false
    private val doneBytes = AtomicLong()
    private val stop = AtomicBoolean(false)
    private val lock = Any()
    private var segs = mutableListOf<Seg>()
    private val errors = ConcurrentLinkedQueue<Throwable>()

    val done: Long get() = doneBytes.get()

    override fun snapshot() = Info(id, url, name, size, done, status, error, file)

    override fun pause() = stop.set(true)

    /** Stop for good and delete the half-finished files (.part, .fdl). A finished file is left alone. */
    override fun discard() {
        discarded = true
        stop.set(true)
        if (status != Status.DOWNLOADING) deletePartials() // otherwise run() does it once its connections have stopped
    }

    private fun deletePartials() {
        val d = dest ?: return
        File(d.path + ".part").delete()
        File(d.path + ".fdl").delete()
        File(d.path + ".fdl.tmp").delete()
    }

    override fun run() {
        if (discarded) return
        try {
            for (attempt in 0 until RETRIES) {
                runOnce()
                if (status != Status.ERROR || !transient || attempt == RETRIES - 1) break
                // The network dropped or stalled (mobile data does that): wait and carry on where it stopped. Shown as
                // still downloading, standing still; a real refusal (404, 403 ...) is not retried.
                status = Status.DOWNLOADING
                error = null
                sleepUnlessStopped(RETRY_WAIT_MS * (attempt + 1))
                if (stop.get()) {
                    status = Status.PAUSED
                    break
                }
            }
        } finally {
            if (discarded) deletePartials()
        }
    }

    @Volatile private var transient = false

    private fun runOnce() {
        stop.set(false)
        errors.clear()
        error = null
        status = Status.DOWNLOADING
        try {
            val p = probe(client, url, headers)
            name = p.name
            size = p.size
            dir.mkdirs()
            val dest = pickDest(dir, fileName ?: p.name, url)
            this.dest = dest
            val part = File(dest.path + ".part")
            val meta = File(dest.path + ".fdl")
            name = dest.name
            when {
                p.size == 0L -> part.writeBytes(ByteArray(0))
                p.ranged && p.size != null -> multi(p, p.size, part, meta)
                else -> single(p, part)
            }
            if (stop.get()) {
                status = Status.PAUSED
                return
            }
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            meta.delete()
            file = dest
            status = Status.DONE
        } catch (e: Throwable) {
            if (stop.get()) {
                status = Status.PAUSED
            } else {
                val code = (e as? HttpException)?.code
                transient = code == null || code >= 500 || code == 408 || code == 429
                error = e.message ?: e.toString()
                status = Status.ERROR
            }
        }
    }

    // ---- one connection: servers without ranges (restarts from zero) ----
    private fun single(p: ProbeResult, part: File) {
        doneBytes.set(0)
        client.newCall(request(p.finalUrl, headers)).execute().use { r ->
            if (!r.isSuccessful) throw HttpException(r.code)
            val src = r.body!!.byteStream()
            part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (!stop.get()) {
                    val n = src.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    doneBytes.addAndGet(n.toLong())
                }
            }
        }
        val expected = p.size
        if (!stop.get() && expected != null && done != expected) throw IOException("incomplete: $done of $expected bytes")
    }

    // ---- several connections ----
    private fun multi(p: ProbeResult, size: Long, part: File, meta: File) {
        segs = loadSegs(meta, part, size, p.validator) ?: freshSegs(size, part)
        doneBytes.set(size - left())
        FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { ch ->
            val owned = ConcurrentHashMap<Seg, Thread>()
            var saved = 0L
            while (true) {
                owned.entries.removeIf { !it.value.isAlive }
                while (owned.size < connections && !stop.get() && errors.isEmpty()) {
                    val seg = nextSeg(owned.keys) ?: break
                    val t = Thread({ worker(p.finalUrl, ch, seg, size) }, "fastdl-$id")
                    t.isDaemon = true
                    owned[seg] = t
                    t.start()
                }
                val now = System.currentTimeMillis()
                if (owned.isEmpty() || now - saved > 1000) {
                    saveMeta(meta, size, p.validator)
                    saved = now
                }
                if (owned.isEmpty()) break
                Thread.sleep(100)
            }
        }
        if (stop.get()) return
        errors.peek()?.let { throw it }
        if (left() != 0L) throw IOException("incomplete: ${size - left()} of $size bytes")
    }

    private fun left(): Long = synchronized(lock) { segs.sumOf { maxOf(0L, it.end - it.start + 1) } }

    /** A piece nobody works on, or the back half of the biggest one (dynamic segmentation). */
    private fun nextSeg(owned: Set<Seg>): Seg? {
        synchronized(lock) {
            val free = segs.firstOrNull { it.start <= it.end && it !in owned }
            if (free != null) return free
            val big = segs.filter { it.start <= it.end }.maxByOrNull { it.end - it.start } ?: return null
            val left = big.end - big.start + 1
            if (left < 2 * TAIL_SPLIT) return null
            val seg = Seg(big.start + left / 2, big.end)
            big.end = seg.start - 1
            segs.add(seg)
            return seg
        }
    }

    private fun freshSegs(size: Long, part: File): MutableList<Seg> {
        RandomAccessFile(part, "rw").use { it.setLength(size) }
        val n = maxOf(1L, minOf(connections.toLong(), size / MIN_SPLIT))
        return (0 until n).map { i -> Seg(i * size / n, (i + 1) * size / n - 1) }.toMutableList()
    }

    private fun loadSegs(meta: File, part: File, size: Long, validator: String): MutableList<Seg>? {
        if (!meta.exists() || !part.exists() || part.length() != size) return null
        val lines = meta.readLines()
        if (lines.size < 4 || lines[0] != url || lines[1].toLongOrNull() != size) return null
        val saved = lines[2]
        if (saved.isNotEmpty() && validator.isNotEmpty() && saved != validator) return null // a different file now
        return lines[3].split(',').filter { it.isNotBlank() }.map {
            val (a, b) = it.split('-')
            Seg(a.toLong(), b.toLong())
        }.toMutableList()
    }

    private fun saveMeta(meta: File, size: Long, validator: String) {
        val live = synchronized(lock) { segs.filter { it.start <= it.end }.map { "${it.start}-${it.end}" } }
        val tmp = File(meta.path + ".tmp")
        tmp.writeText("$url\n$size\n$validator\n${live.joinToString(",")}\n")
        Files.move(tmp.toPath(), meta.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun worker(url: String, ch: FileChannel, seg: Seg, total: Long) {
        var fails = 0
        while (fails < 6 && !stop.get() && seg.start <= seg.end) {
            val before = seg.start
            // Some servers (YouTube) slow down huge ranges: ask for at most rangeCap bytes at a time, then the next piece.
            val end = rangeCap?.let { minOf(seg.end, seg.start + it - 1) } ?: seg.end
            try {
                client.newCall(request(url, headers, "bytes=$before-$end")).execute().use { r ->
                    if (r.code != 206) throw HttpException(r.code) // 200 here = the server stopped honouring ranges
                    val m = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
                        .matchEntire(r.header("Content-Range")?.trim().orEmpty())
                        ?: throw IOException("server returned no valid Content-Range")
                    val (a, b, t) = m.destructured
                    if (a.toLong() != before || b.toLong() != end || t.toLong() != total) {
                        throw IOException("server returned a different range than asked for")
                    }
                    val src = r.body!!.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (!stop.get() && seg.start <= minOf(seg.end, end)) {
                        val n = src.read(buf)
                        if (n < 0) throw IOException("connection closed early")
                        // seg.end can shrink while we read: another connection took the back half
                        val (pos, take) = synchronized(lock) {
                            val at = seg.start
                            val take = maxOf(0L, minOf(n.toLong(), minOf(seg.end, end) - at + 1)).toInt()
                            seg.start += take
                            at to take
                        }
                        if (take > 0) {
                            val bb = ByteBuffer.wrap(buf, 0, take)
                            var at = pos
                            while (bb.hasRemaining()) at += ch.write(bb, at)
                            doneBytes.addAndGet(take.toLong())
                        }
                    }
                }
                fails = 0
            } catch (e: Throwable) {
                if (stop.get()) return
                val code = (e as? HttpException)?.code
                when {
                    code != null && code in 400..499 && code != 408 && code != 429 -> fails = 6 // gone or refused: no retry
                    seg.start > before -> fails = 0 // it was working, the connection just dropped
                    else -> {
                        fails++
                        if (fails < 6) sleepUnlessStopped(minOf(1L shl fails, 15L) * 1000)
                    }
                }
                if (fails >= 6) errors.add(e)
            }
        }
    }

    private fun sleepUnlessStopped(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (!stop.get() && System.currentTimeMillis() < until) Thread.sleep(50)
    }

    companion object {
        /** Tries in all when the network fails; the waits between them grow (5 s, 10 s, 15 s ...). */
        @JvmStatic var RETRIES = 6
        @JvmStatic var RETRY_WAIT_MS = 5_000L

        /** A free name in [dir], or the half-finished one for this same [url] (resume). */
        fun pickDest(dir: File, name: String, url: String): File {
            val base = name.substringBeforeLast('.', name)
            val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
            for (n in 0 until 10_000) {
                val dest = File(dir, if (n == 0) name else "$base ($n)$ext")
                val meta = File(dest.path + ".fdl")
                if (meta.exists()) {
                    if (runCatching { meta.readLines().firstOrNull() }.getOrNull() == url) return dest
                } else if (!dest.exists() && !File(dest.path + ".part").exists()) {
                    return dest
                }
            }
            throw IOException("no free file name")
        }
    }
}
