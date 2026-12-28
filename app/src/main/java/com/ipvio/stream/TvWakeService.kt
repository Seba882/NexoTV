package com.ipvio.stream

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Fire TV only. The :wake process has no catalogue, player, polling loop or wake lock.
 * The main process owns the setting and rechecks it on every wake before opening the UI.
 */
class TvWakeService : Service() {
    private var monitor: TvWakeMonitor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (monitor != null) return START_STICKY
        try {
            val label = getString(R.string.tv_wake_listener)
            val channel = "tv_wake"
            if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                    NotificationChannel(channel, label, NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(this, channel)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(label)
                .setContentIntent(open)
                .setOngoing(true)
                .setSilent(true)
                .build()
            startForeground(4720, notification)
            monitor = TvWakeMonitor(applicationContext).also { it.start() }
        } catch (_: Exception) {
            sendBroadcast(Intent(this, TvWakeReceiver::class.java).setAction(TvWakeReceiver.FALLBACK))
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        monitor?.stop()
        monitor = null
        super.onDestroy()
    }
}
