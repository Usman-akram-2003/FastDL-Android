package dev.fastdl.android

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.fastdl.engine.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.util.concurrent.Executors

data class RemoteTransfer(
    val id: String,
    val name: String,
    val url: String,
    val size: Long?,
    val done: Long,
    val speed: Long,
    val status: String,
    val kind: String,
    val eta: Long?,
    val conns: Int,
)

data class RemoteDevice(
    val deviceKey: String,
    val name: String,
    val platform: String,
    val appVersion: String,
    val country: String,
    val lastSeen: String,
    val isSelf: Boolean,
    val online: Boolean,
    val snapshotAt: String,
    val totalSpeed: Long,
    val activeCount: Int,
    val pendingCount: Int,
    val transfers: List<RemoteTransfer>,
)

data class RemoteCommand(
    val id: String,
    val action: String,
    val url: String,
    val targetDeviceName: String,
    val status: String,
    val error: String,
    val updatedAt: String,
)

data class RemoteOverview(
    val devices: List<RemoteDevice> = emptyList(),
    val commands: List<RemoteCommand> = emptyList(),
    val error: String? = null,
    val loading: Boolean = false,
)

/**
 * Cross-device Remote Control & Queue for FastDL Android:
 * - Pushes a sanitized live transfer snapshot to Supabase (`remote_heartbeat`) and claims queued commands
 *   from Windows PCs or other devices (`add`, `pause`, `resume`, `cancel`, `pause_all`).
 * - Lets this phone monitor live Windows PC downloads, send links to any PC, and Pause/Resume/Cancel remotely.
 */
object Remote {
    private val io = Executors.newSingleThreadExecutor()
    private val _state = MutableStateFlow(RemoteOverview())
    val state: StateFlow<RemoteOverview> = _state

    @Volatile var hotUntil = 0L
        private set

    fun markHot(ms: Long = 60_000L) {
        hotUntil = maxOf(hotUntil, System.currentTimeMillis() + ms)
    }

    /** Signed out: the list of the account's devices goes. */
    fun forgetAccount() {
        _state.value = RemoteOverview()
    }

    internal fun sanitizeUrl(raw: String?): String {
        val u = raw?.trim().orEmpty()
        if (u.isEmpty()) return ""
        val low = u.lowercase()
        if (low.startsWith("magnet:")) return u.take(2048)
        if (!low.startsWith("http://") && !low.startsWith("https://")) return ""
        return runCatching {
            val uri = URI(u)
            val host = uri.host ?: return ""
            URI(uri.scheme, null, host, uri.port, uri.rawPath, uri.rawQuery, uri.rawFragment).toASCIIString().take(2048)
        }.getOrDefault("")
    }

    private fun buildSnapshot(rows: List<DownloadRow>): Triple<JSONArray, Long, Int> {
        val active = mutableListOf<JSONObject>()
        val done = mutableListOf<JSONObject>()
        var totalSpeed = 0L
        var activeCount = 0

        for (r in rows) {
            val statusStr = when (r.status) {
                Status.DOWNLOADING -> "downloading"
                Status.QUEUED -> "queued"
                Status.PAUSED -> "paused"
                Status.DONE -> "done"
                Status.ERROR -> "error"
            }
            val cleanUrl = sanitizeUrl(r.url)
            val kind = when {
                isTorrent(cleanUrl) -> "torrent"
                isVideoSite(cleanUrl) -> "video"
                else -> "download"
            }
            val spd = if (r.status == Status.DOWNLOADING) maxOf(0L, r.speed) else 0L
            val etaSec = if (r.status == Status.DOWNLOADING && spd > 0L && r.size != null && r.size > r.done) {
                minOf(8640000L, (r.size - r.done) / spd)
            } else null

            val obj = JSONObject()
                .put("id", r.id.take(64))
                .put("name", r.name.ifBlank { "Download" }.take(260))
                .put("url", cleanUrl)
                .put("size", r.size ?: JSONObject.NULL)
                .put("done", maxOf(0L, r.done))
                .put("speed", spd)
                .put("status", statusStr)
                .put("kind", kind)
                .put("eta", etaSec ?: JSONObject.NULL)
                .put("conns", maxOf(0, minOf(128, r.connections)))

            if (r.status == Status.DONE) {
                done.add(obj)
            } else {
                active.add(obj)
                if (r.status == Status.DOWNLOADING) {
                    activeCount++
                    totalSpeed += spd
                }
            }
        }
        val arr = JSONArray()
        (active + done.take(5)).take(30).forEach { arr.put(it) }
        return Triple(arr, totalSpeed, activeCount)
    }

