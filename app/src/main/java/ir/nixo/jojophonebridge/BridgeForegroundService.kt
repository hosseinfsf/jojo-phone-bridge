package ir.nixo.jojophonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Visible foreground service while consent is active; stops itself when consent expires. */
class BridgeForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { RelayClient.stop(); BridgeState.consent.revoke(); stopSelf(); return START_NOT_STICKY }
        val notification = buildNotification(this, DEFAULT_TEXT)
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification)
        Thread {
            while (BridgeState.consent.active()) Thread.sleep(5_000)
            stopSelf()
        }.apply { isDaemon = true }.start()
        return START_NOT_STICKY
    }
    companion object {
        const val CHANNEL = "bridge"
        const val ACTION_STOP = "ir.nixo.jojophonebridge.STOP"
        const val NOTIFICATION_ID = 1
        const val DEFAULT_TEXT = "فقط مرورگر — برای توقف بزنید"

        fun buildNotification(context: Context, text: String): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jojo Phone Bridge", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(context, 1,
                Intent(context, BridgeForegroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE)
            val open = PendingIntent.getActivity(context, 2,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(context, CHANNEL)
                .setContentIntent(open)
                .setContentTitle("Jojo Phone Bridge فعال است")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .addAction(Notification.Action.Builder(null, "توقف", stop).build())
                .setOngoing(true).build()
        }

        /** Update the ongoing notification text (e.g. Snapshot countdown while Chrome is in front). */
        fun updateText(context: Context, text: String) {
            context.getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(context, text))
        }
    }
}
