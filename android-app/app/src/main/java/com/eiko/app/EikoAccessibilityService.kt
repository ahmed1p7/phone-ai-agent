package com.eiko.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Eiko-Dive 1.2 — خصائص إمكانية الوصول للغوص، مركّبة داخل الخدمة المسجّلة
 * نفسها (DeviceControlService) حتى لا يفقد المستخدم تفعيلها عند التحديث:
 *   1) Volume-Down المطوّل = Push-to-Talk بلا لمس الشاشة.
 *   2) لمس المستخدم أثناء مهمة يلغي الأتمتة (لمسات المنفّذ مستثناة 400ms).
 */
class EikoAccessibilityService(private val host: Host) {

    interface Host {
        fun pttStart()
        fun pttStop()
        fun onUserTouch()
        val volumePttEnabled: Boolean
        val taskRunning: Boolean
    }

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var lastInjectedAt = 0L
    @Volatile private var volumeDownAt = 0L
    @Volatile private var pttFromVolume = false
    private var longPressRunnable: Runnable? = null

    fun markInjected() { lastInjectedAt = SystemClock.uptimeMillis() }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (!host.volumePttEnabled) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) { volumeDownAt = SystemClock.uptimeMillis(); scheduleLongPress() }
                return true
            }
            KeyEvent.ACTION_UP -> {
                cancelLongPress()
                if (pttFromVolume) { pttFromVolume = false; host.pttStop() }
                return true
            }
        }
        return false
    }

    private fun scheduleLongPress() {
        cancelLongPress()
        val r = Runnable {
            if (SystemClock.uptimeMillis() - volumeDownAt >= 450L) { pttFromVolume = true; host.pttStart() }
        }
        longPressRunnable = r
        handler.postDelayed(r, 500L)
    }

    private fun cancelLongPress() {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
    }

    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                if (host.taskRunning && SystemClock.uptimeMillis() - lastInjectedAt > 400L) {
                    DeviceControlService.log("الأمان: لمس يدوي أثناء المهمة — إلغاء الأتمتة")
                    host.onUserTouch()
                }
            }
        }
    }

    fun release() { cancelLongPress(); handler.removeCallbacksAndMessages(null) }
}
