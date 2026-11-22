package dev.fastdl.android

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.abs

/**
 * The FastDL bubble: a small round button that floats over a video app (Instagram, Facebook, YouTube, TikTok) when that
 * app was opened from FastDL's Apps button, and only then. Tap it after Share → Copy link on a reel or video: the quality
 * menu opens over the app. Drag it anywhere; hold it to switch it off.
 *
 * It goes away by itself when the app is left (with Usage access: FastDL sees which app is in front), or after
 * [NO_USAGE_ACCESS_LIMIT] without that permission. Opening Instagram any other way never shows it.
 */
class BubbleService : Service() {
    companion object {
        private const val CHANNEL = "bubble"
        private const val ID = 7
        private const val ACTION_STOP = "dev.fastdl.android.STOP_BUBBLE"
        private const val NO_USAGE_ACCESS_LIMIT = 15 * 60 * 1000L

        /** Shows the bubble over [targetPackage] (opened from FastDL right after this). */
        fun start(context: Context, targetPackage: String, targetName: String) {
            context.startForegroundService(
                Intent(context, BubbleService::class.java).putExtra("package", targetPackage).putExtra("name", targetName),
            )
        }

        fun canShow(context: Context) = Settings.canDrawOverlays(context)

        /** May FastDL see which app is in front (so the bubble hides when the video app is left)? */
        fun hasUsageAccess(context: Context): Boolean {
            val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
            return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
        }
    }

    private var bubble: View? = null
    private var target: String? = null
    private var targetName = "the app"
    private var startedAt = 0L
    private var awayChecks = 0
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        target = intent?.getStringExtra("package") ?: target
        targetName = intent?.getStringExtra("name") ?: targetName
        startedAt = System.currentTimeMillis()
        awayChecks = 0
        startForeground(ID, notification(), if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        if (bubble == null && canShow(this)) bubble = addBubble()
        main.removeCallbacks(watch)
        main.postDelayed(watch, 4000) // the app needs a moment to come to the front
        return START_NOT_STICKY
    }

    /** Every 1.5 s: is the video app (or FastDL's own quality menu) still in front? If not, twice in a row: off. */
    private val watch = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (!hasUsageAccess(this@BubbleService)) {
                if (now - startedAt > NO_USAGE_ACCESS_LIMIT) stopSelf() else main.postDelayed(this, 1500)
                return
            }
            val front = frontApp()
            awayChecks = if (front == null || front == target || front == packageName) 0 else awayChecks + 1
            if (awayChecks >= 2) stopSelf() else main.postDelayed(this, 1500)
        }
    }

    /** The app most recently brought to the front, from Android's usage events (needs Usage access). */
    private fun frontApp(): String? {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 60_000, now)
        val e = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) last = e.packageName
        }
        return last
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble(): View {
        val wm = getSystemService(WindowManager::class.java)
        val size = (56 * resources.displayMetrics.density).toInt()
        val view = ImageView(this).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF0B122F.toInt()) }
            clipToOutline = true
            elevation = 8 * resources.displayMetrics.density
            contentDescription = "FastDL: download the link you copied"
        }
        val params = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - size - (8 * resources.displayMetrics.density).toInt()
            y = (resources.displayMetrics.heightPixels * 0.45).toInt()
        }
        // drag to move; a tap opens the quality menu for the copied link; a long press switches the bubble off
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val longPress = Runnable {
            Toast.makeText(this, "FastDL bubble off", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
        view.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY; startX = params.x; startY = params.y; moved = false
                    main.postDelayed(longPress, 700)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        main.removeCallbacks(longPress)
                    }
                    if (moved) {
                        params.x = (startX + dx).toInt()
                        params.y = (startY + dy).toInt()
                        wm.updateViewLayout(v, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (!moved) {
                        startActivity(
                            Intent(this, ShareActivity::class.java).setAction(ShareActivity.FROM_CLIPBOARD)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                        )
                    } else { // snap to the nearer side
                        params.x = if (params.x + size / 2 < resources.displayMetrics.widthPixels / 2) 0 else resources.displayMetrics.widthPixels - size
                        wm.updateViewLayout(v, params)
                    }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            true
        }
        wm.addView(view, params)
        Toast.makeText(this, "Copy a video's link (Share → Copy link), then tap the FastDL bubble", Toast.LENGTH_LONG).show()
        return view
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Download bubble", NotificationManager.IMPORTANCE_MIN),
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, BubbleService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("FastDL bubble in $targetName")
            .setContentText("Copy a video's link, then tap the bubble. Tap here to switch it off.")
            .setContentIntent(stop)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        bubble?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        bubble = null
        super.onDestroy()
    }
}
