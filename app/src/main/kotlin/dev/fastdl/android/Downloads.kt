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
)

/**
 * The download list: starts up to [MAX_ACTIVE] at a time, publishes finished files to Downloads/FastDL, and remembers
 * unfinished ones across app restarts (their progress itself is in the engine's .fdl files).
 */
object Downloads {
    private const val MAX_ACTIVE = 3

    private lateinit var app: Context
    internal val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // A connection that receives nothing for 12 s is dropped and its piece continues on a fresh one (mobile
        // networks stall for 10-20 s at a time; waiting 30 s left the whole download standing still).
        .readTimeout(12, TimeUnit.SECONDS)
        .build()
    private val workers = Executors.newCachedThreadPool()
    private val ticker = Executors.newSingleThreadScheduledExecutor()

    private class Item(val d: Task) {
        @Volatile var saved: Saved? = null
        @Volatile var publishing = false
        var lastDone = 0L
        var lastTime = 0L
        var speed = 0L
    }

    private val items = LinkedHashMap<String, Item>() // guarded by this
    private val running = HashSet<String>()           // guarded by this
    private val _rows = MutableStateFlow<List<DownloadRow>>(emptyList())
    val rows: StateFlow<List<DownloadRow>> = _rows

    val activeCount: Int get() = synchronized(this) { running.size }

    @Synchronized
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        workers.execute { runCatching { Ytdl.init(app) } } // unpack yt-dlp's Python now, not when the first video is shared
        restore()
        ticker.scheduleWithFixedDelay({ refresh() }, 0, 500, TimeUnit.MILLISECONDS)
    }

    private val dir: File get() = File(app.getExternalFilesDir(null) ?: app.filesDir, "downloads")

    /** Returns false for something that isn't an http(s) link. */
    fun add(url: String): Boolean {
        val clean = url.trim()
        if (!Regex("""(?i)^https?://\S+$""").matches(clean)) return false
        synchronized(this) {
            val id = UUID.randomUUID().toString().take(8)
            items[id] = Item(Download(id, clean, dir, client))
            save()
        }
        kick()
        return true
    }

    /** A video in the quality the user picked (from [Ytdl.qualities]). */
    fun addVideo(url: String, title: String, quality: Quality, infoJson: String? = null) {
        synchronized(this) {
            val id = UUID.randomUUID().toString().take(8)
            items[id] = Item(VideoJob(id, url, title, quality, dir, infoJson))
            save()
        }
        kick()
    }

    /** Finished ones off the list (their files stay in Downloads). */
    fun clearFinished() {
        synchronized(this) { items.values.removeAll { it.d.status == Status.DONE } }
        refresh()
    }

    fun pause(id: String) {
        synchronized(this) { items[id] }?.d?.pause()
    }

    fun resume(id: String) {
        val d = synchronized(this) { items[id] }?.d ?: return
        if (d.status == Status.PAUSED || d.status == Status.ERROR) {
            synchronized(this) { queuedAgain.add(id) }
            kick()
        }
    }

    /** Off the list; an unfinished download's partial files are deleted too. A finished file stays in Downloads. */
    fun remove(id: String) {
        val item = synchronized(this) { items.remove(id) } ?: return
        item.d.discard()
        synchronized(this) { save() }
        refresh()
    }

    private val queuedAgain = HashSet<String>() // paused/failed ones the user asked to continue

    /** Start waiting downloads while fewer than MAX_ACTIVE run. */
    private fun kick() {
        val toStart = synchronized(this) {
            val waiting = items.values.filter {
                it.d.id !in running && (it.d.status == Status.QUEUED || it.d.id in queuedAgain)
            }
            waiting.take(maxOf(0, MAX_ACTIVE - running.size)).onEach {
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
                    item.d.run()
                    if (item.d.status == Status.DONE) publish(item)
                } finally {
                    synchronized(this) {
                        running.remove(item.d.id)
                        save()
                    }
                    refresh()
                    kick()
                }
            }
        }
    }

    private fun publish(item: Item) {
        val file = item.d.snapshot().file ?: return
        item.publishing = true
        try {
            item.saved = publishToDownloads(app, file)
            if (item.d is VideoJob) file.parentFile?.delete() // the video's own working folder, empty by now
        } catch (e: Exception) {
            item.saved = Saved(file.path, null, mimeOf(file.name)) // stays in the app's own folder; still reachable over USB
        } finally {
            item.publishing = false
        }
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        val rows = synchronized(this) {
            items.values.map { item ->
                val s = item.d.snapshot()
                if (s.status == Status.DOWNLOADING && item.lastTime > 0 && now > item.lastTime) {
                    val instant = (s.done - item.lastDone) * 1000 / (now - item.lastTime)
                    item.speed = (item.speed * 3 + maxOf(0, instant)) / 4 // smoothed
                } else if (s.status != Status.DOWNLOADING) {
                    item.speed = 0
                }
                item.lastDone = s.done
                item.lastTime = now
                val name = s.name ?: s.url.substringBefore('?').substringAfterLast('/').ifEmpty { s.url }
                val saved = if (item.publishing) null else item.saved
                DownloadRow(
                    s.id, s.url, name, s.status, s.done, s.size, item.speed, s.error,
                    saved?.label, saved?.uri, saved?.mime ?: mimeOf(name),
                )
            }
        }
        _rows.value = rows.reversed() // newest first
    }

    // ---- unfinished downloads survive a restart and carry on by themselves, from where they stopped ----
    private val store: File get() = File(app.filesDir, "downloads.json")

    private fun save() {
        val arr = JSONArray()
        items.values.filter { it.d.status != Status.DONE }.forEach {
            val o = JSONObject().put("id", it.d.id).put("url", it.d.url)
            val v = it.d as? VideoJob
            if (v != null) {
                val q = v.quality
                o.put("title", v.title).put("label", q.label).put("format", q.format ?: "").put("ext", q.ext).put("size", q.size ?: -1)
            }
            arr.put(o)
        }
        runCatching { store.writeText(arr.toString()) }
    }

    private fun restore() {
        val arr = runCatching { JSONArray(store.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.getString("id")
            val url = o.getString("url")
            // QUEUED: kick() starts it again; files resume from their .fdl, videos from yt-dlp's .part files
            items[id] = Item(
                if (o.has("title")) {
                    val q = Quality(o.getString("label"), o.getString("format").ifEmpty { null }, o.getString("ext"),
                        o.getLong("size").takeIf { it >= 0 }, false)
                    VideoJob(id, url, o.getString("title"), q, dir)
                } else {
                    Download(id, url, dir, client)
                },
            )
        }
        if (items.isNotEmpty()) kick()
    }
}
