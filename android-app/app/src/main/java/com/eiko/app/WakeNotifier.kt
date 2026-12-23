package com.eiko.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * M3 — إشعار بسيط لتنبيه المستخدم عندما لا يستجيب وكيل Termux للأمر المسلَّم.
 * (منفصل عن خدمة كلمة التنبيه حتى يظهر بعد توقفها إن احتيج.)
 */
object WakeNotifier {

    private const val CHANNEL_ID = "eiko_wake_alerts"

    fun notifyAgentDown(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "تنبيهات كلمة التنبيه", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val pi = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            if (android.os.Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val builder = if (android.os.Build.VERSION.SDK_INT >= 26)
            Notification.Builder(context, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(context)
        val n = builder
            .setContentTitle("إيكو سمع كلمة التنبيه لكن الوكيل غير متصل")
            .setContentText("افتح Termux ونفّذ: python eiko.py --daemon-start")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { nm.notify(1003, n) } catch (_: Exception) {}
    }
}
