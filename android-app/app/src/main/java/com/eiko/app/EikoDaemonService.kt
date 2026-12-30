package com.eiko.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat

/**
 * Eiko-Dive 3.2 — خدمة البقاء الدائمة بلا Termux: إشعار دائم «إيكو يعمل»،
 * PARTIAL_WAKE_LOCK يبقي بايثون والنموذج حيين مع إطفاء الشاشة،
 * START_STICKY، وRestartWorker (WorkManager) بعد المسح من Recent.
 * startForegroundService لا startService (يُلزم على targetSdk 35).
 */
class EikoDaemonService : Service() {
    companion object {
        const val CHANNEL_ID = "eiko_daemon"
        const val NOTIFICATION_ID = 2
        const val ACTION_STOP = "com.eiko.app.action.DAEMON_STOP"

        @Volatile var active = false
            private set
        @Volatile var wakeLockHeld = false
            private set

        fun requestStart(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, EikoDaemonService::class.java))
            } catch (e: Exception) { DeviceControlService.log("خدمة البقاء: ${e.message}") }
        }

        fun statusJson() = org.json.JSONObject()
            .put("ok", active).put("wake_lock", wakeLockHeld)
            .put("worker", PyWorkerService.running).put("model", LlamaServerLauncher.status)
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            createChannel()
            startForegroundWithNotification()
            acquireWakeLock()
            active = true
            DeviceControlService.log("خدمة البقاء: تعمل (إشعار دائم + قفل إيقاظ جزئي)")
        } catch (e: Throwable) {
            // لا تدع فشل الإشعار/القفل يوقف التطبيق عند الفتح — سجّل واستمر
            try { DeviceControlService.log("خدمة البقاء: تحذير بدء — ${e.javaClass.simpleName}: ${e.message}") } catch (_: Throwable) {}
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (!PyWorkerService.running) {
            try { PyWorkerService.requestStart(this) } catch (_: Throwable) {}
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DeviceControlService.log("خدمة البقاء: أُزيل التطبيق من Recent — إعادة جدولة خلال 1.5 ثانية")
        RestartWorker.schedule(this)
        super.onTaskRemoved(rootIntent)
    }

    private fun startForegroundWithNotification() {
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION_ID, n)
        } catch (e: Throwable) {
            try { startForeground(NOTIFICATION_ID, n) } catch (e2: Throwable) {
                DeviceControlService.log("خدمة البقاء: تعذر الإشعار الأمامي — ${e2.message}")
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, EikoDaemonService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat_update)
            .setContentTitle(getString(R.string.daemon_notification_title))
            .setContentText(getString(R.string.daemon_notification_text))
            .setOngoing(true).setPriority(Notification.PRIORITY_LOW).setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.daemon_notification_stop), stop)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val m = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (m.getNotificationChannel(CHANNEL_ID) != null) return
        m.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            getString(R.string.daemon_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.daemon_channel_desc); setShowBadge(false)
        })
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Eiko:daemon")
            wl.setReferenceCounted(false)
            wl.acquire()
            wakeLock = wl; wakeLockHeld = true
        } catch (e: Exception) { DeviceControlService.log("قفل الإيقاظ: ${e.message}") }
    }

    private fun stopAll() {
        active = false
        try { PyWorkerService.requestStop(this) } catch (_: Exception) {}
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null; wakeLockHeld = false
        stopForeground(true); stopSelf()
        DeviceControlService.log("خدمة البقاء: أُوقفت")
    }

    override fun onDestroy() {
        active = false
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null; wakeLockHeld = false
        super.onDestroy()
    }
}
