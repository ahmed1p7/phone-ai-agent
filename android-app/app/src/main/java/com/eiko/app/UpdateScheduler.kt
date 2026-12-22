package com.eiko.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * جدولة الفحص الدوري: كل 6 ساعات يفحص التطبيق القناة ويطلّع إشعار إن فيه تحديث.
 * والمجدول يُعاد جدولته بعد كل إقلاع للجهاز.
 */
object UpdateScheduler {

    const val ACTION_CHECK = "com.eiko.app.action.CHECK_UPDATE"
    private const val REQUEST_CODE = 4711

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + 60_000L,   // أول فحص بعد دقيقة من فتح التطبيق
            UpdateConfig.CHECK_INTERVAL_MS,
            pendingIntent(context)
        )
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, UpdateCheckReceiver::class.java).setAction(ACTION_CHECK)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