    private fun executeCommand(context: Context, cmd: JSONObject) {
        val id = cmd.optString("id")
        val action = cmd.optString("action")
        val fromName = cmd.optString("from_device_name").ifBlank { "your PC" }
        var status = "done"
        var err: String? = null
        try {
            when (action) {
                "add" -> {
                    val url = sanitizeUrl(cmd.optString("url"))
                    if (url.isEmpty()) throw IllegalArgumentException("Invalid URL")
                    if (isVideoSite(url) && !isTorrent(url)) {
                        Downloads.addVideo(url, "", Prefs.videoFormat())
                    } else if (!Downloads.add(url)) {
                        throw IllegalStateException("Could not start download")
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        Toast.makeText(context, "Download started from $fromName", Toast.LENGTH_SHORT).show()
                    }
                }
                "pause" -> {
                    val did = cmd.optString("download_id")
                    if (did.isEmpty()) throw IllegalArgumentException("Missing download_id")
                    Downloads.pause(did)
                }
                "resume" -> {
                    val did = cmd.optString("download_id")
                    if (did.isEmpty()) throw IllegalArgumentException("Missing download_id")
                    Downloads.resume(did)
                }
                "cancel" -> {
                    val did = cmd.optString("download_id")
                    if (did.isEmpty()) throw IllegalArgumentException("Missing download_id")
                    Downloads.removeLater(did)
                }
                "pause_all" -> Downloads.pauseAll()
                else -> throw IllegalArgumentException("Unknown action: $action")
            }
        } catch (e: Exception) {
            status = "failed"
            err = (e.message ?: "Failed").take(280)
        }
        if (id.isNotEmpty()) {
            val body = JSONObject().put("p_command_id", id).put("p_status", status)
            if (err != null) body.put("p_error", err)
            Account.callRpc("/rest/v1/rpc/remote_ack_command", body)
        }
    }

    fun heartbeat(context: Context, runCommands: Boolean = true) {
        if (!Account.allowed()) return
        val key = Account.deviceKey()
        if (key.length < 16) return
        val (transfers, totalSpeed, activeCount) = buildSnapshot(Downloads.rows.value)
        val raw = Account.callRpc(
            "/rest/v1/rpc/remote_heartbeat",
            JSONObject()
                .put("p_device_key", key)
                .put("p_transfers", transfers)
                .put("p_total_speed", totalSpeed)
                .put("p_active_count", activeCount),
        ) ?: return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (obj.has("error")) return
        val cmds = if (runCommands) obj.optJSONArray("commands") else null
        if (cmds != null && cmds.length() > 0) {
            markHot(60_000L)
            for (i in 0 until cmds.length()) {
                val c = cmds.optJSONObject(i) ?: continue
                executeCommand(context.applicationContext, c)
            }
            heartbeat(context, runCommands = false)
        }
    }

    fun refreshOverviewAsync(context: Context) = io.execute { refreshOverview(context) }

