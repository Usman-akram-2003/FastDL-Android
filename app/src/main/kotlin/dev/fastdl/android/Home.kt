package dev.fastdl.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import android.app.Activity
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.fastdl.engine.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.OutlinedButton
import okhttp3.Request
import java.io.File

// ---- look: dark, speed first, every connection visible; pictures and categories for what is finished ----

/** FastDL's colours, dark or light: [light] is set by [FastDLTheme] from the user's choice (Auto follows the phone). */
internal object Pulse {
    var light by mutableStateOf(false)
    private fun c(dark: Long, day: Long) = Color(if (light) day else dark)
    val Bg get() = c(0xFF0B0F14, 0xFFF6F7F9)
    val Surface get() = c(0xFF141A22, 0xFFFFFFFF)
    val Surface2 get() = c(0xFF1B2330, 0xFFEEF1F5)
    val Line get() = c(0xFF263041, 0xFFDCE1E8)
    val Text get() = c(0xFFE8EDF3, 0xFF111827)
    val Soft get() = c(0xFFC5CFDB, 0xFF374151)
    val Muted get() = c(0xFF93A1B3, 0xFF5B6472)
    val Accent get() = c(0xFF5AC8FA, 0xFF0877B3)
    val OnAccent get() = c(0xFF04202B, 0xFFFFFFFF)
    val Selected get() = c(0xFF12324A, 0xFFE1F1FB)
    val Paused get() = c(0xFFFFB454, 0xFFB45309)
    val PausedBar get() = c(0xFF5C6878, 0xFF9AA3AF)
    val Error get() = c(0xFFFF7A7A, 0xFFC62828)
    val Good get() = c(0xFF4ADE80, 0xFF15803D)
    val Pink get() = c(0xFFFF8AC8, 0xFFBE185D)
    val Picture get() = c(0xFF1E2A3A, 0xFFE3E8EF)
    val PinkSoft get() = c(0xFF3A1830, 0xFFFCE7F3)
    val Notice get() = c(0xFF2A2214, 0xFFFFF4E0)
}

/** Light, Dark, or Auto (the phone's own setting); kept across restarts. */
internal enum class ThemeChoice(val label: String) { AUTO("Auto (like the phone)"), LIGHT("Light"), DARK("Dark") }

internal object Look {
    private var loaded = false
    var choice by mutableStateOf(ThemeChoice.AUTO)
        private set

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        choice = runCatching {
            ThemeChoice.valueOf(context.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("theme", "AUTO")!!)
        }.getOrDefault(ThemeChoice.AUTO)
    }

    fun choose(context: Context, c: ThemeChoice, notifySync: Boolean = true) {
        choice = c
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("theme", c.name).apply()
        if (notifySync) Sync.noteSettingsChanged()
    }
}

private fun scheme(light: Boolean) = run {
    if (light) {
        lightColorScheme(
            primary = Pulse.Accent, onPrimary = Pulse.OnAccent, secondary = Pulse.Accent, onSecondary = Pulse.OnAccent,
            primaryContainer = Pulse.Selected, onPrimaryContainer = Pulse.Text,
            background = Pulse.Bg, onBackground = Pulse.Text, surface = Pulse.Bg, onSurface = Pulse.Text,
            surfaceVariant = Pulse.Surface2, onSurfaceVariant = Pulse.Muted,
            surfaceContainerLowest = Pulse.Bg, surfaceContainerLow = Pulse.Surface, surfaceContainer = Pulse.Surface,
            surfaceContainerHigh = Pulse.Surface2, surfaceContainerHighest = Pulse.Surface2,
            outline = Pulse.Line, outlineVariant = Pulse.Line, error = Pulse.Error,
        )
    } else {
        darkColorScheme(
            primary = Pulse.Accent, onPrimary = Pulse.OnAccent, secondary = Pulse.Accent, onSecondary = Pulse.OnAccent,
            primaryContainer = Pulse.Selected, onPrimaryContainer = Pulse.Text,
            background = Pulse.Bg, onBackground = Pulse.Text, surface = Pulse.Bg, onSurface = Pulse.Text,
            surfaceVariant = Pulse.Surface2, onSurfaceVariant = Pulse.Muted,
            surfaceContainerLowest = Pulse.Bg, surfaceContainerLow = Pulse.Surface, surfaceContainer = Pulse.Surface,
            surfaceContainerHigh = Pulse.Surface2, surfaceContainerHighest = Pulse.Surface2,
            outline = Pulse.Line, outlineVariant = Pulse.Line, error = Pulse.Error,
        )
    }
}

