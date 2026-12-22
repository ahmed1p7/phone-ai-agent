package com.eiko.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * يستقبل تنبيه المجدول (وإقلاع الجهاز) ويشغّل فحص التحديث في الخلفية.
 */
class UpdateCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> UpdateScheduler.schedule(app)
            UpdateScheduler.ACTION_CHECK -> {}
            else -> return
        }

        val pending = goAsync()
        UpdateChecker.check(force = false) { result ->
            result.onSuccess { info ->
                if (info != null) {
                    Log.i("EikoUpdate", "يوجد تحديث متاح: " + info.versionName)
                    UpdateNotifier.show(app, info)
                }
            }
            result.onFailure { Log.w("EikoUpdate", "فشل الفحص المجدول", it) }
            pending.finish()
        }
    }
}
