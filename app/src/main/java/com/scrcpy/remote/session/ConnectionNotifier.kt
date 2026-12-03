package com.scrcpy.remote.session

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.scrcpy.remote.R
import com.scrcpy.remote.ui.MainActivity

/**
 * Tells the notification shade that the link to the device dropped, and what came of it.
 *
 * A reconnect loop keeps working while the screen is away, which is exactly when nobody is
 * watching it: a phone in a pocket loses the link and the mirror screen that would have said so
 * is not in front of anyone. Nothing here speaks while that screen is visible — it already says
 * the same thing, and two copies of one failure is noise.
 */
object ConnectionNotifier {

    private const val CHANNEL_ID = "connection-status"

    /** One id for every state: a reconnected device replaces the notice about its loss. */
    private const val NOTIFICATION_ID = 4102

    /** How long "reconnected" stays before it removes itself. */
    private const val RECOVERED_LINGER_MS = 2_500L

    private val main = Handler(Looper.getMainLooper())

    /** A link dropped and recovery is already trying; the notice stays until that decides. */
    fun lost(context: Context, endpoint: String) {
        show(
            context,
            title = context.getString(R.string.connection_lost_title),
            text = context.getString(R.string.connection_lost_body, endpoint),
            ongoing = true,
        )
    }

    /** Recovery succeeded. Shown briefly, then taken away: it is news, not a bookmark. */
    fun recovered(context: Context, endpoint: String) {
        show(
            context,
            title = context.getString(R.string.connection_recovered_title),
            text = context.getString(R.string.connection_recovered_body, endpoint),
            ongoing = false,
        )
        val application = context.applicationContext
        main.postDelayed({ clear(application) }, RECOVERED_LINGER_MS)
    }

    /** Recovery gave up or was never possible; tapping the notice opens the app to retry. */
    fun failed(context: Context, endpoint: String) {
        show(
            context,
            title = context.getString(R.string.connection_lost_title),
            text = context.getString(R.string.connection_failed_body, endpoint),
            ongoing = false,
        )
    }

    fun clear(context: Context) {
        main.removeCallbacksAndMessages(null)
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }

    private fun show(context: Context, title: String, text: String, ongoing: Boolean) {
        // Refused notifications are the user's choice, not an error: recovery still runs, and
        // the mirror screen still explains itself when they come back.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val application = context.applicationContext
        val notification = NotificationCompat.Builder(application, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_session)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(application))
            .setOngoing(ongoing)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(!ongoing)
            .build()
        runCatching { NotificationManagerCompat.from(application).notify(NOTIFICATION_ID, notification) }
    }

    /**
     * Back to the app, not straight to the mirror screen: the session this notice is about may
     * already be gone, and the device list is the one place that can always honour a tap.
     */
    private fun openApp(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.connection_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(R.string.connection_channel_description)
                setShowBadge(false)
            },
        )
    }
}
