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
 * The FastDL bubble (over Instagram, Facebook ...) opens it too, with [FROM_CLIPBOARD]: the link is the one just copied
 * there with Share → Copy link. Android lets an app read the clipboard only while it has the focus, so it is read once
 * this window has it.
 */
class ShareActivity : ComponentActivity() {
    companion object {
        const val FROM_CLIPBOARD = "dev.fastdl.android.FROM_CLIPBOARD"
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
        val text = runCatching {
            getSystemService(ClipboardManager::class.java)?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        val link = LINK.find(text)?.value
        if (link == null) {
            Toast.makeText(this, "First copy the video's link: Share → Copy link. Then tap the bubble.", Toast.LENGTH_LONG).show()
            finish()
        } else {
            handle(link)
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