@Composable
internal fun FastDLTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    Look.load(context)
    val light = when (Look.choice) {
        ThemeChoice.LIGHT -> true
        ThemeChoice.DARK -> false
        ThemeChoice.AUTO -> !isSystemInDarkTheme()
    }
    if (Pulse.light != light) Pulse.light = light
    val colors = remember(light) { scheme(light) }
    val view = LocalView.current
    SideEffect {
        // the status and navigation bars match the page (the see-through share window keeps its transparent ones)
        val activity = view.context as? Activity ?: return@SideEffect
        if (activity is ShareActivity) return@SideEffect
        @Suppress("DEPRECATION")
        activity.window.statusBarColor = Pulse.Bg.toArgb()
        @Suppress("DEPRECATION")
        activity.window.navigationBarColor = Pulse.Bg.toArgb()
        WindowCompat.getInsetsController(activity.window, view).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
    MaterialTheme(colorScheme = colors, content = content)
}

/** A line icon from SVG path data (24 x 24), tinted by [Icon]. */
private fun lineIcon(name: String, vararg paths: String, width: Float = 2f, filled: Boolean = false) =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (d in paths) {
            addPath(
                addPathNodes(d),
                fill = if (filled) SolidColor(Color.Black) else null,
                stroke = if (filled) null else SolidColor(Color.Black),
                strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()

private val PauseIcon = lineIcon("Pause", "M8 5v14M16 5v14", width = 2.5f)
private val PlayIcon = lineIcon("Play", "M8 5l11 7-11 7z", filled = true)
private val ClipboardIcon = lineIcon(
    "Clipboard", "M9 3h6a1 1 0 0 1 1 1v2a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z",
    "M8 5H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-2",
)
private val BoltIcon = lineIcon("Speed", "M13 3L5 14h6l-1 7 8-11h-6z")
private val FolderIcon = lineIcon("Folder", "M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
private val MusicIcon = lineIcon("Music", "M9 18V5l11-2v13", "M3 18a3 3 0 1 0 6 0a3 3 0 1 0-6 0", "M14 16a3 3 0 1 0 6 0a3 3 0 1 0-6 0")
private val CheckIcon = lineIcon("Ready", "M5 12l5 5 9-10", width = 2.5f)
internal val DownloadIcon = lineIcon("Download", "M12 4v11M7 10l5 5 5-5M5 20h14", width = 2.5f)
private val GlobeIcon = lineIcon("Browser", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z", "M3 12h18", "M12 3c2.5 2.5 3.8 5.6 3.8 9s-1.3 6.5-3.8 9c-2.5-2.5-3.8-5.6-3.8-9S9.5 5.5 12 3z")
private val AppsIcon = lineIcon("Apps", "M5 5h5v5H5z", "M14 5h5v5h-5z", "M5 14h5v5H5z", "M14 14h5v5h-5z")

/** The finished files' categories (the chips above the grid). */
internal enum class Category(val label: String) {
    VIDEOS("Videos"), MUSIC("Music"), DOCUMENTS("Documents"), APPS("Apps"), ARCHIVES("Archives"), OTHER("Other")
}

/** A file type's short name, category and tile colours. */
private data class Kind(val label: String, val category: Category, val bg: Color, val fg: Color)

private fun kindOf(name: String): Kind {
    val ext = name.substringAfterLast('.', "").lowercase()
    val short = ext.uppercase().take(4).ifEmpty { "FILE" }
    return when (ext) {
        "mp4", "mkv", "webm", "avi", "mov", "flv", "m4v", "wmv", "3gp", "ts" -> Kind(short, Category.VIDEOS, Pulse.Picture, Pulse.Accent)
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma" -> Kind(short, Category.MUSIC, Pulse.PinkSoft, Pulse.Pink)
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "odt", "ods", "rtf", "epub" ->
            Kind(short, Category.DOCUMENTS, Color(if (Pulse.light) 0xFFFEE2E2 else 0xFF3A1A1E), Color(if (Pulse.light) 0xFFB91C1C else 0xFFFF9A9A))
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz" -> Kind(short, Category.ARCHIVES, Color(if (Pulse.light) 0xFFFEF3C7 else 0xFF3A2A12), Pulse.Paused)
        "apk", "apks", "xapk", "exe", "msi", "dmg", "iso", "deb", "rpm", "appx", "msix" ->
            Kind(short, Category.APPS, Color(if (Pulse.light) 0xFFCCFBF1 else 0xFF0F3330), Color(if (Pulse.light) 0xFF0F766E else 0xFF5EEAD4))
        else -> Kind(short, Category.OTHER, Color(if (Pulse.light) 0xFFE5E9F0 else 0xFF1E2530), Pulse.Muted)
    }
}

/** Below this many bytes a second the connection is standing still: a time-left figure would be nonsense ("1213h"). */
private const val STALLED = 1024L

private fun eta(seconds: Long): String = when {
    seconds < 60 -> "${maxOf(1, seconds)} s"
    seconds < 3600 -> "${seconds / 60} min"
    else -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
}

/** What went wrong, in words. */
private fun friendly(error: String?): String {
    val e = error.orEmpty()
    return when {
        "web page" in e -> "This link is a web page, not a file. Tap ▶ to find the video on it."
        "404" in e -> "Not found on the server: the link is broken or the file was removed."
        "403" in e || "401" in e -> "The server refused it. The link may have expired: get a fresh one."
        "410" in e -> "The file was removed from the server."
        "429" in e -> "The site says too many requests. Wait a while, then retry."
        "UnknownHost" in e || "Unable to resolve" in e || "failed to connect" in e -> "Can't reach the server. Check your internet connection."
        "timeout" in e.lowercase() -> "The server stopped answering. Retry when the connection is better."
        "unexpected end of stream" in e -> "The server hung up without answering. Retry later."
        e.isBlank() -> "Something went wrong."
        else -> e
    }
}

// ---- pictures: a video's thumbnail from the web, or the phone's own preview of a downloaded file ----

private object Thumbs {
    private val memory = LruCache<String, ImageBitmap>(48)

    fun cached(key: String): ImageBitmap? = memory.get(key)

    /** A web picture, kept in the app's cache folder (small: decoded at about 480 px wide). */
    fun web(context: Context, url: String): ImageBitmap? {
        memory.get(url)?.let { return it }
        val file = File(context.cacheDir, "thumbs/${url.hashCode().toUInt()}")
        if (!file.isFile) {
            file.parentFile?.mkdirs()
            Downloads.client.newCall(Request.Builder().url(url).header("User-Agent", dev.fastdl.engine.USER_AGENT).build()).execute().use { r ->
                if (!r.isSuccessful) return null
                val tmp = File(file.path + ".tmp")
                tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                tmp.renameTo(file)
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 480) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        return bmp.asImageBitmap().also { memory.put(url, it) }
    }

    /** Android's own preview of a file in Downloads (videos, pictures). */
    fun local(context: Context, uri: Uri): ImageBitmap? {
        val key = uri.toString()
        memory.get(key)?.let { return it }
        return context.contentResolver.loadThumbnail(uri, android.util.Size(480, 270), null).asImageBitmap()
            .also { memory.put(key, it) }
    }
}

@Composable
private fun Thumb(web: String?, local: Uri?, kind: Kind, modifier: Modifier, corner: Dp, big: Boolean = false) {
    val context = LocalContext.current
    val showLocal = local != null && kind.category == Category.VIDEOS
    val key = web ?: if (showLocal) local.toString() else null
    val image by produceState(key?.let { Thumbs.cached(it) }, key) {
        if (key != null && value == null) {
            value = withContext(Dispatchers.IO) {
                runCatching { if (web != null) Thumbs.web(context, web) else Thumbs.local(context, local!!) }.getOrNull()
            }
        }
    }
    Box(modifier.clip(RoundedCornerShape(corner)).background(kind.bg), contentAlignment = Alignment.Center) {
        val picture = image
        when {
            picture != null -> Image(picture, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            kind.category == Category.VIDEOS -> Icon(PlayIcon, null, tint = Pulse.Muted, modifier = Modifier.size(if (big) 30.dp else 20.dp))
            kind.category == Category.MUSIC -> Icon(MusicIcon, null, tint = kind.fg, modifier = Modifier.size(if (big) 30.dp else 22.dp))
            else -> Text(kind.label, color = kind.fg, fontWeight = FontWeight.Bold, fontSize = if (big) 22.sp else 15.sp, maxLines = 1)
        }
    }
}

// ---- the main screen ----

private fun LazyGridScope.full(key: String, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }

/**
 * What slows downloads with the screen off: Battery saver ([saver]), and Android limiting FastDL's battery use
 * (not [unrestricted]). [askDismissed]: "Not now" on the second one (kept); [saverDismissed]: on the first (until next start).
 */
data class PowerState(val saver: Boolean, val unrestricted: Boolean, val askDismissed: Boolean, val saverDismissed: Boolean = false)

@Composable
internal fun Screen(
    onAdd: (String) -> Boolean, onCheckUpdates: () -> Unit, copied: String?, onCopiedDone: () -> Unit,
    power: PowerState, onPowerAction: () -> Unit, onPowerDismiss: () -> Unit,
    /** A "download" that turned out to be a web page: look for a video on it instead. */
    onFindVideo: (String) -> Unit = {},
) {
    val rows by Downloads.rows.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf(false) } // the Apps sheet: Instagram, Facebook, YouTube, TikTok
    var devices by remember { mutableStateOf(false) }
    var convertRow by remember { mutableStateOf<DownloadRow?>(null) }
    val remote by Remote.state.collectAsState()
    val hasOnlineRemote = remember(remote.devices) { remote.devices.any { !it.isSelf && it.online } }
    var category by remember { mutableStateOf<Category?>(null) }
    val active = remember(rows) { rows.filter { it.status != Status.DONE } }
    val finished = remember(rows) { rows.filter { it.status == Status.DONE } }
    val downloading = remember(active) { active.filter { it.status == Status.DOWNLOADING } }
    val speed = remember(downloading) { downloading.sumOf { it.speed } }
    val history = remember { mutableStateListOf<Long>() }
    LaunchedEffect(rows) {
        if (downloading.isEmpty()) history.clear() else history.add(speed)
        if (history.size > 60) history.removeAt(0)
    }
    val chosen = remember(category, finished) { category?.takeIf { c -> finished.any { kindOf(it.name).category == c } } }
    val visibleFinished = remember(finished, chosen) {
        if (chosen == null) finished else finished.filter { kindOf(it.name).category == chosen }
    }

    Scaffold(
        containerColor = Pulse.Bg,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true }, containerColor = Pulse.Accent, contentColor = Pulse.OnAccent,
                shape = RoundedCornerShape(18.dp),
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("Add link", fontWeight = FontWeight.Bold) },
            )
        },
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 104.dp), // room for the button
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            full("top") { TopBar(hasFinished = finished.isNotEmpty(), hasOnlineRemote = hasOnlineRemote, onCheckUpdates = onCheckUpdates, onSettings = { settings = true }, onApps = { apps = true }, onDevices = { devices = true }) }
            if (downloading.isNotEmpty()) full("speed") { SpeedPanel(speed, downloading, history) }
            when {
                // Once FastDL is exempt from Android's battery limits, Battery saver doesn't hold its downloads back
                // (measured: full line speed with it on), so there is nothing to say. Otherwise one notice, while
                // something downloads, whose button exempts FastDL: Battery saver itself can stay on.
                !power.unrestricted && !power.askDismissed && active.isNotEmpty() -> full("power") {
                    PowerNotice(
                        if (power.saver) "Battery saver is slowing FastDL" else "Keep full speed with the screen off",
                        if (power.saver) {
                            "Let FastDL download without battery limits. Battery saver stays on for everything else."
                        } else {
                            "Let FastDL run without Android's battery limits while it downloads."
                        },
                        "Allow", onPowerAction, onPowerDismiss,
                    )
                }
            }
            if (copied != null) {
                full("copied") { CopiedBar(copied, onGet = { onAdd(copied); onCopiedDone() }, onDismiss = onCopiedDone) }
            }
            if (rows.isEmpty()) full("empty") { EmptyState() }
            if (active.isNotEmpty()) {
                full("activeTitle") { SectionTitle("Now downloading") }
                items(active, key = { it.id }, span = { GridItemSpan(maxLineSpan) }) { ActiveCard(it, onFindVideo) }
            }
            if (finished.isNotEmpty()) {
                full("doneTitle") { SectionTitle("Finished") }
                full("chips") { CategoryChips(finished, chosen) { category = it } }
                items(visibleFinished, key = { it.id }) { FinishedTile(it, onConvert = { convertRow = it }) }
            }
        }
    }
    if (adding) AddLinkSheet(onDismiss = { adding = false }, onAdd = onAdd)
    if (apps) AppsSheet(onDismiss = { apps = false })
    if (devices) MyDevicesScreen(onClose = { devices = false })
    convertRow?.let { ConvertTrimSheet(it, onDismiss = { convertRow = null }) }
    if (settings) {
        SettingsScreen(power, onPowerAction, onCheckUpdates, hasFinished = finished.isNotEmpty(), onAddFromCloud = { onAdd(it) }, onClose = { settings = false })
    }
}

