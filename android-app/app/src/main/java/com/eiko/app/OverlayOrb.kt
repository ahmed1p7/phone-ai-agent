package com.eiko.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast

/**
 * Eiko-Dive القسم 1 — الزر العائم (Floating Orb) على نمط PhoneDive:
 * نقرة واحدة = تفعيل/إيقاف الاستماع الدائم (خدمة كلمة التنبيه «يا إيكو»
 * بالتعرف المحلي — WakeWordService). سحب = نقله في أي مكان على الشاشة.
 * ضغطة مطولة = فتح تطبيق إيكو.
 *
 * يحتاج صلاحية «العرض فوق التطبيقات» (SYSTEM_ALERT_WINDOW — تُطلب من
 * شاشة الأذونات). بلا صلاحية: يظهر تنبيه ويرجع بهدوء (لا انهياراً).
 *
 * كل شيء محلي: العلامة لا تتصل بأي شبكة — مجرد زر.
 */
object OverlayOrb {

    private var view: View? = null
    private var wm: WindowManager? = null

    val shown: Boolean get() = view != null

    /** هل يملك التطبيق صلاحية العرض فوق التطبيقات؟ */
    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** إظهار العلامة — ناجحة فقط إن كانت الصلاحية ممنوحة */
    fun show(context: Context) {
        if (!canDraw(context)) return
        if (view != null) return
        val ctx = context.applicationContext
        wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 320
        }
        val v = buildOrbView(ctx, params)
        view = v
        try {
            wm?.addView(v, params)
        } catch (_: Exception) {
            view = null
        }
    }

    /** إخفاء العلامة */
    fun hide(context: Context) {
        val v = view ?: return
        try {
            wm?.removeView(v)
        } catch (_: Exception) {
        }
        view = null
    }

    /**
     * تبديل الاستماع الدائم من العلامة — نفس منطق MainActivity.toggleWake:
     * يفحص صلاحية الميكروفون ونموذج Vosk ثم يبدأ/يوقف خدمة كلمة التنبيه.
     */
    fun toggleListening(context: Context) {
        val ctx = context.applicationContext
        if (WakeWordService.active) {
            WakeWordService.requestStop(ctx)
            Toast.makeText(ctx, R.string.orb_wake_stopped, Toast.LENGTH_SHORT).show()
            return
        }
        if (!WakeAudioPermission.granted(ctx)) {
            // من الخلفية لا يمكن طلب الصلاحية — نفتح التطبيق ليطلبها
            openApp(ctx)
            Toast.makeText(ctx, R.string.orb_permission_needed, Toast.LENGTH_LONG).show()
            return
        }
        if (WakeWordService.modelDir(ctx) == null) {
            openApp(ctx)
            Toast.makeText(ctx, R.string.orb_model_missing, Toast.LENGTH_LONG).show()
            return
        }
        WakeWordService.setEnabled(ctx, true)
        try {
            WakeWordService.requestStart(ctx)
            Toast.makeText(ctx, R.string.orb_wake_started, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(ctx, R.string.wake_start_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun openApp(context: Context) {
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    /** بناء منظر العلامة: دائرة + نقرة/سحب/ضغطة مطولة */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildOrbView(ctx: Context, params: WindowManager.LayoutParams): View {
        val size = (ctx.resources.displayMetrics.density * 56).toInt()
        val v = View(ctx)
        v.setBackgroundResource(R.drawable.orb_bg)
        v.contentDescription = ctx.getString(R.string.orb_desc)

        var rawX0 = 0f
        var rawY0 = 0f
        var paramsX0 = 0
        var paramsY0 = 0
        var moved = false
        v.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rawX0 = ev.rawX; rawY0 = ev.rawY
                    paramsX0 = params.x; paramsY0 = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val nx = paramsX0 + (ev.rawX - rawX0).toInt()
                    val ny = paramsY0 + (ev.rawY - rawY0).toInt()
                    if (nx != params.x || ny != params.y) {
                        params.x = nx; params.y = ny
                        moved = moved || (Math.abs(ev.rawX - rawX0) > 12 || Math.abs(ev.rawY - rawY0) > 12)
                        try { wm?.updateViewLayout(v, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        when {
                            ev.eventTime - ev.downTime > 700L -> openApp(ctx)      // ضغطة مطولة
                            else -> toggleListening(ctx)                           // نقرة
                        }
                    }
                    true
                }
                else -> false
            }
        }
        v.layoutParams = android.view.ViewGroup.LayoutParams(size, size)
        return v
    }
}
