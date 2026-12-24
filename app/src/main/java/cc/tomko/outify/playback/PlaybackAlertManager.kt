package cc.tomko.outify.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import cc.tomko.outify.MainActivity
import cc.tomko.outify.R
import cc.tomko.outify.ui.GlobalPopupController
import cc.tomko.outify.ui.PopupSpec
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Explains why playback stopped when Spotify refuses to hand out audio keys.
 *
 * Shows a dialog while the app is visible and a system notification otherwise.
 * Repeated refusals (retries, prefetch of the same failing context) are throttled.
 */
@Singleton
class PlaybackAlertManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        private const val CHANNEL_ID = "playback_alerts"
        private const val NOTIFICATION_ID = 1003
        private const val MIN_INTERVAL_MS = 20_000L
    }

    private val notificationManager =
        context.getSystemService(NotificationManager::class.java)

    private var lastShownAt = 0L

    init {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_playback_alerts_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_playback_alerts_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    @Synchronized
    fun onAudioKeyRefused() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastShownAt < MIN_INTERVAL_MS) return
        lastShownAt = now

        if (AppVisibility.isForeground) {
            GlobalPopupController.show(PopupSpec.PlaybackLimited)
        } else {
            showNotification()
        }
    }

    private fun showNotification() {
        if (!notificationManager.areNotificationsEnabled()) return

        val openApp = PendingIntent.getActivity(
            context,
            100,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val message = context.getString(R.string.playback_limited_message)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.playback_limited_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS is not granted: nothing we can show in the background.
        }
    }
}
