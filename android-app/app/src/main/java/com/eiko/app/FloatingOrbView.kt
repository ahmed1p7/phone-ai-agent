package com.eiko.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Eiko-Dive 1.3 — الكرة العائمة: نقرة = شريط المهام، ضغط مطول = PTT (توهج
 * نبضي)، نقرة مزدوجة = الوضع الحُر، سحب = التصاق بالحافة. 48dp تنكمش إلى
 * 40dp في الخمول، وشارة عدد المهام النشطة.
 */
class FloatingOrbView(context: Context) : View(context) {
    var orbSizeDp = 48f
        set(value) { field = value; updateSize() }
    var idleSizeDp = 40f
    var idleShrinkMs = 5000L
    var colors: OverlayManager.Palette = OverlayManager.Palette.DARK
        set(value) { field = value; invalidate() }

    private val density = context.resources.displayMetrics.density
    private var currentDp = orbSizeDp
    private var targetDp = orbSizeDp

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handler = Handler(Looper.getMainLooper())
    private var idleRunnable: Runnable? = null
    private var pulseRunnable: Runnable? = null
    private var pulsePhase = 0f
    private var activeTasks = 0
    private var pttActive = false
    private var handsFree = false

    private var downX = 0f; private var downY = 0f
    private var lastMoveX = 0f; private var lastMoveY = 0f
    private var dragging = false
    private var longPressFired = false
    private var lastTapAt = 0L
    private var longPressRunnable: Runnable? = null

    var onTap: (() -> Unit)? = null
    var onDoubleTap: (() -> Unit)? = null
    var onPttStart: (() -> Unit)? = null
    var onPttStop: (() -> Unit)? = null

    init {
        fillPaint.style = Paint.Style.FILL
        glowPaint.style = Paint.Style.FILL
        badgePaint.style = Paint.Style.FILL
        badgeTextPaint.style = Paint.Style.FILL
        badgeTextPaint.textAlign = Paint.Align.CENTER
        badgeTextPaint.color = Color.WHITE
        badgeTextPaint.isFakeBoldText = true
        ringPaint.style = Paint.Style.STROKE
        ringPaint.strokeWidth = 2f * density
        updateSize()
    }

    private fun updateSize() {
        val px = (currentDp * density).toInt()
        if (px > 0) layoutParams = layoutParams?.apply { width = px; height = px }
        requestLayout(); invalidate()
    }

    fun setActiveTasks(count: Int) { activeTasks = count; invalidate() }

    fun setPtt(active: Boolean) {
        pttActive = active
        if (active) { noteInteraction(); startPulse(); onPttStart?.invoke() }
        else { stopPulse(); invalidate(); onPttStop?.invoke() }
    }

    fun setHandsFree(enabled: Boolean) { handsFree = enabled; invalidate() }

    private fun startPulse() {
        stopPulse()
        val r = object : Runnable {
            override fun run() {
                pulsePhase = (pulsePhase + 0.08f) % 1f
                invalidate()
                handler.postDelayed(this, 40L)
            }
        }
        pulseRunnable = r
        handler.post(r)
    }

    private fun stopPulse() { pulseRunnable?.let { handler.removeCallbacks(it) }; pulseRunnable = null }

    fun noteInteraction() {
        idleRunnable?.let { handler.removeCallbacks(it) }
        targetDp = orbSizeDp
        animateSize()
        val r = object : Runnable { override fun run() { targetDp = idleSizeDp; animateSize() } }
        idleRunnable = r
        handler.postDelayed(r, idleShrinkMs)
    }

