package dev.fastdl.engine

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder

/** A server's answer that isn't the file: 404, 403, 500 ... */
class HttpException(val code: Int, /** The site's own words, when it gives them. */ said: String = "", /** Refused because
    of too many connections or requests: the link itself is fine. */ val tooMany: Boolean = code == 429) :
    IOException(if (tooMany && said.isNotEmpty()) "The site allows no more connections right now. Wait a while, then retry. It says: \"$said\"" else "HTTP $code")

/** [r] isn't the file. Usually "too many" is 429, but some sites (pixeldrain) answer 403 and only say so in their JSON. */
internal fun refusal(r: Response): HttpException {
    val body = runCatching { r.peekBody(4096).string() }.getOrDefault("").trim()
    val parts = if (!body.startsWith("{")) emptyMap() else
        Regex(""""(value|code|error|message)"\s*:\s*"((?:[^"\\]|\\.)*)"""").findAll(body).associate { it.groupValues[1] to it.groupValues[2] }
    val tooMany = r.code == 429 || r.code == 403 &&
        Regex("concurrent|simultaneous|too.many|maximum number|rate.?limit", RegexOption.IGNORE_CASE).containsMatchIn(parts.values.joinToString(" "))
    return HttpException(r.code, parts["message"].orEmpty().replace("\\\"", "\"").take(250), tooMany)
}

/** The link opens a web page (HTML), not a file: saving it would give the user a useless "watch" file. */
class WebPageException : IOException("This link opens a web page, not a file")

/** What a 1-byte range request tells about a file. [validator] says which version it is (strong ETag, else Last-Modified). */
data class ProbeResult(val finalUrl: String, val name: String, val size: Long?, val ranged: Boolean, val validator: String)

/**
 * FastDL's name to servers, the same as FastDL for Windows. OkHttp's own ("okhttp/4.x") is refused by some servers:
 * Hetzner's hang up at once ("unexpected end of stream"), so such downloads never started.
 */
const val USER_AGENT = "Mozilla/5.0 FastDL"

/** Which link a request's headers belong to; it stays on the request when OkHttp follows a redirect. */
private class Owner(val url: HttpUrl)

private fun site(url: HttpUrl) = url.topPrivateDomain() ?: url.host // a.co.uk and b.co.uk are two sites

/**
 * This client, but a link's cookies and sign-in go to that link's own site only, and never from https down to http.
 * OkHttp itself sends a Cookie header along to wherever a link redirects. Checked on every hop, so it covers redirects
 * and the later requests that go straight to the final address alike.
 */
fun OkHttpClient.keepingCookiesHome(): OkHttpClient = newBuilder().addNetworkInterceptor { chain ->
    val r = chain.request()
    val owner = r.tag(Owner::class.java)?.url
    val home = owner == null || (site(owner) == site(r.url) && (r.url.isHttps || !owner.isHttps))
    chain.proceed(if (home) r else r.newBuilder().removeHeader("Cookie").removeHeader("Authorization").build())
}.build()

/** [owner]: the link [headers] were given for, when [url] is where it led. */
internal fun request(url: String, headers: Map<String, String>, range: String? = null, owner: String = url): Request =
    Request.Builder().url(url).tag(Owner::class.java, Owner(owner.toHttpUrl())).apply {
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
        if (!r.isSuccessful) throw refusal(r)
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
