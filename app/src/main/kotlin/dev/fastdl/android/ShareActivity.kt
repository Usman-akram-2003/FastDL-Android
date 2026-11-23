package dev.fastdl.android

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

/**
 * Where "Share -> FastDL" and "Open with FastDL" land: a see-through window over the app the link came from, not the
 * whole FastDL screen. A video page shows only the quality sheet; a file starts downloading at once. Either way the
 * window closes and the download carries on in the background with its notification.
 *
 * FastDL's download button (over Instagram, Facebook ...) opens it too, with [FROM_CLIPBOARD]: the link is the one just copied
 * there with Share → Copy link. Android lets an app read the clipboard only while it has the focus, so it is read once
 * this window has it.
 */
class ShareActivity : ComponentActivity() {
    companion object {
        const val FROM_CLIPBOARD = "dev.fastdl.android.FROM_CLIPBOARD"

        /** With [FROM_CLIPBOARD]: the time of the tap (ms); only a link copied after it is taken. */
        const val COPIED_AFTER = "copiedAfter"
    }

    private var waitingForClipboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        if (intent?.action == FROM_CLIPBOARD) {
            waitingForClipboard = savedInstanceState == null
            if (!waitingForClipboard) finish()
            return
        }
        handle(linkFrom(intent))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !waitingForClipboard) return
        waitingForClipboard = false
        readCopiedLink(intent.getLongExtra(COPIED_AFTER, 0L), System.currentTimeMillis() + 6000)
    }

    /**
     * The link the app copied after [after] (the tap). Instagram makes its share link online first, so it may arrive a
     * second or two later: checks every 250 ms until [deadline]. An older clip is skipped so a previous link is never
     * downloaded by mistake. Android lets an app read the clipboard only while it has the focus, so this window reads it.
     */
    private fun readCopiedLink(after: Long, deadline: Long) {
        val clip = runCatching { getSystemService(ClipboardManager::class.java)?.primaryClip }.getOrNull()
        val fresh = clip != null && (after == 0L || clip.description.timestamp >= after - 1000)
        val link = if (fresh) LINK.find(clip!!.getItemAt(0)?.coerceToText(this)?.toString().orEmpty())?.value else null
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) { // times and yes/no only, never the clip
            android.util.Log.d("FastDLButton", "clip: has=${runCatching { getSystemService(ClipboardManager::class.java)?.hasPrimaryClip() }.getOrNull()} focus=${hasWindowFocus()} at=${clip?.description?.timestamp} tap=$after fresh=$fresh link=${link != null}")
        }
        when {
            link != null -> handle(link)
            System.currentTimeMillis() < deadline && !isFinishing -> window.decorView.postDelayed({ readCopiedLink(after, deadline) }, 250)
            else -> {
                Toast.makeText(this, VideoButtonService.HOW_TO, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun handle(link: String?) {
        if (link != null && applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // debug builds: what kind of link, never the link (a Meta/YouTube/TikTok host name, else just "another site")
            val host = runCatching { java.net.URI(link).host }.getOrNull().orEmpty().lowercase()
            val known = listOf("facebook", "fb.", "instagram", "youtu", "tiktok").any { it in host }
            android.util.Log.d("FastDLButton", "link: host=${if (known) host else "another site"} videoSite=${isVideoSite(link)}")
        }
        when {
            link == null -> {
                Toast.makeText(this, "No web link found in what was shared", Toast.LENGTH_LONG).show()
                finish()
            }
            isTorrent(link) -> {
                if (Downloads.add(link)) Toast.makeText(this, "Torrent added to FastDL", Toast.LENGTH_SHORT).show()
                finish()
            }
            isVideoSite(link) -> showQualities(link)
            // another site: a file starts downloading; a web page gets the quality sheet (yt-dlp looks for its video)
            else -> Downloads.checkLink(
                link,
                onFile = {
                    Toast.makeText(this, "Downloading in FastDL", Toast.LENGTH_SHORT).show()
                    finish()
                },
                onPage = { showQualities(link) },
            )
        }
    }

    private fun showQualities(link: String) = setContent {
        FastDLTheme {
            QualitySheet(link, onDismiss = { finish() })
        }
    }

    /**
     * Hidden behind another app (the user went back to it): close. A see-through window left in the background only
     * comes back later, stale, in front of the next link (seen: a YouTube menu shown again for a Facebook tap).
     */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0) // just disappear: no slide over the app underneath
    }

    private val LINK = Regex("""(?i)(https?://|magnet:\?)\S+""")

    private fun linkFrom(intent: Intent?): String? {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return null
        return LINK.find(text)?.value
    }
}
