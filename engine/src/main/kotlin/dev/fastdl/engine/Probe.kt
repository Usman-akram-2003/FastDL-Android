package dev.fastdl.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder

/** A server's answer that isn't the file: 404, 403, 500 ... */
class HttpException(val code: Int) : IOException("HTTP $code")

/** The link opens a web page (HTML), not a file: saving it would give the user a useless "watch" file. */
class WebPageException : IOException("This link opens a web page, not a file")

/** What a 1-byte range request tells about a file. [validator] says which version it is (strong ETag, else Last-Modified). */
data class ProbeResult(val finalUrl: String, val name: String, val size: Long?, val ranged: Boolean, val validator: String)

/**
 * FastDL's name to servers, the same as FastDL for Windows. OkHttp's own ("okhttp/4.x") is refused by some servers:
 * Hetzner's hang up at once ("unexpected end of stream"), so such downloads never started.
 */
const val USER_AGENT = "Mozilla/5.0 FastDL"

internal fun request(url: String, headers: Map<String, String>, range: String? = null): Request =
    Request.Builder().url(url).apply {
        header("User-Agent", USER_AGENT) // a video's own headers (from yt-dlp) replace it below
        headers.forEach { (k, v) -> header(k, v) }
        if (range != null) header("Range", range) else header("Accept-Encoding", "identity") // no silent gunzip: sizes must match
    }.build()

fun probe(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): ProbeResult {
    client.newCall(request(url, headers, "bytes=0-0")).execute().use { r ->
        val finalUrl = r.request.url.toString()
        val name = fileName(r, finalUrl)
        val validator = validatorOf(r)
        if (r.code == 416) return ProbeResult(finalUrl, name, 0, false, validator) // byte 0 doesn't exist: an empty file
        if (!r.isSuccessful) throw HttpException(r.code)
        val type = r.header("Content-Type").orEmpty().lowercase()
        if (type.startsWith("text/html") || type.startsWith("application/xhtml")) throw WebPageException()
        if (r.code == 206) {
            val total = r.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
            if (total != null) return ProbeResult(finalUrl, name, total, true, validator)
        }
        val length = if (r.code == 200) r.header("Content-Length")?.toLongOrNull() else null
        return ProbeResult(finalUrl, name, length, false, validator)
    }
}

internal fun validatorOf(r: Response): String {
    val etag = r.header("ETag")?.trim().orEmpty()
    return if (etag.isNotEmpty() && !etag.startsWith("W/")) etag else r.header("Last-Modified")?.trim().orEmpty()
}

internal fun fileName(r: Response, finalUrl: String): String {
    val fromHeader = dispositionName(r.header("Content-Disposition"))
    val fromPath = finalUrl.substringBefore('?').substringBefore('#').substringAfterLast('/')
        .let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
    return sanitize(fromHeader ?: fromPath)
}

/** filename*=UTF-8''name (RFC 5987) first, then filename="name". */
internal fun dispositionName(header: String?): String? {
    if (header.isNullOrBlank()) return null
    Regex("""filename\*\s*=\s*[^']*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(header)?.let {
        return runCatching { URLDecoder.decode(it.groupValues[1].trim(), "UTF-8") }.getOrNull()
    }
    return Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)?.trim()
}

/** A name that is safe on every filesystem Android uses (and on Windows, where the file may end up). */
internal fun sanitize(name: String): String {
    val cleaned = name.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").trim().trim('.', ' ').take(150)
    return cleaned.ifEmpty { "download" }
}
