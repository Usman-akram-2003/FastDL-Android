package dev.fastdl.android

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * FastDL's own browser: Android's Chrome takes no extensions, so this is the phone's version of the PC browser button.
 * It notices video and audio files as pages load them, and offers them, or the page's video through yt-dlp (its
 * quality menu), with a Download button. A site's own download links go straight to FastDL, with the browser's cookies.
 */
class BrowserActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Downloads.init(this)
        val start = intent.dataString ?: "https://www.google.com/"
        setContent { FastDLTheme { BrowserScreen(start, onClose = ::finish) } }
    }
}

/** Media the page loads: video and audio files, and streams (HLS, DASH) that yt-dlp can turn into a file. */
private val MEDIA = Regex("""\.(mp4|m4v|webm|mkv|mov|3gp|m4a|mp3|aac|ogg|opus|flac|wav|m3u8|mpd)$""", RegexOption.IGNORE_CASE)

private fun isStream(url: String) = Regex("""\.(m3u8|mpd)$""", RegexOption.IGNORE_CASE).containsMatchIn(url.substringBefore('?'))

/** What a download from this page needs to be let in: the browser's name, its cookies for the site, the page. */
private fun headersFor(url: String, userAgent: String, page: String): Map<String, String> = buildMap {
    put("User-Agent", userAgent)
    put("Referer", page)
    CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
}

/**
 * Runs in every page FastDL's browser shows (installed once per page, survives in-page navigation): every 0.7 s it finds
 * the video that takes up most of the screen and tells FastDL its page link (the reel's or post's own link, or the
 * page address on Instagram/YouTube/TikTok/Facebook reels, where the address follows the swipe) plus its file address
 * when it is a plain file. FastDL shows its Download button for exactly that video, so the button follows each swipe.
 */
private const val VIDEO_SPOTTER = """
(function () {
  if (window.__fastdl) return; window.__fastdl = true;
  var last = null;
  var LINKS = 'a[href*="/reel/"],a[href*="/reels/"],a[href*="/p/"],a[href*="/videos/"],a[href*="/watch"],a[href*="/shorts/"],a[href*="/video/"]';
  function linkFor(v) {
    var a = v.closest('a[href]');
    if (a && /\/(reel|reels|p|videos|watch|shorts|video)\b/.test(a.href)) return a.href;
    var box = v.closest('article') || v.closest('[role="article"]');
    var inBox = box && box.querySelector(LINKS);
    return inBox ? inBox.href : location.href;
  }
  function tick() {
    var best = null, bestArea = 0, vw = innerWidth, vh = innerHeight;
    var videos = document.querySelectorAll('video');
    for (var i = 0; i < videos.length; i++) {
      var r = videos[i].getBoundingClientRect();
      var w = Math.max(0, Math.min(r.right, vw) - Math.max(r.left, 0));
      var h = Math.max(0, Math.min(r.bottom, vh) - Math.max(r.top, 0));
      if (w * h > bestArea) { bestArea = w * h; best = videos[i]; }
    }
    var msg = '';
    if (best && bestArea > vw * vh * 0.12) {
      var src = best.currentSrc || best.src || '';
      msg = linkFor(best) + '\n' + (src.indexOf('http') === 0 ? src : '');
    }
    if (msg !== last) { last = msg; try { FastDL.current(msg); } catch (e) {} }
  }
  setInterval(tick, 700);
})();
"""

/** The sites whose sign-ins yt-dlp may use (so reels that need a login download, from the browser and from Share too). */
private val SIGN_IN_SITES = listOf("instagram.com", "facebook.com", "youtube.com", "google.com", "tiktok.com", "x.com", "twitter.com")

/**
 * The browser's sign-ins for those sites, in the cookie-file format yt-dlp reads ([Ytdl] passes it with --cookies).
 * Kept in FastDL's private storage; Settings → Sign out of all sites deletes it with the browser's cookies.
 */
