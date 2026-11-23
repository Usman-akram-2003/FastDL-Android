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
 * Android's accessibility service is the only way to see those buttons from outside the app. This one is limited to
 * those four apps (res/xml/video_button_service.xml): it gets nothing from any other app. It shows the button only while
 * an app opened from FastDL's Apps button is in front.
 */
class VideoButtonService : AccessibilityService() {
    companion object {
        @Volatile private var instance: VideoButtonService? = null

        /** The app opened from FastDL's Apps button: the button shows in it until it is left. */
        @Volatile var session: String? = null

        /** Is FastDL's download-button service switched on in Android's accessibility settings? */
        fun enabled(context: Context): Boolean {
            val me = ComponentName(context, VideoButtonService::class.java).flattenToString()
            val on = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return on.split(':').any { it.equals(me, ignoreCase = true) }
        }

        /** Opens [pkg] with the Download button (FastDL's Apps button → App). */
        fun openWithButton(context: Context, pkg: String) {
            session = pkg
            instance?.away = 0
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
    /** Checks in a row that found the session's app no longer in front (2 = it was left: session over). */
    @Volatile var away = 0
    private var busy = false

    override fun onServiceConnected() {
        instance = this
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
        // events only start a quick re-check; the button itself is placed by tick (also every 400 ms)
        main.removeCallbacks(tick)
        main.postDelayed(tick, 80)
    }

    private val tick = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            runCatching { update() }
            main.postDelayed(this, 400)
        }
    }

    private fun update() {
        if (busy) return
        val root = rootInActiveWindow
        val front = root?.packageName?.toString()
        val wanted = session
        // the session ends once its app has been left (another app or the home screen in front, twice in a row)
        if (wanted != null && front != wanted && front != packageName) {
            if (++away >= 2) session = null
        } else {
            away = 0
        }
        val showHere = root != null && front != packageName && session != null && front == session
        val share = if (showHere) findShare(root!!) else null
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

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun show(share: Rect) {
        val wm = getSystemService(WindowManager::class.java)
        val size = dp(46)
        val x = (share.centerX() - size / 2).coerceAtLeast(0)
        val y = (share.top - size - dp(10)).coerceAtLeast(0)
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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
        val root = rootInActiveWindow ?: return
        val target = findShare(root) ?: return
        val shareNode = forEachNode(root) { n ->
            val r = Rect().also(n::getBoundsInScreen)
            r == target
        } ?: return
        busy = true
        hide()
        if (!clickable(shareNode).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            busy = false
            Toast.makeText(this, HOW_TO, Toast.LENGTH_LONG).show()
            return
        }
        var tries = 0
        val findCopy = object : Runnable {
            override fun run() {
                val copy = rootInActiveWindow?.let { r ->
                    forEachNode(r) { n -> COPY.matches((n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()) && n.isVisibleToUser }
                }
                when {
                    copy != null -> {
                        clickable(copy).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        main.postDelayed({
                            busy = false
                            startActivity(
                                Intent(this@VideoButtonService, ShareActivity::class.java).setAction(ShareActivity.FROM_CLIPBOARD)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                            )
                        }, 450) // the app puts the link on the clipboard a moment after the tap
                    }
                    ++tries < 20 -> main.postDelayed(this, 150)
                    else -> { // no Copy link in that panel (a different layout or language): leave it open, say what to tap
                        busy = false
                        Toast.makeText(this@VideoButtonService, HOW_TO, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        main.postDelayed(findCopy, 250)
    }

    /** The node itself if it can be clicked, else its nearest clickable parent (icons often sit inside the button). */
    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        return n ?: node
    }
}
