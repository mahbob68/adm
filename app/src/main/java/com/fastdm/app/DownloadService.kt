package com.fastdm.app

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class DownloadService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    private val listener: () -> Unit = {
        val (activeCount, totalSpeed) = DownloadEngine.getActiveSummary()
        if (!DownloadEngine.hasActiveWork()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val text = if (activeCount > 0) {
                "در حال دانلود $activeCount فایل • ${formatSpeed(totalSpeed)}"
            } else {
                "در حال آماده‌سازی صف دانلود..."
            }
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    override fun onCreate() {
        super.onCreate()
        DownloadEngine.init(applicationContext)
        createChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FastDM::DownloadWakeLock").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
        DownloadEngine.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("دانلود منیجر در حال اجراست...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        if (!DownloadEngine.hasActiveWork()) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        DownloadEngine.removeListener(listener)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "دانلودهای فعال",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("دانلود منیجر پرسرعت")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val kb = bytesPerSec / 1024.0
        return if (kb >= 1024.0) String.format(Locale.US, "%.2f MB/s", kb / 1024.0)
        else String.format(Locale.US, "%.0f KB/s", kb)
    }

    companion object {
        private const val CHANNEL_ID = "fastdm_channel"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
