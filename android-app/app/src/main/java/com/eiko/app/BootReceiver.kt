package com.eiko.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Eiko-Dive 3.3 — التشغيل بعد إعادة تشغيل الهاتف: يستمع إلى
 * ACTION_BOOT_COMPLETED ويستدعي startForegroundService فقط — لا startActivity
 * (أندرويد 10+ يحظر بدء الأنشطة من الخلفية).
 * قيد نظام لا يمكن تجاوزه شرعياً: أندرويد 8+ لا يوصل بث الإقلاع لتطبيق لم
 * يُفتح أبداً — أول فتح يدوي إلزامي، وبعده يعمل كل شيء تلقائياً.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("eiko_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("setup_done", false)) return
        if (!prefs.getBoolean("autostart_enabled", true)) return
        try { EikoDaemonService.requestStart(context) }
        catch (e: Exception) { DeviceControlService.log("الإقلاع: ${e.message}") }
    }
}
