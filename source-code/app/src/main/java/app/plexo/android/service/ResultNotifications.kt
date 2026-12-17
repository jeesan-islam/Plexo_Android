package app.plexo.android.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import app.plexo.android.MainActivity
import app.plexo.android.R
import app.plexo.android.download.DownloadItem
import app.plexo.android.download.Storage

/** The "finished" and "failed" notifications. Separate from the ongoing progress one, so they stay after the service stops. */
object ResultNotifications {
    private const val CHANNEL = "results"

    fun done(context: Context, item: DownloadItem) {
        val view = item.path?.let {
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(it), Storage.mimeFor(item.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val size = "%.1f MB".format(item.progress.totalBytes / 1_048_576.0)
        // Tapping opens the file; if nothing can open that type the system just says so.
        post(context, item, "Download complete", "${item.name}  ·  $size", view ?: Intent(context, MainActivity::class.java))
    }

    fun failed(context: Context, item: DownloadItem) {
        post(context, item, "Download failed", "${item.name}  ·  ${item.error ?: "Something went wrong"}", Intent(context, MainActivity::class.java))
    }

    private fun post(context: Context, item: DownloadItem, title: String, text: String, tap: Intent) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        val pending = PendingIntent.getActivity(
            context, item.id.hashCode(), tap, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            item.id.hashCode(),
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_plexo)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build(),
        )
    }
}
