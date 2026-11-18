package dev.fastdl.android

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import dev.fastdl.engine.Download
import dev.fastdl.engine.Info
import dev.fastdl.engine.Status
import dev.fastdl.engine.Task
import java.io.File
import java.io.IOException

/** Sites whose links are video pages: they go to yt-dlp and its quality menu instead of being downloaded as files. */
private val VIDEO_HOSTS = listOf(
    "youtube.com", "youtu.be", "youtube-nocookie.com", "instagram.com", "facebook.com", "fb.watch", "tiktok.com",
    "twitter.com", "x.com", "vimeo.com", "dailymotion.com", "dai.ly", "reddit.com", "redd.it", "twitch.tv",
    "soundcloud.com", "bilibili.com", "ok.ru", "pinterest.com", "pin.it", "threads.net", "rumble.com", "streamable.com",
)

fun isVideoSite(url: String): Boolean {
    val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()?.removePrefix("www.") ?: return false
    return VIDEO_HOSTS.any { host == it || host.endsWith(".$it") }
}

/** One choice in the quality menu. [format] is a yt-dlp format selector; null = best. */
data class Quality(val label: String, val format: String?, val ext: String, val size: Long?, val approx: Boolean)

/** [infoJson]: yt-dlp's full answer, saved so the download needn't look the video up again. */
data class VideoMenu(val title: String, val items: List<Quality>, val infoJson: String? = null)

/**
 * yt-dlp on the phone (youtubedl-android: Python, yt-dlp, ffmpeg and QuickJS for YouTube's challenges).
 * Starting it the first time unpacks Python (a few seconds); yt-dlp itself is updated once a day, because video sites
 * break old versions (the copy inside the app is as old as the app).
 */
