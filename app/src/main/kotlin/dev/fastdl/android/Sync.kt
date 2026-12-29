package dev.fastdl.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.fastdl.engine.Status
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class CloudHistoryItem(
    val itemId: String,
    val url: String,
    val name: String,
    val size: Long?,
    val kind: String,
    val status: String,
    val platform: String,
    val deviceName: String,
    val addedAt: String,
)

data class SyncUiState(
    val enabled: Boolean = true,
    val syncing: Boolean = false,
    val lastOkMs: Long = 0L,
    val lastError: String = "",
    val history: List<CloudHistoryItem> = emptyList(),
)

/**
 * FastDL Cloud Sync (Android): syncs portable settings and download history per Google account via Supabase RPCs.
 * Never uploads tokens, site cookies, or local file paths. Offline-first.
 */
object Sync {
    private const val SYNC_EVERY_MS = 5 * 60_000L
    private const val DEBOUNCE_MS = 2_000L

    private lateinit var app: Context
    private lateinit var file: File
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var pendingPush: ScheduledFuture<*>? = null
    @Volatile private var lastSyncAttempt = 0L

    private var s = JSONObject()
    private val _state = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = _state

    @Synchronized
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        file = File(app.filesDir, "sync.json")
        s = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
        if (!s.has("history")) s.put("history", JSONObject())
        if (!s.has("tombstones")) s.put("tombstones", JSONObject())
        publishState()
    }

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun parseIso(v: String?): Long {
        if (v.isNullOrBlank()) return 0L
        val clean = v.replace(Regex("""\.\d+"""), "").replace("+00:00", "Z")
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(clean)?.time ?: 0L
        }.getOrDefault(0L)
    }

    internal fun sanitizeUrl(raw: String?): String {
        val u = raw?.trim().orEmpty()
        if (u.isEmpty()) return ""
        if (u.startsWith("magnet:", ignoreCase = true)) return u.take(2048)
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) return ""
        return runCatching {
            val uri = URI(u)
            val host = uri.host ?: return ""
            URI(uri.scheme, null, host, uri.port, uri.rawPath, uri.rawQuery, uri.rawFragment).toString().take(2048)
        }.getOrDefault("")
    }

    @Synchronized
    private fun saveFile() {
        if (!::file.isInitialized) return
        runCatching {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(s.toString())
            if (!tmp.renameTo(file)) { file.writeText(s.toString()); tmp.delete() }
        }
    }

    @Synchronized
    private fun resetIfAccountChanged() {
        val email = Account.state.value.email?.lowercase().orEmpty()
        val owner = s.optString("owner")
        if (email.isNotEmpty() && owner.isNotEmpty() && owner != email) {
            s = JSONObject().put("owner", email).put("history", JSONObject()).put("tombstones", JSONObject())
            saveFile()
        } else if (email.isNotEmpty() && owner.isEmpty()) {
            s.put("owner", email)
        }
    }

    /** Signed out, or the account deleted: its history doesn't stay on the phone. On the sync thread, after any sync. */
    fun forgetAccount() {
        if (!::app.isInitialized) return
        worker.execute {
            synchronized(this) {
                s = JSONObject().put("history", JSONObject()).put("tombstones", JSONObject())
                saveFile()
                publishState(error = "")
            }
        }
    }

    private fun publishState(syncing: Boolean = false, error: String = _state.value.lastError) {
        val histObj = s.optJSONObject("history") ?: JSONObject()
        val list = mutableListOf<CloudHistoryItem>()
        val keys = histObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val o = histObj.optJSONObject(k) ?: continue
            if (o.optBoolean("deleted", false)) continue
            val url = o.optString("url")
            if (url.isEmpty()) continue
            list += CloudHistoryItem(
                itemId = o.optString("item_id", k),
                url = url,
                name = o.optString("name").ifEmpty { url },
                size = if (o.isNull("size")) null else o.optLong("size").takeIf { it >= 0 },
                kind = o.optString("kind", "download"),
                status = o.optString("status", "done"),
                platform = o.optString("platform", "windows"),
                deviceName = o.optString("device_name", ""),
                addedAt = o.optString("added_at", ""),
            )
        }
        list.sortByDescending { parseIso(it.addedAt) }
        _state.value = SyncUiState(
            enabled = Prefs.syncEnabled,
            syncing = syncing,
            lastOkMs = s.optLong("last_ok", 0L),
            lastError = error,
            history = list.take(500),
        )
    }

    fun noteSettingsChanged() {
        if (!::app.isInitialized) return
        synchronized(this) {
            s.put("settings_at", isoNow())
            saveFile()
        }
        schedulePush()
    }

    fun noteDownloadChanged() {
        if (!::app.isInitialized) return
        schedulePush()
    }

    fun noteDeleted(id: String) {
        if (!::app.isInitialized || id.isBlank()) return
        synchronized(this) {
            s.optJSONObject("tombstones")?.put(id, isoNow())
            s.optJSONObject("history")?.remove(id)
            saveFile()
            publishState()
        }
        schedulePush()
    }

    fun schedulePush() {
        if (!::app.isInitialized || !Prefs.syncEnabled || !Account.allowed()) return
        synchronized(this) {
            pendingPush?.cancel(false)
            pendingPush = worker.schedule({ syncNow() }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    fun syncIfDue(context: Context) {
        init(context)
        val now = System.currentTimeMillis()
        if (!Prefs.syncEnabled || !Account.allowed() || now - lastSyncAttempt < SYNC_EVERY_MS) return
        syncAsync(context)
    }

    fun syncAsync(context: Context) {
        init(context)
        worker.execute { syncNow() }
    }

    private fun themeToWire(c: ThemeChoice): String = when (c) {
        ThemeChoice.DARK -> "dark"
        ThemeChoice.LIGHT -> "light"
        ThemeChoice.AUTO -> "system"
    }

    private fun themeFromWire(v: String?): ThemeChoice? = when (v) {
        "dark" -> ThemeChoice.DARK
        "light" -> ThemeChoice.LIGHT
        "system" -> ThemeChoice.AUTO
        else -> null
    }

    private fun applyRemoteSettings(shared: JSONObject?, android: JSONObject?) {
        val nextTheme = themeFromWire(shared?.optString("theme"))
        val nextMax = shared?.optInt("max_active", -1)?.takeIf { it in 1..10 }?.coerceIn(1, 5)
        val nextConns = shared?.optInt("conns", -1)?.takeIf { it in 1..32 }?.let {
            when {
                it <= 4 -> 4
                it <= 8 -> 8
                else -> 16
            }
        }
        val nextGrow = if (android != null && android.has("grow")) android.optBoolean("grow") else null
        val nextQual = android?.optString("quality")?.takeIf { it in listOf("best", "1080", "720", "480", "audio") }

        main.post {
            nextTheme?.let { Look.choose(app, it, notifySync = false) }
            var changed = false
            nextMax?.let { if (Prefs.maxActive != it) { Prefs.maxActive = it; changed = true } }
            nextConns?.let { if (Prefs.connections != it) { Prefs.connections = it; changed = true } }
            nextGrow?.let { if (Prefs.grow != it) { Prefs.grow = it; changed = true } }
            nextQual?.let { if (Prefs.quality != it) { Prefs.quality = it; changed = true } }
            if (changed) Prefs.save(app, notifySync = false)
        }
    }

    private fun localHistoryArray(): JSONArray {
        val arr = JSONArray()
        val dev = Account.deviceName(app)
        val nowIso = isoNow()
        val rows = Downloads.rows.value.take(180)
        for (r in rows) {
            val clean = sanitizeUrl(r.url)
            if (clean.isEmpty()) continue
            val kind = when {
                clean.startsWith("magnet:", ignoreCase = true) -> "torrent"
                r.mime.startsWith("video/") -> "video"
                else -> "download"
            }
            val status = when (r.status) {
                Status.DOWNLOADING -> "downloading"
                Status.QUEUED -> "queued"
                Status.PAUSED -> "paused"
                Status.DONE -> "done"
                Status.ERROR -> "error"
            }
            val item = JSONObject()
                .put("item_id", r.id.take(64))
                .put("url", clean)
                .put("name", r.name.take(260))
                .put("kind", kind)
                .put("status", status)
                .put("platform", "android")
                .put("device_name", dev)
                .put("added_at", nowIso)
                .put("updated_at", nowIso)
                .put("deleted", false)
            r.size?.takeIf { it >= 0 }?.let { item.put("size", it) }
            arr.put(item)
        }
        val tombs = s.optJSONObject("tombstones")
        if (tombs != null) {
            var c = 0
            val keys = tombs.keys()
            while (keys.hasNext() && c < 20) {
                val id = keys.next()
                arr.put(
                    JSONObject()
                        .put("item_id", id.take(64))
                        .put("url", "")
                        .put("name", "")
                        .put("platform", "android")
                        .put("device_name", dev)
                        .put("updated_at", tombs.optString(id, nowIso))
                        .put("deleted", true),
                )
                c++
            }
        }
        return arr
    }

    @Synchronized
    fun syncNow() {
        if (!::app.isInitialized || !Prefs.syncEnabled || !Account.allowed()) {
            publishState(syncing = false, error = "")
            return
        }
        lastSyncAttempt = System.currentTimeMillis()
        resetIfAccountChanged()
        publishState(syncing = true, error = "")

        try {
            val since = s.optString("last_sync").ifEmpty { null }
            val pullReq = JSONObject().put("p_since", since ?: JSONObject.NULL)
            val pullText = Account.callRpc("/rest/v1/rpc/sync_pull", pullReq)
            if (pullText == null) {
                publishState(syncing = false, error = "Offline or sync not set up on server yet.")
                return
            }
            val pulled = JSONObject(pullText)
            if (pulled.optString("error") == "signed_out") {
                publishState(syncing = false, error = "")
                return
            }

            val cloudAt = pulled.optString("settings_updated_at").takeIf { it.isNotEmpty() && !pulled.isNull("settings_updated_at") }
            val localAt = s.optString("settings_at")
            val cloudSettings = pulled.optJSONObject("settings")
            var appliedRemote = false
            if (cloudSettings != null && (localAt.isEmpty() || parseIso(cloudAt) > parseIso(localAt))) {
                applyRemoteSettings(cloudSettings.optJSONObject("shared"), cloudSettings.optJSONObject("android"))
                s.put("settings_at", cloudAt ?: isoNow())
                appliedRemote = true
            }

            val histObj = s.optJSONObject("history") ?: JSONObject().also { s.put("history", it) }
            val remoteHist = pulled.optJSONArray("history")
            if (remoteHist != null) {
                for (i in 0 until remoteHist.length()) {
                    val row = remoteHist.optJSONObject(i) ?: continue
                    val id = row.optString("item_id")
                    if (id.isEmpty()) continue
                    if (row.optBoolean("deleted", false)) histObj.remove(id)
                    else if (sanitizeUrl(row.optString("url")).isNotEmpty()) histObj.put(id, row)
                }
            }

            val pushSettings = !appliedRemote && (cloudAt == null || parseIso(localAt) >= parseIso(cloudAt))
            val pushAt = s.optString("settings_at").ifEmpty { isoNow() }
            val sharedObj = JSONObject()
                .put("theme", themeToWire(Look.choice))
                .put("conns", Prefs.connections)
                .put("max_active", Prefs.maxActive)
            val androidObj = JSONObject()
                .put("grow", Prefs.grow)
                .put("quality", Prefs.quality)
            val historyArr = localHistoryArray()

            val pushReq = JSONObject()
                .put("p_shared", if (pushSettings) sharedObj else JSONObject.NULL)
                .put("p_platform", "android")
                .put("p_platform_settings", if (pushSettings) androidObj else JSONObject.NULL)
                .put("p_settings_at", if (pushSettings) pushAt else JSONObject.NULL)
                .put("p_history", historyArr)

            val pushText = Account.callRpc("/rest/v1/rpc/sync_push", pushReq)
            if (pushText == null) {
                publishState(syncing = false, error = "Couldn't reach sync server.")
                return
            }
            val pushed = runCatching { JSONObject(pushText) }.getOrNull()
            val serverTime = pushed?.optString("server_time")?.ifEmpty { null }
                ?: pulled.optString("server_time").ifEmpty { isoNow() }

            val tombs = s.optJSONObject("tombstones") ?: JSONObject().also { s.put("tombstones", it) }
            for (i in 0 until historyArr.length()) {
                val r = historyArr.optJSONObject(i) ?: continue
                val id = r.optString("item_id")
                if (id.isEmpty()) continue
                if (r.optBoolean("deleted", false)) {
                    tombs.remove(id)
                    histObj.remove(id)
                } else {
                    histObj.put(id, r)
                }
            }
            if (pushSettings && s.optString("settings_at").isEmpty()) s.put("settings_at", pushAt)
            s.put("last_sync", serverTime)
            s.put("last_ok", System.currentTimeMillis())
            saveFile()
            publishState(syncing = false, error = "")
        } catch (e: Exception) {
            publishState(syncing = false, error = e.message ?: "Sync failed.")
        }
    }

    fun clearCloudHistoryAsync(context: Context) {
        init(context)
        worker.execute {
            synchronized(this) {
                publishState(syncing = true, error = "")
                val res = Account.callRpc("/rest/v1/rpc/sync_clear_history", JSONObject())
                if (res == null) {
                    publishState(syncing = false, error = "Couldn't reach sync server.")
                    return@execute
                }
                s.put("history", JSONObject())
                s.put("tombstones", JSONObject())
                s.put("last_ok", System.currentTimeMillis())
                saveFile()
                publishState(syncing = false, error = "")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudHistorySheet(onDownload: (String) -> Unit, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val st by Sync.state.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = Pulse.Surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Cloud History", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                    Text("${st.history.size} synced downloads across your devices", fontSize = 13.sp, color = Pulse.Muted)
                }
                OutlinedButton(
                    onClick = { Sync.syncAsync(context) },
                    enabled = !st.syncing,
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (st.syncing) "Syncing..." else "Sync now", color = Pulse.Text) }
            }
            Spacer(Modifier.height(14.dp))
            if (st.history.isEmpty()) {
                Text(
                    "No synced downloads yet. Downloads from your Windows PC and Android devices signed in with this Google account appear here.",
                    color = Pulse.Muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 20.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(st.history, key = { it.itemId }) { item ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pulse.Surface2)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(item.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val src = (if (item.platform == "android") "Android" else "Windows") +
                                    (item.deviceName.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                                val sz = item.size?.let { " · ${human(it)}" } ?: ""
                                Text("$src$sz", fontSize = 12.sp, color = Pulse.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { onDownload(item.url); onDismiss() },
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
                            ) { Text("Get", fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }
            }
        }
    }
}
