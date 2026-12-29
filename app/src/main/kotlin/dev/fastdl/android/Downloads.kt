package dev.fastdl.android

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.fastdl.engine.Download
import dev.fastdl.engine.Task
import dev.fastdl.engine.Status
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One line of the list, as the screen and the notification show it. */
data class DownloadRow(
    val id: String, val url: String, val name: String, val status: Status,
    val done: Long, val size: Long?, val speed: Long, val error: String?,
    val savedTo: String?, val uri: android.net.Uri?, val mime: String,
    /** See [dev.fastdl.engine.Info.parts]; empty = unknown. */
    val parts: List<Float> = emptyList(),
    val connections: Int = 0,
    /** A video's picture (web link). */
    val thumbnail: String? = null,
    /** A video still being looked up (see [VideoJob.finding]). */
    val finding: Boolean = false,
)

/**
 * The download list: starts up to [Prefs.maxActive] at a time, publishes finished files to Downloads/FastDL, and remembers
 * unfinished ones across app restarts (their progress itself is in the engine's .fdl files).
 */
object Downloads {

    private lateinit var app: Context
    internal val client by lazy {
        OkHttpClient.Builder()
        // HTTP/1.1 only: over HTTP/2 (YouTube, most CDNs) all "8 connections" would share ONE connection to the server,
        // and splitting the file would gain little. 1.1 gives each its own, which is the point of FastDL.
        // (measured on a phone, YouTube 480p: the same speed either way there, ~7 MB/s; the mobile line was the limit)
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectionPool(okhttp3.ConnectionPool(48, 5, TimeUnit.MINUTES)) // 3 downloads x 16 connections, kept warm
        .connectTimeout(15, TimeUnit.SECONDS)
        // A connection that receives nothing for 12 s is dropped and its piece continues on a fresh one (mobile
        // networks stall for 10-20 s at a time; waiting 30 s left the whole download standing still).
        .readTimeout(12, TimeUnit.SECONDS)
        .build()
    }
    private val workers = Executors.newCachedThreadPool()
    private val ticker = Executors.newSingleThreadScheduledExecutor()

    private class Item(val d: Task) {
        @Volatile var saved: Saved? = null
        @Volatile var publishing = false
        /** Paused or failed before the app last closed: shown so, and not started until the user (or a returning network) says. */
        @Volatile var held: Status? = null
        @Volatile var heldError: String? = null
        /** When it last failed (for "resume when the internet is back"). */
        @Volatile var failedAt = 0L
        /** Sent with every request (from the built-in browser: its cookies and the page it came from). */
        var headers: Map<String, String> = emptyMap()
        var lastDone = 0L
        var lastTime = 0L
        var speed = 0L
    }

    private val items = LinkedHashMap<String, Item>() // guarded by this
    private val running = HashSet<String>()           // guarded by this
    @Volatile private var dirty = true
    private val _rows = MutableStateFlow<List<DownloadRow>>(emptyList())
    val rows: StateFlow<List<DownloadRow>> = _rows

    val activeCount: Int get() = synchronized(this) { running.size }