object Ytdl {
    @Volatile private var ready = false
    @Volatile private var updater: Thread? = null
    @Volatile var cachePath: String? = null; private set
    private const val PREFS = "ytdl"
    private const val DAY = 24 * 60 * 60 * 1000L

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        YoutubeDL.getInstance().init(context)
        FFmpeg.getInstance().init(context)
        cachePath = cacheDir(context)
        ready = true
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("updated", 0) > DAY) {
            updater = Thread {
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
                    prefs.edit().putLong("updated", System.currentTimeMillis()).apply()
                } catch (_: Exception) {
                    // offline or GitHub unreachable: the current copy is used; next start tries again
                }
            }.apply { isDaemon = true; start() }
        }
    }

    /** Never updated yet: the copy inside the app is likely too old for YouTube, so wait (up to a minute) for the update. */
    private fun awaitFirstUpdate(context: Context) {
        val never = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("updated", 0) == 0L
        if (never) updater?.join(60_000)
    }

    /** yt-dlp's cache: YouTube's decoded player challenge is kept per player version, so it isn't solved every time. */
    fun cacheDir(context: Context): String = File(context.filesDir, "yt-dlp-cache").apply { mkdirs() }.absolutePath

    private fun isYouTube(url: String) =
        runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()?.let { it.endsWith("youtube.com") || it == "youtu.be" } == true

    fun version(context: Context): String? = runCatching { YoutubeDL.getInstance().versionName(context) }.getOrNull()

    /** One format of yt-dlp's answer, the fields the menu needs. */
    private class Fmt(o: JSONObject, duration: Double) {
        val id: String = o.optString("format_id")
        val ext: String = o.optString("ext", "mp4")
        val height = o.optInt("height", 0)
        val vcodec: String = o.optString("vcodec", "")
        val acodec: String = o.optString("acodec", "")
        val tbr = o.optDouble("tbr", 0.0).takeIf { !it.isNaN() } ?: 0.0
        val abr = o.optDouble("abr", 0.0).takeIf { !it.isNaN() } ?: 0.0
        val exact = o.optLong("filesize", 0)
        val approxBytes = o.optLong("filesize_approx", 0)
        /** Exact size, else yt-dlp's estimate, else bitrate x duration (YouTube often gives none). */
        val size: Long? = when {
            exact > 0 -> exact
            approxBytes > 0 -> approxBytes
            tbr > 0 && duration > 0 -> (tbr * 1000 / 8 * duration).toLong()
            else -> null
        }
        val approx = exact <= 0 && size != null
        val isVideo get() = height > 0 && vcodec.isNotEmpty() && vcodec != "none"
        val isAudioOnly get() = vcodec == "none" && acodec.isNotEmpty() && acodec != "none"
    }

    /**
     * The quality menu for a video page: one entry per resolution (video + matching audio), then audio only.
     * yt-dlp's full answer is kept in [VideoMenu.infoJson]: the download starts from it instead of looking the video
     * up again (that second lookup was 15-20 s of "waiting" on a phone).
     */
    fun qualities(context: Context, url: String): VideoMenu {
        init(context)
        awaitFirstUpdate(context)
        fun lookup(extractorArgs: String?): String? {
            val request = YoutubeDLRequest(url).addOption("--no-playlist").addOption("--dump-single-json")
                .addOption("--cache-dir", cacheDir(context))
            if (extractorArgs != null) request.addOption("--extractor-args", extractorArgs)
            val response = YoutubeDL.getInstance().execute(request)
            return response.out.lineSequence().lastOrNull { it.trimStart().startsWith("{") }
                ?: throw IllegalStateException(response.err.ifBlank { "No video found on this page." })
        }
        // YouTube: skip the HLS manifest (one more round trip, no extra quality). (Asking its Android VR player instead,
        // to avoid the JavaScript step, was tried: YouTube gives that player a single 360p format now.)
        val json = lookup(if (isYouTube(url)) "youtube:skip=hls" else null)!!
        val info = JSONObject(json)
        val keep = File(context.cacheDir, "info-${url.hashCode().toUInt()}.json").apply { writeText(json) }
        val duration = info.optDouble("duration", 0.0).takeIf { !it.isNaN() } ?: 0.0
        val arr = info.optJSONArray("formats") ?: JSONArray()
        val formats = (0 until arr.length()).map { Fmt(arr.getJSONObject(it), duration) }
        val audio = formats.filter { it.isAudioOnly }
        val items = mutableListOf<Quality>()
        val best = HashMap<Int, Fmt>() // height -> best video: mp4 first (plays everywhere), then bitrate
        for (f in formats.filter { it.isVideo }) {
            val old = best[f.height]
            if (old == null || compareValuesBy(f, old, { it.ext == "mp4" }, { it.tbr }) > 0) best[f.height] = f
        }
        for (h in best.keys.sortedDescending()) {
            val v = best.getValue(h)
            val label = "${h}p" + if (h >= 720) " HD" else ""
            if ((v.acodec.isEmpty() || v.acodec == "none") && audio.isNotEmpty()) {
                val want = if (v.ext == "mp4") "m4a" else "webm"
                val a = audio.maxWith(compareBy<Fmt>({ it.ext == want }, { it.abr }))
                val ext = if (v.ext == "mp4" && a.ext == "m4a") "mp4" else "mkv"
                val total = if (v.size != null && a.size != null) v.size + a.size else null
                items += Quality(label, "${v.id}+${a.id}", ext, total, v.approx || a.approx)
            } else {
                items += Quality(label, v.id, v.ext, v.size, v.approx)
            }
        }
        audio.maxByOrNull { (if (it.ext == "m4a") 1_000_000.0 else 0.0) + it.abr }?.let { a ->
            items += Quality("Audio only, ${a.abr.toInt()} kbps", a.id, a.ext, a.size, a.approx)
        }
        if (items.isEmpty()) items += Quality("Best quality", null, info.optString("ext", "mp4"), null, false)
        return VideoMenu(info.optString("title", url), items, keep.path)
    }
}

