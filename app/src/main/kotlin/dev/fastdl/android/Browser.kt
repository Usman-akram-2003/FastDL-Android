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
 * Runs in every page FastDL's browser shows (once per page; in-page navigation keeps it running), like the Windows
 * extension's button: a round ⬇ button on the corner of every video on screen, moving with it as the page scrolls or
 * the reel is swiped, gone when the video leaves the screen. Tapping it hands FastDL that video's page link (the reel's
 * or post's own link, else the address, which follows the swipe on Instagram/YouTube/TikTok/Facebook) and its file
 * address when it is a plain file. The tap stops there: the video underneath doesn't also pause.
 *
 * The buttons sit in their own layer over the page (z-index max), built with createElement (no innerHTML: YouTube
 * forbids it), and call FastDL with __TOKEN__, a secret made per page: the page's own scripts can't start downloads.
 */
private const val VIDEO_BUTTONS = """
(function () {
  if (window.__fastdl) return; window.__fastdl = true;
  var TOKEN = '__TOKEN__';
  var LINKS = 'a[href*="/reel/"],a[href*="/reels/"],a[href*="/p/"],a[href*="/videos/"],a[href*="/watch"],a[href*="/shorts/"],a[href*="/video/"]';
  function linkFor(v) {
    var a = v.closest('a[href]');
    if (a && /\/(reel|reels|p|videos|watch|shorts|video)\b/.test(a.href)) return a.href;
    var box = v.closest('article') || v.closest('[role="article"]');
    var inBox = box && box.querySelector(LINKS);
    return inBox ? inBox.href : location.href;
  }
  var layer = document.createElement('div');
  layer.style.cssText = 'position:fixed;left:0;top:0;width:0;height:0;z-index:2147483647;pointer-events:none';
  function root() { return document.documentElement || document.body; }
  root().appendChild(layer);
  var buttons = new Map();
  function stop(e) { e.stopPropagation(); e.preventDefault(); }
  function makeButton(v) {
    var b = document.createElement('div');
    b.setAttribute('role', 'button');
    b.setAttribute('aria-label', 'Download this video with FastDL');
    b.style.cssText = 'position:fixed;width:44px;height:44px;border-radius:22px;background:#0A84C6;' +
      'box-shadow:0 2px 10px rgba(0,0,0,.45);pointer-events:auto;display:flex;align-items:center;justify-content:center;' +
      'touch-action:manipulation;transition:transform .12s';
    var ns = 'http://www.w3.org/2000/svg', svg = document.createElementNS(ns, 'svg'), path = document.createElementNS(ns, 'path');
    svg.setAttribute('viewBox', '0 0 24 24'); svg.setAttribute('width', '24'); svg.setAttribute('height', '24');
    path.setAttribute('d', 'M12 4v11M7 10l5 5 5-5M5 20h14'); path.setAttribute('fill', 'none'); path.setAttribute('stroke', '#fff');
    path.setAttribute('stroke-width', '2.5'); path.setAttribute('stroke-linecap', 'round'); path.setAttribute('stroke-linejoin', 'round');
    svg.appendChild(path); b.appendChild(svg);
    // Touch-down only stops the page from seeing it (preventDefault there would cancel the tap itself); the download
    // starts when the finger lifts; the click and the rest are swallowed so the video doesn't also pause or open.
    var fired = 0;
    function fire(e) {
      if (!e.isTrusted) return; // the page's own script "tapping" the button
      stop(e);
      if (Date.now() - fired < 800) return; fired = Date.now();
      b.style.transform = 'scale(.85)'; setTimeout(function () { b.style.transform = ''; }, 160);
      var src = v.currentSrc || v.src || '';
      try { FastDL.download(TOKEN, linkFor(v) + '\n' + (src.indexOf('http') === 0 ? src : '')); } catch (x) {}
    }
    ['pointerdown', 'touchstart', 'mousedown'].forEach(function (t) { b.addEventListener(t, function (e) { e.stopPropagation(); }, true); });
    b.addEventListener('pointerup', fire, true);
    b.addEventListener('click', fire, true);
    ['touchend', 'mouseup', 'dblclick'].forEach(function (t) { b.addEventListener(t, stop, true); });
    layer.appendChild(b);
    return b;
  }
  function place() {
    var vw = innerWidth, vh = innerHeight, seen = new Set(), videos = document.querySelectorAll('video');
    for (var i = 0; i < videos.length && i < 40; i++) {
      var v = videos[i], r = v.getBoundingClientRect();
      if (r.width < 120 || r.height < 80 || r.bottom < 110 || r.top > vh - 60 || r.right < 60 || r.left > vw - 60) continue;
      seen.add(v);
      var b = buttons.get(v);
      if (!b) { b = makeButton(v); buttons.set(v, b); }
      // top-right corner, below the site's own top bar (64 px down on full-screen reels)
      var top = Math.max(r.top, 0) + (r.top < 40 ? 64 : 10);
      b.style.top = Math.min(top, vh - 60) + 'px';
      b.style.left = (Math.min(r.right, vw) - 56) + 'px';
      b.style.display = 'flex';
    }
    buttons.forEach(function (b, v) {
      if (!v.isConnected) { b.remove(); buttons.delete(v); } else if (!seen.has(v)) b.style.display = 'none';
    });
    if (!layer.isConnected) root().appendChild(layer); // some sites rebuild the page
    requestAnimationFrame(place);
  }
  requestAnimationFrame(place);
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
    /** The secret the page's ⬇ buttons send with a tap: calls without it (the site's own scripts) are ignored. */
    val token = remember { java.util.UUID.randomUUID().toString() }
    // sign-ins made here are handed to yt-dlp (Share → FastDL benefits too) when the browser closes
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { runCatching { exportSignIns(context) } } }

    /** A ⬇ button on a video was tapped: the quality menu for its page link, else the plain file itself. */
    fun downloadVideo(link: String, file: String?) {
        if (quality != null) return // a menu is already open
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
                                /** A tap on a video's ⬇ button (only with this page's secret). */
                                @android.webkit.JavascriptInterface
                                fun download(secret: String, message: String) {
                                    if (secret != token || message.isBlank()) return
                                    post { downloadVideo(message.substringBefore('\n'), message.substringAfter('\n', "").ifBlank { null }) }
                                }
                            },
                            "FastDL",
                        )
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                page = url
                                address = url
                                found.clear() // a new page: what the last one played doesn't count
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                view.evaluateJavascript(VIDEO_BUTTONS.replace("__TOKEN__", token), null)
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
            // Each video carries its own ⬇ button (in the page). This small one, bottom-left, lists the media files the page
            // loaded and offers "the video on this page", for pages whose videos the buttons can't reach.
            if (found.isNotEmpty() || isVideoSite(page)) {
                androidx.compose.material3.SmallFloatingActionButton(
                    onClick = { sheet = true }, containerColor = Pulse.Surface, contentColor = Pulse.Text,
                    modifier = Modifier.align(Alignment.BottomStart).padding(16.dp),
                ) {
                    Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(DownloadIcon, contentDescription = "Files on this page", modifier = Modifier.size(18.dp))
                        if (found.isNotEmpty()) Text(" ${found.size}", fontWeight = FontWeight.Bold)
                    }
                }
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
