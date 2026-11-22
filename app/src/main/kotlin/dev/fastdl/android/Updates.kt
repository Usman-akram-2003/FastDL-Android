package dev.fastdl.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.fastdl.engine.Download
import dev.fastdl.engine.Status
import okhttp3.Request
import org.json.JSONArray
import java.io.File

/**
 * Updates from GitHub: the FastDL-Android repository's releases, tagged vX.Y.Z (android-vX.Y.Z while Android shared the
 * Windows repository). The newest one with an .apk is offered; installing downloads it with FastDL's engine
 * and hands it to Android's installer. Only a build signed with the same key can replace the installed app.
 */
object Updates {
    private const val RELEASES = "https://api.github.com/repos/Usman-akram-2003/FastDL-Android/releases?per_page=30"
    private const val PREFS = "updates"
    private const val KEEP_MS = 30 * 60 * 1000L // GitHub allows 60 unauthenticated checks an hour: reuse an answer for 30 min

    data class Release(val version: String, val apkUrl: String, val notes: String)

    fun current(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "0"

    /** "0.10.1" > "0.9.3": compared number by number. */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** The newest Android release with an APK, or null. Throws when GitHub can't be reached (and nothing is cached). */
    fun latest(context: Context, fresh: Boolean = false): Release? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = prefs.getString("json", null)?.takeIf { !fresh && System.currentTimeMillis() - prefs.getLong("at", 0) < KEEP_MS }
            ?: Downloads.client.newCall(
                Request.Builder().url(RELEASES).header("Accept", "application/vnd.github+json").header("User-Agent", "FastDL-Android").build(),
            ).execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException("GitHub answered ${r.code}")
                r.body!!.string()
            }.also { prefs.edit().putString("json", it).putLong("at", System.currentTimeMillis()).apply() }
        val arr = JSONArray(json)
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { !it.optBoolean("draft") && Regex("""^(android-)?v\d""").containsMatchIn(it.optString("tag_name")) }
            .mapNotNull { r ->
                val assets = r.optJSONArray("assets") ?: return@mapNotNull null
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.optString("name").endsWith(".apk") } ?: return@mapNotNull null
                Release(r.optString("tag_name").removePrefix("android-").removePrefix("v"), apk.optString("browser_download_url"), r.optString("body").take(400))
            }
            .maxWithOrNull { a, b -> if (newer(a.version, b.version)) 1 else if (newer(b.version, a.version)) -1 else 0 }
    }

    /** A release newer than the installed app, or null (also when offline: no nagging about something unknown). */
    fun available(context: Context, fresh: Boolean = false): Release? =
        runCatching { latest(context, fresh) }.getOrNull()?.takeIf { newer(it.version, current(context)) }

    /**
     * Downloads the APK (progress 0..1 through [progress]) and opens Android's installer. Returns null when it
     * started, or what went wrong. The first time, Android asks to allow installing apps from FastDL: that settings
     * page is opened instead, and Update now works when the user comes back.
     */
    fun install(context: Context, release: Release, progress: (Float) -> Unit): String? {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return "Allow FastDL to install updates, then tap Update now again."
        }
        val dir = File(context.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
        val d = Download("update", release.apkUrl, dir, Downloads.client, 8, fileName = "FastDL-${release.version}.apk")
        val t = Thread { d.run() }.apply { start() }
        while (t.isAlive) {
            val s = d.snapshot()
            s.size?.takeIf { it > 0 }?.let { progress(s.done.toFloat() / it) }
            Thread.sleep(300)
        }
        val apk = d.snapshot().file
        if (d.status != Status.DONE || apk == null) return "The update couldn't be downloaded: ${d.snapshot().error}"
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return null
    }
}
