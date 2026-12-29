package com.eiko.app

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Eiko-Dive 3.4 — عامل إعادة التشغيل: عند مسح التطبيق من Recent تقتل One UI
 * الخدمة. WorkManager يبقى حياً بعد المسح، فنطلب منه إعادة تشغيل الخدمة
 * خلال 1-2 ثانية — جدولة نظامية معلنة لا بثّ خفي.
 */
class RestartWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object {
        const val UNIQUE_NAME = "eiko_restart_worker"
        const val DELAY_MS = 1500L

        fun schedule(context: Context) {
            try {
                val req = androidx.work.OneTimeWorkRequestBuilder<RestartWorker>()
                    .setInitialDelay(DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS).build()
                androidx.work.WorkManager.getInstance(context)
                    .enqueueUniqueWork(UNIQUE_NAME,
                        androidx.work.ExistingWorkPolicy.REPLACE, req)
            } catch (e: Exception) { DeviceControlService.log("إعادة التشغيل: ${e.message}") }
        }
    }

    override fun doWork(): Result = try {
        EikoDaemonService.requestStart(applicationContext)
        Result.success()
    } catch (e: Exception) { Result.retry() }
}
