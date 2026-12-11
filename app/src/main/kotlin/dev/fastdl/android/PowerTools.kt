package dev.fastdl.android

import android.content.Context
import android.net.Uri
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URI
import java.util.zip.ZipInputStream

// ---- 1. Playlist & Channel Batch Downloader ----

private val MEDIA_EXTS = setOf(
    "mp4", "mkv", "webm", "mov", "avi", "m4v", "flv", "ts", "wmv", "3gp",
    "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus",
)

internal fun isMediaName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in MEDIA_EXTS

internal fun isZipName(name: String): Boolean =
    name.lowercase().endsWith(".zip")

internal fun isPlaylistUrl(url: String): Boolean {
    val u = url.trim()
    val uri = runCatching { URI(u) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return false
    val path = uri.path?.lowercase().orEmpty()
    val query = uri.rawQuery.orEmpty()
    if (host in listOf("youtube.com", "youtu.be", "music.youtube.com")) {
        if (Regex("""(?:^|&)list=[^&]+""").containsMatchIn(query)) return true
        if (path.startsWith("/playlist") || path.startsWith("/@") || path.startsWith("/channel/")) return true
    }
    if (host == "soundcloud.com" && "/sets/" in path) return true
    return false
}

data class PlaylistEntry(val index: Int, val title: String, val url: String, val duration: Long?)
data class PlaylistMenu(val title: String, val uploader: String, val entries: List<PlaylistEntry>)

object YtdlPlaylist {
    fun inspect(context: Context, url: String): PlaylistMenu {
        Ytdl.init(context.applicationContext)
        val req = YoutubeDLRequest(url)
            .addOption("--flat-playlist")
            .addOption("--dump-single-json")
            .addOption("--playlist-end", 100)
            .addOption("--ignore-errors")
            .addOption("--socket-timeout", 15)
        Ytdl.cachePath?.let { req.addOption("--cache-dir", it) }
        Ytdl.pluginPath?.let { req.addOption("--plugin-dirs", it) }
        Ytdl.signInFile(context).takeIf { it.isFile && it.length() > 0 }?.let { req.addOption("--cookies", it.absolutePath) }

        val res = YoutubeDL.getInstance().execute(req)
        val jsonLine = res.out.lineSequence().lastOrNull { it.trimStart().startsWith("{") }
            ?: throw IllegalStateException("Couldn't read this playlist.")
        val root = JSONObject(jsonLine)
        val arr = root.optJSONArray("entries")
        val entries = mutableListOf<PlaylistEntry>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                var eUrl = e.optString("webpage_url").ifBlank { e.optString("url") }.trim()
                if (eUrl.isEmpty()) continue
                if (!eUrl.startsWith("http://", true) && !eUrl.startsWith("https://", true)) {
                    if (Ytdl.isYouTube(url)) eUrl = "https://www.youtube.com/watch?v=$eUrl" else continue
                }
                val title = e.optString("title").trim().ifBlank { "Video ${entries.size + 1}" }
                if (title == "[Private video]" || title == "[Deleted video]") continue
                val dur = e.optDouble("duration", -1.0).takeIf { !it.isNaN() && it > 0 }?.toLong()
                entries.add(PlaylistEntry(entries.size + 1, title, eUrl, dur))
            }
        }
        if (entries.isEmpty()) throw IllegalStateException("No downloadable videos found in this playlist.")
        val plTitle = root.optString("title").ifBlank { root.optString("uploader").ifBlank { "Playlist" } }
        val uploader = root.optString("uploader").ifBlank { root.optString("channel") }
        return PlaylistMenu(plTitle, uploader, entries)
    }
}