    fun refreshOverview(context: Context): RemoteOverview {
        if (!Account.allowed()) {
            val empty = RemoteOverview(error = "Sign in to see your devices.")
            _state.value = empty
            return empty
        }
        val key = Account.deviceKey()
        val raw = Account.callRpc(
            "/rest/v1/rpc/remote_overview",
            JSONObject().put("p_device_key", key),
        )
        if (raw == null) {
            val cur = _state.value.copy(
                error = "Remote control server isn't reachable yet (deploy supabase/remote.sql & relay-worker.js).",
                loading = false,
            )
            _state.value = cur
            return cur
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        if (obj == null || obj.has("error")) {
            val cur = _state.value.copy(error = obj?.optString("error") ?: "Could not load devices.", loading = false)
            _state.value = cur
            return cur
        }
        val devArr = obj.optJSONArray("devices") ?: JSONArray()
        val devices = ArrayList<RemoteDevice>(devArr.length())
        for (i in 0 until devArr.length()) {
            val d = devArr.optJSONObject(i) ?: continue
            val tArr = d.optJSONArray("transfers") ?: JSONArray()
            val transfers = ArrayList<RemoteTransfer>(tArr.length())
            for (j in 0 until tArr.length()) {
                val t = tArr.optJSONObject(j) ?: continue
                transfers.add(
                    RemoteTransfer(
                        id = t.optString("id"),
                        name = t.optString("name").ifBlank { "Download" },
                        url = t.optString("url"),
                        size = if (t.isNull("size")) null else t.optLong("size"),
                        done = t.optLong("done", 0L),
                        speed = t.optLong("speed", 0L),
                        status = t.optString("status", "downloading"),
                        kind = t.optString("kind", "download"),
                        eta = if (t.isNull("eta")) null else t.optLong("eta"),
                        conns = t.optInt("conns", 0),
                    ),
                )
            }
            devices.add(
                RemoteDevice(
                    deviceKey = d.optString("device_key"),
                    name = d.optString("name").ifBlank { "Device" },
                    platform = d.optString("platform", "windows"),
                    appVersion = d.optString("app_version"),
                    country = d.optString("country"),
                    lastSeen = d.optString("last_seen"),
                    isSelf = d.optBoolean("is_self", false),
                    online = d.optBoolean("online", false),
                    snapshotAt = d.optString("snapshot_at"),
                    totalSpeed = d.optLong("total_speed", 0L),
                    activeCount = d.optInt("active_count", 0),
                    pendingCount = d.optInt("pending_count", 0),
                    transfers = transfers,
                ),
            )
        }
        val cmdArr = obj.optJSONArray("commands") ?: JSONArray()
        val commands = ArrayList<RemoteCommand>(cmdArr.length())
        for (i in 0 until cmdArr.length()) {
            val c = cmdArr.optJSONObject(i) ?: continue
            commands.add(
                RemoteCommand(
                    id = c.optString("id"),
                    action = c.optString("action"),
                    url = c.optString("url"),
                    targetDeviceName = c.optString("target_device_name").ifBlank { "Device" },
                    status = c.optString("status", "pending"),
                    error = c.optString("error"),
                    updatedAt = c.optString("updated_at"),
                ),
            )
        }
        val fresh = RemoteOverview(devices = devices, commands = commands, error = null, loading = false)
        _state.value = fresh
        return fresh
    }

    fun sendCommand(
        context: Context,
        targetDeviceKey: String,
        action: String,
        url: String? = null,
        downloadId: String? = null,
    ): Result<String> {
        if (!Account.allowed()) return Result.failure(IllegalStateException("Sign in to FastDL first."))
        val fromKey = Account.deviceKey()
        val cleanUrl = if (action == "add") sanitizeUrl(url) else null
        if (action == "add" && cleanUrl.isNullOrEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a valid http(s) or magnet link."))
        }
        val body = JSONObject()
            .put("p_from_device_key", fromKey)
            .put("p_target_device_key", targetDeviceKey)
            .put("p_action", action)
            .put("p_url", cleanUrl ?: JSONObject.NULL)
            .put("p_download_id", downloadId ?: JSONObject.NULL)
        val raw = Account.callRpc("/rest/v1/rpc/remote_send_command", body)
            ?: return Result.failure(IllegalStateException("Couldn't reach FastDL's server."))
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        if (obj == null || obj.has("error")) {
            return Result.failure(IllegalStateException(obj?.optString("error") ?: "Remote command failed."))
        }
        markHot(45_000L)
        refreshOverview(context)
        val dev = _state.value.devices.firstOrNull { it.deviceKey == targetDeviceKey }
        val targetName = dev?.name ?: "device"
        val msg = when (action) {
            "add" -> if (dev?.online == true) "Sent to $targetName — starting now" else "Queued for $targetName (starts when online)"
            "pause" -> "Pause sent to $targetName"
            "resume" -> "Resume sent to $targetName"
            "cancel" -> "Cancel sent to $targetName"
            "pause_all" -> "Pause All sent to $targetName"
            else -> "Sent to $targetName"
        }
        return Result.success(msg)
    }
}

private fun fmtEta(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
}

private fun relAgo(iso: String): String {
    if (iso.isBlank()) return ""
    val ms = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return ""
    val s = maxOf(0L, (System.currentTimeMillis() - ms) / 1000L)
    return when {
        s < 10 -> "just now"
        s < 60 -> "${s}s ago"
        s < 3600 -> "${s / 60}m ago"
        s < 86400 -> "${s / 3600}h ago"
        else -> "${s / 86400}d ago"
    }
}

internal val DevicesIcon: ImageVector by lazy {
    ImageVector.Builder("Devices", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            addPathNodes("M3 5h11a1 1 0 0 1 1 1v7a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z M6 17h5 M17 9h4a1 1 0 0 1 1 1v9a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1v-9a1 1 0 0 1 1-1z"),
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        )
    }.build()
}

