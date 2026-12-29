package dev.fastdl.android

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Color

// ---- the settings themselves (kept in the "ui" preferences) ----

/** What the Settings screen changes. Read anywhere; [load] once at start. */
internal object Prefs {
    /** Downloads running at the same time; the rest wait. */
    var maxActive by mutableStateOf(3)
    /** Connections a file starts with (fewer where a site is known to refuse more). */
    var connections by mutableStateOf(8)
    /** Add connections (up to 16) while that makes a big file faster. */
    var grow by mutableStateOf(true)
    /** The quality the video menu picks first: "best", "1080", "720", "480" or "audio". */
    var quality by mutableStateOf("1080")
    /** Sync portable settings and download history across devices signed in with the same Google account. */
    var syncEnabled by mutableStateOf(true)
    /** Automatically unzip finished .zip archives into a subfolder under Downloads/FastDL. */
    var autoExtract by mutableStateOf(false)

    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
        maxActive = p.getInt("maxActive", 3).coerceIn(1, 5)
        connections = p.getInt("connections", 8).coerceIn(1, 16)
        grow = p.getBoolean("grow", true)
        quality = p.getString("quality", "1080") ?: "1080"
        syncEnabled = p.getBoolean("syncEnabled", true)
        autoExtract = p.getBoolean("autoExtract", false)
    }

    fun save(context: Context, notifySync: Boolean = true) {
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit()
            .putInt("maxActive", maxActive).putInt("connections", connections).putBoolean("grow", grow)
            .putString("quality", quality).putBoolean("syncEnabled", syncEnabled)
            .putBoolean("autoExtract", autoExtract).apply()
        if (notifySync) Sync.noteSettingsChanged()
    }

    /** yt-dlp's format choice for the preferred quality (links added several at once skip the menu). */
    fun videoFormat(): Quality = when (quality) {
        "audio" -> Quality("Audio only", "ba/b", "m4a", null, false)
        "best" -> Quality("Best quality", "bv*+ba/b", "mp4", null, false)
        else -> Quality("${quality}p", "bv*[height<=$quality]+ba/b[height<=$quality]/b", "mp4", null, false)
    }
}

// ---- the Settings screen ----

private val BackIcon = ImageVector.Builder("Back", 24.dp, 24.dp, 24f, 24f).apply {
    addPath(
        androidx.compose.ui.graphics.vector.addPathNodes("M15 5l-7 7 7 7"),
        stroke = androidx.compose.ui.graphics.SolidColor(androidx.compose.ui.graphics.Color.Black), strokeLineWidth = 2.5f,
        strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round, strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round,
    )
}.build()

