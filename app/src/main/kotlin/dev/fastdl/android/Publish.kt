package dev.fastdl.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException

/**
 * Downloads are written into the app's own folder (no permission needed, resume-friendly), then copied into the
 * phone's Downloads/FastDL folder where every app and the file manager see them. Returns where it went.
 * ponytail: the finished file is copied once (needs its size free twice for a moment); writing straight into
 * MediaStore is the upgrade if big files run out of space.
 */
/** Where a finished file went: [label] for people, [uri] for opening and sharing it. */
data class Saved(val label: String, val uri: Uri?, val mime: String)

/** [subfolder]: inside Downloads/FastDL (a torrent's own folders), e.g. "Some album/CD1". */
fun publishToDownloads(context: Context, file: File, subfolder: String? = null): Saved {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
        put(MediaStore.Downloads.MIME_TYPE, mimeOf(file.name))
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FastDL" + (subfolder?.let { "/$it" } ?: ""))
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads is not available")
    try {
        resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
            ?: throw IOException("Downloads is not writable")
        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
    file.delete()
    return Saved("Downloads/FastDL/" + (subfolder?.let { "$it/" } ?: "") + file.name, uri, mimeOf(file.name))
}

fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

fun human(n: Long): String {
    var v = n.toDouble()
    for (unit in listOf("B", "KB", "MB", "GB")) {
        if (v < 1024) return if (unit == "B") "${v.toLong()} B" else "%.1f %s".format(v, unit)
        v /= 1024
    }
    return "%.1f TB".format(v)
}
