package com.example.nova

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
import androidx.core.app.NotificationCompat
import com.example.MainActivity

/**
 * خدمة أمامية بتخلي NOVA جاهز في الخلفية: إشعار واضح + زرار إيقاف.
 * مفيش أي تنفيذ بيحصل من غير أمر من المستخدم.
 */
class NovaService : Service() {

    companion object {
        private const val TAG = "NovaService"
        const val ACTION_STOP = "com.example.nova.action.STOP_ALIVE"
        const val CHANNEL_ID = "nova_alive"
        const val NOTIF_ID = 4243

        fun start(context: Context) {
            val intent = Intent(context, NovaService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                NovaBus.log("WARN", "مش قادر أشغّل خدمة الخلفية: ${e.message ?: "خطأ"}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, NovaService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            NovaBus.log("WARN", "المستخدم وقف خدمة الخلفية.")
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            NovaBus.log("WARN", "الإشعار الدائم مش شغال: ${e.message ?: "خطأ"}")
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NOVA AI — جاهز في الخلفية",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "إشعار ثابت يوضح إن NOVA جاهز لأوامرك" }
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            11,
            Intent(this, NovaService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NOVA AI جاهز")
            .setContentText("افتح التطبيق واكتب أو اتكلم. مفيش تنفيذ من غير أمرك.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "إيقاف", stop)
            .build()
    }
}