    private fun animateSize() {
        if (abs(currentDp - targetDp) < 0.5f) { currentDp = targetDp; updateSize(); return }
        currentDp += (targetDp - currentDp) * 0.35f
        updateSize()
        handler.postDelayed({ animateSize() }, 16L)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val cx = w / 2f; val cy = h / 2f; val radius = min(w, h) / 2f

        if (pttActive) {
            val gr = radius * (1.35f + 0.18f * pulsePhase)
            glowPaint.shader = RadialGradient(cx, cy, gr,
                intArrayOf((colors.accent and 0x00FFFFFF) or (0x99 shl 24),
                    (colors.accent and 0x00FFFFFF) or (0x22 shl 24), Color.TRANSPARENT),
                floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, gr, glowPaint)
            glowPaint.shader = null
        }

        fillPaint.color = colors.orbFill
        canvas.drawCircle(cx, cy, radius * 0.94f, fillPaint)
        fillPaint.style = Paint.Style.STROKE
        fillPaint.strokeWidth = 1.5f * density
        fillPaint.color = colors.orbStroke
        canvas.drawCircle(cx, cy, radius * 0.94f, fillPaint)
        fillPaint.style = Paint.Style.FILL

        fillPaint.color = if (pttActive || handsFree) colors.accent else colors.text
        canvas.drawCircle(cx, cy, radius * 0.26f, fillPaint)

        if (handsFree) {
            ringPaint.color = (colors.accent and 0x00FFFFFF) or (0x88 shl 24)
            canvas.drawCircle(cx, cy, radius * 0.78f, ringPaint)
        }

        if (activeTasks > 0) {
            val badgeR = radius * 0.42f
            val bx = cx + radius * 0.62f
            val by = cy - radius * 0.62f
            badgePaint.color = colors.danger
            canvas.drawCircle(bx, by, badgeR, badgePaint)
            badgeTextPaint.textSize = badgeR * 1.05f
            val label = if (activeTasks > 9) "9+" else activeTasks.toString()
            canvas.drawText(label, bx, by - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f, badgeTextPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX; downY = event.rawY
                lastMoveX = event.rawX; lastMoveY = event.rawY
                dragging = false; longPressFired = false
                noteInteraction(); scheduleLongPress()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX; val dy = event.rawY - downY
                if (!dragging && sqrt(dx * dx + dy * dy) > 8 * density) {
                    dragging = true; cancelOrbLongPress()
                    if (pttActive) setPtt(false)
                }
                if (dragging) {
                    moveBy(event.rawX - lastMoveX, event.rawY - lastMoveY)
                    lastMoveX = event.rawX; lastMoveY = event.rawY
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelOrbLongPress()
                if (pttActive) { setPtt(false); return true }
                if (!dragging && !longPressFired) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastTapAt < 320L) { lastTapAt = 0L; onDoubleTap?.invoke() }
                    else {
                        lastTapAt = now
                        handler.postDelayed({ if (lastTapAt == now) onTap?.invoke() }, 340L)
                    }
                }
                if (dragging) snapToEdge()
                return true
            }
            MotionEvent.ACTION_CANCEL -> { cancelOrbLongPress(); if (pttActive) setPtt(false); return true }
        }
        return super.onTouchEvent(event)
    }

    private fun scheduleLongPress() {
        cancelOrbLongPress()
        val r = Runnable { longPressFired = true; setPtt(true) }
        longPressRunnable = r
        handler.postDelayed(r, 420L)
    }

    private fun cancelOrbLongPress() {
        longPressRunnable?.let { handler.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun moveBy(dx: Float, dy: Float) {
        val lp = layoutParams as? android.view.WindowManager.LayoutParams ?: return
        lp.x += dx.toInt(); lp.y += dy.toInt()
        try {
            (context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)
                ?.updateViewLayout(this, lp)
        } catch (_: Exception) {}
    }

    fun snapToEdge() {
        val lp = layoutParams as? android.view.WindowManager.LayoutParams ?: return
        val dm = context.resources.displayMetrics
        val midX = lp.x + (currentDp * density / 2f)
        lp.x = if (midX < dm.widthPixels / 2f) 8 else (dm.widthPixels - lp.width - 8)
        lp.y = lp.y.coerceIn(0, (dm.heightPixels - lp.height).coerceAtLeast(0))
        try {
            (context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)
                ?.updateViewLayout(this, lp)
        } catch (_: Exception) {}
    }

    override fun onDetachedFromWindow() {
        stopPulse(); handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }
}
