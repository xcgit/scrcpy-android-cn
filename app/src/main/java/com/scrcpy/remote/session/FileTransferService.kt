package com.scrcpy.remote.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.scrcpy.remote.R
import com.scrcpy.remote.session.FileManagerSession.TransferKind
import com.scrcpy.remote.session.FileManagerSession.TransferState

/**
 * Keeps a file transfer running once the file manager is no longer on screen.
 *
 * Android freezes cached processes and the device can drop its network while asleep, so a large
 * download abandoned when the screen locks looked like a failure. A `dataSync` foreground service
 * plus a partial wake lock is the platform's answer to both; the notification is also where the
 * progress is visible without reopening the app.
 *
 * The service owns no transfer state. It renders [FileManagerSession.transfer] so there is exactly
 * one source of truth for what is running.
 */
class FileTransferService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Held for the whole service lifetime, not per update: the cpu must stay awake between
        // the socket reads that make up a long transfer.
        wakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                ?.apply {
                    setReferenceCounted(false)
                    acquire(MAX_WAKE_MS)
                }
        }.onFailure { Log.w(TAG, "Could not take a wake lock for the transfer", it) }.getOrNull()
        // The cpu staying awake is not enough: with the screen off the Wi-Fi stack parks itself
        // and the socket goes quiet. This keeps the radio at full power for the duration.
        wifiLock = runCatching {
            applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG)
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.onFailure { Log.w(TAG, "Could not take a wifi lock for the transfer", it) }.getOrNull()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Must happen immediately: Android kills the process if a started foreground service does
        // not call this within its deadline.
        startInForeground()
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val notification = build(FileManagerSession.transfer.value)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // A refused type throws; letting it escape would take the app down in the middle of
            // the transfer this service exists to protect.
            Log.w(TAG, "Could not start the transfer foreground service", e)
            stopSelf()
        }
    }

    /** Redraws the notification; a no-op when the service is not running. */
    private fun render(state: TransferState) {
        if (!state.running) return
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, build(state))
        }.onFailure { Log.w(TAG, "Updating the transfer notification failed", it) }
    }

    private fun build(state: TransferState): Notification {
        createChannel()
        val open = PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?: Intent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Percent first: it is the one number that answers "how much longer", and it stays
        // readable when the system collapses the notification to a single line.
        val details = if (state.retrying) {
            getString(R.string.transfer_service_retrying)
        } else {
            buildString {
                append(state.percent).append('%')
                if (state.total > 0) {
                    append(" · ")
                        .append(RemoteFiles.formatSize(state.transferred))
                        .append(" / ")
                        .append(RemoteFiles.formatSize(state.total))
                } else {
                    append(" · ").append(RemoteFiles.formatSize(state.transferred))
                }
                if (state.bytesPerSecond > 0) {
                    append(" · ").append(RemoteFiles.formatSize(state.bytesPerSecond)).append("/s")
                }
            }
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_session)
            .setContentTitle(
                getString(
                    if (state.kind == TransferKind.UPLOAD) R.string.transfer_service_uploading
                    else R.string.transfer_service_downloading,
                    state.name,
                ),
            )
            .setContentText(details)
            .apply {
                val left = state.remainingMs
                if (left > 0) setSubText(getString(R.string.transfer_service_eta, clock(left)))
            }
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            // Without this every progress tick would re-alert, which reads as a stuck sound.
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply {
                if (state.total > 0) {
                    setProgress(100, state.percent, false)
                } else {
                    setProgress(0, 0, true)
                }
            }
            .build()
    }

    /** Remaining time as `m:ss` or `h:mm:ss`; digits only, so it needs no translation. */
    private fun clock(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.transfer_service_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.transfer_service_channel_description)
                setShowBadge(false)
            },
        )
    }

    override fun onDestroy() {
        instance = null
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
        }.onFailure { Log.w(TAG, "Releasing the transfer wake lock failed", it) }
        wakeLock = null
        runCatching {
            wifiLock?.takeIf { it.isHeld }?.release()
        }.onFailure { Log.w(TAG, "Releasing the transfer wifi lock failed", it) }
        wifiLock = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FileTransferService"
        private const val CHANNEL_ID = "file-transfer"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_STOP = "com.scrcpy.remote.STOP_FILE_TRANSFER"
        private const val WAKE_LOCK_TAG = "scrcpy:file-transfer"
        private const val WIFI_LOCK_TAG = "scrcpy:file-transfer-wifi"

        /** Long enough for a multi-gigabyte transfer over wireless, short enough to expire. */
        private const val MAX_WAKE_MS = 6 * 60 * 60 * 1000L

        @Volatile private var instance: FileTransferService? = null

        /**
         * Starts the foreground hold. Called before the first byte moves, and while the Activity
         * is still in the foreground — starting from an already-cached process is rejected.
         */
        fun start(context: Context) {
            runCatching {
                context.startForegroundService(
                    Intent(context, FileTransferService::class.java),
                )
            }.onFailure { Log.w(TAG, "Could not ask for a transfer foreground service", it) }
        }

        /** Pushes a new state into the notification; safe to call when the service is not up. */
        fun update(state: TransferState) {
            instance?.render(state)
        }

        fun stop(context: Context) {
            instance = null
            runCatching { context.stopService(Intent(context, FileTransferService::class.java)) }
                .onFailure { Log.w(TAG, "Stopping the transfer foreground service failed", it) }
        }
    }
}
