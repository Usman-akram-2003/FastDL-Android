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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        if (savedInstanceState == null) take(intent) // not again after a rotation
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent {
            FastDLTheme {
                Screen(onAdd = ::route, onCheckUpdates = ::checkUpdates)
                videoLink?.let { QualitySheet(it, onDismiss = { videoLink = null }) }
                updateUi?.let { UpdateDialog(it, Updates.current(this), onLater = { updateUi = null }, onUpdate = ::installUpdate) }
            }
        }
    }

    /** What the update dialog shows; null = no dialog. */
    private var updateUi by mutableStateOf<UpdateUi?>(null)

    override fun onStart() {
        super.onStart()
        Ytdl.updateIfDue(applicationContext) // the daily yt-dlp update, also when the app has been running for days
        // Every time FastDL comes to the front, a newer version that is waiting is offered ("Later" hides it until then).
        if (updateUi == null) Thread {
            val release = Updates.available(applicationContext)
            if (release != null) runOnUiThread { if (updateUi == null) updateUi = UpdateUi(release) }
        }.start()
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
                    { UpdateUi(null, message = "Couldn't check for updates: ${it.message ?: "no connection"}") },
                )
            }
        }.start()
    }

    private fun installUpdate(release: Updates.Release) {
        updateUi = UpdateUi(release, progress = 0f)
        Thread {
            val problem = Updates.install(applicationContext, release) { p -> runOnUiThread { updateUi = updateUi?.copy(progress = p) } }
            runOnUiThread { updateUi = if (problem == null) null else UpdateUi(release, message = problem) }
        }.start()
    }

    /** Video pages get the quality menu; anything else is downloaded as a file. False = not a web link. */
    private fun route(url: String): Boolean {
        val link = url.trim()
        if (!Regex("""(?i)^https?://\S+$""").matches(link)) return false
        if (isVideoSite(link)) videoLink = link else Downloads.add(link)
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    /** A link shared to FastDL, or opened with it. */
    private fun take(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        val link = Regex("""https?://\S+""").find(text)?.value
        if (link == null || !route(link)) {
            Toast.makeText(this, "No web link found in what was shared", Toast.LENGTH_LONG).show()
        }
    }
}

// ---- look ----

private val BrandLight = lightColorScheme(primary = Color(0xFF1F5FD6), secondary = Color(0xFF1F5FD6))
private val BrandDark = darkColorScheme(primary = Color(0xFF4D8BF5), secondary = Color(0xFF4D8BF5))

/** The phone's own colours (Material You) on Android 12+, FastDL's blue before that. */
@Composable
internal fun FastDLTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
        dark -> BrandDark
        else -> BrandLight
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/** File-type colours, the same as FastDL for Windows. */
private data class Kind(val label: String, val color: Color)

private fun kindOf(name: String): Kind {
    val ext = name.substringAfterLast('.', "").lowercase()
    val short = ext.uppercase().take(4).ifEmpty { "FILE" }
    return when (ext) {
        "mp4", "mkv", "webm", "avi", "mov", "flv", "m4v", "wmv", "3gp", "ts" -> Kind(short, Color(0xFF1F5FD6))
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma" -> Kind(short, Color(0xFFB0306E))
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "odt", "ods", "rtf", "epub" -> Kind(short, Color(0xFFC62828))
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz" -> Kind(short, Color(0xFFA86400))
        "exe", "msi", "apk", "dmg", "iso", "deb", "rpm", "appx", "msix" -> Kind(short, Color(0xFF0F7B8A))
        else -> Kind(short, Color(0xFF5F6672))
    }
}

private val PauseIcon: ImageVector = ImageVector.Builder("Pause", 24.dp, 24.dp, 24f, 24f).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(6f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(6f, 19f); close()
        moveTo(14f, 5f); lineTo(18f, 5f); lineTo(18f, 19f); lineTo(14f, 19f); close()
    }
}.build()

/** Below this many bytes a second the connection is standing still: a time-left figure would be nonsense ("1213h"). */
private const val STALLED = 1024L

private fun eta(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
}

/** What went wrong, in words. */
private fun friendly(error: String?): String {
    val e = error.orEmpty()
    return when {
        "404" in e -> "Not found on the server: the link is broken or the file was removed."
        "403" in e || "401" in e -> "The server refused it. The link may have expired: get a fresh one."
        "410" in e -> "The file was removed from the server."
        "429" in e -> "The site says too many requests. Wait a while, then retry."
        "UnknownHost" in e || "Unable to resolve" in e -> "Can't reach the server. Check your internet connection."
        "timeout" in e.lowercase() -> "The server stopped answering. Retry when the connection is better."
        e.isBlank() -> "Something went wrong."
        else -> e
    }
}

