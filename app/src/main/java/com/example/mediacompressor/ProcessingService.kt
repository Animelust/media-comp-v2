package com.example.mediacompressor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Holds foreground priority while the ViewModel runs a user-requested media conversion.
 * The ViewModel still owns the work, so process death can interrupt a batch; durable work scheduling
 * is a separate architectural improvement. Android may also time-limit media-processing services.
 */
class ProcessingService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Compression", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Compressing media")
            .setContentText("Keep the app open for the fastest results")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
        val serviceType = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        startForeground(NOTIFICATION_ID, notification, serviceType)
        return START_NOT_STICKY
    }

    /** Android 15+ callback for the platform's foreground-service time budget. */
    override fun onTimeout(startId: Int, foregroundServiceType: Int) {
        onProcessingTimeout?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null
    companion object {
        @Volatile var onProcessingTimeout: (() -> Unit)? = null
        const val CHANNEL_ID = "compression"
        const val NOTIFICATION_ID = 1
    }
}