internal fun exportSignIns(context: android.content.Context) {
    val cm = CookieManager.getInstance()
    cm.flush()
    val lines = mutableListOf("# Netscape HTTP Cookie File", "# Written by FastDL from its browser's sign-ins")
    val expires = System.currentTimeMillis() / 1000 + 30 * 24 * 3600
    for (site in SIGN_IN_SITES) {
        val cookies = cm.getCookie("https://www.$site/") ?: continue
        for (pair in cookies.split(';')) {
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "").trim()
            if (name.isNotEmpty()) lines += listOf(".$site", "TRUE", "/", "TRUE", "$expires", name, value).joinToString("\t")
        }
    }
    val file = Ytdl.signInFile(context)
    if (lines.size > 2) file.writeText(lines.joinToString("\n") + "\n") else file.delete()
}

/** What the address bar typed becomes: a link as it is, a bare site name with https://, anything else a web search. */
private fun toUrl(typed: String): String {
    val t = typed.trim()
    return when {
        Regex("""(?i)^https?://""").containsMatchIn(t) -> t
        !t.contains(' ') && Regex("""^[\w-]+(\.[\w-]+)+(/.*)?$""").matches(t) -> "https://$t"
        else -> "https://www.google.com/search?q=" + java.net.URLEncoder.encode(t, "UTF-8")
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserScreen(start: String, onClose: () -> Unit) {
    val context = LocalContext.current
    var address by remember { mutableStateOf(start) }
    var page by remember { mutableStateOf(start) }
    var progress by remember { mutableStateOf(0) }
    val found = remember { mutableStateListOf<String>() }
    var sheet by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf<String?>(null) }
    var web by remember { mutableStateOf<WebView?>(null) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    /** The video taking up the screen right now: its page link and (when a plain file) its file address. */
    var onScreen by remember { mutableStateOf<Pair<String, String?>?>(null) }
    // sign-ins made here are handed to yt-dlp (Share → FastDL benefits too) when the browser closes
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { runCatching { exportSignIns(context) } } }

    /** The Download button for the video on screen: the quality menu for a page link, else the plain file itself. */
    fun downloadOnScreen() {
        val (link, file) = onScreen ?: return
        val pageIsTheVideo = isVideoSite(link) || link != page || file == null
        if (pageIsTheVideo) {
            runCatching { exportSignIns(context) } // yt-dlp gets the sign-in for reels that need one
            quality = link
        } else if (Downloads.add(file!!, headersFor(file, web?.settings?.userAgentString.orEmpty(), page))) {
            Toast.makeText(context, "Downloading in FastDL", Toast.LENGTH_SHORT).show()
        }
    }

    BackHandler { if (web?.canGoBack() == true) web?.goBack() else onClose() }

    Column(Modifier.fillMaxSize().background(Pulse.Bg).systemBarsPadding()) { // clear of the status and navigation bars (Android 15 draws edge to edge)
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Close the browser", tint = Pulse.Soft) }
            OutlinedTextField(
                value = address, onValueChange = { address = it }, singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp, color = Pulse.Text),
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Pulse.Accent, unfocusedBorderColor = Pulse.Line),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    web?.loadUrl(toUrl(address))
                    keyboard?.hide() // the page needs the room
                    // focus to the page: dropped focus lands on the close button, and a hardware Enter's release "clicked" it
                    web?.requestFocus()
                }),
                modifier = Modifier.weight(1f),
            )
        }
        if (progress in 1..99) {
            LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp), color = Pulse.Accent, trackColor = Pulse.Bg)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = true
                        // Introduce itself as mobile Chrome: Instagram and Facebook treat an app's built-in browser
                        // ("; wv") differently, with sign-in pages that loop or ask to open the app.
                        settings.userAgentString = settings.userAgentString.replace("; wv)", ")").replace(Regex("""Version/[\d.]+ """), "")
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        addJavascriptInterface(
                            object {
                                @android.webkit.JavascriptInterface
                                fun current(message: String) {
                                    post {
                                        onScreen = message.takeIf { it.isNotBlank() }?.let { m ->
                                            m.substringBefore('\n') to m.substringAfter('\n', "").ifBlank { null }
                                        }
                                    }
                                }
                            },
                            "FastDL",
                        )
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                page = url
                                address = url
                                found.clear() // a new page: what the last one played doesn't count
                                onScreen = null
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                view.evaluateJavascript(VIDEO_SPOTTER, null)
                            }

                            // Links that would leave for an app (intent://, instagram://, fb://): stay here, in FastDL
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                                request.url.scheme?.lowercase() !in listOf("http", "https")

                            // pages that change their address without loading a new page (YouTube's mobile site)
                            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                                if (url != page) {
                                    page = url
                                    address = url
                                }
                            }

                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                val url = request.url.toString()
                                if (MEDIA.containsMatchIn(url.substringBefore('?').substringBefore('#'))) {
                                    view.post { if (url !in found && found.size < 30) found.add(url) }
                                }
                                return null // the page loads as usual; FastDL only takes note
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView, newProgress: Int) {
                                progress = newProgress
                            }
                        }
                        // a site's own download link ("Download", an attachment): straight to FastDL, cookies included
                        setDownloadListener { url, userAgent, _, _, _ ->
                            if (Downloads.add(url, headersFor(url, userAgent, page))) {
                                Toast.makeText(ctx, "Downloading in FastDL", Toast.LENGTH_SHORT).show()
                            }
                        }
                        loadUrl(start)
                        web = this
                    }
                },
            )
            if (onScreen != null) {
                // the video on screen: this button follows each swipe
                ExtendedFloatingActionButton(
                    onClick = ::downloadOnScreen, containerColor = Pulse.Accent, contentColor = Pulse.OnAccent, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    icon = { Icon(DownloadIcon, contentDescription = null) },
                    text = { Text("Download this video", fontWeight = FontWeight.Bold) },
                )
                if (found.isNotEmpty()) {
                    androidx.compose.material3.SmallFloatingActionButton(
                        onClick = { sheet = true }, containerColor = Pulse.Surface, contentColor = Pulse.Text,
                        modifier = Modifier.align(Alignment.BottomStart).padding(16.dp),
                    ) { Text("${found.size}", fontWeight = FontWeight.Bold) }
                }
            } else if (found.isNotEmpty() || isVideoSite(page)) {
                ExtendedFloatingActionButton(
                    onClick = { sheet = true }, containerColor = Pulse.Accent, contentColor = Pulse.OnAccent, shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    icon = { Icon(DownloadIcon, contentDescription = null) },
                    text = { Text(if (found.isEmpty()) "Download" else "Download (${found.size})", fontWeight = FontWeight.Bold) },
                )
            }
        }
    }

    if (sheet) {
        ModalBottomSheet(onDismissRequest = { sheet = false }, containerColor = Pulse.Surface) {
            Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                Text("Download from this page", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                Spacer(Modifier.height(12.dp))
                Choice("The video on this page", "Pick a quality (works on YouTube and thousands of sites)") {
                    sheet = false
                    quality = page
                }
                for (url in found.reversed()) {
                    val name = url.substringBefore('?').substringAfterLast('/').ifEmpty { url }
                    Choice(name, if (isStream(url)) "Stream: FastDL turns it into one file" else url.substringAfter("://").substringBefore('/')) {
                        sheet = false
                        if (isStream(url)) {
                            quality = url
                        } else if (Downloads.add(url, headersFor(url, web?.settings?.userAgentString.orEmpty(), page))) {
                            Toast.makeText(context, "Downloading in FastDL", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }
    quality?.let { QualitySheet(it, onDismiss = { quality = null }) }
}

@Composable
private fun Choice(title: String, detail: String, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Pulse.Surface2)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, fontSize = 12.sp, color = Pulse.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