/** What yt-dlp's error means, in words. */
fun friendlyVideoError(message: String?): String {
    val m = message.orEmpty()
    return when {
        "Sign in to confirm" in m || "not a bot" in m ->
            "YouTube wants a sign-in to prove you're not a bot. Try again later, or on another network (Wi-Fi / mobile data)."
        "Private video" in m || "members-only" in m -> "This video is private or for members only."
        "DRM" in m -> "This video is DRM-protected: it can't be downloaded."
        "Unsupported URL" in m -> "No video found on this page."
        "HTTP Error 429" in m -> "The site says too many requests. Wait a while, then retry."
        "Requested format is not available" in m -> "That quality isn't available any more: pick another one."
        "Unable to download" in m || "timed out" in m || "Connection" in m -> "Can't reach the site. Check your connection and retry."
        else -> m.substringAfter("ERROR: ").lineSequence().firstOrNull()?.take(200)?.ifBlank { null } ?: "The video couldn't be downloaded."
    }
}

/**
 * One video download through yt-dlp: the chosen quality, video and audio joined by ffmpeg, a few pieces at once.
 * Pausing stops yt-dlp; starting again continues its .part files.
 */
class VideoJob(
    override val id: String,
    override val url: String,
    val title: String,
    val quality: Quality,
    private val dir: File,
    private val infoJson: String? = null,
) : Task {
    @Volatile override var status = Status.QUEUED; private set
    @Volatile private var done = 0L
    @Volatile private var size: Long? = quality.size
    @Volatile private var error: String? = null
    @Volatile private var file: File? = null
    @Volatile private var stopped = false
    @Volatile private var discarded = false

    private val work get() = File(dir, "video-$id")
    private val name get() = "${title.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").take(120)}.${quality.ext}"

    override fun snapshot() = Info(id, url, file?.name ?: name, size, done, status, error, file)

    override fun pause() {
        stopped = true
        parts.forEach { it.pause() }
        YoutubeDL.getInstance().destroyProcessById(id)
    }

    @Volatile private var parts: List<Download> = emptyList()

    /**
     * The fast way, like FastDL for Windows: yt-dlp only found the stream links (the quality menu's saved answer);
     * FastDL's own engine fetches the video and audio streams at the same time, 8 connections each, in pieces of at
     * most 10 MB (YouTube slows down bigger ones; one yt-dlp connection got ~1 MB/s). Then yt-dlp finds both streams
     * already on disk under the names it expects and only joins them with ffmpeg.
     * False = this quality isn't plain files (a stream in pieces: HLS/DASH): yt-dlp downloads it itself.
     */
    private fun fast(info: File): Boolean {
        val selector = quality.format ?: return false
        val all = JSONObject(info.readText()).optJSONArray("formats") ?: return false
        val byId = (0 until all.length()).map { all.getJSONObject(it) }.associateBy { it.optString("format_id") }
        val chosen = selector.split('+').map { byId[it] ?: return false }
        if (chosen.any { it.optString("protocol") !in listOf("https", "http") || it.optString("url").isEmpty() }) return false
        val streams = chosen.map { f ->
            val h = f.optJSONObject("http_headers")
            val headers = h?.keys()?.asSequence()?.associateWith { h.getString(it) }.orEmpty()
            Download(
                "$id-${f.optString("format_id")}", f.getString("url"), work, Downloads.client, 8, headers,
                fileName = "video.f${f.optString("format_id")}.${f.optString("ext")}",
            ).apply {
                rangeCap = f.optJSONObject("downloader_options")?.optLong("http_chunk_size", 0)?.takeIf { it > 0 } ?: (10L shl 20)
            }
        }
        parts = streams
        val threads = streams.map { d -> Thread { d.run() }.apply { isDaemon = true; start() } }
        while (threads.any { it.isAlive }) {
            done = streams.sumOf { it.done }
            val sizes = streams.map { it.snapshot().size }
            if (sizes.all { it != null }) size = sizes.sumOf { it ?: 0L }
            Thread.sleep(300)
        }
        done = streams.sumOf { it.done }
        if (stopped) return true
        streams.firstOrNull { it.status != Status.DONE }?.let { throw IOException(it.snapshot().error ?: "stream download failed") }
        if (streams.size == 1) return true // a single file: nothing to join
        YoutubeDL.getInstance().execute(
            YoutubeDLRequest(emptyList<String>()).apply {
                addOption("--load-info-json", info.absolutePath)
                addOption("-f", selector)
                addOption("--merge-output-format", "mp4/mkv")
                addOption("-o", File(work, "video.%(ext)s").absolutePath)
                Ytdl.cachePath?.let { addOption("--cache-dir", it) }
            },
            id,
        )
        return true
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
            // The quality menu's answer, if it is still fresh: no second lookup. Stream links last hours; an hour is safe.
            val saved = infoJson?.let(::File)?.takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() < 60 * 60 * 1000L }
            try {
                if (saved == null || !fast(saved)) download(saved)
            } catch (e: Exception) {
                if (saved == null || stopped) throw e
                download(null) // the saved links were refused (expired): look the video up again
            }
            if (stopped) {
                status = Status.PAUSED
                return
            }
            // the joined file is what is left in the job's folder (temporary pieces are gone by now)
            val out = work.listFiles().orEmpty()
                .filter {
                    it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.contains(".part-Frag") &&
                        !it.name.endsWith(".fdl") && !it.name.endsWith(".json")
                }
                .maxByOrNull { it.length() }
                ?.let { found -> // named after the video, not "video.mp4"
                    val named = File(work, "${title.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").take(120)}.${found.extension}")
                    if (found == named || found.renameTo(named)) named else found
                }
                ?: throw IllegalStateException("yt-dlp finished but left no file")
            file = out
            size = out.length()
            done = out.length()
            status = Status.DONE
        } catch (e: Exception) {
            if (stopped) {
                status = Status.PAUSED
            } else {
                android.util.Log.w("FastDL", "video download failed: ${e.message}")
                error = friendlyVideoError(e.message)
                status = Status.ERROR
            }
        } finally {
            if (discarded) work.deleteRecursively()
        }
    }

    private fun download(info: File?) {
        val request = (if (info != null) YoutubeDLRequest(emptyList<String>()) else YoutubeDLRequest(url)).apply {
            if (info != null) addOption("--load-info-json", info.absolutePath)
            addOption("--no-playlist")
            addOption("-f", quality.format ?: "bv*+ba/b")
            addOption("--merge-output-format", "mp4/mkv")
            addOption("-o", File(work, "%(title).120B.%(ext)s").absolutePath)
            addOption("-N", 4) // stream pieces (HLS/DASH fragments) four at a time
            addOption("--retries", 10)
            addOption("--fragment-retries", 10)
            addOption("--socket-timeout", 15) // mobile networks stall: reconnect instead of waiting
            addOption("--no-mtime")
            addOption("--newline") // one progress line per update: that is what the progress callback reads
            Ytdl.cachePath?.let { addOption("--cache-dir", it) }
        }
        // Video and audio come one after the other, each 0-100 %: add them up so the bar only moves forward.
        var base = 0L
        var stream = 0L
        var last = 0f
        YoutubeDL.getInstance().execute(request, id) { percent, _, line ->
            val total = parseSize(line)
            if (total != null && total != stream && last > 90f) base += stream // the next stream started
            if (total != null) stream = total
            if (percent >= 0) last = percent
            done = base + (stream * maxOf(0f, percent) / 100).toLong()
            size = maxOf(quality.size ?: 0L, base + stream).takeIf { it > 0 }
        }
    }

    /** "[download]  12.3% of ~ 45.67MiB at ..." -> bytes. */
    private fun parseSize(line: String): Long? {
        val m = Regex("""of\s+~?\s*([\d.]+)\s*(KiB|MiB|GiB|B)\b""").find(line) ?: return null
        val n = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = when (m.groupValues[2]) { "KiB" -> 1024.0; "MiB" -> 1024.0 * 1024; "GiB" -> 1024.0 * 1024 * 1024; else -> 1.0 }
        return (n * unit).toLong()
    }
}
