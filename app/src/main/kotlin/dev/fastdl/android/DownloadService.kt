package dev.fastdl.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import dev.fastdl.engine.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Android stops background work unless an app shows that it is busy: this service holds a notification ("2 downloads,
 * 45%") and a CPU wake lock while anything downloads, and goes away when nothing does.
 */
class DownloadService : Service() {
    companion object {
        @Volatile var running = false
            private set
        private const val CHANNEL = "downloads"
        private const val ID = 1
        private const val ACTION_PAUSE = "dev.fastdl.android.PAUSE_ALL"
        private const val ACTION_CANCEL = "dev.fastdl.android.CANCEL"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wake: PowerManager.WakeLock? = null
    private var wifiLocks: List<android.net.wifi.WifiManager.WifiLock> = emptyList()
    private var idleTicks = 0
    private var lastNotifSig: String? = null
    private val openIntent: PendingIntent by lazy {
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW),
        )
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FastDL:downloads")
            .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) } // released when done; 6 h at most
        // Keep Wi-Fi fully awake while downloading: its power saving (worst with the screen off) can pause the whole link
        // for many seconds. HIGH_PERF for the screen off, LOW_LATENCY while FastDL is on screen (Android 10+).
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        wifiLocks = listOfNotNull(
            @Suppress("DEPRECATION") runCatching { wifi?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FastDL:wifi") }.getOrNull(),
            runCatching { wifi?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "FastDL:wifi-low-latency") }.getOrNull(),
        ).onEach { runCatching { it.setReferenceCounted(false); it.acquire() } }
        scope.launch {
            while (isActive) {
                delay(1000)
                if (Downloads.activeCount == 0) {
                    if (++idleTicks >= 2) stopSelf() // twice in a row: the next one in the queue didn't start meanwhile
                } else {
                    idleTicks = 0
                    val (sig, notif) = buildNotification(Downloads.rows.value)
                    if (sig != lastNotifSig) {
                        lastNotifSig = sig
                        getSystemService(NotificationManager::class.java).notify(ID, notif)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification(Downloads.rows.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        // the notification's buttons
        when (intent?.action) {
            ACTION_PAUSE -> Downloads.pauseAll()
            ACTION_CANCEL -> intent.getStringExtra("id")?.let(Downloads::removeLater) // file work off the main thread
        }
        return START_NOT_STICKY
    }

    private fun action(name: String, id: String? = null) = PendingIntent.getForegroundService(
        this, (name + id).hashCode(),
        Intent(this, DownloadService::class.java).setAction(name).apply { id?.let { putExtra("id", it) } },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    override fun onDestroy() {
        running = false
        scope.cancel()
        wake?.release()
        wifiLocks.forEach { runCatching { if (it.isHeld) it.release() } }
        super.onDestroy()
    }

    private fun notification(rows: List<DownloadRow>): Notification {
        val (sig, notif) = buildNotification(rows)
        lastNotifSig = sig
        return notif
    }

    private fun buildNotification(rows: List<DownloadRow>): Pair<String, Notification> {
        val active = rows.filter { it.status == Status.DOWNLOADING }
        val total = active.sumOf { it.size ?: 0L }
        val done = active.filter { it.size != null }.sumOf { it.done } // the same downloads as total: a size-less stream would push it past 100 %
        val percent = if (total > 0) (done * 100 / total).toInt() else 0
        val speed = active.sumOf { it.speed }
        val title = if (active.size == 1) active[0].name else "${active.size} downloads"
        val text = when {
            active.isEmpty() -> "Starting..."
            total > 0 && speed > 0 -> "$percent%  ·  ${human(speed)}/s  ·  ${human(maxOf(0, total - done))} left"
            total > 0 -> "$percent%  ·  waiting for the server"
            else -> "${human(active.sumOf { it.done })}  ·  ${human(speed)}/s"
        }
        val singleId = if (active.size == 1) active[0].id else ""
        val sig = "$title|$text|$percent|${total == 0L}|${active.size}|$singleId"
        val notif = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, percent, total == 0L)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .apply {
                if (active.isNotEmpty()) {
                    addAction(Notification.Action.Builder(null, if (active.size == 1) "Pause" else "Pause all", action(ACTION_PAUSE)).build())
                }
                if (active.size == 1) {
                    addAction(Notification.Action.Builder(null, "Cancel", action(ACTION_CANCEL, active[0].id)).build())
                }
            }
            .build()
        return sig to notif
    }
}