private fun formatDur(seconds: Long?): String {
    if (seconds == null || seconds <= 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistSheet(url: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var menu by remember(url) { mutableStateOf<PlaylistMenu?>(null) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    var preset by remember { mutableStateOf("1080") }
    var numbered by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<Set<Int>>(emptySet()) }
    val cobalt = Color(if (Pulse.light) 0xFF1C64D8 else 0xFF2F81F7)

    LaunchedEffect(url) {
        withContext(Dispatchers.IO) {
            runCatching { YtdlPlaylist.inspect(context.applicationContext, url) }
                .onSuccess {
                    menu = it
                    selected = it.entries.map { e -> e.index }.toSet()
                }
                .onFailure { error = it.message ?: "Couldn't load playlist." }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Pulse.Surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    menu?.let { "Playlist (${it.entries.size} videos)" } ?: "Loading playlist…",
                    fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Pulse.Text,
                )
                Text(
                    "Batch", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Pulse.Accent,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Pulse.Selected).padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }

            when {
                error != null -> {
                    Text(error!!, color = Pulse.Error, fontSize = 14.sp)
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                menu == null -> {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 16.dp)) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp, color = Pulse.Accent)
                        Spacer(Modifier.width(14.dp))
                        Text("Reading playlist videos…", fontSize = 14.sp, color = Pulse.Soft)
                    }
                }
                else -> {
                    val pl = menu!!
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pulse.Surface2).border(1.dp, Pulse.Line, RoundedCornerShape(14.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(pl.title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Pulse.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("QUALITY FOR ALL SELECTED", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((k, lbl) in listOf("best" to "Best", "1080" to "1080p", "720" to "720p", "480" to "480p", "audio" to "Audio M4A")) {
                                val on = preset == k
                                Box(
                                    Modifier.clip(RoundedCornerShape(10.dp))
                                        .background(if (on) Pulse.Selected else Pulse.Surface)
                                        .border(1.dp, if (on) Pulse.Accent else Pulse.Line, RoundedCornerShape(10.dp))
                                        .clickable { preset = k }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                ) {
                                    Text(lbl, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (on) Pulse.Accent else Pulse.Soft)
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Number files (01 - Title)", fontSize = 13.sp, color = Pulse.Soft)
                            Switch(
                                checked = numbered, onCheckedChange = { numbered = it },
                                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = cobalt),
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${selected.size} of ${pl.entries.size} selected", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(onClick = { selected = pl.entries.map { it.index }.toSet() }) { Text("All", color = Pulse.Accent) }
                            TextButton(onClick = { selected = emptySet() }) { Text("None", color = Pulse.Muted) }
                        }
                    }

                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (e in pl.entries) {
                            val checked = e.index in selected
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .background(if (checked) Pulse.Selected else Pulse.Surface2)
                                    .border(1.dp, if (checked) Pulse.Accent else Pulse.Line, RoundedCornerShape(12.dp))
                                    .clickable { selected = if (checked) selected - e.index else selected + e.index }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = { c -> selected = if (c) selected + e.index else selected - e.index })
                                Column(Modifier.weight(1f)) {
                                    Text("%02d · %s".format(e.index, e.title), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val dur = formatDur(e.duration)
                                    if (dur.isNotEmpty()) Text(dur, fontSize = 11.5.sp, color = Pulse.Muted)
                                }
                            }
                        }
                    }

                    Button(
                        onClick = {
                            val q = when (preset) {
                                "audio" -> Quality("Audio only", "ba/b", "m4a", null, false)
                                "best" -> Quality("Best quality", "bv*+ba/b", "mp4", null, false)
                                else -> Quality("${preset}p", "bv*[height<=$preset]+ba/b[height<=$preset]/b", "mp4", null, false)
                            }
                            val chosen = pl.entries.filter { it.index in selected }
                            for (item in chosen) {
                                val title = if (numbered) "%02d - %s".format(item.index, item.title) else item.title
                                Downloads.addVideo(item.url, title, q)
                            }
                            Toast.makeText(context, "Queued ${chosen.size} videos from playlist", Toast.LENGTH_SHORT).show()
                            onDismiss()
                        },
                        enabled = selected.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = cobalt, contentColor = Color.White),
                    ) {
                        Text("Download ${selected.size} videos", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

// ---- 2. Built-in Media Converter & Trimmer (bundled ffmpeg) ----

object MediaConverter {
    private val TIME_RE = Regex("""^(?:(\d+):)?(?:(\d{1,2}):)?(\d{1,2}(?:\.\d+)?)$""")

    private fun parseTime(raw: String): Double? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val m = TIME_RE.matchEntire(s) ?: throw IllegalArgumentException("Invalid time '$s' (use mm:ss, e.g. 01:30)")
        val (g1, g2, g3) = m.destructured
        return when {
            g1.isNotEmpty() && g2.isNotEmpty() -> g1.toInt() * 3600.0 + g2.toInt() * 60.0 + g3.toDouble()
            g1.isNotEmpty() -> g1.toInt() * 60.0 + g3.toDouble()
            else -> g3.toDouble()
        }
    }

    fun convert(context: Context, uri: Uri, origName: String, preset: String, startRaw: String, endRaw: String): Saved {
        val startS = parseTime(startRaw)
        val endS = parseTime(endRaw)
        if (startS != null && endS != null && endS <= startS) {
            throw IllegalArgumentException("End time must be after Start time.")
        }
        FFmpeg.getInstance().init(context.applicationContext)
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val binary = listOf(
            File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so"),
            File(packages, "ffmpeg/usr/bin/ffmpeg"),
        ).firstOrNull { it.isFile } ?: throw IllegalStateException("ffmpeg binary not found in app.")

        val work = File(context.cacheDir, "conv-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val origExt = origName.substringAfterLast('.', "mp4").lowercase()
            val stem = origName.substringBeforeLast('.').ifBlank { "media" }
            val inFile = File(work, "input.$origExt")
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(inFile).use { out -> inp.copyTo(out) }
            } ?: throw IllegalStateException("Could not open source file.")

            val outExt = if (preset == "trim") origExt else preset
            val suffix = when {
                startS != null || endS != null -> " (trimmed)"
                preset == "trim" -> " (clip)"
                outExt == origExt -> " (converted)"
                else -> ""
            }
            val outFile = File(work, "$stem$suffix.$outExt")

            val cmd = mutableListOf(binary.absolutePath, "-y", "-hide_banner", "-loglevel", "error")
            if (startS != null) cmd += listOf("-ss", "%.3f".format(java.util.Locale.US, startS))
            cmd += listOf("-i", inFile.absolutePath)
            if (endS != null) cmd += listOf("-t", "%.3f".format(java.util.Locale.US, endS - (startS ?: 0.0)))
            when (preset) {
                "mp3" -> cmd += listOf("-vn", "-c:a", "libmp3lame", "-b:a", "320k")
                "m4a" -> cmd += listOf("-vn", "-c:a", "aac", "-b:a", "256k")
                "mp4" -> cmd += listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart")
                "trim" -> cmd += listOf("-c", "copy", "-avoid_negative_ts", "make_zero")
            }
            cmd += outFile.absolutePath

            val pb = ProcessBuilder(cmd).directory(work).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = listOf("ffmpeg", "python", "aria2c").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
            val p = pb.start()
            val log = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            if (code != 0 || !outFile.isFile || outFile.length() == 0L) {
                throw IllegalStateException("ffmpeg failed: ${log.trim().takeLast(180).ifBlank { "exit $code" }}")
            }
            return publishToDownloads(context.applicationContext, outFile)
        } finally {
            work.deleteRecursively()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConvertTrimSheet(row: DownloadRow, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf("mp3") }
    var start by remember { mutableStateOf("") }
    var end by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val cobalt = Color(if (Pulse.light) 0xFF1C64D8 else 0xFF2F81F7)

    val stem = row.name.substringBeforeLast('.').ifBlank { row.name }
    val origExt = row.name.substringAfterLast('.', "mp4").lowercase()
    val outExt = if (preset == "trim") origExt else preset
    val outName = "$stem${if (start.isNotBlank() || end.isNotBlank()) " (trimmed)" else if (preset == "trim") " (clip)" else ""}.$outExt"

    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, containerColor = Pulse.Surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Convert / Trim", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Pulse.Text)
                Text(
                    "ffmpeg", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Pulse.Accent,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Pulse.Selected).padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pulse.Surface2).padding(12.dp)) {
                Text(row.name, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Pulse.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${human(row.size ?: row.done)} · Downloads/FastDL", fontSize = 12.sp, color = Pulse.Muted)
            }

            Text("OUTPUT FORMAT", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((k, lbl) in listOf("mp3" to "Extract MP3", "m4a" to "Audio M4A", "mp4" to "Convert MP4", "trim" to "Trim Only")) {
                    val on = preset == k
                    Box(
                        Modifier.clip(RoundedCornerShape(10.dp))
                            .background(if (on) Pulse.Selected else Pulse.Surface2)
                            .border(1.dp, if (on) Pulse.Accent else Pulse.Line, RoundedCornerShape(10.dp))
                            .clickable(enabled = !busy) { preset = k }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(lbl, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (on) Pulse.Accent else Pulse.Soft)
                    }
                }
            }

            Text("TRIM CLIP (OPTIONAL, mm:ss)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Pulse.Muted)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = start, onValueChange = { start = it; error = null }, singleLine = true, enabled = !busy,
                    label = { Text("Start") }, placeholder = { Text("00:00", color = Pulse.Muted) },
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Pulse.Accent, unfocusedBorderColor = Pulse.Line, focusedTextColor = Pulse.Text, unfocusedTextColor = Pulse.Text),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = end, onValueChange = { end = it; error = null }, singleLine = true, enabled = !busy,
                    label = { Text("End") }, placeholder = { Text("Full", color = Pulse.Muted) },
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Pulse.Accent, unfocusedBorderColor = Pulse.Line, focusedTextColor = Pulse.Text, unfocusedTextColor = Pulse.Text),
                    modifier = Modifier.weight(1f),
                )
            }

            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Pulse.Surface2).padding(12.dp)) {
                Text("Saves as: $outName", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Original file stays untouched in Downloads/FastDL", fontSize = 11.5.sp, color = Pulse.Good)
            }

            error?.let { Text(it, color = Pulse.Error, fontSize = 13.sp) }

            Button(
                onClick = {
                    val uri = row.uri
                    if (uri == null) { error = "File isn't accessible."; return@Button }
                    busy = true; error = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching { MediaConverter.convert(context.applicationContext, uri, row.name, preset, start, end) }
                        }
                        busy = false
                        res.onSuccess { saved ->
                            Toast.makeText(context, "Saved ${saved.label}", Toast.LENGTH_LONG).show()
                            onDismiss()
                        }.onFailure { e ->
                            error = e.message ?: "Conversion failed."
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = cobalt, contentColor = Color.White),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                    Spacer(Modifier.width(10.dp))
                    Text("Converting…", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                } else {
                    Text("Convert & Save ${outExt.uppercase()}", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

// ---- 3. Zip-Slip Safe Auto-Extract Archives (.zip) ----

object ArchiveExtractor {
    private fun sanitizeName(name: String): String =
        name.replace(Regex("""[<>:"/\\|?*\x00-\x1f]+"""), " ").trim().ifBlank { "Extracted" }.take(80)

    fun extractZipFile(context: Context, file: File): Int =
        FileInputStream(file).use { extractStream(context, it, file.name) }

    fun extractZipUri(context: Context, uri: Uri, name: String): Int =
        context.contentResolver.openInputStream(uri)?.use { extractStream(context, it, name) }
            ?: throw IllegalStateException("Could not open archive.")

    private fun extractStream(context: Context, input: InputStream, archiveName: String): Int {
        val folderName = sanitizeName(archiveName.substringBeforeLast('.'))
        val work = File(context.cacheDir, "unzip-${System.currentTimeMillis()}").apply { mkdirs() }
        val rootCanonical = work.canonicalFile
        var count = 0
        try {
            ZipInputStream(input).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val norm = entry.name.replace('\\', '/')
                    if (entry.isDirectory || norm.isBlank() || norm.startsWith("/") || norm.contains("..")) {
                        zis.closeEntry()
                        continue
                    }
                    val target = File(work, norm).canonicalFile
                    if (!target.path.startsWith(rootCanonical.path + File.separator)) {
                        throw SecurityException("Blocked unsafe path in archive: ${entry.name}")
                    }
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out -> zis.copyTo(out) }
                    val relDir = target.parentFile?.relativeTo(work)?.path?.replace('\\', '/')?.takeIf { it.isNotEmpty() && it != "." }
                    val sub = if (relDir != null) "$folderName/$relDir" else folderName
                    publishToDownloads(context.applicationContext, target, subfolder = sub)
                    count++
                    zis.closeEntry()
                }
            }
            return count
        } finally {
            work.deleteRecursively()
        }
    }
}
