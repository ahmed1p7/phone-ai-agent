package com.eiko.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Eiko-Dive 1.2 — ودجت الشاشة الرئيسية: ميكروفون (PTT) + وضع حُر + فتح التطبيق. */
class EikoWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_MIC = "com.eiko.app.action.WIDGET_MIC"
        const val ACTION_HANDS_FREE = "com.eiko.app.action.WIDGET_HANDS_FREE"

        fun update(context: Context, manager: AppWidgetManager, ids: IntArray) {
            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_eiko)
                views.setOnClickPendingIntent(R.id.widget_open,
                    pending(context, Intent(context, MainActivity::class.java), 1))
                views.setOnClickPendingIntent(R.id.widget_mic,
                    pending(context, Intent(context, EikoWidget::class.java).setAction(ACTION_MIC), 2))
                views.setOnClickPendingIntent(R.id.widget_hands_free,
                    pending(context, Intent(context, EikoWidget::class.java).setAction(ACTION_HANDS_FREE), 3))
                views.setTextViewText(R.id.widget_status,
                    if (DiveRuntime.handsFree) "الوضع الحر: يعمل" else "إيكو جاهز")
                try { manager.updateAppWidget(id, views) } catch (_: Exception) {}
            }
        }

        private fun pending(context: Context, intent: Intent, code: Int): PendingIntent =
            PendingIntent.getBroadcast(context, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        update(context, appWidgetManager, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        super.onReceive(context, intent)
        when (intent?.action) {
            ACTION_MIC -> { DiveRuntime.queueCommand(null); DiveRuntime.pttStart(context) }
            ACTION_HANDS_FREE -> {
                DiveRuntime.toggleHandsFree(context)
                val manager = AppWidgetManager.getInstance(context)
                update(context, manager, manager.getAppWidgetIds(
                    android.content.ComponentName(context, EikoWidget::class.java)))
            }
        }
    }
}