    private fun scheduleTick() {
        val delayMs = if (activeCount > 0 || dirty) 500L else 2000L
        ticker.schedule({
            runCatching { refresh(force = false) }
            scheduleTick()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        Account.init(app) // new downloads need a signed-in account (add, addVideo)
        Prefs.load(app) // the Settings screen's choices: downloads at once, connections, video quality
        Sync.init(app) // cloud sync for portable settings + download history
        typicalSpeed = app.getSharedPreferences("ui", Context.MODE_PRIVATE).getLong("speed", 0)
        // Defer yt-dlp Python unpack past first-frame render so cold startup stays snappy (on-demand init still works immediately)
        ticker.schedule({ workers.execute { runCatching { Ytdl.init(app) } } }, 2500, TimeUnit.MILLISECONDS)
        restore()
        watchNetwork()
        refresh(force = true)
        scheduleTick()
    }

    private val dir: File get() = File(app.getExternalFilesDir(null) ?: app.filesDir, "downloads")

    /** Returns false for something that isn't an http(s) or magnet link. Torrents (magnet, .torrent) go to aria2c. */
    fun add(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        if (!Account.allowed()) return false // signed out: the sign-in screen shows instead
        Account.checkIfDue(app, 60_000) // an admin's Deactivate or Sign out counts from the next download on
        val clean = url.trim()
        if (!Regex("""(?i)^(https?://|magnet:\?)\S+$""").matches(clean)) return false
        synchronized(this) {
            val id = UUID.randomUUID().toString().take(8)
            items[id] = Item(if (isTorrent(clean)) TorrentJob(id, clean, dir, app) else fileDownload(id, clean, headers)).also { it.headers = headers }
            dirty = true
            save()
        }
        kick()
        refresh(force = true)
        Sync.noteDownloadChanged()
        return true
    }

    /**
     * A link from a site that isn't a known video site: one quick request tells whether it is a file (download it,
     * [onFile]) or a web page ([onPage]: yt-dlp then looks for a video on it, which works on thousands of sites).
     * Both callbacks run on the main thread. Unreachable links go the file way and show their error there.
     */
    fun checkLink(url: String, onFile: () -> Unit, onPage: () -> Unit) {
        workers.execute {
            // twice: a slow site's first answer can time out, and a page taken for a file only fails later
            var problem: Throwable? = null
            for (attempt in 1..2) {
                problem = runCatching { dev.fastdl.engine.probe(client, url) }.exceptionOrNull()
                if (problem == null || problem is dev.fastdl.engine.WebPageException) break
                android.util.Log.w("FastDL", "link check $attempt failed: $problem")
            }
            val page = problem is dev.fastdl.engine.WebPageException
            if (!page) add(url)
            android.os.Handler(android.os.Looper.getMainLooper()).post { if (page) onPage() else onFile() }
        }
    }

    /** A video in the quality the user picked (from [Ytdl.qualities]). */
    fun addVideo(url: String, title: String, quality: Quality, infoJson: String? = null, thumbnail: String? = null) {
        if (!Account.allowed()) return
        Account.checkIfDue(app, 60_000)
        synchronized(this) {
            val id = UUID.randomUUID().toString().take(8)
            items[id] = Item(VideoJob(id, url, title, quality, dir, infoJson, thumbnail))
            dirty = true
            save()
        }
        kick()
        refresh(force = true)
        Sync.noteDownloadChanged()
    }

    // ---- how many connections each site accepts (learned; forgotten after a week, sites change) ----
    private const val DAY = 24 * 60 * 60 * 1000L // a learned limit is forgotten after a day: sites change, and a bad hour shouldn't stick

    private fun hostOf(url: String) = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()

    private fun siteLimit(host: String): Int? {
        val o = runCatching { JSONObject(app.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("siteLimits", "{}")!!) }.getOrNull()
            ?.optJSONObject(host) ?: return null
        return o.optInt("n").takeIf { it > 0 && System.currentTimeMillis() - o.optLong("at") < DAY }
    }

    private fun rememberLimit(host: String, n: Int) {
        val prefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)
        val all = runCatching { JSONObject(prefs.getString("siteLimits", "{}")!!) }.getOrDefault(JSONObject())
        all.put(host, JSONObject().put("n", n).put("at", System.currentTimeMillis()))
        prefs.edit().putString("siteLimits", all.toString()).apply()
        android.util.Log.i("FastDL", "$host accepts $n connections: its next downloads start with that many")
    }

    /** A file: 8 connections, growing to 16 while that makes it faster; fewer where the site is known to refuse more. */
    private fun fileDownload(id: String, url: String, headers: Map<String, String> = emptyMap()): Download {
        val limit = siteLimit(hostOf(url))
        return Download(id, url, dir, client, connections = limit ?: Prefs.connections, headers = headers, grow = limit == null && Prefs.grow)
    }

    // ---- continue by itself when the internet comes back ----
    @Volatile private var lostAt = 0L

    private fun watchNetwork() {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onLost(network: android.net.Network) {
                lostAt = System.currentTimeMillis()
            }

            override fun onAvailable(network: android.net.Network) {
                // Downloads that failed on the network around the time it went away (a tunnel, Wi-Fi <-> mobile data)
                // continue now. One that failed while the network was fine stays failed: retrying can't help it.
                val lost = lostAt
                if (lost == 0L) return
                val again = synchronized(this@Downloads) {
                    items.values.filter { it.failedAt >= lost - 120_000 && (it.d.retryable || it.held == Status.ERROR && it.failedAt > 0) }
                        .onEach { queuedAgain.add(it.d.id); it.held = null }
                }
                if (again.isNotEmpty()) {
                    android.util.Log.i("FastDL", "network back: continuing ${again.size} download(s)")
                    kick()
                }
            }
        })
    }

    /** Finished ones off the list (their files stay in Downloads). */
    fun clearFinished() {
        synchronized(this) {
            items.values.removeAll { it.d.status == Status.DONE }
            save()
        }
        refresh()
    }

    /** The notification's Pause: every running download stops where it is (each can be resumed later). */
    fun pauseAll() {
        val runningNow = synchronized(this) {
            // the waiting ones too: otherwise they start the moment the running ones stop, and the data keeps flowing
            items.values.filter { it.d.id !in running && it.d.status == Status.QUEUED && it.held == null }.forEach {
                it.held = Status.PAUSED
                queuedAgain.remove(it.d.id)
            }
            save()
            items.values.filter { it.d.id in running }
        }
        runningNow.forEach { it.d.pause() }
        refresh()
    }

    /** [remove] off the main thread (the notification's Cancel: deleting a big partial file or folder takes a moment). */
    fun removeLater(id: String) = workers.execute { remove(id) }

    /** A finished download from an earlier run: only listed (its file is in Downloads/FastDL). */
    private class Finished(
        override val id: String, override val url: String, val name: String, val size: Long, val thumbnail: String?,
    ) : Task {
        override val status = Status.DONE
        override fun run() {}
        override fun pause() {}
        override fun discard() {}
        override fun snapshot() = dev.fastdl.engine.Info(id, url, name, size, size, Status.DONE, null, null, List(8) { 1f }, 0)
    }

    private fun thumbnailOf(d: Task) = (d as? VideoJob)?.thumbnail ?: (d as? Finished)?.thumbnail

    /** Finished downloads kept in the list across restarts (the newest ones; older ones drop off). */
    private const val HISTORY = 200

    fun pause(id: String) {
        synchronized(this) { items[id] }?.d?.pause()
        dirty = true
    }

    fun resume(id: String) {
        val item = synchronized(this) { items[id] } ?: return
        val d = item.d
        if (d.status == Status.PAUSED || d.status == Status.ERROR || item.held != null) {
            synchronized(this) {
                item.held = null
                queuedAgain.add(id)
                dirty = true
            }
            kick()
            refresh(force = true)
        }
    }

    /** Off the list; an unfinished download's partial files are deleted too. A finished file stays in Downloads. */
    fun remove(id: String) {
        val item = synchronized(this) {
            val removed = items.remove(id) ?: return
            // another download of the same link may be writing the very file a search would find: then don't search
            (removed.d as? Download)?.mayFindPartials = items.values.none { it.d.url == removed.d.url && it.d.status != Status.DONE }
            removed
        }
        item.d.discard()
        synchronized(this) { save() }
        Sync.noteDeleted(id)
        refresh()
    }

    /**
     * How fast one download usually goes here (bytes/s): the quality menu tells how long each choice will take.
     * Kept across restarts; 0 = not measured yet.
     */
    @Volatile var typicalSpeed = 0L
        private set(value) {
            field = value
            if (::app.isInitialized && System.currentTimeMillis() - speedSaved > 30_000) {
                speedSaved = System.currentTimeMillis()
                app.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putLong("speed", value).apply()
            }
        }
    private var speedSaved = 0L

    private val queuedAgain = HashSet<String>() // paused/failed ones the user asked to continue

    /** Start waiting downloads while fewer than Prefs.maxActive run. */
    private fun kick() {
        val toStart = synchronized(this) {
            val waiting = items.values.filter {
                it.d.id !in running && (it.d.status == Status.QUEUED && it.held == null || it.d.id in queuedAgain)
            }
            waiting.take(maxOf(0, Prefs.maxActive - running.size)).onEach {
                running.add(it.d.id)
                queuedAgain.remove(it.d.id)
            }
        }
        // Android 12+ refuses to start a foreground service from the background; when one more download starts after
        // another finished, the service is still running and is simply kept.
        if (toStart.isNotEmpty() && !DownloadService.running) {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        }
        for (item in toStart) {
            workers.execute {
                try {
                    val began = System.currentTimeMillis()
                    item.d.run()
                    val s = item.d.snapshot()
                    val secs = maxOf(1L, (System.currentTimeMillis() - began) / 1000)
                    android.util.Log.i("FastDL", "download ${s.id}: ${s.status} after $secs s, ${human(s.done)} at ${human(s.done / secs)}/s" +
                        ((item.d as? Download)?.let { ", ${it.reconnects} slow connection(s) replaced" } ?: "") +
                        (s.error?.let { ", error: $it" } ?: ""))
                    if (item.d.status == Status.DONE) publish(item)
                    if (item.d.status == Status.ERROR) item.failedAt = System.currentTimeMillis()
                    // a failure that will resume by itself once the network is back gets no "failed" notice (its card shows the state)
                    if (item.d.status == Status.DONE || item.d.status == Status.ERROR && !item.d.retryable) runCatching { notifyEnd(item) }
                    (item.d as? Download)?.limitedTo?.let { rememberLimit(hostOf(item.d.url), it) }
                } finally {
                    synchronized(this) {
                        running.remove(item.d.id)
                        save()
                    }
                    refresh()
                    kick()
                    Sync.noteDownloadChanged()
                }
            }
        }
    }

    private fun publish(item: Item) {
        (item.d as? TorrentJob)?.result?.let { result ->
            item.publishing = true
            try {
                item.saved = publishTorrent(app, result)
            } catch (e: Exception) {
                item.saved = Saved(result.path, null, mimeOf(result.name))
            } finally {
                item.publishing = false
            }
            return
        }
        val file = item.d.snapshot().file ?: return
        item.publishing = true
        try {
            val saved = publishToDownloads(app, file)
            item.saved = saved
            if (Prefs.autoExtract && isZipName(file.name)) {
                runCatching {
                    val n = saved.uri?.let { ArchiveExtractor.extractZipUri(app, it, file.name) } ?: 0
                    if (n > 0) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(app, "Extracted $n files from ${file.name}", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }.onFailure { android.util.Log.w("FastDL", "auto-extract failed: ${it.message}") }
            }
            if (item.d is VideoJob) file.parentFile?.delete() // the video's own working folder, empty by now
        } catch (e: Exception) {
            item.saved = Saved(file.path, null, mimeOf(file.name)) // stays in the app's own folder; still reachable over USB
        } finally {
            item.publishing = false
        }
    }

    private var progressLogged = 0L

    private fun refresh(force: Boolean = true) {
        if (!force && !dirty && activeCount == 0) return
        val now = System.currentTimeMillis()
        var anyActive = false
        val rows = synchronized(this) {
            dirty = false
            items.values.map { item ->
                val s = item.d.snapshot()
                if (s.status == Status.DOWNLOADING || item.publishing) anyActive = true
                if (s.status == Status.DOWNLOADING && item.lastTime > 0 && now > item.lastTime) {
                    val instant = (s.done - item.lastDone) * 1000 / (now - item.lastTime)
                    item.speed = (item.speed * 3 + maxOf(0, instant)) / 4 // smoothed
                    if (item.speed > 256 * 1024) typicalSpeed = if (typicalSpeed == 0L) item.speed else (typicalSpeed * 63 + item.speed) / 64 // slowly, from real downloads
                } else if (s.status != Status.DOWNLOADING) {
                    item.speed = 0
                }
                item.lastDone = s.done
                item.lastTime = now
                val name = s.name ?: s.url.substringBefore('?').substringAfterLast('/').ifEmpty { s.url }
                val saved = if (item.publishing) null else item.saved
                val held = item.held
                DownloadRow(
                    s.id, s.url, name, held ?: s.status, s.done, s.size, item.speed, if (held == Status.ERROR) item.heldError else s.error,
                    saved?.label, saved?.uri, saved?.mime ?: mimeOf(name), s.parts, s.connections, thumbnailOf(item.d), (item.d as? VideoJob)?.finding == true,
                )
            }
        }
        if (anyActive) dirty = true
        _rows.value = rows.reversed() // newest first
        if (now - progressLogged >= 10_000) { // a line every 10 s in logcat: speed and stalls can be checked afterwards
            progressLogged = now
            rows.filter { it.status == Status.DOWNLOADING }.forEach {
                android.util.Log.i("FastDL", "progress ${it.id}: ${human(it.done)} of ${it.size?.let(::human) ?: "?"} at ${human(it.speed)}/s, ${it.connections} connections")
            }
        }
    }

    // ---- the list survives a restart: unfinished downloads carry on from where they stopped, finished ones stay listed ----
    private val store: File get() = File(app.filesDir, "downloads.json")

    private fun save() {
        val arr = JSONArray()
        val finished = items.values.filter { it.d.status == Status.DONE && it.saved != null }
        val keep = finished.takeLast(HISTORY).toSet()
        for (it in items.values) {
            if (it.d.status == Status.DONE) {
                val saved = it.saved
                if (it !in keep || saved == null) continue // still being copied to Downloads, or too old to keep
                val s = it.d.snapshot()
                arr.put(
                    JSONObject().put("id", it.d.id).put("url", it.d.url).put("done", true)
                        .put("name", s.name ?: saved.label.substringAfterLast('/')).put("size", s.size ?: s.done)
                        .put("label", saved.label).put("uri", saved.uri?.toString() ?: "").put("mime", saved.mime)
                        .apply { thumbnailOf(it.d)?.let { t -> put("thumb", t) } },
                )
                continue
            }
            val o = JSONObject().put("id", it.d.id).put("url", it.d.url)
            // paused and failed ones stay so after a restart (they used to start again by themselves)
            when (it.held ?: it.d.status) {
                Status.PAUSED -> o.put("state", "paused")
                Status.ERROR -> o.put("state", "failed").put("error", it.heldError ?: it.d.snapshot().error.orEmpty())
                else -> {}
            }
            if (it.d is TorrentJob) o.put("torrent", true)
            if (it.headers.isNotEmpty()) o.put("headers", JSONObject(it.headers)) // the browser's cookies and referrer
            val v = it.d as? VideoJob
            if (v != null) {
                val q = v.quality
                o.put("title", v.title).put("label", q.label).put("format", q.format ?: "").put("ext", q.ext).put("size", q.size ?: -1)
                v.thumbnail?.let { o.put("thumb", it) }
            }
            arr.put(o)
        }
        // written beside, then swapped in: a kill mid-write must not leave a cut-off list (that lost every entry)
        runCatching {
            val tmp = File(store.path + ".tmp")
            tmp.writeText(arr.toString())
            java.nio.file.Files.move(tmp.toPath(), store.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /** Settings → Sign out of all sites: the sign-ins saved with unfinished downloads go too. */
    @Synchronized
    fun forgetCookies() {
        for (it in items.values) it.headers = it.headers.filterKeys { k -> !k.equals("Cookie", ignoreCase = true) }
        save()
    }

    private fun restore() {
        val arr = runCatching { JSONArray(store.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.getString("id")
            val url = o.getString("url")
            if (o.optBoolean("done")) { // a finished one: listed again as it was
                items[id] = Item(Finished(id, url, o.optString("name"), o.optLong("size"), o.optString("thumb").ifEmpty { null })).apply {
                    saved = Saved(o.optString("label"), o.optString("uri").ifEmpty { null }?.let(android.net.Uri::parse), o.optString("mime"))
                }
                continue
            }
            val savedHeaders = o.optJSONObject("headers")?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } }.orEmpty()
            // QUEUED: kick() starts it again; files resume from their .fdl, videos from yt-dlp's .part files
            items[id] = Item(
                if (o.has("title")) {
                    val q = Quality(o.getString("label"), o.getString("format").ifEmpty { null }, o.getString("ext"),
                        o.getLong("size").takeIf { it >= 0 }, false)
                    VideoJob(id, url, o.getString("title"), q, dir, thumbnail = o.optString("thumb").ifEmpty { null })
                } else if (o.optBoolean("torrent")) {
                    TorrentJob(id, url, dir, app)
                } else {
                    fileDownload(id, url, savedHeaders)
                },
            )
            items[id]!!.apply {
                headers = savedHeaders
                held = when (o.optString("state")) { "paused" -> Status.PAUSED; "failed" -> Status.ERROR; else -> null }
                heldError = o.optString("error").ifEmpty { null }
            }
        }
        if (items.values.any { it.held == null && it.d.status != Status.DONE }) kick()
        workers.execute { forgetDeleted() }
    }

    /** Finished files someone deleted since (in Files, in the gallery) leave the list, so a tap never opens nothing. */
    private fun forgetDeleted() {
        val gone = synchronized(this) { items.values.filter { it.d is Finished } }.filter { item ->
            val uri = item.saved?.uri ?: return@filter false
            runCatching { app.contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns._ID), null, null, null)?.use { it.count == 0 } ?: false } // no answer (media index not ready): keep it
                .getOrDefault(false)
        }
        if (gone.isEmpty()) return
        synchronized(this) {
            gone.forEach { items.remove(it.d.id) }
            save()
        }
        refresh()
    }

    // ---- "Download complete" / "Download failed" notifications ----
    private const val DONE_CHANNEL = "finished"

    /** One notification per finished or failed download: tap to open the file (or FastDL, for a failure). */
    private fun notifyEnd(item: Item) {
        val nm = app.getSystemService(android.app.NotificationManager::class.java) ?: return
        nm.createNotificationChannel(android.app.NotificationChannel(DONE_CHANNEL, "Finished downloads", android.app.NotificationManager.IMPORTANCE_LOW))
        val s = item.d.snapshot()
        val ok = s.status == Status.DONE
        val saved = item.saved
        val tap = if (ok && saved?.uri != null) {
            Intent(Intent.ACTION_VIEW).setDataAndType(saved.uri, saved.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(app, MainActivity::class.java)
        }
        val name = s.name ?: s.url.substringBefore('?').substringAfterLast('/')
        nm.notify(
            s.id.hashCode(),
            android.app.Notification.Builder(app, DONE_CHANNEL)
                .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(if (ok) "Download complete" else "Download failed")
                .setContentText(if (ok) "$name · ${human(s.size ?: s.done)}" else name)
                .setContentIntent(android.app.PendingIntent.getActivity(app, s.id.hashCode(), tap, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true)
                .build(),
        )
    }
}