@Composable
internal fun SettingsScreen(
    power: PowerState, onPowerAction: () -> Unit, onCheckUpdates: () -> Unit, hasFinished: Boolean,
    onAddFromCloud: (String) -> Unit, onClose: () -> Unit,
) {
    val context = LocalContext.current
    BackHandler(onBack = onClose)
    fun changed() = Prefs.save(context)
    val ytdlp by produceState<String?>(null) { value = withContext(Dispatchers.IO) { Ytdl.version(context) } }

    Column(Modifier.fillMaxSize().background(Pulse.Bg).systemBarsPadding()) { // clear of the status and navigation bars (Android 15 draws edge to edge)
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, end = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(BackIcon, contentDescription = "Back", tint = Pulse.Text) }
            Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Section("Look") {
                Setting("Theme", "Auto follows your phone's light or dark mode.") {
                    Options(ThemeChoice.entries.map { it.label.substringBefore(' ') to it }, Look.choice) { Look.choose(context, it) }
                }
            }

            Section("Downloads") {
                Setting("Downloads at once", "The rest wait their turn.") {
                    Options((1..5).map { "$it" to it }, Prefs.maxActive) { Prefs.maxActive = it; changed() }
                }
                Divider()
                Setting("Connections per file", "More is usually faster. Sites that allow fewer are noticed and remembered.") {
                    Options(listOf("4" to 4, "8" to 8, "16" to 16), Prefs.connections) { Prefs.connections = it; changed() }
                }
                Divider()
                Toggle("Add connections while it helps", "Big files go up to 16, 2 at a time, as long as each step is faster.", Prefs.grow) {
                    Prefs.grow = it
                    changed()
                }
                Divider()
                Divider()
                Toggle(
                    "Auto-extract .zip archives",
                    "Unzip finished .zip files into a subfolder under Downloads/FastDL (Zip-Slip safe).",
                    Prefs.autoExtract,
                ) { Prefs.autoExtract = it; changed() }
                Info("Saved to", "Downloads/FastDL (torrents keep their folders)")
            }

            Section("Videos") {
                Setting("Quality picked first", "The quality menu starts here; you can still pick another.") {
                    Options(
                        listOf("Best" to "best", "1080p" to "1080", "720p" to "720", "480p" to "480", "Audio" to "audio"),
                        Prefs.quality,
                    ) { Prefs.quality = it; changed() }
                }
                Divider()
                Info("yt-dlp", "Version " + (ytdlp?.removePrefix("yt-dlp")?.trim() ?: "…") + " · updates itself every day (sites change often)")
            }

            Section("Battery") {
                // What counts is the exemption: an exempt FastDL downloads at full speed with Battery saver on or off.
                Info(
                    "Battery limits for FastDL",
                    if (power.unrestricted) "None: downloads keep full speed, also with the screen off" else "Android limits FastDL: downloads slow down with the screen off",
                    alert = !power.unrestricted,
                )
                Divider()
                Info(
                    "Battery saver",
                    when {
                        !power.saver -> "Off"
                        power.unrestricted -> "On · FastDL is exempt: it doesn't slow your downloads"
                        else -> "On · it slows FastDL down until FastDL is allowed to run without limits"
                    },
                    alert = power.saver && !power.unrestricted,
                )
                if (!power.unrestricted) {
                    TextButton(onClick = onPowerAction, modifier = Modifier.padding(start = 4.dp)) {
                        Text("Let FastDL run without limits", color = Pulse.Accent, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Section("Account & Cloud Sync") {
                val account by Account.state.collectAsState()
                val sync by Sync.state.collectAsState()
                var asking by remember { mutableStateOf(false) }
                var askingClear by remember { mutableStateOf(false) }
                var showCloud by remember { mutableStateOf(false) }
                var problem by remember { mutableStateOf<String?>(null) }
                val isPro = account.plan == "pro"
                val proGold = Color(if (Pulse.light) 0xFF9A630A else 0xFFD29922)
                val proBg = Color(if (Pulse.light) 0x1FB07410 else 0x26D29922)
                val proBorder = Color(if (Pulse.light) 0x57B07410 else 0x61D29922)
                val planDetail = if (isPro) {
                    account.planUntil?.take(10)?.let { "Plan: Pro (until $it) · All features unlocked" }
                        ?: "Plan: Pro (no expiry) · All features unlocked"
                } else {
                    "Plan: Free · All features enabled"
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("Signed in with Google", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Pulse.Text)
                        Text(account.email ?: "—", fontSize = 13.sp, color = Pulse.Muted)
                        Spacer(Modifier.height(3.dp))
                        Text(planDetail, fontSize = 12.sp, color = if (isPro) proGold else Pulse.Muted)
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(99.dp))
                            .background(if (isPro) proBg else Pulse.Surface2)
                            .border(1.dp, if (isPro) proBorder else Pulse.Line, RoundedCornerShape(99.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (isPro) "★ Pro" else "Free",
                            fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            color = if (isPro) proGold else Pulse.Soft,
                        )
                    }
                }
                Divider()
                Toggle(
                    "Cloud Sync",
                    "Sync theme, settings, and download history across your Windows PC and Android devices. Cookies and files stay on this phone.",
                    Prefs.syncEnabled,
                ) {
                    Prefs.syncEnabled = it
                    changed()
                    if (it) Sync.syncAsync(context)
                }
                val syncDetail = when {
                    sync.syncing -> "Syncing..."
                    sync.lastError.isNotEmpty() -> sync.lastError
                    sync.lastOkMs > 0L -> "${sync.history.size} items in cloud history"
                    else -> "Not synced yet"
                }
                Info("Sync status", syncDetail, alert = sync.lastError.isNotEmpty())
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { Sync.syncAsync(context) }, enabled = Prefs.syncEnabled && !sync.syncing, shape = RoundedCornerShape(12.dp)) {
                        Text(if (sync.syncing) "Syncing..." else "Sync now", color = Pulse.Text)
                    }
                    OutlinedButton(onClick = { showCloud = true }, shape = RoundedCornerShape(12.dp)) {
                        Text("Cloud history (${sync.history.size})", color = Pulse.Text)
                    }
                }
                problem?.let { Info("Couldn't delete the account", it, alert = true) }
                Row(Modifier.padding(start = 4.dp)) {
                    TextButton(onClick = { askingClear = true }) {
                        Text("Clear cloud history", color = Pulse.Muted, fontWeight = FontWeight.Medium)
                    }
                    TextButton(onClick = { Thread { Account.signOut() }.start() }) {
                        Text("Sign out", color = Pulse.Accent, fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = { asking = true }) { Text("Delete account", color = Pulse.Error, fontWeight = FontWeight.SemiBold) }
                }
                if (showCloud) CloudHistorySheet(onDownload = { url -> showCloud = false; onClose(); onAddFromCloud(url) }, onDismiss = { showCloud = false })
                if (askingClear) AlertDialog(
                    onDismissRequest = { askingClear = false },
                    title = { Text("Clear cloud history?") },
                    text = { Text("Removes your synced download history from the cloud. Local files on this phone stay untouched.") },
                    confirmButton = {
                        TextButton(onClick = {
                            askingClear = false
                            Sync.clearCloudHistoryAsync(context)
                        }) { Text("Clear", color = Pulse.Error, fontWeight = FontWeight.SemiBold) }
                    },
                    dismissButton = { TextButton(onClick = { askingClear = false }) { Text("Cancel", color = Pulse.Muted) } },
                )
                if (asking) AlertDialog(
                    onDismissRequest = { asking = false },
                    title = { Text("Delete your FastDL account?") },
                    text = { Text("Your account and its device list are deleted for good, and FastDL signs out. Your downloads and files stay on this phone.") },
                    confirmButton = {
                        TextButton(onClick = {
                            asking = false
                            Thread { problem = Account.delete() }.start()
                        }) { Text("Delete", color = Pulse.Error, fontWeight = FontWeight.SemiBold) }
                    },
                    dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel", color = Pulse.Muted) } },
                )
            }

            Section("Security") {
                val scope = rememberCoroutineScope()
                val clipboard = LocalClipboardManager.current
                val activity = context as? android.app.Activity
                var sec by remember { mutableStateOf(Account.SecurityStatus()) }
                var secBusy by remember { mutableStateOf(false) }
                var secMsg by remember { mutableStateOf<String?>(null) }
                var enrollData by remember { mutableStateOf<Account.MfaEnrollment?>(null) }
                var enrollCode by remember { mutableStateOf("") }
                var disableDialog by remember { mutableStateOf(false) }
                var disableCode by remember { mutableStateOf("") }
                var dialogErr by remember { mutableStateOf<String?>(null) }
                val okGreen = Color(if (Pulse.light) 0xFF1A7F37 else 0xFF3FB950)
                val okBg = Color(if (Pulse.light) 0x1A1A7F37 else 0x243FB950)
                val okBorder = Color(if (Pulse.light) 0x471A7F37 else 0x593FB950)

                LaunchedEffect(Unit) {
                    sec = withContext(Dispatchers.IO) { Account.securityStatus() }
                }

                // 2FA (TOTP)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("Two-Factor Auth (2FA)", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Pulse.Text)
                        Text(
                            if (sec.mfaEnabled) "Authenticator app (TOTP) required on new sign-ins." else "Add a 6-digit authenticator code for extra account security.",
                            fontSize = 13.sp, color = Pulse.Muted,
                        )
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(99.dp))
                            .background(if (sec.mfaEnabled) okBg else Pulse.Surface2)
                            .border(1.dp, if (sec.mfaEnabled) okBorder else Pulse.Line, RoundedCornerShape(99.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (sec.mfaEnabled) "Protected" else "Off",
                            fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            color = if (sec.mfaEnabled) okGreen else Pulse.Muted,
                        )
                    }
                }
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!sec.mfaEnabled) {
                        Button(
                            onClick = {
                                secBusy = true; secMsg = null; dialogErr = null
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { Account.startMfaEnroll() }
                                    secBusy = false
                                    res.onSuccess { enrollData = it; enrollCode = "" }
                                        .onFailure { secMsg = it.message ?: "Couldn't start 2FA setup." }
                                }
                            },
                            enabled = !secBusy, shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
                        ) { Text("Enable 2FA", fontWeight = FontWeight.SemiBold) }
                    } else {
                        OutlinedButton(
                            onClick = { disableCode = ""; dialogErr = null; disableDialog = true },
                            enabled = !secBusy, shape = RoundedCornerShape(12.dp),
                        ) { Text("Disable 2FA", color = Pulse.Error, fontWeight = FontWeight.SemiBold) }
                    }
                }

                Divider()

                // Passkeys (Android Credential Manager)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("Passkeys", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Pulse.Text)
                        Text(
                            if (!sec.passkeysEnabled) "Enable Passkeys in Supabase → Authentication → Passkeys."
                            else if (sec.passkeys.isEmpty()) "Sign in with 1-tap Fingerprint or Face biometrics."
                            else "${sec.passkeys.size} passkey${if (sec.passkeys.size == 1) "" else "s"} linked to this account.",
                            fontSize = 13.sp, color = Pulse.Muted,
                        )
                    }
                    Button(
                        onClick = {
                            if (activity == null) return@Button
                            secBusy = true; secMsg = null
                            scope.launch {
                                val err = Account.registerPasskey(activity)
                                sec = withContext(Dispatchers.IO) { Account.securityStatus() }
                                secBusy = false
                                secMsg = err ?: "Passkey added to your account!"
                            }
                        },
                        enabled = !secBusy && activity != null, shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
                    ) { Text("Add", fontWeight = FontWeight.SemiBold) }
                }
                sec.passkeys.forEach { pk ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(pk.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (pk.createdAt.length >= 10) "Added ${pk.createdAt.take(10)}" else "Registered passkey", fontSize = 12.sp, color = Pulse.Muted)
                        }
                        TextButton(onClick = {
                            secBusy = true; secMsg = null
                            scope.launch {
                                val err = withContext(Dispatchers.IO) { Account.deletePasskey(pk.id) }
                                sec = withContext(Dispatchers.IO) { Account.securityStatus() }
                                secBusy = false
                                if (err != null) secMsg = err
                            }
                        }) { Text("Remove", color = Pulse.Error, fontWeight = FontWeight.SemiBold) }
                    }
                }
                secMsg?.let { Info("Security status", it) }

                // 2FA Enrollment Dialog
                enrollData?.let { en ->
                    AlertDialog(
                        onDismissRequest = { if (!secBusy) enrollData = null },
                        title = { Text("Set up Two-Factor Auth") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Add this key to Google Authenticator, Authy, or 1Password, then enter the 6-digit code.", fontSize = 13.sp, color = Pulse.Muted)
                                Text(en.secret, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (en.uri.startsWith("otpauth://")) {
                                        OutlinedButton(onClick = {
                                            runCatching {
                                                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(en.uri)))
                                            }.onFailure { dialogErr = "No authenticator app handled the link — tap Copy key instead." }
                                        }, shape = RoundedCornerShape(10.dp)) { Text("Open Authenticator", color = Pulse.Text, fontSize = 12.sp) }
                                    }
                                    OutlinedButton(onClick = {
                                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(en.secret))
                                        dialogErr = "Secret key copied."
                                    }, shape = RoundedCornerShape(10.dp)) { Text("Copy key", color = Pulse.Text, fontSize = 12.sp) }
                                }
                                OutlinedTextField(
                                    value = enrollCode,
                                    onValueChange = { enrollCode = it.filter(Char::isDigit).take(6); dialogErr = null },
                                    singleLine = true,
                                    label = { Text("6-digit code") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                dialogErr?.let { Text(it, fontSize = 12.sp, color = if (it.startsWith("Secret")) okGreen else Pulse.Error) }
                            }
                        },
                        confirmButton = {
                            TextButton(
                                enabled = enrollCode.length == 6 && !secBusy,
                                onClick = {
                                    secBusy = true; dialogErr = null
                                    scope.launch {
                                        val err = withContext(Dispatchers.IO) { Account.verifyMfa(context, enrollCode, en.id) }
                                        sec = withContext(Dispatchers.IO) { Account.securityStatus() }
                                        secBusy = false
                                        if (err != null) dialogErr = err else { enrollData = null; secMsg = "Two-Factor Authentication is now active." }
                                    }
                                },
                            ) { Text(if (secBusy) "Verifying..." else "Confirm 2FA", color = Pulse.Accent, fontWeight = FontWeight.SemiBold) }
                        },
                        dismissButton = { TextButton(onClick = { enrollData = null }) { Text("Cancel", color = Pulse.Muted) } },
                    )
                }

                // 2FA Disable Dialog
                if (disableDialog) {
                    AlertDialog(
                        onDismissRequest = { if (!secBusy) disableDialog = false },
                        title = { Text("Disable Two-Factor Auth?") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Enter your current 6-digit authenticator code to turn off 2FA.", fontSize = 13.sp, color = Pulse.Muted)
                                OutlinedTextField(
                                    value = disableCode,
                                    onValueChange = { disableCode = it.filter(Char::isDigit).take(6); dialogErr = null },
                                    singleLine = true,
                                    label = { Text("6-digit code") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                dialogErr?.let { Text(it, fontSize = 12.sp, color = Pulse.Error) }
                            }
                        },
                        confirmButton = {
                            TextButton(
                                enabled = disableCode.length == 6 && !secBusy,
                                onClick = {
                                    secBusy = true; dialogErr = null
                                    scope.launch {
                                        val err = withContext(Dispatchers.IO) { Account.disableMfa(context, disableCode) }
                                        sec = withContext(Dispatchers.IO) { Account.securityStatus() }
                                        secBusy = false
                                        if (err != null) dialogErr = err else { disableDialog = false; secMsg = "Two-Factor Authentication disabled." }
                                    }
                                },
                            ) { Text(if (secBusy) "Disabling..." else "Disable", color = Pulse.Error, fontWeight = FontWeight.SemiBold) }
                        },
                        dismissButton = { TextButton(onClick = { disableDialog = false }) { Text("Cancel", color = Pulse.Muted) } },
                    )
                }
            }

            Section("Sign-ins") {
                var signedOut by remember { mutableStateOf(false) }
                Info(
                    "Sites you signed in to in FastDL's browser",
                    if (signedOut) "Signed out of all sites." else
                        "Instagram, Facebook and others: used to download videos that need a login, also from Share. " +
                            "They stay on this phone, inside FastDL.",
                )
                TextButton(
                    onClick = {
                        // the browser's cookies and site storage, and the copy yt-dlp uses
                        android.webkit.CookieManager.getInstance().removeAllCookies(null)
                        android.webkit.CookieManager.getInstance().flush()
                        android.webkit.WebStorage.getInstance().deleteAllData()
                        Ytdl.signInFile(context).delete()
                        Downloads.forgetCookies()
                        signedOut = true
                    },
                    enabled = !signedOut,
                    modifier = Modifier.padding(start = 4.dp),
                ) { Text("Sign out of all sites", color = if (signedOut) Pulse.Muted else Pulse.Error, fontWeight = FontWeight.SemiBold) }
            }

            Section("About") {
                Info("FastDL for Android", "Version ${Updates.current(context)}")
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onCheckUpdates, shape = RoundedCornerShape(14.dp)) { Text("Check for updates", color = Pulse.Text) }
                    OutlinedButton(onClick = { Downloads.clearFinished() }, enabled = hasFinished, shape = RoundedCornerShape(14.dp)) {
                        Text("Clear finished", color = if (hasFinished) Pulse.Text else Pulse.Muted)
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.Image(
                        androidx.compose.ui.res.painterResource(R.drawable.avicenna), contentDescription = null,
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("Powered by", fontSize = 12.sp, color = Pulse.Muted)
                        Text("Avicenna Stack", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                    }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(
            title.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Muted, letterSpacing = 0.6.sp,
            modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 8.dp),
        )
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Pulse.Surface).padding(vertical = 6.dp), content = content)
    }
}

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Pulse.Line)

