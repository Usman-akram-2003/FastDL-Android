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
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        if (!Account.allowed()) { // signed out: FastDL's own screen asks to sign in first
            Toast.makeText(this, "Sign in to FastDL first, then share the link again.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return finish()
        }
        handle(linkFrom(intent))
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
