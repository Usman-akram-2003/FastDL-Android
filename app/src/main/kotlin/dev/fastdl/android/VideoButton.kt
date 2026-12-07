package dev.fastdl.android

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast

/**
 * The Download button inside Instagram, Facebook, YouTube and TikTok (the real apps): a round ⬇ just above the Share
 * button of the video on screen, following it as you swipe. One tap presses the app's own Share → Copy link, then
 * FastDL's quality menu opens over the app with that link.
 *
 * Android's accessibility service is the only way to see those buttons from outside the app. It does anything only
 * during a session: after FastDL's Apps → App opened one of the four apps, until that app has been left for 4 s.
 * Then it checks every 400 ms which app is in front (any app's name, as Android reports the front window) and looks
 * for the Share button only inside the session's app. Outside a session it looks at nothing. Events come only from
 * the four apps (res/xml/video_button_service.xml).
 */
class VideoButtonService : AccessibilityService() {
    companion object {
        @Volatile private var instance: VideoButtonService? = null

        /** The app opened from FastDL's Apps button: the button shows in it until it is left. */
        @Volatile var session: String? = null

        /** When the session's app was last seen in front (or opened): 4 s away from it ends the session. */
        @Volatile private var seenAt = 0L

        /** Is FastDL's download-button service switched on in Android's accessibility settings? */
        fun enabled(context: Context): Boolean {
            val me = ComponentName(context, VideoButtonService::class.java).flattenToString()
            val on = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return on.split(':').any { it.equals(me, ignoreCase = true) }
        }

        /** Switched on, but Android hasn't started it (seen after an update: stuck "binding" until switched off and on). */
        fun stuck(context: Context) = enabled(context) && instance == null

        /** Opens [pkg] with the Download button (FastDL's Apps button → App). */
        fun openWithButton(context: Context, pkg: String) {
            session = pkg
            seenAt = android.os.SystemClock.uptimeMillis()
            instance?.watch() // the service only watches during such a session
            context.packageManager.getLaunchIntentForPackage(pkg)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }

        // The app's own buttons, by what they say to accessibility (English): Share in the video's action column, and
        // Copy link in the share panel that opens.
        private val SHARE = Regex("""(?i)^(share|send|send post|share post|share reel|send reel|share this video|share video)\b.*""")
        private val COPY = Regex("""(?i)^copy\s*link$""")

        /** When the button can't get the link itself: the two ways the user can. */
        const val HOW_TO = "Couldn't get this video's link. Tap Share → FastDL, or Share → Copy link and then open FastDL."
    }

    private val main = Handler(Looper.getMainLooper())
    private var button: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var busy = false
    private var lastLog = ""

    override fun onServiceConnected() {
        instance = this
        if (session != null) watch()
    }

    /** Checks every 400 ms while a session lasts (an app opened from FastDL's App button); none at all otherwise. */
    private fun watch() {
        main.removeCallbacks(tick)
        main.post(tick)
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        hide()
        super.onDestroy()
    }

