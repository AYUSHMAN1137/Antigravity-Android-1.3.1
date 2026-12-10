package dev.agentic.workspace.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.agentic.workspace.MainActivity

/**
 * Lightweight Foreground Service (dataSync) that keeps the on-device Antigravity
 * language_server and its outbound HTTPS connections alive while the user
 * switches to Chrome for Google OAuth or backgrounds the workspace briefly.
 */
class BackendKeepAliveService : Service() {

    companion object {
        private const val TAG = "BackendKeepAliveService"
        private const val CHANNEL_ID = "antigravity_backend_keepalive"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_STOP_SERVICE = "dev.agentic.workspace.action.STOP_KEEPALIVE"

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        fun start(context: Context) {
            try {
                val intent = Intent(context, BackendKeepAliveService::class.java)
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start keep-alive service: ${e.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BackendKeepAliveService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop keep-alive service: ${e.message}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            isServiceRunning = false
            requestTileUpdate()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isServiceRunning = true
        requestTileUpdate()
        return START_STICKY
    }

    override fun onDestroy() {
        isServiceRunning = false
        requestTileUpdate()
        super.onDestroy()
    }

    private fun requestTileUpdate() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, BackendQuickSettingsTileService::class.java)
            )
        } catch (_: Exception) {}
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Antigravity Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps local workspace runtime and sign-in active"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BackendKeepAliveService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Antigravity Workspace")
            .setContentText("Local engine & authentication active")
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .addAction(0, "Open", pendingIntent)
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }
}
