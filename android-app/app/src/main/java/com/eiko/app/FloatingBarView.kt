package com.eiko.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Eiko-Dive 1.3 — شريط الخطوات الحية: 56dp أسفل الشاشة، مؤشر نابض، نص
 * «الخطوة 3 من 8: …»، زر Stop أحمر 40dp، وتوسيع لسجل الخطوات الكامل.
 */
class FloatingBarView(context: Context) : View(context) {
    var collapsedHeightDp = 56f
    var maxExpandedHeightDp = 240f
    var colors: OverlayManager.Palette = OverlayManager.Palette.DARK
        set(value) { field = value; invalidate() }

    enum class Status { IDLE, WORKING, DONE, ERROR }

    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stopIconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var stepText = ""
    private var stepIndex = 0
    private var stepTotal = 0
    private var status = Status.IDLE
    private var expanded = false
    private val stepLog = ArrayList<String>()
    private var pulse = 0f
    private val handler = Handler(Looper.getMainLooper())
    private var pulseRunnable: Runnable? = null
    private val stopRect = RectF()
    private val expandRect = RectF()

    var onStop: (() -> Unit)? = null
    var onExpandToggle: ((Boolean) -> Unit)? = null

    init {
        bgPaint.style = Paint.Style.FILL
        textPaint.textSize = 14f * density
        smallTextPaint.textSize = 11f * density
        stopIconPaint.style = Paint.Style.STROKE
        stopIconPaint.strokeWidth = 2.2f * density
        chevronPaint.style = Paint.Style.STROKE
    }

    fun update(index: Int, total: Int, text: String, newStatus: Status) {
        stepIndex = index; stepTotal = total; stepText = text; status = newStatus
        if (text.isNotBlank()) {
            stepLog.add(0, "الخطوة $index: $text")
            while (stepLog.size > 30) stepLog.removeAt(stepLog.size - 1)
        }
        applyHeight()
        if (newStatus == Status.WORKING) startPulse() else stopPulse()
        invalidate()
    }

    fun addLogLine(line: String) {
        if (line.isBlank()) return
        stepLog.add(0, line)
        while (stepLog.size > 30) stepLog.removeAt(stepLog.size - 1)
        if (expanded) { applyHeight(); invalidate() }
    }

    fun setExpanded(value: Boolean) {
        expanded = value; applyHeight(); onExpandToggle?.invoke(value); invalidate()
    }

    private fun applyHeight() {
        val lp = layoutParams ?: return
        val h = if (expanded) (collapsedHeightDp + 20 + min(stepLog.size, 6) * 26).coerceAtMost(maxExpandedHeightDp)
        else collapsedHeightDp
        lp.height = (h * density).toInt()
        try {
            (context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)
                ?.updateViewLayout(this, lp)
        } catch (_: Exception) {}
        requestLayout()
    }

    private fun startPulse() {
        stopPulse()
        val r = object : Runnable {
            override fun run() {
                pulse = (pulse + 0.06f) % 1f
                invalidate()
                handler.postDelayed(this, 50L)
            }
        }
        pulseRunnable = r
        handler.post(r)
    }

    private fun stopPulse() { pulseRunnable?.let { handler.removeCallbacks(it) }; pulseRunnable = null }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val radius = 16f * density
        bgPaint.color = colors.surface
        canvas.drawRoundRect(RectF(0f, 0f, w, h), radius, radius, bgPaint)

        val pad = 12f * density
        val dotCx = pad + 7f * density
        val dotCy = (collapsedHeightDp * density) / 2f

        dotPaint.color = when (status) {
            Status.WORKING -> {
                val alpha = (110 + 145 * (0.5f + 0.5f * kotlin.math.sin(pulse * 6.283f))).toInt()
                (colors.accent and 0x00FFFFFF) or (alpha shl 24)
            }
            Status.DONE -> colors.success
            Status.ERROR -> colors.danger
            Status.IDLE -> colors.textMuted
        }
        canvas.drawCircle(dotCx, dotCy, 6f * density, dotPaint)

        textPaint.color = colors.text
        val textLeft = dotCx + 14f * density
        val textRight = w - 108f * density
        val label = if (stepTotal > 0) {
            if (stepText.isBlank()) "الخطوة $stepIndex من $stepTotal"
            else "الخطوة $stepIndex من $stepTotal: $stepText"
        } else stepText
        drawEllipsized(canvas, label, textPaint, textLeft, textRight,
            dotCy - (textPaint.descent() + textPaint.ascent()) / 2f)

        val chevCx = w - 78f * density
        expandRect.set(chevCx - 18f * density, dotCy - 18f * density,
            chevCx + 18f * density, dotCy + 18f * density)
        chevronPaint.color = colors.textMuted
        chevronPaint.strokeWidth = 2f * density
        val dir = if (expanded) -1f else 1f
        val path = android.graphics.Path().apply {
            moveTo(chevCx - 6f * density, dotCy - dir * 4f * density)
            lineTo(chevCx, dotCy + dir * 4f * density)
            lineTo(chevCx + 6f * density, dotCy - dir * 4f * density)
        }
        canvas.drawPath(path, chevronPaint)

        val stopCx = w - 34f * density
        val stopR = 20f * density
        stopRect.set(stopCx - stopR, dotCy - stopR, stopCx + stopR, dotCy + stopR)
        stopPaint.color = colors.danger
        canvas.drawCircle(stopCx, dotCy, stopR, stopPaint)
        stopIconPaint.color = 0xFFFFFFFF.toInt()
        val sq = 7f * density
        canvas.drawRect(stopCx - sq, dotCy - sq, stopCx + sq, dotCy + sq, stopIconPaint)

        if (expanded) {
            var y = collapsedHeightDp * density + 14f * density
            smallTextPaint.color = colors.textMuted
            for (i in 0 until min(stepLog.size, 6)) {
                drawEllipsized(canvas, stepLog[i], smallTextPaint, pad, w - pad, y)
                y += 26f * density
            }
        }
    }

    private fun drawEllipsized(canvas: Canvas, text: String, paint: Paint,
                                left: Float, right: Float, baselineY: Float) {
        val maxW = right - left
        if (maxW <= 0) return
        var shown = text
        if (paint.measureText(shown) > maxW) {
            while (shown.isNotEmpty() && paint.measureText("$shown…") > maxW) shown = shown.dropLast(1)
            shown = "$shown…"
        }
        canvas.drawText(shown, left, baselineY, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                if (stopRect.contains(event.x, event.y)) { onStop?.invoke(); return true }
                if (expandRect.contains(event.x, event.y)) { setExpanded(!expanded); return true }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopPulse(); handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }
}
