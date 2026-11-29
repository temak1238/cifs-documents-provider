package com.wa2c.android.cifsdocumentsprovider.presentation.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.wa2c.android.cifsdocumentsprovider.common.utils.logE
import com.wa2c.android.cifsdocumentsprovider.common.values.NOTIFICATION_CHANNEL_ID_PREFETCH
import com.wa2c.android.cifsdocumentsprovider.common.values.NOTIFICATION_ID_PREFETCH
import com.wa2c.android.cifsdocumentsprovider.common.values.ThumbnailPrefetchProgress
import com.wa2c.android.cifsdocumentsprovider.presentation.R

/**
 * Thumbnail prefetch progress notification (fork addition)
 */
class PrefetchNotification(
    private val context: Context,
) {
    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    init {
        createChannel()
    }

    private fun createChannel() {
        if (notificationManager.getNotificationChannel(NOTIFICATION_CHANNEL_ID_PREFETCH) != null) return
        NotificationChannel(
            NOTIFICATION_CHANNEL_ID_PREFETCH,
            context.getString(R.string.notification_channel_name_prefetch),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            enableLights(false)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }.let {
            notificationManager.createNotificationChannel(it)
        }
    }

    /**
     * Show progress, or remove the notification if [progress] is null.
     */
    fun update(progress: ThumbnailPrefetchProgress?) {
        try {
            if (progress == null) {
                notificationManager.cancel(NOTIFICATION_ID_PREFETCH)
                return
            }
            val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID_PREFETCH)
                .setSmallIcon(R.drawable.ic_notification)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentText(context.getString(R.string.notification_text_prefetch, progress.done, progress.total))
            if (progress.finished) {
                builder
                    .setContentTitle(context.getString(R.string.notification_title_prefetch_done, progress.folderName))
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setTimeoutAfter(FINISHED_TIMEOUT_MS)
            } else {
                builder
                    .setContentTitle(context.getString(R.string.notification_title_prefetch, progress.folderName))
                    .setOngoing(true)
                    .setProgress(progress.total, progress.done, false)
            }
            notificationManager.notify(NOTIFICATION_ID_PREFETCH, builder.build())
        } catch (e: SecurityException) {
            // Notification permission not granted
            logE(e)
        }
    }

    companion object {
        private const val FINISHED_TIMEOUT_MS = 5000L
    }
}