@Composable
private fun TopBar(hasFinished: Boolean, hasOnlineRemote: Boolean, onCheckUpdates: () -> Unit, onSettings: () -> Unit, onApps: () -> Unit, onDevices: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.logo), contentDescription = null, modifier = Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)))
        Spacer(Modifier.width(10.dp))
        Text("FastDL", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, modifier = Modifier.weight(1f))
        val context = LocalContext.current
        Box {
            IconButton(onClick = onDevices) {
                Icon(DevicesIcon, contentDescription = "My Devices: send links and control PC downloads", tint = Pulse.Soft)
            }
            if (hasOnlineRemote) {
                Box(Modifier.align(Alignment.TopEnd).padding(top = 9.dp, end = 9.dp).size(8.dp).clip(CircleShape).background(Pulse.Good))
            }
        }
        IconButton(onClick = onApps) { Icon(AppsIcon, contentDescription = "Apps: download from Instagram, Facebook, YouTube, TikTok", tint = Pulse.Soft) }
        IconButton(onClick = { context.startActivity(Intent(context, BrowserActivity::class.java)) }) {
            Icon(GlobeIcon, contentDescription = "Browser: find videos on any site", tint = Pulse.Soft)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More options", tint = Pulse.Soft) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Settings") }, onClick = { menu = false; onSettings() })
                DropdownMenuItem(text = { Text("Clear finished") }, enabled = hasFinished, onClick = { Downloads.clearFinished(); menu = false })
                DropdownMenuItem(text = { Text("Check for updates") }, onClick = { menu = false; onCheckUpdates() })
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, modifier = Modifier.padding(top = 10.dp, start = 4.dp))
}

