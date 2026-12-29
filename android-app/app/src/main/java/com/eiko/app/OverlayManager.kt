package com.eiko.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Eiko-Dive 1.3/2.1 — مدير العناصر العائمة والثيم: الكرة، شريط الخطوات،
 * شريحة المخاطر، وثلاثة ثيمات (داكن #0F1115/#1A1D23/#E6E8EB/#4F8CFF،
 * فاتح #FAFAFA/#2563EB، أسود AMOLED). صلاحية العرض فوق التطبيقات مطلوبة؛
 * بلاها لا تُضاف أي نافذة ويعمل التطبيق عادياً. كل شيء محلي.
 */
object OverlayManager {
    enum class Palette(
        val background: Int, val surface: Int, val text: Int, val textMuted: Int,
        val accent: Int, val danger: Int, val success: Int, val surfaceVariant: Int,
        val orbFill: Int, val orbStroke: Int,
    ) {
        DARK(
            background = Color.parseColor("#0F1115"), surface = Color.parseColor("#1A1D23"),
            text = Color.parseColor("#E6E8EB"), textMuted = Color.parseColor("#8A9099"),
            accent = Color.parseColor("#4F8CFF"), danger = Color.parseColor("#E5484D"),
            success = Color.parseColor("#30A46C"), surfaceVariant = Color.parseColor("#262A32"),
            orbFill = Color.parseColor("#D91A1D23"), orbStroke = Color.parseColor("#334F8CFF"),
        ),
        LIGHT(
            background = Color.parseColor("#FAFAFA"), surface = Color.parseColor("#FFFFFF"),
            text = Color.parseColor("#1A1A1A"), textMuted = Color.parseColor("#5F6368"),
            accent = Color.parseColor("#2563EB"), danger = Color.parseColor("#DC2626"),
            success = Color.parseColor("#16A34A"), surfaceVariant = Color.parseColor("#E8EAED"),
            orbFill = Color.parseColor("#CCFFFFFF"), orbStroke = Color.parseColor("#332563EB"),
        ),
        AMOLED(
            background = Color.parseColor("#000000"), surface = Color.parseColor("#0B0D10"),
            text = Color.parseColor("#E6E8EB"), textMuted = Color.parseColor("#7A8088"),
            accent = Color.parseColor("#4F8CFF"), danger = Color.parseColor("#E5484D"),
            success = Color.parseColor("#30A46C"), surfaceVariant = Color.parseColor("#16191E"),
            orbFill = Color.parseColor("#E60B0D10"), orbStroke = Color.parseColor("#334F8CFF"),
        );

        companion object {
            fun fromPrefs(prefs: SharedPreferences): Palette = when (prefs.getString("theme", "dark")) {
                "light" -> LIGHT
                "amoled" -> AMOLED
                else -> DARK
            }
        }
    }

    private const val PREFS = "eiko_prefs"
    private var wm: WindowManager? = null
    private var orb: FloatingOrbView? = null
    private var bar: FloatingBarView? = null
    private var risk: RiskSheet? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeTasks = AtomicInteger()
    private val decisionResult = AtomicReference<Boolean?>()

    fun canDraw(context: Context): Boolean =
        try { Settings.canDrawOverlays(context) } catch (_: Exception) { false }

    private fun palette(context: Context) =
        Palette.fromPrefs(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    fun applyTheme(context: Context) {
        val p = palette(context)
        orb?.colors = p; bar?.colors = p; risk?.colors = p
    }

    fun showOrb(context: Context) {
        if (!canDraw(context)) return
        val appContext = context.applicationContext
        mainHandler.post {
            try {
                if (orb != null) return@post
                val view = FloatingOrbView(appContext).apply {
                    colors = palette(appContext)
                    setActiveTasks(activeTasks.get())
                    onTap = { toggleBar(appContext) }
                    onDoubleTap = { DiveRuntime.toggleHandsFree(appContext) }
                    onPttStart = { DiveRuntime.pttStart(appContext) }
                    onPttStop = { DiveRuntime.pttStop(appContext) }
                }
                val params = overlayParams(Gravity.TOP or Gravity.START).apply {
                    x = 8; y = 320; width = dp(appContext, 48); height = dp(appContext, 48)
                }
                windowManager(appContext).addView(view, params)
                orb = view
            } catch (e: Exception) {
                DeviceControlService.log("العناصر العائمة: تعذر إظهار الكرة — ${e.message}")
            }
        }
    }

    fun hideOrb() {
        mainHandler.post {
            try { orb?.let { windowManager(it.context).removeView(it) } } catch (_: Exception) {}
            orb = null
        }
    }

    val orbShown: Boolean get() = orb != null

    fun setActiveTasks(count: Int) {
        activeTasks.set(count)
        mainHandler.post { orb?.setActiveTasks(count) }
    }

    fun setHandsFreeRing(enabled: Boolean) { mainHandler.post { orb?.setHandsFree(enabled) } }

    private fun toggleBar(context: Context) {
        if (bar != null) hideBar() else { Haptics.tap(context); showBar(context) }
    }

    fun showBar(context: Context) {
        if (!canDraw(context)) return
        val appContext = context.applicationContext
        mainHandler.post {
            try {
                if (bar != null) return@post
                val view = FloatingBarView(appContext).apply {
                    colors = palette(appContext)
                    onStop = { Haptics.reject(appContext); DiveRuntime.stopTask(); hideBar() }
                    onExpandToggle = { Haptics.tap(appContext) }
                }
                val params = overlayParams(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    y = dp(appContext, 96)
                    width = appContext.resources.displayMetrics.widthPixels - dp(appContext, 16)
                    height = dp(appContext, 56)
                }
                windowManager(appContext).addView(view, params)
                bar = view
            } catch (e: Exception) {
                DeviceControlService.log("العناصر العائمة: تعذر إظهار الشريط — ${e.message}")
            }
        }
    }

    fun hideBar() {
        mainHandler.post {
            try { bar?.let { windowManager(it.context).removeView(it) } } catch (_: Exception) {}
            bar = null
        }
    }

    val barShown: Boolean get() = bar != null

    fun updateStep(index: Int, total: Int, text: String, status: FloatingBarView.Status) {
        mainHandler.post { bar?.update(index, total, text, status) }
    }

    fun addStepLog(line: String) { mainHandler.post { bar?.addLogLine(line) } }

    /** شريحة تأكيد حاجبة حتى القرار أو المهلة. @return true إذا سمح المستخدم */
    fun confirmRisk(context: Context, title: String, message: String,
                    timeoutMs: Long = 10_000L): Boolean {
        val appContext = context.applicationContext
        if (!canDraw(appContext)) {
            DeviceControlService.log("الأمان: لا صلاحية عرض فوق التطبيقات — الإجراء الحساس مرفوض")
            return false
        }
        val latch = CountDownLatch(1)
        decisionResult.set(null)
        mainHandler.post {
            try {
                risk?.let { try { windowManager(appContext).removeView(it) } catch (_: Exception) {} }
                risk = null
                val view = RiskSheet(appContext).apply {
                    colors = palette(appContext)
                    bind(title, message)
                    this.timeoutMs = timeoutMs
                    onDecision = { allow -> decisionResult.set(allow); latch.countDown() }
                }
                windowManager(appContext).addView(view, overlayParamsFullScreen())
                risk = view
                Haptics.risk(appContext)
                view.present()
            } catch (e: Exception) {
                DeviceControlService.log("الأمان: تعذر إظهار شريحة المخاطر — ${e.message}")
                decisionResult.set(false)
                latch.countDown()
            }
        }
        val decided = try { latch.await(timeoutMs + 1500L, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { false }
        mainHandler.post {
            try { risk?.let { windowManager(appContext).removeView(it) } } catch (_: Exception) {}
            risk = null
        }
        return decided && (decisionResult.get() == true)
    }

    private fun windowManager(context: Context): WindowManager =
        wm ?: (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).also { wm = it }

    private fun overlayParams(gravity: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }

    private fun overlayParamsFullScreen(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun hideAll() { hideBar(); hideOrb() }
}
