package dev.fastdl.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.fastdl.engine.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    /** A video page waiting for the user to pick a quality. */
    private var videoLink by mutableStateOf<String?>(null)
    /** A playlist/channel URL waiting for batch video selection. */
    private var playlistLink by mutableStateOf<String?>(null)
    /** True while MainActivity is started (in the foreground); stops idle background network polling. */
    private var isForeground by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 31) {
            // Remove Android 12+'s starting window immediately so only our single Compose SplashOverlay is shown.
            splashScreen.setOnExitAnimationListener { it.remove() }
        }
        Downloads.init(this)
        // Not again after a rotation, nor when Android reopens FastDL from the recent apps with the intent it first had
        if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) take(intent)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent {
            FastDLTheme {
                var showSplash by remember { mutableStateOf(!SplashState.shown) }
                val account by Account.state.collectAsState()
                LaunchedEffect(isForeground) { // while FastDL is in foreground: check-in every 15m + cloud sync every 5m
                    if (!isForeground) return@LaunchedEffect
                    Sync.syncIfDue(applicationContext)
                    withContext(Dispatchers.IO) { Remote.refreshOverview(applicationContext) }
                    while (isForeground) {
                        kotlinx.coroutines.delay(60_000)
                        if (!isForeground) break
                        Account.checkIfDue(applicationContext)
                        Sync.syncIfDue(applicationContext)
                    }
                }
                LaunchedEffect(account.allowed, isForeground) { // adaptive remote heartbeat: pauses when idle in background
                    if (!account.allowed) return@LaunchedEffect
                    if (isForeground) kotlinx.coroutines.delay(2_000)
                    while (isForeground || Downloads.activeCount > 0) {
                        withContext(Dispatchers.IO) { Remote.heartbeat(applicationContext) }
                        val busy = Downloads.activeCount > 0 || System.currentTimeMillis() < Remote.hotUntil
                        val delayMs = when {
                            !isForeground && Downloads.activeCount > 0 -> 10_000L
                            busy -> 5_000L
                            else -> 20_000L
                        }
                        kotlinx.coroutines.delay(delayMs)
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    if (!account.allowed) {
                        SignInScreen(this@MainActivity) // signed out: nothing else until then
                    } else {
                        Screen(
                            onAdd = ::route, onCheckUpdates = ::checkUpdates, copied = copiedLink, onCopiedDone = { copiedLink = null },
                            power = power, onPowerAction = ::fixPower, onPowerDismiss = ::dismissPower, onFindVideo = { videoLink = it },
                        )
                        videoLink?.let { QualitySheet(it, onDismiss = { videoLink = null }) }
                        playlistLink?.let { PlaylistSheet(it, onDismiss = { playlistLink = null }) }
                    }
                    updateUi?.let { UpdateDialog(it, Updates.current(this@MainActivity), onLater = { updateUi = null }, onUpdate = ::openUpdate) }
                    if (showSplash) {
                        SplashOverlay(onDone = { showSplash = false })
                    }
                }
            }
        }
    }

    /** A link the user copied in another app, offered at the top ("Get video"); null = none. */
    private var copiedLink by mutableStateOf<String?>(null)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            checkClipboard() // Android lets an app read the clipboard only while it has the focus
            checkPower() // also when coming back from the battery settings
        }
    }

    /**
     * A web link on the clipboard that is new since the last look. The clip's time is read first (that is silent); the
     * text only for a new clip, so Android's "FastDL pasted from your clipboard" note shows once per copied link.
     */
    private fun checkClipboard() {
        val cm = getSystemService(android.content.ClipboardManager::class.java) ?: return
        val desc = cm.primaryClipDescription ?: return
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (desc.timestamp == prefs.getLong("clipSeen", -1)) return
        prefs.edit().putLong("clipSeen", desc.timestamp).apply()
        if ((0 until desc.mimeTypeCount).none { desc.getMimeType(it).startsWith("text/") }) return
        val text = runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull() ?: return
        val link = Regex("""https?://\S+""").find(text)?.value ?: return
        if (Downloads.rows.value.none { it.url == link }) copiedLink = link
    }

    /** Battery saver, and whether Android limits FastDL's battery use: both slow downloads with the screen off. */
    private var power by mutableStateOf(PowerState(saver = false, unrestricted = true, askDismissed = true))

    private fun checkPower() {
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return
        // "Not now" counts for a week (it used to last forever, or only until FastDL was opened again)
        val dismissed = System.currentTimeMillis() - getSharedPreferences("ui", MODE_PRIVATE).getLong("batteryAskDismissedAt", 0) < 7 * 24 * 60 * 60 * 1000L
        power = PowerState(pm.isPowerSaveMode, pm.isIgnoringBatteryOptimizations(packageName), askDismissed = dismissed, saverDismissed = power.saverDismissed)
    }

    /** The notice's button: Battery saver's settings, or Android's "let FastDL run without limits?" question. */
    /**
     * The battery notice's button: Android's "let FastDL run without battery limits?" question. That exemption is what
     * matters, with or without Battery saver: an exempt app keeps downloading at full speed while it is on.
     */
    private fun fixPower() {
        val intents = if (power.unrestricted) {
            listOf(Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS)) // already exempt: just show the setting
        } else {
            listOf(
                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")),
                Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
        }
        intents.firstOrNull { runCatching { startActivity(it) }.isSuccess }
    }

    /** "Not now": the notice stays away for a week. */
    private fun dismissPower() {
        getSharedPreferences("ui", MODE_PRIVATE).edit().putLong("batteryAskDismissedAt", System.currentTimeMillis()).apply()
        power = power.copy(askDismissed = true)
    }

    /** What the update dialog shows; null = no dialog. */
    private var updateUi by mutableStateOf<UpdateUi?>(null)

    override fun onStart() {
        super.onStart()
        isForeground = true
        Ytdl.updateIfDue(applicationContext) // the daily yt-dlp update, also when the app has been running for days
        Account.checkIfDue(applicationContext, 60_000) // the sign-in check: when FastDL comes to the front (then every 15 minutes)
        // Every time FastDL comes to the front, a newer version that is waiting is offered ("Later" hides it until then).
        if (updateUi == null) Thread {
            val release = Updates.available(applicationContext)
            if (release != null) runOnUiThread { if (updateUi == null) updateUi = UpdateUi(release) }
        }.start()
    }

    override fun onStop() {
        isForeground = false
        super.onStop()
    }

    /** The menu's "Check for updates": asks GitHub now and always answers, also when there is nothing new. */
    private fun checkUpdates() {
        updateUi = UpdateUi(null, checking = true)
        Thread {
            val result = runCatching { Updates.latest(applicationContext, fresh = true) }
            runOnUiThread {
                val current = Updates.current(this)
                updateUi = result.fold(
                    { r -> if (r != null && Updates.newer(r.version, current)) UpdateUi(r) else UpdateUi(null, message = "You have the newest version ($current).") },
                    {
                        val why = it.message.orEmpty()
                        UpdateUi(
                            null,
                            message = when {
                                // GitHub answers 404 for a private repository: its releases can't be seen without signing in
                                "404" in why -> "FastDL's releases aren't public yet, so this phone can't see new versions. " +
                                    "You have version $current; get newer ones from the developer."
                                "403" in why || "429" in why -> "GitHub asked to wait (too many checks from this network). Try again in an hour."
                                else -> "Couldn't reach GitHub to check for updates. Check your connection and try again."
                            },
                        )
                    },
                )
            }
        }.start()
    }

    private fun openUpdate(release: Updates.Release) {
        Updates.open(this, release)
        updateUi = null
    }

    /** Video pages get the quality menu; anything else is downloaded as a file. False = not a web link. */
    private fun route(url: String): Boolean {
        val link = url.trim()
        if (!Regex("""(?i)^(https?://|magnet:\?)\S+$""").matches(link)) return false
        if (isTorrent(link)) return Downloads.add(link) // magnet or .torrent: aria2c
        if (isPlaylistUrl(link)) { playlistLink = link; return true }
        if (isVideoSite(link)) videoLink = link else Downloads.checkLink(link, onFile = {}, onPage = { videoLink = link })
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    /** A link shared to FastDL, or opened with it. */
    private fun take(intent: Intent?) {
        if (intent?.data?.toString()?.startsWith(Account.CALLBACK) == true) { // back from Google sign-in
            val uri = intent.data!!
            Thread { Account.finish(applicationContext, uri) }.start()
            return
        }
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        val link = Regex("""(?i)(https?://|magnet:\?)\S+""").find(text)?.value
        if (link == null || !route(link)) {
            Toast.makeText(this, "No web link found in what was shared", Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
internal fun AddDialog(onDismiss: () -> Unit, onAdd: (String) -> Boolean) {
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a download") },
        text = {
            Column {
                OutlinedTextField(
                    value = link, onValueChange = { link = it; error = null }, singleLine = true,
                    label = { Text("Link (https://...)") }, isError = error != null,
                    supportingText = { error?.let { Text(it) } },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                TextButton(onClick = { clipboard.getText()?.text?.trim()?.let { link = it; error = null } }) { Text("Paste from clipboard") }
            }
        },
        confirmButton = {
            TextButton(enabled = link.isNotBlank(), onClick = {
                if (onAdd(link)) onDismiss() else error = "That isn't a web link: it must start with http:// or https://"
            }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---- updates ----

/** The update dialog's state: a release to offer (or null), a check running, a message. */
data class UpdateUi(
    val release: Updates.Release?,
    val checking: Boolean = false,
    val message: String? = null,
)

@Composable
private fun UpdateDialog(ui: UpdateUi, current: String, onLater: () -> Unit, onUpdate: (Updates.Release) -> Unit) {
    val release = ui.release
    val busy = ui.checking
    AlertDialog(
        onDismissRequest = { if (!busy) onLater() },
        title = { Text(if (ui.checking) "Checking for updates" else if (release != null) "Update available" else "Updates") },
        text = {
            Column {
                if (ui.checking) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Asking GitHub...")
                    }
                } else if (release != null) {
                    Text("FastDL ${release.version} is out. You have $current.")
                    if (release.notes.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(release.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                }
                ui.message?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            when {
                busy -> {}
                release != null -> TextButton(onClick = { onUpdate(release) }) { Text("Open download page") }
                else -> TextButton(onClick = onLater) { Text("OK") }
            }
        },
        dismissButton = { if (release != null && !busy) TextButton(onClick = onLater) { Text("Later") } },
    )
}