@Composable
private fun Setting(title: String, detail: String, control: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Pulse.Text)
            Text(detail, fontSize = 13.sp, color = Pulse.Muted)
        }
        control()
    }
}

/** A row of choices, one selected (segmented). */
@Composable
private fun <T> Options(options: List<Pair<String, T>>, selected: T, onChoose: (T) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pulse.Surface2).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((label, value) in options) {
            val on = value == selected
            Box(
                Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(11.dp))
                    .background(if (on) Pulse.Accent else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable(onClickLabel = "Choose $label") { onChoose(value) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, color = if (on) Pulse.OnAccent else Pulse.Soft, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Toggle(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!on) }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Pulse.Text)
            Text(detail, fontSize = 13.sp, color = Pulse.Muted)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = on, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Pulse.Accent, checkedThumbColor = Pulse.OnAccent, uncheckedTrackColor = Pulse.Surface2),
        )
    }
}

@Composable
private fun Info(title: String, detail: String, alert: Boolean = false) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Pulse.Text)
        Text(detail, fontSize = 13.sp, color = if (alert) Pulse.Paused else Pulse.Muted)
    }
}

// ---- Add a download ----

private val LINKS = Regex("""(?i)(https?://|magnet:\?)\S+""")

/** What a pasted link is, as the sheet shows it before anything is downloaded. */
private fun describe(link: String): Pair<String, String> = when {
    isTorrent(link) -> "Torrent" to "Downloads with aria2c; the files go to Downloads/FastDL"
    isVideoSite(link) -> "Video" to "You pick the quality next"
    else -> "Web link" to "A file downloads at once; a page is searched for its video"
}

