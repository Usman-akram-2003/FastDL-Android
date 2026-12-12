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
/** [thumbnail]: the video's picture (a web link); [duration] in seconds, 0 = unknown. */
data class VideoMenu(
    val title: String, val items: List<Quality>, val infoJson: String? = null, val thumbnail: String? = null, val duration: Long = 0,
)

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
        pluginPath = writePlugin(context)
        appContext = context.applicationContext
        ready = true
        updateIfDue(context)
    }

    /**
     * yt-dlp updates itself from GitHub at most once a day (YouTube breaks old versions). Called when yt-dlp starts and
     * each time the app opens: Android can keep FastDL's process alive for days, so "at start" alone wasn't enough.
     */
    @Synchronized
    fun updateIfDue(context: Context) {
        if (!ready || updater?.isAlive == true) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("updated", 0) <= DAY) return
        val app = context.applicationContext
        updater = Thread {
            try {
                var attempt = 0
                val status = generateSequence { attempt++ }.take(3).firstNotNullOf { n ->
                    // mobile networks drop connections ("connection abort"): try again a few seconds later
                    runCatching { YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE) }
                        .onFailure { if (n == 2) throw it else Thread.sleep(5_000L * (n + 1)) }.getOrNull()
                }
                prefs.edit().putLong("updated", System.currentTimeMillis()).apply()
                android.util.Log.i("FastDL", "yt-dlp update: $status, now ${version(app)}")
            } catch (e: Exception) {
                android.util.Log.w("FastDL", "yt-dlp update failed (tried again next time): ${generateSequence(e as Throwable) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }}")
            }
        }.apply { isDaemon = true; start() }
    }

    /** Never updated yet: the copy inside the app is likely too old for YouTube, so wait (up to a minute) for the update. */
    private fun awaitFirstUpdate(context: Context) {
        val never = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("updated", 0) == 0L
        if (never) updater?.join(60_000)
    }

    /** yt-dlp's cache: YouTube's decoded player challenge is kept per player version, so it isn't solved every time. */
    fun cacheDir(context: Context): String = File(context.filesDir, "yt-dlp-cache").apply { mkdirs() }.absolutePath

    @Volatile var pluginPath: String? = null; private set

    /**
     * A tiny yt-dlp plugin (loaded with --plugin-dirs) that switches on yt-dlp's cache of YouTube's analysed player for
     * QuickJS. yt-dlp has it but leaves it off; without it every lookup re-analyses the 2.5 MB player in QuickJS.
     * Measured on a phone: that step went from 13.4 s to 2.0 s, the whole lookup from 22.5 s to 8.0 s.
     * If yt-dlp's insides change, the plugin quietly does nothing and lookups are just slower again.
     */
    private fun writePlugin(context: Context): String? = runCatching {
        val root = File(context.filesDir, "yt-dlp-plugins")
        root.deleteRecursively() // an older layout must not linger
        // --plugin-dirs takes a folder of plugin packages: <dir>/<package>/yt_dlp_plugins/extractor/<module>.py
        File(root, "fastdl/yt_dlp_plugins/extractor").mkdirs()
        File(root, "fastdl/yt_dlp_plugins/extractor/fastdl_speedups.py").writeText(
            """
            # Written by FastDL: keep YouTube's analysed player between runs (QuickJS takes ~13 s to redo it on a phone).
            try:
                from yt_dlp.extractor.youtube.jsc._builtin import quickjs as _quickjs
                _quickjs.QuickJSJCP._ENABLE_PREPROCESSED_PLAYER_CACHE = True
            except Exception:
                pass

            # Written by FastDL: signed out, Instagram's extractor first downloads the whole home page for a token that
            # only its "impersonated" request uses, and that request needs curl_cffi, which Android's yt-dlp lacks. Skip
            # that page there (one large download less per lookup); signed in, or with impersonation, nothing changes.
            try:
                from yt_dlp.extractor.instagram import InstagramIE as _InstagramIE
                _instagram_init = _InstagramIE._real_initialize

                def _fastdl_instagram_init(self):
                    if not self._is_logged_in and not self._can_impersonate:
                        return
                    _instagram_init(self)

                _InstagramIE._real_initialize = _fastdl_instagram_init
            except Exception:
                pass

            # Written by FastDL, debug builds only: how long each page took and how big it was (no addresses), to find
            # slow lookups. Printed to stderr, which FastDL's debug log keeps.
            if ${if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) "True" else "False"}:
                try:
                    import sys as _sys, time as _time
                    from yt_dlp.extractor.common import InfoExtractor as _IE
                    _download_webpage_handle = _IE._download_webpage_handle

                    def _timed_download_webpage_handle(self, url_or_request, video_id, note=None, *args, **kwargs):
                        t, size = _time.time(), 0
                        try:
                            res = _download_webpage_handle(self, url_or_request, video_id, note, *args, **kwargs)
                            size = len(res[0]) if isinstance(res, tuple) and isinstance(res[0], str) else 0
                            return res
                        finally:
                            print('[timing] %s: %.1f s, %d KB' % (note if isinstance(note, str) else 'webpage', _time.time() - t, size // 1024), file=_sys.stderr)

                    _IE._download_webpage_handle = _timed_download_webpage_handle
                except Exception:
                    pass

            # Written by FastDL: sites whose address from the phone's DNS can't be reached (seen on a mobile network: a
            # CDN node that never answered) are looked up at Cloudflare's public DNS instead. FastDL lists them in
            # DOH_HOSTS after such a timeout; everything else uses the phone's DNS as usual.
            import json as _json, socket as _socket, urllib.request as _request
            _DOH_HOSTS = '${dohFile(context).absolutePath}'
            _system_getaddrinfo = _socket.getaddrinfo
            _found = {}

            def _listed(host):
                try:
                    with open(_DOH_HOSTS) as f:
                        return host in {line.strip() for line in f}
                except OSError:
                    return False

            def _public_dns(host):
                if host not in _found:
                    req = _request.Request('https://1.1.1.1/dns-query?name=%s&type=A' % host, headers={'Accept': 'application/dns-json'})
                    with _request.urlopen(req, timeout=6) as r:
                        _found[host] = [a['data'] for a in _json.load(r).get('Answer', []) if a.get('type') == 1]
                return _found[host]

            def _getaddrinfo(host, port, family=0, type=0, proto=0, flags=0):
                if isinstance(host, str) and _listed(host):
                    try:
                        ips = _public_dns(host)
                        if ips:
                            return [(_socket.AF_INET, type or _socket.SOCK_STREAM, proto or 6, '', (ip, int(port or 0))) for ip in ips]
                    except Exception:
                        pass
                return _system_getaddrinfo(host, port, family, type, proto, flags)

            _socket.getaddrinfo = _getaddrinfo
            """.trimIndent() + "\n",
        )
        root.absolutePath
    }.getOrNull()

    /** Hosts yt-dlp looks up at a public DNS (see the plugin), one per line. */
    private fun dohFile(context: Context) = File(context.filesDir, "doh-hosts.txt")

    /** yt-dlp timed out on [url]'s site: from now on its address comes from a public DNS. False if it already did. */
    private fun usePublicDns(context: Context, url: String): Boolean {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return false
        val file = dohFile(context)
        if (file.isFile && host in file.readLines()) return false
        file.appendText(host + "\n")
        android.util.Log.i("FastDL", "$host: no answer through the phone's DNS address, using a public DNS for it")
        return true
    }

    /** What every yt-dlp run gets: the shared cache, FastDL's plugin, and the browser's sign-ins if there are any. */
    fun YoutubeDLRequest.withFastDLOptions(): YoutubeDLRequest = apply {
        cachePath?.let { addOption("--cache-dir", it) }
        pluginPath?.let { addOption("--plugin-dirs", it) }
        // signed in to Instagram/Facebook in FastDL's browser: reels that need a login download (also from Share)
        appContext?.let(::signInFile)?.takeIf { it.isFile && it.length() > 0 }?.let { addOption("--cookies", it.absolutePath) }
    }

    /** The sign-ins from FastDL's browser, in yt-dlp's cookie-file format (written by exportSignIns, private to FastDL). */
    fun signInFile(context: Context) = File(context.filesDir, "sign-ins.txt")

    fun isYouTube(url: String) =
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
    /** One yt-dlp lookup: its JSON answer and what it said on the side (warnings). */
    private fun lookup(context: Context, url: String, extractorArgs: String?, stallSeconds: Int = 10): Pair<String, String> {
        val request = YoutubeDLRequest(url).addOption("--no-playlist").addOption("--dump-single-json")
            .withFastDLOptions()
            // Mobile networks stall: a request that gets nothing for 10 s is retried on a new connection (which then
            // usually answers at once) instead of waiting ~30 s. Measured: one stalled lookup went from 87 s to 27 s.
            .addOption("--socket-timeout", stallSeconds)
            .addOption("--extractor-retries", 5)
        if (extractorArgs != null) request.addOption("--extractor-args", extractorArgs)
        val debug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debug) request.addOption("--verbose")
        val t0 = System.currentTimeMillis()
        fun log(err: String?) {
            if (!debug) return
            // debug builds: how long, and yt-dlp's steps without IDs or links ("[Instagram] Downloading JSON metadata")
            val steps = err.orEmpty().lineSequence().filter { it.isNotBlank() && !it.startsWith("[debug] ") }
                .filter { !it.startsWith(" ") } // a Python traceback's lines (they quote the command line and link)
                .map {
                    it.replace(Regex("""https?://\S+"""), "<link>").replace(Regex("""^(ERROR: )?(\[\w+\]) [\w-]+: """), "$1$2 ")
                        .substringBefore(" (caused by")
                }.toList()
            android.util.Log.d("FastDLLookup", "${System.currentTimeMillis() - t0} ms, cookies=${signInFile(context).let { it.isFile && it.length() > 0 }}, steps=$steps")
        }
        val response = try {
            YoutubeDL.getInstance().execute(request)
        } catch (e: Exception) {
            log(e.message)
            throw e
        }
        log(response.err)
        val json = response.out.lineSequence().lastOrNull { it.trimStart().startsWith("{") }
            ?: throw IllegalStateException(response.err.ifBlank { "No video found on this page." })
        return json to response.err
    }

    private val prepared = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Future<File?>>()
    private val preparedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val menuCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, VideoMenu>>()
    private val inflightMenus = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<VideoMenu>>()
    private const val MENU_CACHE_TTL_MS = 5 * 60_000L
    private val background = java.util.concurrent.Executors.newCachedThreadPool()

    /**
     * The full lookup (with YouTube's JavaScript check solved, ~13 s of QuickJS on a phone) whose stream links the
     * download uses. Started as soon as the menu is shown, so it runs while the user is choosing.
     */
    private fun prepare(context: Context, url: String) {
        val prev = prepared[url]
        val at = preparedAt[url] ?: 0L
        if (prev != null && System.currentTimeMillis() - at < 10 * 60_000L) {
            if (!prev.isDone) return
            val f = runCatching { prev.get() }.getOrNull()
            if (f != null && f.isFile && f.length() > 0) return
        }
        preparedAt[url] = System.currentTimeMillis()
        prepared[url] = background.submit<File?> { fullLookup(context, url) }
    }

    /**
     * yt-dlp's full answer for [url] saved to a file, or null if it failed. 15 s per stall here (not 10): the 2.5 MB
     * player script must survive a short stall, or YouTube's check fails and the links are throttled.
     */
    fun fullLookup(context: Context, url: String): File? {
        val t0 = System.currentTimeMillis()
        val args = if (isYouTube(url)) "youtube:skip=hls" else null
        return runCatching {
            var (json, err) = lookup(context, url, args, stallSeconds = 15)
            android.util.Log.i("FastDL", "full lookup: ${System.currentTimeMillis() - t0} ms, " +
                if ("challenge solving failed" in err) "challenge FAILED, retrying" else "ok")
            if ("challenge solving failed" in err) json = lookup(context, url, args, stallSeconds = 15).first // one more try
            File(context.cacheDir, "info-${url.hashCode().toUInt()}.json").apply { writeText(json) }
        }.onFailure { android.util.Log.w("FastDL", "full lookup failed: ${it.message}") }.getOrNull()
    }

    /**
     * The full lookup the menu started for [url]: waits for it as long as it runs (checking [stopped] every second, so
     * Pause still works), or null if there is none or it failed.
     */
    fun preparedInfo(url: String, stopped: () -> Boolean): File? {
        val future = prepared[url] ?: return null
        while (!stopped()) {
            try {
                return future.get(1, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // still looking: keep waiting
            } catch (_: Exception) {
                return null
            }
        }
        return null
    }

    /** The stream links for [url] are there: picking a quality starts downloading at once. */
    fun linksReady(url: String): Boolean = !isYouTube(url) || prepared[url]?.let { it.isDone && runCatching { it.get() }.getOrNull() != null } == true

    /** The app's context, for lookups started by a download (set by [init]). */
    @Volatile var appContext: Context? = null; private set

    fun qualities(context: Context, url: String): VideoMenu {
        val now = System.currentTimeMillis()
        menuCache[url]?.let { (ts, cached) ->
            if (now - ts < MENU_CACHE_TTL_MS) {
                if (isYouTube(url)) prepare(context, url)
                return cached
            }
            menuCache.remove(url)
        }
        val fresh = java.util.concurrent.CompletableFuture<VideoMenu>()
        val existing = inflightMenus.putIfAbsent(url, fresh)
        if (existing != null) {
            return try {
                existing.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                throw (e.cause as? Exception) ?: e
            }
        }
        try {
            val menu = computeQualities(context, url)
            if (menuCache.size >= 32) {
                val cutoff = System.currentTimeMillis() - MENU_CACHE_TTL_MS
                menuCache.entries.removeIf { it.value.first < cutoff }
                if (menuCache.size >= 32) menuCache.clear()
            }
            menuCache[url] = System.currentTimeMillis() to menu
            fresh.complete(menu)
            return menu
        } catch (e: Throwable) {
            fresh.completeExceptionally(e)
            throw e
        } finally {
            inflightMenus.remove(url, fresh)
        }
    }

    private fun computeQualities(context: Context, url: String): VideoMenu {
        init(context)
        awaitFirstUpdate(context)
        val youtube = isYouTube(url)
        // YouTube: the menu only needs the list of qualities, and that comes without solving YouTube's JavaScript check
        // (player_skip=js): 6 s instead of 20 s on a phone. The full lookup with usable links runs meanwhile (prepare).
        // The HLS manifest is skipped too (one more round trip, no extra quality).
        // The full lookup starts right now too, side by side: its links are usually ready soon after the menu.
        if (youtube) prepare(context, url)
        // Ordinary web pages: 20 s per stall. They are often slow to send (one took 8 s on a PC), and 10 s made such pages
        // time out on a phone. Video sites answer at once, so 10 s: a connection stuck in its handshake on mobile data
        // (seen with Facebook: 20 s lost, then the retry took 4 s) is given up on and retried sooner.
        val args = if (youtube) "youtube:skip=hls;player_skip=js" else null
        val stall = if (isVideoSite(url)) 10 else 20
        fun menuLookup(): JSONObject {
            val (json, _) = try {
                lookup(context, url, args, stallSeconds = stall)
            } catch (e: Exception) {
                val message = e.message.orEmpty()
                if ("timed out" !in message) throw e
                // Once more, on a new connection (the stalled one usually was the only problem). Only when the site's
                // address never answered, with its address from a public DNS: a handshake timeout means it did answer.
                if ("handshake" !in message) usePublicDns(context, url)
                lookup(context, url, args, stallSeconds = stall)
            }
            var info = JSONObject(json)
            // A web page with several videos comes back as a list ("entries"): the menu offers the first one that has any.
            info.optJSONArray("entries")?.let { e ->
                (0 until e.length()).mapNotNull { e.optJSONObject(it) }.firstOrNull { (it.optJSONArray("formats")?.length() ?: 0) > 0 }
                    ?.let { first -> info = first.apply { if (optString("title").isEmpty()) put("title", JSONObject(json).optString("title")) } }
            }
            return info
        }
        val info: JSONObject
        val keep: File?
        if (youtube) {
            info = menuLookup()
            keep = null // the download takes the full lookup started above
        } else {
            // the same lookup serves the download: "Download now" while it runs waits for it (preparedInfo), not a second one
            val future = background.submit<File?> {
                File(context.cacheDir, "info-${url.hashCode().toUInt()}.json").apply { writeText(menuLookup().toString()) }
            }
            prepared[url] = future
            keep = try {
                future.get()!!
            } catch (e: java.util.concurrent.ExecutionException) {
                throw (e.cause as? Exception) ?: e
            }
            info = JSONObject(keep.readText())
        }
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
        // Plain video files on a web page often come without a resolution: offer the file itself (mp4 first), which
        // FastDL's engine then downloads over several connections like any file.
        if (best.isEmpty()) {
            formats.filter { !it.isAudioOnly && it.id.isNotEmpty() }.maxWithOrNull(compareBy<Fmt>({ it.ext == "mp4" }, { it.size ?: 0L }))?.let { v ->
                items.add(0, Quality("Original video", v.id, v.ext, v.size, v.approx))
            }
        }
        if (items.isEmpty()) items += Quality("Best quality", null, info.optString("ext", "mp4"), null, false)
        return VideoMenu(
            info.optString("title", url), items, keep?.path,
            info.optString("thumbnail").ifEmpty { null }, duration.toLong(),
        )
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
        "No video formats found" in m -> "This post has no video, only photos. FastDL downloads videos."
        "Unsupported URL" in m -> "No video found on this page."
        "HTTP Error 429" in m -> "The site says too many requests. Wait a while, then retry."
        "Requested format is not available" in m -> "That quality isn't available any more: pick another one."
        ("HTTP Error 404" in m || "HTTP Error 403" in m) && ("[facebook]" in m || "[Instagram]" in m) ->
            "Facebook/Instagram didn't show this post to FastDL: it may need a sign-in. Sign in once in Apps → In FastDL, then retry."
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
    val thumbnail: String? = null,
) : Task {
    @Volatile override var status = Status.QUEUED; private set
    override val retryable: Boolean get() = status == Status.ERROR && error?.startsWith("Can't reach") == true
    @Volatile private var done = 0L
    @Volatile private var size: Long? = quality.size
    @Volatile private var error: String? = null
    @Volatile private var file: File? = null
    @Volatile private var stopped = false

    /** Waiting for the video's lookup (its links), not for the video's server: the card says "Finding the video". */
    @Volatile var finding = false
    @Volatile private var discarded = false

    private val work get() = File(dir, "video-$id")
    // A video added among several links has no title yet (yt-dlp finds it): shown by its site until then.
    private val name get() = title.ifBlank { "Video from " + (runCatching { java.net.URI(url).host?.removePrefix("www.") }.getOrNull() ?: "the web") }
        .replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").take(120) + ".${quality.ext}"

    override fun snapshot(): Info {
        val streams = parts
        // the bar shows the biggest stream (the video) filling up; the connections of both streams count
        val bar = if (status == Status.DONE) List(8) { 1f } else streams.maxByOrNull { it.size ?: 0L }?.parts().orEmpty()
        return Info(id, url, file?.name ?: name, size, done, status, error, file, bar, streams.sumOf { it.active })
    }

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
        val began = System.currentTimeMillis()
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
        android.util.Log.i("FastDL", "video $id: streams downloaded in ${System.currentTimeMillis() - began} ms, ${done} bytes")
        if (streams.size == 1) return true // a single file: nothing to join
        val joinStart = System.currentTimeMillis()
        YoutubeDL.getInstance().execute(
            YoutubeDLRequest(emptyList<String>()).apply {
                addOption("--load-info-json", info.absolutePath)
                addOption("-f", selector)
                addOption("--merge-output-format", "mp4/mkv")
                addOption("-o", File(work, "video.%(ext)s").absolutePath)
                with(Ytdl) { withFastDLOptions() }
            },
            id,
        )
        android.util.Log.i("FastDL", "video $id: joined in ${System.currentTimeMillis() - joinStart} ms")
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
            // YouTube: the full lookup the menu started in the background (it usually finished while the user chose)
            val waitStart = System.currentTimeMillis()
            finding = true
            var info = infoJson?.let(::File) ?: Ytdl.preparedInfo(url) { stopped }
            // no saved answer (a restored download, or the background lookup failed): look it up here, still the fast way
            if (info == null && !stopped) info = Ytdl.appContext?.let { Ytdl.fullLookup(it, url) }
            finding = false
            android.util.Log.i("FastDL", "video $id: links ready after ${System.currentTimeMillis() - waitStart} ms (${info?.name})")
            val saved = info?.takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() < 60 * 60 * 1000L }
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
                    // no title (added among several links): yt-dlp already named it after the video's real title
                    val named = if (title.isBlank()) found else File(work, "${title.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").take(120)}.${found.extension}")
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
            with(Ytdl) { withFastDLOptions() }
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
