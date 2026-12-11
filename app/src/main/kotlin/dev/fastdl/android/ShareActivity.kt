package dev.fastdl.android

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
 * FastDL's download button inside Instagram, Facebook ... opens it too, with [FROM_CLIPBOARD]: the link is the one just
 * copied there with Share → Copy link. Android lets an app read the clipboard only while it has the focus, so it is read
 * once this window has it. This window is open to every app (for Share), so the clipboard read needs [key], which only
 * FastDL's own process knows: no other app can make FastDL read the clipboard.
 */
class ShareActivity : ComponentActivity() {
    companion object {
        const val FROM_CLIPBOARD = "dev.fastdl.android.FROM_CLIPBOARD"

        /** With [FROM_CLIPBOARD]: the time of the tap (ms); only a link copied after it is taken. */
        const val COPIED_AFTER = "copiedAfter"

        /** With [FROM_CLIPBOARD]: must be [key]. */
        const val KEY = "key"

        /** A secret made fresh each time FastDL starts; it never leaves FastDL's process. */
        val key: String = java.util.UUID.randomUUID().toString()
    }

    private var waitingForClipboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        if (!Account.allowed()) { // signed out: FastDL's own screen asks to sign in first
            Toast.makeText(this, "Sign in to FastDL first, then share the link again.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return finish()
        }
        if (intent?.action == FROM_CLIPBOARD) {
            // only FastDL's own download button knows the key; anything else asking for the clipboard is ignored
            waitingForClipboard = savedInstanceState == null && intent.getStringExtra(KEY) == key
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
     * downloaded by mistake.
     */
    private fun readCopiedLink(after: Long, deadline: Long) {
        val clip = runCatching { getSystemService(android.content.ClipboardManager::class.java)?.primaryClip }.getOrNull()
        val fresh = clip != null && (after == 0L || clip.description.timestamp >= after - 1000)
        val link = if (fresh) LINK.find(clip!!.getItemAt(0)?.coerceToText(this)?.toString().orEmpty())?.value else null
        VideoButtonService.debugNote(this, "clip: has=${clip != null} at=${clip?.description?.timestamp} tap=$after fresh=$fresh link=${link != null} focus=${hasWindowFocus()}")
        when {
            link != null -> handle(link)
            System.currentTimeMillis() < deadline && !isFinishing -> window.decorView.postDelayed({ readCopiedLink(after, deadline) }, 50) // every 50 ms: the menu opens as soon as the link is there
            else -> {
                Toast.makeText(this, VideoButtonService.HOW_TO, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun handle(link: String?) {
        when {
            link == null -> {
                Toast.makeText(this, "No web link found in what was shared", Toast.LENGTH_LONG).show()
                finish()
            }
            isTorrent(link) -> {
                if (Downloads.add(link)) Toast.makeText(this, "Torrent added to FastDL", Toast.LENGTH_SHORT).show()
                finish()
            }
            isPlaylistUrl(link) -> setContent {
                FastDLTheme { PlaylistSheet(link, onDismiss = { finish() }) }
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
