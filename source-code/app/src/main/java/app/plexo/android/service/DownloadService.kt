package app.plexo.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import app.plexo.android.CrashLog
import app.plexo.android.MainActivity
import app.plexo.android.R
import app.plexo.android.download.DownloadItem
import app.plexo.android.download.DownloadManager
import app.plexo.android.network.NetworkManager
import app.plexo.android.network.NetworkSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** Shared with the download code, which needs the live Wi-Fi / mobile data connections. */
object DownloadHub {
    lateinit var networks: NetworkManager
        internal set
}

/** "name  ·  42%  ·  3.5 MB/s". The name is never part of a format string: it may contain `%`. */
internal fun progressText(active: List<DownloadItem>, percent: Int): String {
    val title = if (active.size == 1) active[0].name else "${active.size} downloads"
    val speed = "%.1f".format(active.sumOf { it.progress.bytesPerSec } / 1_048_576.0)
    return "$title  ·  $percent%  ·  $speed MB/s"
}

/**
 * Keeps the app running in the background while anything is queued or downloading, holds the
 * Wi-Fi and mobile data requests, and shows one notification for all downloads. Stops itself
 * when nothing is active. The downloads themselves live in [DownloadManager].
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observer: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NetworkSettings.init(this)
        DownloadManager.init(this)
        networks = NetworkManager(this).also { it.start(scope) }
        DownloadHub.networks = networks
        // With the screen off the processor would sleep and the download crawl. The service only lives
        // while something is downloading, so the lock does too; the limit is a safety net.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "plexo:download")
            .apply { setReferenceCounted(false); acquire(WAKE_LOCK_LIMIT_MS) }
    }

    private lateinit var networks: NetworkManager
    private lateinit var wakeLock: PowerManager.WakeLock
    @Volatile private var shownText = ""
    private var shownAtMs = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A foreground service started with startForegroundService must show its notification at once.
        try {
            startForegroundCompat(build("Starting…", 0, true))
            shownText = ""
        } catch (e: Exception) {
            CrashLog.record(this, "Could not start the download service", e)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_ADD -> {
                val url = intent.getStringExtra(EXTRA_URL)
                val location = intent.getStringExtra(EXTRA_LOCATION)
                if (url != null && location != null) {
                    val bundle = intent.getBundleExtra(EXTRA_HEADERS)
                    val headers = bundle?.keySet()?.associateWith { bundle.getString(it).orEmpty() } ?: emptyMap()
                    DownloadManager.add(url, location, intent.getStringExtra(EXTRA_NAME) ?: "download", headers)
                }
            }
            ACTION_RESUME -> intent.getStringExtra(EXTRA_ID)?.let { DownloadManager.resume(it) }
        }
        if (DownloadManager.items.value.none { it.active }) stopSelf() // e.g. a resume that changed nothing
        observe()
        return START_NOT_STICKY
    }

    private fun observe() {
        if (observer != null) return
        observer = DownloadManager.items.onEach { items ->
            val active = items.filter { it.active }
            if (active.isEmpty()) {
                stopSelf()
                return@onEach
            }
            // The notification is only information: failing to draw it must not end the downloads.
            try {
                val total = active.sumOf { it.progress.totalBytes }
                val done = active.sumOf { it.progress.downloadedBytes }
                val percent = if (total > 0) (done * 100 / total).toInt() else 0
                val text = progressText(active, percent)
                val now = SystemClock.elapsedRealtime()
                if (text != shownText && now - shownAtMs >= NOTIFY_EVERY_MS) {
                    shownText = text
                    shownAtMs = now
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(text, percent, total == 0L))
                }
            } catch (e: Exception) {
                CrashLog.record(this, "Could not update the download notification", e)
            }
        }.launchIn(scope)
    }

    private fun build(text: String, percent: Int, indeterminate: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_plexo)
            .setContentTitle("Plexo")
            .setContentText(text)
            .setContentIntent(open)
            .setProgress(100, percent, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /** Android 15 limits how long a data sync service may run; not stopping here crashes the app. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DownloadManager.items.value.filter { it.active }.forEach { DownloadManager.pause(it.id) }
        stopSelf()
    }

    /** The app was swiped away from Recents: stop downloading, discard partial files, remove the notification. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        DownloadManager.dropUnfinished()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        networks.stop() // this instance's own, not DownloadHub's: a newer service may already own that
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFY_EVERY_MS = 1000L
        private const val WAKE_LOCK_LIMIT_MS = 6 * 60 * 60_000L // as long as Android lets this service run
        private const val ACTION_ADD = "app.plexo.ADD"
        private const val ACTION_RESUME = "app.plexo.RESUME"
        private const val EXTRA_URL = "url"
        private const val EXTRA_ID = "id"
        private const val EXTRA_LOCATION = "location"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_HEADERS = "headers"

        private fun intent(c: Context, action: String) = Intent(c, DownloadService::class.java).setAction(action)
        fun add(c: Context, url: String, location: String, name: String, headers: Map<String, String> = emptyMap()) =
            c.startForegroundService(
                intent(c, ACTION_ADD).putExtra(EXTRA_URL, url).putExtra(EXTRA_LOCATION, location).putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_HEADERS, Bundle().apply { headers.forEach { (k, v) -> putString(k, v) } }),
            )
        fun resume(c: Context, id: String) = c.startForegroundService(intent(c, ACTION_RESUME).putExtra(EXTRA_ID, id))
    }
}
