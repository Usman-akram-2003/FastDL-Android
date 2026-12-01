package dev.fastdl.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.Request
import org.json.JSONArray

/**
 * Updates from GitHub: the FastDL-Android repository's releases, tagged vX.Y.Z (android-vX.Y.Z while Android shared the
 * Windows repository). The newest one with an .apk is offered: its
 * page opens in the browser, where the user downloads and installs it (FastDL itself can't install apps).
 */
object Updates {
    private const val RELEASES = "https://api.github.com/repos/Usman-akram-2003/FastDL-Android/releases?per_page=30"
    private const val PREFS = "updates"
    private const val KEEP_MS = 30 * 60 * 1000L // GitHub allows 60 unauthenticated checks an hour: reuse an answer for 30 min

    data class Release(val version: String, val page: String, val notes: String)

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
                if ((0 until assets.length()).map { assets.getJSONObject(it) }.none { it.optString("name").endsWith(".apk") }) return@mapNotNull null
                Release(r.optString("tag_name").removePrefix("android-").removePrefix("v"), r.optString("html_url"), r.optString("body").take(400))
            }
            .maxWithOrNull { a, b -> if (newer(a.version, b.version)) 1 else if (newer(b.version, a.version)) -1 else 0 }
    }

    /** A release newer than the installed app, or null (also when offline: no nagging about something unknown). */
    fun available(context: Context, fresh: Boolean = false): Release? =
        runCatching { latest(context, fresh) }.getOrNull()?.takeIf { newer(it.version, current(context)) }

    /** The release's page, in a browser (a browser, not FastDL's own "Open with"). */
    fun open(context: Context, release: Release) {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(release.page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        view.selector = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER)
        runCatching { context.startActivity(view) }
    }
}