// ---- screen ----

private enum class Filter(val label: String) { ALL("All"), ACTIVE("Downloading"), DONE("Finished") }

private fun isActive(r: DownloadRow) = r.status == Status.DOWNLOADING || r.status == Status.QUEUED || r.status == Status.PAUSED

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Screen(onAdd: (String) -> Boolean, onCheckUpdates: () -> Unit) {
    val rows by Downloads.rows.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(Filter.ALL) }
    var menu by remember { mutableStateOf(false) }
    val downloading = rows.filter { it.status == Status.DOWNLOADING }
    val speed = downloading.sumOf { it.speed }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    Image(
                        painterResource(R.drawable.logo), contentDescription = null,
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp).size(36.dp).clip(RoundedCornerShape(9.dp)),
                    )
                },
                title = {
                    Column {
                        Text("FastDL", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (downloading.isEmpty()) "Ready" else "${downloading.size} downloading  ·  ${human(speed)}/s",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Clear finished") },
                            enabled = rows.any { it.status == Status.DONE },
                            onClick = { Downloads.clearFinished(); menu = false },
                        )
                        DropdownMenuItem(
                            text = { Text("Check for updates") },
                            onClick = { menu = false; onCheckUpdates() },
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("Add link") },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (rows.isEmpty()) {
                EmptyState(onAdd = { adding = true })
            } else {
                if (downloading.isNotEmpty()) Summary(downloading, speed)
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (f in Filter.entries) {
                        val n = when (f) {
                            Filter.ALL -> rows.size
                            Filter.ACTIVE -> rows.count(::isActive)
                            Filter.DONE -> rows.count { it.status == Status.DONE || it.status == Status.ERROR }
                        }
                        FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text("${f.label}  $n") })
                    }
                }
                val shown = when (filter) {
                    Filter.ALL -> rows
                    Filter.ACTIVE -> rows.filter(::isActive)
                    Filter.DONE -> rows.filter { it.status == Status.DONE || it.status == Status.ERROR }
                }
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp), // room for the button
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(shown, key = { it.id }) { DownloadCard(it) }
                }
            }
        }
    }
    if (adding) AddDialog(onDismiss = { adding = false }, onAdd = onAdd)
}