/**
 * The Add link sheet: paste one link or several (one per line); each is recognised (video, torrent, file or page)
 * before anything starts. One video opens its quality menu; several links are all added at once (videos in the
 * quality chosen in Settings).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddLinkSheet(onDismiss: () -> Unit, onAdd: (String) -> Boolean) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val remote by Remote.state.collectAsState()
    val otherDevices = remember(remote.devices) { remote.devices.filter { !it.isSelf } }
    var text by remember { mutableStateOf("") }
    var sendRemote by remember { mutableStateOf(false) }
    var targetKey by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focus.requestFocus() }
        withContext(Dispatchers.IO) { Remote.refreshOverview(context.applicationContext) }
    }
    LaunchedEffect(otherDevices) {
        if (targetKey.isEmpty() || otherDevices.none { it.deviceKey == targetKey }) {
            targetKey = otherDevices.firstOrNull { it.online }?.deviceKey ?: otherDevices.firstOrNull()?.deviceKey ?: ""
        }
    }
    val chosenDevice = otherDevices.firstOrNull { it.deviceKey == targetKey } ?: otherDevices.firstOrNull()
    val links = LINKS.findAll(text).map { it.value.trimEnd(',', ')', '"', '\'') }.distinct().toList()
    val cobalt = Color(if (Pulse.light) 0xFF1C64D8 else 0xFF2F81F7)

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Pulse.Surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        // scrolls, and stays above the keyboard: several links and the Download button can be reached while typing
        Column(
            Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column {
                Text("Add a download", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                Text("A link to a file, a video page, a magnet or a .torrent. Several? One per line.", fontSize = 13.sp, color = Pulse.Muted)
            }
            OutlinedTextField(
                value = text, onValueChange = { text = it }, minLines = 3, maxLines = 6,
                placeholder = { Text("https://…", color = Pulse.Muted) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp, color = Pulse.Text),
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Pulse.Accent, unfocusedBorderColor = Pulse.Line),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { clipboard.getText()?.text?.let { text = if (text.isBlank()) it else text.trimEnd() + "\n" + it } }, shape = RoundedCornerShape(14.dp)) {
                    Text("Paste", color = Pulse.Text)
                }
                if (text.isNotEmpty()) TextButton(onClick = { text = "" }) { Text("Clear", color = Pulse.Muted) }
            }

            if (otherDevices.isNotEmpty()) {
                Text("DOWNLOAD DESTINATION", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Pulse.Surface2).border(1.dp, Pulse.Line, RoundedCornerShape(12.dp)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(9.dp))
                            .background(if (!sendRemote) cobalt else Color.Transparent)
                            .clickable { sendRemote = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("This phone", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (!sendRemote) Color.White else Pulse.Muted)
                    }
                    Box(
                        Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(9.dp))
                            .background(if (sendRemote) cobalt else Color.Transparent)
                            .clickable { sendRemote = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Send to PC", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (sendRemote) Color.White else Pulse.Muted)
                    }
                }
                if (sendRemote) {
                    for (dev in otherDevices.take(3)) {
                        val picked = chosenDevice?.deviceKey == dev.deviceKey
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(if (picked) Pulse.Selected else Pulse.Surface2)
                                .border(1.dp, if (picked) Pulse.Accent else Pulse.Line, RoundedCornerShape(12.dp))
                                .clickable { targetKey = dev.deviceKey }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (dev.online) Pulse.Good else Pulse.Muted.copy(alpha = 0.5f)))
                                    Text(dev.name, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Pulse.Text)
                                }
                                Text(
                                    if (dev.online) "${if (dev.platform == "android") "Android" else "Windows"} · Online now" + if (dev.totalSpeed > 0) " · ${human(dev.totalSpeed)}/s" else ""
                                    else "${if (dev.platform == "android") "Android" else "Windows"} · Offline (queues until awake)",
                                    fontSize = 11.5.sp, color = Pulse.Muted,
                                )
                            }
                            Text(if (picked) "Selected ✓" else "Select", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (picked) Pulse.Accent else Pulse.Muted)
                        }
                    }
                }
            }

            if (text.isNotBlank() && links.isEmpty()) {
                Text("No link here yet: it must start with http://, https:// or magnet:", fontSize = 13.sp, color = Pulse.Error)
            }
            for (link in links.take(5)) {
                val (kind, detail) = describe(link)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pulse.Surface2).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        kind, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Pulse.Accent,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Pulse.Selected).padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (link.startsWith("magnet:", ignoreCase = true)) {
                                Regex("""[?&]dn=([^&]+)""").find(link)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: "Magnet link"
                            } else {
                                runCatching { java.net.URI(link).host?.removePrefix("www.") }.getOrNull() ?: link.take(40)
                            },
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(detail, fontSize = 12.sp, color = Pulse.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (links.size > 5) Text("and ${links.size - 5} more", fontSize = 13.sp, color = Pulse.Muted)

            Button(
                onClick = {
                    if (sendRemote && chosenDevice != null) {
                        sending = true
                        scope.launch {
                            var okCount = 0
                            var lastMsg = ""
                            withContext(Dispatchers.IO) {
                                for (link in links) {
                                    Remote.sendCommand(context.applicationContext, chosenDevice.deviceKey, "add", url = link)
                                        .onSuccess { okCount++; lastMsg = it }
                                        .onFailure { lastMsg = it.message ?: "Failed to send" }
                                }
                            }
                            sending = false
                            val msg = if (okCount > 1) "Sent $okCount links to ${chosenDevice.name}" else lastMsg
                            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                            if (okCount > 0) onDismiss()
                        }
                    } else {
                        if (links.size == 1) {
                            onAdd(links[0]) // one video: its quality menu opens
                        } else {
                            for (link in links) {
                                // several: videos skip the menu and take the quality chosen in Settings
                                if (isVideoSite(link) && !isTorrent(link)) Downloads.addVideo(link, "", Prefs.videoFormat()) else onAdd(link)
                            }
                        }
                        onDismiss()
                    }
                },
                enabled = links.isNotEmpty() && !sending && (!sendRemote || chosenDevice != null),
                modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = if (sendRemote) cobalt else Pulse.Accent, contentColor = if (sendRemote) Color.White else Pulse.OnAccent),
            ) {
                Icon(if (sendRemote) SendIcon else DownloadIcon, null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    when {
                        sending -> "Sending…"
                        sendRemote && chosenDevice != null -> if (links.size > 1) "Send ${links.size} links to ${chosenDevice.name}" else "Send to ${chosenDevice.name}"
                        links.size > 1 -> "Download ${links.size} links"
                        else -> "Download"
                    },
                    fontSize = 16.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