internal val SendIcon: ImageVector by lazy {
    ImageVector.Builder("Send", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            addPathNodes("M22 2L11 13 M22 2l-7 20-4-9-9-4 20-7z"),
            stroke = SolidColor(Color.Black), strokeLineWidth = 2.0f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        )
    }.build()
}

private val CobaltBtn get() = Color(if (Pulse.light) 0xFF1C64D8 else 0xFF2F81F7)

@Composable
internal fun MyDevicesScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val overview by Remote.state.collectAsState()
    val others = remember(overview.devices) { overview.devices.filter { !it.isSelf } }
    var selectedKey by remember { mutableStateOf("") }
    var urlText by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val selected = others.firstOrNull { it.deviceKey == selectedKey }
        ?: others.firstOrNull()
        ?: overview.devices.firstOrNull()

    LaunchedEffect(others) {
        if (selectedKey.isEmpty() || others.none { it.deviceKey == selectedKey }) {
            selectedKey = others.firstOrNull()?.deviceKey ?: ""
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { Remote.refreshOverview(context.applicationContext) }
            delay(3_000)
        }
    }

    Column(
        Modifier.fillMaxSize().background(Pulse.Bg).systemBarsPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Pulse.Text)
            }
            Text("My Devices", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Pulse.Text, modifier = Modifier.weight(1f))
            IconButton(onClick = { scope.launch(Dispatchers.IO) { Remote.refreshOverview(context.applicationContext) } }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Pulse.Soft)
            }
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            overview.error?.let { err ->
                Text(
                    err, fontSize = 13.sp, color = Pulse.Error,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Pulse.Surface).border(1.dp, Pulse.Line, RoundedCornerShape(12.dp)).padding(12.dp),
                )
            }
            notice?.let { msg ->
                Text(
                    msg, fontSize = 13.sp, color = Pulse.Good, fontWeight = FontWeight.Medium,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Pulse.Selected).padding(horizontal = 12.dp, vertical = 9.dp),
                )
            }

            if (others.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Pulse.Surface).border(1.dp, Pulse.Line, RoundedCornerShape(16.dp)).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("No other devices linked yet", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                    Text(
                        "Sign in with the same Google account in FastDL for Windows (or another Android phone) to send links and control downloads remotely.",
                        fontSize = 13.sp, color = Pulse.Muted, lineHeight = 19.sp,
                    )
                }
            } else {
                // Device switcher pills
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (dev in others) {
                        val isSel = selected?.deviceKey == dev.deviceKey
                        Column(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isSel) Pulse.Selected else Pulse.Surface)
                                .border(1.5.dp, if (isSel) Pulse.Accent else Pulse.Line, RoundedCornerShape(14.dp))
                                .clickable { selectedKey = dev.deviceKey }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(if (dev.online) Pulse.Good else Pulse.Muted.copy(alpha = 0.5f)))
                                Text(dev.name, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(
                                if (dev.online) {
                                    "Online" + if (dev.totalSpeed > 0) " · ${human(dev.totalSpeed)}/s" else " · Idle"
                                } else {
                                    "Offline" + relAgo(dev.lastSeen).takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                                },
                                fontSize = 11.5.sp, color = Pulse.Muted,
                            )
                        }
                    }
                }

                // Send link card
                selected?.let { dev ->
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Pulse.Surface).border(1.dp, Pulse.Line, RoundedCornerShape(16.dp)).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("SEND LINK TO ${dev.name.uppercase()}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(
                                if (dev.online) "Starts immediately" else "Queues until online",
                                fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (dev.online) Pulse.Good else Pulse.Paused,
                            )
                        }
                        OutlinedTextField(
                            value = urlText,
                            onValueChange = { urlText = it },
                            singleLine = true,
                            placeholder = { Text("https://… or magnet:?…", color = Pulse.Muted, fontSize = 13.sp) },
                            trailingIcon = {
                                TextButton(onClick = { clipboard.getText()?.text?.trim()?.let { urlText = it } }) {
                                    Text("Paste", color = Pulse.Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Pulse.Accent, unfocusedBorderColor = Pulse.Line, focusedTextColor = Pulse.Text, unfocusedTextColor = Pulse.Text),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                val u = urlText.trim()
                                if (u.isEmpty()) return@Button
                                sending = true
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { Remote.sendCommand(context.applicationContext, dev.deviceKey, "add", url = u) }
                                    sending = false
                                    res.onSuccess { msg ->
                                        urlText = ""
                                        notice = msg
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }.onFailure { e ->
                                        Toast.makeText(context, e.message ?: "Failed to send", Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            enabled = urlText.isNotBlank() && !sending,
                            modifier = Modifier.fillMaxWidth().height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = CobaltBtn, contentColor = Color.White),
                        ) {
                            Icon(SendIcon, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (sending) "Sending…" else "Send to ${dev.name}", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    // Live transfers header
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "LIVE ON ${dev.name.uppercase()} (${dev.activeCount} ACTIVE)",
                            fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted,
                        )
                        val synced = relAgo(dev.snapshotAt)
                        if (synced.isNotEmpty()) Text("Synced $synced", fontSize = 11.5.sp, color = Pulse.Muted)
                    }

                    val hasRunning = dev.transfers.any { it.status == "downloading" || it.status == "queued" || it.status == "connecting" }
                    if (hasRunning) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { Remote.sendCommand(context.applicationContext, dev.deviceKey, "pause_all") }
                                    res.onSuccess { notice = it; Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                                }
                            },
                            modifier = Modifier.align(Alignment.End),
                        ) { Text("Pause All on ${dev.name}", color = Pulse.Paused, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
                    }

                    if (dev.transfers.isEmpty()) {
                        Text(
                            if (dev.online) "No active downloads on ${dev.name} right now." else "${dev.name} is offline. Links you send will start automatically when it comes online.",
                            fontSize = 13.sp, color = Pulse.Muted,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pulse.Surface).border(1.dp, Pulse.Line, RoundedCornerShape(14.dp)).padding(14.dp),
                        )
                    } else {
                        for (t in dev.transfers) {
                            RemoteTransferCard(
                                t = t,
                                onAction = { action ->
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            Remote.sendCommand(context.applicationContext, dev.deviceKey, action, downloadId = t.id)
                                        }
                                        res.onSuccess { notice = it; Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                                            .onFailure { Toast.makeText(context, it.message ?: "Action failed", Toast.LENGTH_SHORT).show() }
                                    }
                                },
                            )
                        }
                    }

                    // Recent sent queue strip
                    if (overview.commands.isNotEmpty()) {
                        Text("RECENT REMOTE QUEUE", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted, modifier = Modifier.padding(top = 4.dp))
                        for (c in overview.commands.take(4)) {
                            val title = if (c.action == "add" && c.url.isNotEmpty()) {
                                runCatching { URI(c.url).host?.removePrefix("www.") }.getOrNull() ?: c.url.take(30)
                            } else c.action.replace('_', ' ')
                            val stColor = when (c.status) {
                                "done" -> Pulse.Good
                                "failed" -> Pulse.Error
                                else -> Pulse.Paused
                            }
                            val stLabel = when (c.status) {
                                "done" -> "✓ Done"
                                "accepted" -> "Running…"
                                "failed" -> c.error.ifBlank { "Failed" }
                                else -> "Queued"
                            }
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Pulse.Surface2).padding(horizontal = 12.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("$title → ${c.targetDeviceName}", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(8.dp))
                                Text(stLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = stColor)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun RemoteTransferCard(t: RemoteTransfer, onAction: (String) -> Unit) {
    val pct = if (t.size != null && t.size > 0) (t.done.toFloat() / t.size.toFloat()).coerceIn(0f, 1f) else if (t.status == "done") 1f else 0f
    val pctInt = (pct * 100f).toInt()
    val isActive = t.status == "downloading" || t.status == "queued" || t.status == "connecting" || t.status == "merging"
    val barColor = when (t.status) {
        "paused" -> Pulse.Paused
        "done" -> Pulse.Good
        "error" -> Pulse.Error
        else -> CobaltBtn
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Pulse.Surface).border(1.dp, Pulse.Line, RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(t.name, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Pulse.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val sub = buildString {
                    append(human(t.done))
                    if (t.size != null && t.size > 0) append(" / ${human(t.size)}")
                    if (t.conns > 0 && isActive) append(" · ${t.conns} conn")
                }
                Text(sub, fontSize = 12.sp, color = Pulse.Muted)
            }
            val badgeBg = if (t.status == "paused") Pulse.Notice else if (t.status == "done") Pulse.Surface2 else Pulse.Selected
            val badgeFg = if (t.status == "paused") Pulse.Paused else if (t.status == "done") Pulse.Good else Pulse.Accent
            Text(
                if (t.status == "paused") "Paused" else if (t.status == "done") "Done" else "$pctInt%",
                fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = badgeFg,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(badgeBg).padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        LinearProgressIndicator(
            progress = { pct },
            modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
            color = barColor,
            trackColor = Pulse.Surface2,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (t.speed > 0) "${human(t.speed)}/s" else if (t.status == "done") "Finished" else "0 B/s", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Soft)
            Text(
                when {
                    t.eta != null && t.eta > 0 -> "${fmtEta(t.eta)} left"
                    t.status == "paused" -> "Paused"
                    t.status == "done" -> "Done"
                    else -> t.status
                },
                fontSize = 12.sp, color = Pulse.Muted,
            )
        }
        if (t.status != "done") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(9.dp))
                        .background(if (isActive) Pulse.Notice else Pulse.Selected)
                        .clickable { onAction(if (isActive) "pause" else "resume") },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (isActive) "Pause" else "Resume",
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        color = if (isActive) Pulse.Paused else Pulse.Good,
                    )
                }
                Box(
                    Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(9.dp))
                        .background(Pulse.Surface2)
                        .clickable { onAction("cancel") },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Cancel", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Error)
                }
            }
        }
    }
}