@Composable
private fun SpeedPanel(speed: Long, downloading: List<DownloadRow>, history: List<Long>) {
    val left = downloading.filter { it.size != null }.sumOf { maxOf(0L, it.size!! - it.done) }
    val parts = human(speed).split(' ')
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Pulse.Surface).padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(parts[0], fontSize = 44.sp, lineHeight = 44.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1).sp, color = Pulse.Text)
            Text(" ${parts.getOrElse(1) { "B" }}/s", fontSize = 16.sp, color = Pulse.Muted, modifier = Modifier.padding(bottom = 5.dp))
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    downloading.isNotEmpty() && downloading.all { it.finding } -> "Finding the video..."
                    speed < STALLED -> "Waiting for the server..."
                    left > 0 -> "${human(left)} left · about ${eta(left / speed)}"
                    else -> ""
                },
                fontSize = 13.sp, color = Pulse.Soft, modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Sparkline(history, Modifier.fillMaxWidth().height(36.dp))
        Spacer(Modifier.height(6.dp))
        val connections = downloading.sumOf { it.connections }
        Text(
            "${downloading.size} downloading" + if (connections > 0) " · $connections connections" else "",
            fontSize = 13.sp, color = Pulse.Muted,
        )
    }
}

/** The total speed over the last half minute. */
@Composable
private fun Sparkline(values: List<Long>, modifier: Modifier) {
    Canvas(modifier) {
        if (values.size < 2) return@Canvas
        val top = maxOf(1L, values.max()).toFloat()
        val step = size.width / (values.size - 1)
        fun y(v: Long) = size.height - 2f - (v / top) * (size.height - 6f)
        val line = Path().apply {
            moveTo(0f, y(values[0]))
            values.forEachIndexed { i, v -> if (i > 0) lineTo(i * step, y(v)) }
        }
        val area = Path().apply {
            addPath(line)
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawPath(area, Pulse.Accent.copy(alpha = 0.12f))
        drawPath(line, Pulse.Accent, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun CopiedBar(link: String, onGet: () -> Unit, onDismiss: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Pulse.Surface2).padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(ClipboardIcon, contentDescription = null, tint = Pulse.Muted, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Link you copied", fontSize = 12.sp, color = Pulse.Muted)
            Text(link.substringAfter("://").removePrefix("www."), fontSize = 14.sp, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onGet, shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
        ) { Text(if (isVideoSite(link)) "Get video" else "Download", fontWeight = FontWeight.SemiBold) }
        IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Not now", tint = Pulse.Muted, modifier = Modifier.size(18.dp)) }
    }
}

@Composable
private fun PowerNotice(title: String, text: String, action: String, onAction: () -> Unit, onDismiss: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Pulse.Notice).padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(BoltIcon, null, tint = Pulse.Paused, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
        }
        Spacer(Modifier.height(4.dp))
        Text(text, fontSize = 13.sp, color = Pulse.Soft, modifier = Modifier.padding(start = 30.dp, end = 8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text("Not now", color = Pulse.Muted) }
            TextButton(onClick = onAction) { Text(action, color = Pulse.Paused, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun EmptyState() {
    Column(Modifier.fillMaxWidth().padding(top = 72.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Image(painterResource(R.drawable.logo), contentDescription = null, modifier = Modifier.size(88.dp).clip(RoundedCornerShape(22.dp)))
        Spacer(Modifier.height(20.dp))
        Text("Nothing downloading yet", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
        Spacer(Modifier.height(8.dp))
        Text(
            "In your browser or any app, tap Share and pick FastDL. Or copy a link and come back here.",
            fontSize = 14.sp, color = Pulse.Muted, textAlign = TextAlign.Center,
        )
    }
}

/** How full the file is, per connection's share of it: [parts] from the engine, else one bar; null = size unknown. */
private fun barOf(row: DownloadRow): List<Float>? = when {
    row.parts.isNotEmpty() -> row.parts
    row.size != null && row.size > 0 -> listOf((row.done.toFloat() / row.size).coerceIn(0f, 1f))
    else -> null
}

@Composable
private fun SegmentBar(parts: List<Float>?, color: Color, modifier: Modifier) {
    if (parts == null) {
        LinearProgressIndicator(modifier.height(6.dp), color = color, trackColor = Pulse.Line, strokeCap = StrokeCap.Round)
        return
    }
    Canvas(modifier.height(6.dp)) {
        val gap = if (parts.size > 1) 3.dp.toPx() else 0f
        val w = (size.width - gap * (parts.size - 1)) / parts.size
        val r = CornerRadius(size.height / 2)
        parts.forEachIndexed { i, f ->
            val x = i * (w + gap)
            drawRoundRect(Pulse.Line, Offset(x, 0f), Size(w, size.height), r)
            if (f > 0f) drawRoundRect(color, Offset(x, 0f), Size(maxOf(size.height, w * f), size.height), r)
        }
    }
}

@Composable
private fun ActiveCard(row: DownloadRow, onFindVideo: (String) -> Unit = {}) {
    val kind = kindOf(row.name)
    val size = row.size
    val percent = if (size != null && size > 0) "${(row.done * 100 / size).coerceIn(0, 100)}%" else null
    val joining = row.status == Status.DOWNLOADING && row.thumbnail != null && row.parts.isNotEmpty() &&
        row.parts.all { it >= 1f } && row.connections == 0
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Pulse.Surface).padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Thumb(row.thumbnail, null, kind, Modifier.size(88.dp, 50.dp), corner = 10.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(row.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                val line = buildAnnotatedString {
                    when (row.status) {
                        Status.QUEUED -> append("Waiting for a free slot")
                        Status.DOWNLOADING -> when {
                            joining -> append("Joining video and audio...")
                            else -> {
                                percent?.let { append("$it · ") }
                                append(if (size != null) "${human(row.done)} of ${human(size)}" else human(row.done))
                                append(" · ")
                                if (row.finding) append("finding the video")
                                else if (row.speed < STALLED) append("waiting for the server")
                                else withStyle(SpanStyle(color = Pulse.Accent)) { append("${human(row.speed)}/s") }
                            }
                        }
                        Status.PAUSED -> withStyle(SpanStyle(color = Pulse.Paused)) {
                            append("Paused" + (percent?.let { " · $it" } ?: "") + (size?.let { " of ${human(it)}" } ?: ""))
                        }
                        Status.ERROR -> withStyle(SpanStyle(color = Pulse.Error)) { append(friendly(row.error)) }
                        Status.DONE -> {}
                    }
                }
                Text(line, fontSize = 13.sp, color = Pulse.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            when (row.status) {
                Status.DOWNLOADING -> RoundAction(PauseIcon, "Pause", Pulse.Surface2, Pulse.Text) { Downloads.pause(row.id) }
                Status.PAUSED -> RoundAction(PlayIcon, "Resume", Pulse.Accent, Pulse.OnAccent) { Downloads.resume(row.id) }
                Status.ERROR -> if (row.error.orEmpty().contains("web page")) {
                    RoundAction(PlayIcon, "Find the video on this page", Pulse.Accent, Pulse.OnAccent) {
                        Downloads.remove(row.id)
                        onFindVideo(row.url)
                    }
                } else {
                    RoundAction(Icons.Default.Refresh, "Retry", Pulse.Accent, Pulse.OnAccent) { Downloads.resume(row.id) }
                }
                else -> {}
            }
            IconButton(onClick = { Downloads.remove(row.id) }) {
                Icon(Icons.Default.Close, contentDescription = "Cancel", tint = Pulse.Muted, modifier = Modifier.size(20.dp))
            }
        }
        if (row.status == Status.DOWNLOADING || row.status == Status.PAUSED) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                val paused = row.status == Status.PAUSED
                SegmentBar(barOf(row), if (paused) Pulse.PausedBar else Pulse.Accent, Modifier.weight(1f))
                val label = when {
                    paused || joining -> ""
                    else -> listOfNotNull(
                        row.connections.takeIf { it > 0 }?.let { if (isTorrent(row.url)) "$it peers" else "$it conn" },
                        if (size != null && row.speed >= STALLED) eta(maxOf(0L, size - row.done) / row.speed) else null,
                    ).joinToString(" · ")
                }
                if (label.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    Text(label, fontSize = 12.sp, color = Pulse.Muted)
                }
            }
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, bg: Color, fg: Color, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.padding(start = 4.dp).size(44.dp).clip(RoundedCornerShape(22.dp)).background(bg)) {
        Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun CategoryChips(finished: List<DownloadRow>, chosen: Category?, onChoose: (Category?) -> Unit) {
    val counts = finished.groupingBy { kindOf(it.name).category }.eachCount()
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip("All ${finished.size}", chosen == null) { onChoose(null) }
        for (c in Category.entries) {
            val n = counts[c] ?: continue
            Chip("${c.label} $n", chosen == c) { onChoose(if (chosen == c) null else c) }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected, onClick = onClick, label = { Text(text, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium) },
        shape = RoundedCornerShape(18.dp),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent, labelColor = Pulse.Soft,
            selectedContainerColor = Pulse.Text, selectedLabelColor = Pulse.Bg,
        ),
        border = FilterChipDefaults.filterChipBorder(enabled = true, selected = selected, borderColor = Pulse.Line, selectedBorderColor = Pulse.Text),
    )
}

@Composable
private fun FinishedTile(row: DownloadRow, onConvert: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val kind = kindOf(row.name)
    var menu by remember { mutableStateOf(false) }
    Column {
        Thumb(
            row.thumbnail, row.uri, kind,
            Modifier.fillMaxWidth().height(96.dp).clickable(enabled = row.uri != null, onClickLabel = "Open") { open(context, row) },
            corner = 16.dp, big = true,
        )
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).padding(top = 6.dp)) {
                Text(row.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (row.uri == null && row.savedTo == null) "Saving to Downloads..." else "${kind.label} · ${human(row.size ?: row.done)}",
                    fontSize = 12.sp, color = Pulse.Muted,
                )
            }
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Options for ${row.name}", tint = Pulse.Muted, modifier = Modifier.size(20.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (row.uri != null) {
                        DropdownMenuItem(text = { Text("Open") }, onClick = { menu = false; open(context, row) })
                        if (isMediaName(row.name)) {
                            DropdownMenuItem(text = { Text("Convert / Trim") }, onClick = { menu = false; onConvert() })
                        }
                        if (isZipName(row.name)) {
                            DropdownMenuItem(text = { Text("Extract archive") }, onClick = {
                                menu = false
                                Toast.makeText(context, "Extracting ${row.name}…", Toast.LENGTH_SHORT).show()
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        runCatching { ArchiveExtractor.extractZipUri(context.applicationContext, row.uri, row.name) }
                                    }
                                    res.onSuccess { n ->
                                        Toast.makeText(context, "Extracted $n files to Downloads/FastDL", Toast.LENGTH_LONG).show()
                                    }.onFailure { e ->
                                        Toast.makeText(context, e.message ?: "Extraction failed", Toast.LENGTH_LONG).show()
                                    }
                                }
                            })
                        }
                        DropdownMenuItem(text = { Text("Share") }, onClick = { menu = false; share(context, row) })
                    }
                    DropdownMenuItem(text = { Text("Remove from list") }, onClick = { menu = false; Downloads.remove(row.id) })
                }
            }
        }
    }
}