@Composable
private fun Summary(active: List<DownloadRow>, speed: Long) {
    val total = active.sumOf { it.size ?: 0L }
    val done = active.sumOf { it.done }
    Card(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(human(speed) + "/s", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer)
                Spacer(Modifier.weight(1f))
                if (total > 0) {
                    Text(if (speed < STALLED) "Waiting for the server..." else "${eta((total - done) / speed)} left",
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            Spacer(Modifier.height(10.dp))
            if (total > 0) {
                LinearProgressIndicator(
                    progress = { (done.toFloat() / total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp), strokeCap = StrokeCap.Round,
                )
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth().height(6.dp), strokeCap = StrokeCap.Round)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "${active.size} file${if (active.size == 1) "" else "s"}  ·  ${human(done)}" + if (total > 0) " of ${human(total)}" else "",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun EmptyState(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Image(painterResource(R.drawable.logo), contentDescription = null, modifier = Modifier.size(96.dp).clip(RoundedCornerShape(24.dp)))
        Spacer(Modifier.height(20.dp))
        Text("Nothing downloading yet", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(
            "In your browser or any app, tap Share and pick FastDL. Or paste a link here.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        FilledTonalButton(onClick = onAdd) {
            Icon(Icons.Default.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Paste a link")
        }
    }
}

@Composable
private fun TypeBadge(name: String) {
    val kind = kindOf(name)
    Box(
        Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).background(kind.color),
        contentAlignment = Alignment.Center,
    ) {
        Text(kind.label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun DownloadCard(row: DownloadRow) {
    val context = LocalContext.current
    val size = row.size
    val fraction = if (size != null && size > 0) (row.done.toFloat() / size).coerceIn(0f, 1f) else null
    val percent = fraction?.let { "${(it * 100).toInt()}%" }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TypeBadge(row.name)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    val (line, isError) = when (row.status) {
                        Status.QUEUED -> "Waiting for a free slot" to false
                        Status.DOWNLOADING -> buildList {
                            percent?.let(::add)
                            add(if (size != null) "${human(row.done)} of ${human(size)}" else human(row.done))
                            if (row.speed < STALLED) {
                                add("Waiting for the server...")
                            } else {
                                add("${human(row.speed)}/s")
                                if (size != null) add("${eta((size - row.done) / row.speed)} left")
                            }
                        }.joinToString("  ·  ") to false
                        Status.PAUSED -> ("Paused" + (percent?.let { "  ·  $it" } ?: "") +
                            (size?.let { "  of ${human(it)}" } ?: "")) to false
                        Status.DONE -> (row.savedTo?.let { "${human(size ?: row.done)}  ·  ${it.substringBeforeLast('/')}" }
                            ?: "Saving to Downloads...") to false
                        Status.ERROR -> friendly(row.error) to true
                    }
                    Text(line, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Actions(row, context)
            }
            if (row.status == Status.DOWNLOADING || row.status == Status.PAUSED) {
                Spacer(Modifier.height(10.dp))
                val color = if (row.status == Status.PAUSED) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary
                Box(Modifier.padding(end = 8.dp)) {
                    if (fraction != null) {
                        LinearProgressIndicator(progress = { fraction }, color = color, strokeCap = StrokeCap.Round,
                            modifier = Modifier.fillMaxWidth().height(5.dp))
                    } else {
                        LinearProgressIndicator(color = color, strokeCap = StrokeCap.Round, modifier = Modifier.fillMaxWidth().height(5.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Actions(row: DownloadRow, context: Context) {
    Row {
        when (row.status) {
            Status.DOWNLOADING -> IconButton(onClick = { Downloads.pause(row.id) }) { Icon(PauseIcon, contentDescription = "Pause") }
            Status.PAUSED -> IconButton(onClick = { Downloads.resume(row.id) }) { Icon(Icons.Default.PlayArrow, contentDescription = "Resume") }
            Status.ERROR -> IconButton(onClick = { Downloads.resume(row.id) }) { Icon(Icons.Default.Refresh, contentDescription = "Retry") }
            Status.DONE -> if (row.uri != null) {
                IconButton(onClick = { open(context, row) }) { Icon(Icons.Default.PlayArrow, contentDescription = "Open") }
                IconButton(onClick = { share(context, row) }) { Icon(Icons.Default.Share, contentDescription = "Share") }
            }
            Status.QUEUED -> {}
        }
        IconButton(onClick = { Downloads.remove(row.id) }) {
            Icon(Icons.Default.Close, contentDescription = if (row.status == Status.DONE) "Remove from list" else "Cancel")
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

@Composable
private fun AddDialog(onDismiss: () -> Unit, onAdd: (String) -> Boolean) {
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

// ---- quality menu for video pages ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QualitySheet(url: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var menu by remember(url) { mutableStateOf<VideoMenu?>(null) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    LaunchedEffect(url) {
        withContext(Dispatchers.IO) {
            try {
                menu = Ytdl.qualities(context.applicationContext, url)
            } catch (e: Exception) {
                android.util.Log.w("FastDL", "quality lookup failed: ${e.message}")
                error = friendlyVideoError(e.message)
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(menu?.title ?: "Video", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(runCatching { java.net.URI(url).host.removePrefix("www.") }.getOrDefault(url),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            val failed = error
            val found = menu
            when {
                failed != null -> {
                    Text(failed, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                found == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    Spacer(Modifier.width(14.dp))
                    Text("Finding qualities... (the first time takes longer)", style = MaterialTheme.typography.bodyMedium)
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Choose a quality", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    for (q in found.items) {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .clickable { Downloads.addVideo(url, found.title, q, found.infoJson); onDismiss() }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TypeBadge("x.${q.ext}")
                            Spacer(Modifier.width(14.dp))
                            Text(q.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            Text(q.size?.let { (if (q.approx) "≈ " else "") + human(it) } ?: "",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

// ---- updates ----

/** The update dialog's state: a release to offer (or null), a check running, the download's progress, a message. */
data class UpdateUi(
    val release: Updates.Release?,
    val checking: Boolean = false,
    val progress: Float? = null,
    val message: String? = null,
)

@Composable
private fun UpdateDialog(ui: UpdateUi, current: String, onLater: () -> Unit, onUpdate: (Updates.Release) -> Unit) {
    val release = ui.release
    val busy = ui.checking || ui.progress != null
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
                    Text("FastDL ${release.version} is ready to install. You have $current.")
                    if (release.notes.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(release.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                }
                ui.progress?.let { p ->
                    Spacer(Modifier.height(14.dp))
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth(), strokeCap = StrokeCap.Round)
                    Spacer(Modifier.height(6.dp))
                    Text("Downloading the update... ${(p * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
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
                release != null -> TextButton(onClick = { onUpdate(release) }) { Text("Update now") }
                else -> TextButton(onClick = onLater) { Text("OK") }
            }
        },
        dismissButton = { if (release != null && !busy) TextButton(onClick = onLater) { Text("Later") } },
    )
}