    override fun onInterrupt() = hide()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (session == null) return // no session: FastDL doesn't look at anything
        // events (only from the four apps) start a quick re-check; the button itself is placed by tick
        main.removeCallbacks(tick)
        main.postDelayed(tick, 80)
    }

    private val tick = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            runCatching { update() }
            if (session != null) main.postDelayed(this, 400) else hide() // the session ended: stop looking
        }
    }

    private fun update() {
        if (busy || session == null) return
        val root = rootInActiveWindow
        val front = root?.packageName?.toString()
        val wanted = session
        // the session ends once its app has been left for 4 s: not on the moment another window shows, because the
        // launch animation can be in front briefly. FastDL's own windows and the system's (notification shade, volume,
        // recents) never end it: the user is checking the download, not leaving
        val now = android.os.SystemClock.uptimeMillis()
        if (wanted != null) {
            if (front == wanted || front == packageName || front == null || front == "com.android.systemui") seenAt = now else if (now - seenAt > 4000) session = null
        }
        val showHere = root != null && front != packageName && session != null && front == session
        val share = if (showHere) findShare(root!!) else null
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) { // app names and whether a Share button was found: never anything on the screen
            val line = "front=$front session=$session share=${share != null}"
            if (line != lastLog) android.util.Log.d("FastDLButton", line).also { lastLog = line }
        }
        if (share == null) hide() else show(share)
    }

    /** The Share button of the video most in view: the one nearest the middle of the screen (reels: right column). */
    private fun findShare(root: AccessibilityNodeInfo): Rect? {
        val screenH = resources.displayMetrics.heightPixels
        var best: Rect? = null
        var bestDistance = Int.MAX_VALUE
        forEachNode(root) { node ->
            val label = (node.contentDescription ?: node.text)?.toString()?.trim().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if (node.isVisibleToUser && (SHARE.matches(label) || id.endsWith("direct_share_button") || id.endsWith("share_button"))) {
                val r = Rect().also(node::getBoundsInScreen)
                if (r.width() > 0 && r.height() > 0 && r.top > 0 && r.bottom < screenH) {
                    val d = kotlin.math.abs(r.centerY() - screenH / 2)
                    if (d < bestDistance) {
                        bestDistance = d
                        best = r
                    }
                }
            }
            false
        }
        return best
    }

    /** Visits the nodes (at most 1500); stops early when [visit] returns true. */
    private fun forEachNode(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var seen = 0
        while (queue.isNotEmpty() && seen++ < 1500) {
            val n = queue.removeFirst()
            if (visit(n)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
        }
        return null
    }

    /** Debug builds only: logs app names and Android view IDs (the apps' internal button names), never on-screen text. */
    private fun debug(line: String) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) android.util.Log.d("FastDLButton", line)
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun show(share: Rect) {
        val wm = getSystemService(WindowManager::class.java)
        val size = dp(46)
        // beside Share, never over it: to its right when there is room (feed rows), else to its left (the right-hand
        // column of reels and shorts)
        val screenW = resources.displayMetrics.widthPixels
        val gap = dp(8)
        val x = if (share.right + gap + size <= screenW) share.right + gap else (share.left - gap - size).coerceAtLeast(0)
        val y = (share.centerY() - size / 2).coerceAtLeast(0)
        val existing = button
        if (existing != null) {
            params?.let { p ->
                if (p.x != x || p.y != y) {
                    p.x = x
                    p.y = y
                    wm.updateViewLayout(existing, p)
                }
            }
            existing.visibility = View.VISIBLE
            return
        }
        val view = TextView(this).apply {
            text = "⬇"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF0A84C6.toInt()) }
            elevation = dp(6).toFloat()
            contentDescription = "Download this video with FastDL"
            setOnClickListener { download() }
        }
        val p = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, // x, y are screen coordinates, like the Share button's
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        wm.addView(view, p)
        button = view
        params = p
    }

    private fun hide() {
        button?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        button = null
        params = null
    }

    /**
     * The tap: the app's own Share button, then Copy link in the panel it opens, then FastDL's share window reads the
     * link (Android lets an app read the clipboard only while it has the focus) and opens the quality menu.
     */
    private fun download() {
        debug("tap")
        val root = rootInActiveWindow ?: return debug("tap: no active window")
        val target = findShare(root) ?: return debug("tap: no Share button now, front=${root.packageName}")
        val shareNode = forEachNode(root) { n ->
            val r = Rect().also(n::getBoundsInScreen)
            r == target
        } ?: return debug("tap: Share button gone")
        debug("tap: pressing id=${shareNode.viewIdResourceName} clickable=${clickable(shareNode).viewIdResourceName}")
        busy = true
        hide()
        val tappedAt = System.currentTimeMillis()
        if (!press(shareNode)) {
            busy = false
            Toast.makeText(this, HOW_TO, Toast.LENGTH_LONG).show()
            return
        }
        var tries = 0
        val findCopy = object : Runnable {
            override fun run() {
                val copy = rootInActiveWindow?.let { r ->
                    forEachNode(r) { n -> COPY.matches((n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()) }
                }
                if (copy != null && !copy.isVisibleToUser && ++tries < 20) {
                    // Instagram's share row: Copy link is its last button, off the screen's edge. Scroll it into view.
                    var row: AccessibilityNodeInfo? = copy.parent
                    while (row != null && !row.isScrollable) row = row.parent
                    val shown = copy.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id) ||
                        row?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
                    debug("copy: off screen, scrolled=$shown")
                    main.postDelayed(this, 250)
                    return
                }
                when {
                    copy != null -> {
                        val pressed = press(copy)
                        debug("copy: id=${copy.viewIdResourceName} clickable=${clickable(copy).viewIdResourceName} pressed=$pressed")
                        main.postDelayed({
                            busy = false
                            startActivity(
                                Intent(this@VideoButtonService, ShareActivity::class.java).setAction(ShareActivity.FROM_CLIPBOARD)
                                    .putExtra(ShareActivity.KEY, ShareActivity.key) // only FastDL can start the clipboard read
                                    .putExtra(ShareActivity.COPIED_AFTER, tappedAt)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION), // a fresh window, never the last one
                            )
                        }, 150) // the share window then waits for the link (Instagram makes it online first)
                    }
                    ++tries < 20 -> main.postDelayed(this, 150)
                    else -> { // no Copy link in that panel (a different layout or language): leave it open, say what to tap
                        rootInActiveWindow?.let { r ->
                            val ids = mutableListOf<String>()
                            forEachNode(r) { n -> if (n.isClickable && n.isVisibleToUser) ids += n.viewIdResourceName ?: "-"; false }
                            debug("no Copy link; front=${r.packageName} clickable ids=$ids")
                            // the share row's buttons (all id "button"): their labels, like "Copy link" or "Add to story"
                            forEachNode(r) { n ->
                                if (n.viewIdResourceName.orEmpty().endsWith("/button")) {
                                    val labels = mutableListOf<String>()
                                    forEachNode(n) { c -> (c.text ?: c.contentDescription)?.let { labels += "\"$it\"" }; false }
                                    debug("row button: visible=${n.isVisibleToUser} labels=$labels")
                                }
                                false
                            }
                        }
                        busy = false
                        Toast.makeText(this@VideoButtonService, HOW_TO, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        main.postDelayed(findCopy, 250)
    }

    /**
     * Presses [node] like a finger would: its click action, or, when the app ignores that (some Instagram buttons only
     * react to real touches), a tap gesture at its middle. False if it is off the screen.
     */
    private fun press(node: AccessibilityNodeInfo): Boolean {
        if (clickable(node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = Rect().also(node::getBoundsInScreen)
        if (r.isEmpty || r.right <= 0 || r.bottom <= 0) return false
        val path = android.graphics.Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val tap = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60)).build()
        debug("press: tap gesture")
        return dispatchGesture(tap, null, null)
    }

    /** The node itself if it can be clicked, else its nearest clickable parent (icons often sit inside the button). */
    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        return n ?: node
    }
}