private fun open(context: Context, row: DownloadRow) {
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(row.uri, row.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app on this phone opens this kind of file", Toast.LENGTH_LONG).show()
    }
}

private fun share(context: Context, row: DownloadRow) {
    val send = Intent(Intent.ACTION_SEND).setType(row.mime).putExtra(Intent.EXTRA_STREAM, row.uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, row.name))
}

// ---- quality menu for video pages ----

private fun height(q: Quality) = q.label.takeWhile { it.isDigit() }.toIntOrNull()

private fun tileLabel(q: Quality): String = when (height(q)) {
    null -> q.label
    in 4000..Int.MAX_VALUE -> "8K"
    in 2000..3999 -> "4K"
    else -> "${height(q)}p"
}

private fun sizeText(q: Quality): String = q.size?.let { (if (q.approx) "≈ " else "") + human(it) } ?: q.ext.uppercase()

private fun duration(seconds: Long): String =
    if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QualitySheet(url: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var menu by remember(url) { mutableStateOf<VideoMenu?>(null) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    var picked by remember(url) { mutableStateOf<Quality?>(null) }
    var ready by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url) {
        withContext(Dispatchers.IO) {
            Remote.refreshOverviewAsync(context.applicationContext)
            try {
                menu = Ytdl.qualities(context.applicationContext, url)
            } catch (e: Exception) {
                android.util.Log.w("FastDL", "quality lookup failed: ${friendlyVideoError(e.message)}") // not the message: it holds the link
                error = friendlyVideoError(e.message)
            }
        }
    }
    LaunchedEffect(url, menu) {
        while (menu != null && !ready) {
            ready = Ytdl.linksReady(url)
            if (!ready) delay(500)
        }
    }
    val found = menu
    val host = runCatching { java.net.URI(url).host.removePrefix("www.") }.getOrDefault(url)
    val videos = found?.items.orEmpty().filter { !it.label.startsWith("Audio") }
    val audios = found?.items.orEmpty().filter { it.label.startsWith("Audio") }
    // the first choice is the quality set in Settings (the highest up to it; "audio": audio only)
    val preferred = when (Prefs.quality) {
        "audio" -> audios.firstOrNull()
        "best" -> videos.firstOrNull()
        else -> videos.firstOrNull { (height(it) ?: 0) in 1..(Prefs.quality.toIntOrNull() ?: 1080) }
    }
    val choice = picked ?: preferred ?: videos.firstOrNull() ?: found?.items?.firstOrNull()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Pulse.Surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            // the choices scroll; the Download button below stays in view
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                Thumb(found?.thumbnail, null, kindOf("video.mp4"), Modifier.fillMaxSize(), corner = 18.dp, big = true)
                if (found != null && found.duration > 0) {
                    Text(
                        duration(found.duration), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White, // on a dark strip in both themes
                        modifier = Modifier.align(Alignment.BottomEnd).padding(10.dp).clip(RoundedCornerShape(6.dp))
                            .background(Color(0xCC05080B)).padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
            Column {
                Text(found?.title ?: "Video", fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Text(host + (found?.duration?.takeIf { it > 0 }?.let { " · ${duration(it)}" } ?: ""), fontSize = 13.sp, color = Pulse.Muted)
            }
            val failed = error
            when {
                failed != null -> {
                    Text(failed, color = Pulse.Error, fontSize = 15.sp)
                    Row {
                        TextButton(onClick = onDismiss) { Text("Close") }
                        // nothing FastDL can take from this page: let the browser show it (the video may need a sign-in)
                        TextButton(onClick = {
                            val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
                            view.selector = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER) // a browser, not FastDL again
                            runCatching { context.startActivity(view) }
                            onDismiss()
                        }) { Text("Open in browser", color = Pulse.Accent) }
                    }
                }
                found == null -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp, color = Pulse.Accent)
                        Spacer(Modifier.width(14.dp))
                        Text("Finding qualities... (the first time takes longer)", fontSize = 14.sp, color = Pulse.Soft)
                    }
                    // no need to wait for the list: the download takes the lookup already running (Settings → video quality)
                    Button(
                        onClick = {
                            Downloads.addVideo(url, "", Prefs.videoFormat())
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
                    ) { Text("Download now (${Prefs.videoFormat().label})", fontWeight = FontWeight.SemiBold) }
                }
                choice != null -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (ready) {
                            Icon(CheckIcon, null, tint = Pulse.Good, modifier = Modifier.size(16.dp))
                        } else {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Pulse.Muted)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (ready) "Links ready: starts the moment you pick" else "Getting the links... you can pick already",
                            fontSize = 13.sp, color = if (ready) Pulse.Good else Pulse.Muted,
                        )
                    }
                    for (line in videos.chunked(3)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (q in line) QualityTile(q, q == choice, Modifier.weight(1f)) { picked = q }
                            repeat(3 - line.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    for (q in audios) AudioTile(q, q == choice) { picked = q }
                    InfoBox(choice)
                }
            }
        }
        if (found != null && choice != null) {
            val scope = rememberCoroutineScope()
            val remote by Remote.state.collectAsState()
            val targetPc = remember(remote.devices) {
                remote.devices.firstOrNull { !it.isSelf && it.online } ?: remote.devices.firstOrNull { !it.isSelf }
            }
            Button(
                onClick = { Downloads.addVideo(url, found.title, choice, found.infoJson, found.thumbnail); onDismiss() },
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = if (targetPc != null) 8.dp else 20.dp).fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
            ) {
                Icon(DownloadIcon, null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                val what = if (choice in audios) "audio" else tileLabel(choice)
                Text("Download $what" + (choice.size?.let { " · ${human(it)}" } ?: ""), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
            if (targetPc != null) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { Remote.sendCommand(context.applicationContext, targetPc.deviceKey, "add", url = url) }
                            res.onSuccess { Toast.makeText(context, it, Toast.LENGTH_SHORT).show(); onDismiss() }
                                .onFailure { Toast.makeText(context, it.message ?: "Failed to send", Toast.LENGTH_LONG).show() }
                        }
                    },
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 20.dp).fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(SendIcon, null, tint = Pulse.Accent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Send to ${targetPc.name}", color = Pulse.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun QualityTile(q: Quality, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.height(64.dp).clip(RoundedCornerShape(16.dp))
            .background(if (selected) Pulse.Selected else Pulse.Surface2)
            .border(2.dp, if (selected) Pulse.Accent else Color.Transparent, RoundedCornerShape(16.dp))
            .clickable(onClickLabel = "Choose ${tileLabel(q)}", onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Text(tileLabel(q), fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = if (selected) Pulse.Accent else Pulse.Text)
        Text(sizeText(q), fontSize = 12.sp, color = Pulse.Muted)
    }
}

@Composable
private fun AudioTile(q: Quality, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(16.dp))
            .background(if (selected) Pulse.PinkSoft else Pulse.Surface2)
            .border(2.dp, if (selected) Pulse.Pink else Color.Transparent, RoundedCornerShape(16.dp))
            .clickable(onClickLabel = "Choose audio only", onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(MusicIcon, null, tint = Pulse.Pink, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Text("Audio only", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, modifier = Modifier.weight(1f))
        Text(
            listOfNotNull(q.ext.uppercase(), q.label.substringAfter(", ", "").ifEmpty { null }, q.size?.let { sizeText(q) }).joinToString(" · "),
            fontSize = 13.sp, color = Pulse.Muted,
        )
    }
}

@Composable
private fun InfoBox(choice: Quality) {
    val speed = Downloads.typicalSpeed
    val size = choice.size
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Pulse.Bg).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(BoltIcon, null, tint = Pulse.Accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                (if (speed > 0 && size != null) "About ${eta(size / speed)} at your speed · " else "") + "8 connections",
                fontSize = 13.sp, color = Pulse.Soft,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(FolderIcon, null, tint = Pulse.Muted, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text("Saves to Downloads/FastDL", fontSize = 13.sp, color = Pulse.Soft)
        }
    }
}
