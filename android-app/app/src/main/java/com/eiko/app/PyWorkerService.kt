package com.eiko.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/**
 * Eiko-Dive 3.1 — عامل بايثون: Chaquopy يشغّل CPython 3.11 مضمّناً داخل APK
 * بلا Termux وبلا شبكة، في عملية منفصلة :pyworker حتى لا تتجمد الواجهة ولو
 * علّق السكربت. المصدر واحد: ملفات termux العربية (py) تُنسخ عند البناء (syncEikoPython).
 */
class PyWorkerService : Service() {
    companion object {
        const val CHANNEL_ID = "eiko_worker"
        const val NOTIFICATION_ID = 4
        const val ACTION_STOP = "com.eiko.app.action.WORKER_STOP"

        @Volatile var running = false
            private set
        @Volatile var lastError = ""
            private set

        fun requestStart(context: Context) {
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    context, Intent(context, PyWorkerService::class.java))
            } catch (e: Exception) { DeviceControlService.log("عامل بايثون: ${e.message}") }
        }

        fun requestStop(context: Context) {
            context.startService(Intent(context, PyWorkerService::class.java).setAction(ACTION_STOP))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() { super.onCreate(); createChannel() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopWorker(); stopSelf(); return START_NOT_STICKY }
        startForegroundWithNotification()
        startPython()
        return START_STICKY
    }

    private fun startForegroundWithNotification() {
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION_ID, n)
        } catch (e: Throwable) {
            // احتياط: بعض الأنظمة ترفض النوع المdeclared — نبقى أماميين بالنوع العام
            try { startForeground(NOTIFICATION_ID, n) } catch (e2: Throwable) {
                DeviceControlService.log("عامل بايثون: تعذر الإشعار الأمامي — ${e2.message}")
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, PyWorkerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.worker_notification_title))
            .setContentText(getString(R.string.worker_notification_text))
            .setOngoing(true).setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.worker_notification_stop), stop)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val m = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (m.getNotificationChannel(CHANNEL_ID) != null) return
        m.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            getString(R.string.worker_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.worker_channel_desc); setShowBadge(false)
        })
    }

    private fun startPython() {
        try {
            java.io.File(filesDir, "eiko-token").writeText(AuthToken.get(this), Charsets.UTF_8)
            if (!Python.isStarted()) Python.start(AndroidPlatform(this))
            Python.getInstance().getModule("eiko_embed").callAttr("start", this)
            running = true; lastError = ""
            DeviceControlService.log("عامل بايثون: الوكيل يعمل داخل التطبيق (127.0.0.1:8090)")
            Thread({
                val ok = LlamaServerLauncher.start(this)
                if (!ok) DeviceControlService.log("النموذج غير جاهز (${LlamaServerLauncher.status}) — الصوت يعمل")
            }, "eiko-llama-start").start()
        } catch (e: Throwable) {
            // الطرفية (PyException أو خطأ تحميل مثل UnsatisfiedLinkError): نسجّل
            // السبب ونوقف الخدمة بهدوء بدل انهيار العملية وحلقة «التطبيق يتوقف».
            running = false
            lastError = "${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
            try { DeviceControlService.log("عامل بايثون: تعذر البدء — $lastError") } catch (_: Throwable) {}
            stopForeground(true)
            stopSelf()
        }
    }

    private fun stopWorker() {
        running = false
        try { LlamaServerLauncher.stop() } catch (_: Exception) {}
        DeviceControlService.log("عامل بايثون: أُوقف")
    }

    override fun onDestroy() { stopWorker(); super.onDestroy() }
}
