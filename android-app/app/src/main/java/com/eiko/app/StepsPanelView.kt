package com.eiko.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/**
 * Eiko-Dive 2.3 — لوحة الخطوات: Bottom Sheet بارتفاع 70%، خلفية السطح
 * الداكن وزوايا علوية 24dp، شريط تقدم أعلى، وخط زمني (دائرة حالة + نص
 * الخطوة + المدة ms + توسيع التفاصيل).
 */
class StepsPanelView(context: Context) : View(context) {
    enum class StepStatus { PENDING, WORKING, DONE, ERROR }
    data class Step(val index: Int, val text: String, val durationMs: Long = 0,
                    val status: StepStatus = StepStatus.PENDING, val detail: String = "")

    var colors: OverlayManager.Palette = OverlayManager.Palette.DARK
        set(value) { field = value; invalidate() }

    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val progressBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val steps = ArrayList<Step>()
    private var title = ""
    private var progress = 0f
    private var expandedIndex = -1
    private var scrollY = 0f
    private var contentHeight = 0f
    private var pulse = 0f
    private val handler = Handler(Looper.getMainLooper())
    private var pulseRunnable: Runnable? = null
    private val closeRect = RectF()

    var onClose: (() -> Unit)? = null

    init {
        titlePaint.textSize = 18f * density; titlePaint.isFakeBoldText = true
        textPaint.textSize = 14f * density
        mutedPaint.textSize = 12f * density
        progressPaint.style = Paint.Style.FILL
        progressBgPaint.style = Paint.Style.FILL
        ringPaint.style = Paint.Style.STROKE; ringPaint.strokeWidth = 2f * density
        linePaint.style = Paint.Style.STROKE; linePaint.strokeWidth = 1.5f * density
    }

    fun bind(taskTitle: String) {
        title = taskTitle; steps.clear(); expandedIndex = -1; scrollY = 0f; progress = 0f; invalidate()
    }

    fun addStep(step: Step) { steps.add(step); invalidate() }

    fun updateStep(index: Int, status: StepStatus, durationMs: Long = 0, detail: String = "") {
        val existing = steps.firstOrNull { it.index == index }
        if (existing == null) steps.add(Step(index, "", durationMs, status, detail))
        else {
            val i = steps.indexOf(existing)
            steps[i] = existing.copy(status = status, durationMs = durationMs, detail = detail)
        }
        progress = if (steps.isEmpty()) 0f
        else steps.count { it.status == StepStatus.DONE }.toFloat() / steps.size
        if (status == StepStatus.WORKING) startPulse() else stopPulse()
        invalidate()
    }

    fun setProgress(done: Int, total: Int) {
        progress = if (total <= 0) 0f else done.toFloat() / total
        invalidate()
    }

    private fun startPulse() {
        stopPulse()
        val r = object : Runnable {
            override fun run() {
                pulse = (pulse + 0.05f) % 1f
                invalidate()
                handler.postDelayed(this, 60L)
            }
        }
        pulseRunnable = r; handler.post(r)
    }

    private fun stopPulse() { pulseRunnable?.let { handler.removeCallbacks(it) }; pulseRunnable = null }

    private val rowHeight: Float get() = 64f * density
    private val headerHeight: Float get() = 72f * density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val radius = 24f * density
        val sheet = Path().apply {
            addRoundRect(RectF(0f, 0f, w, h),
                floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f), Path.Direction.CW)
        }
        bgPaint.color = colors.surface
        canvas.drawPath(sheet, bgPaint)

        val barTop = 6f * density
        val barH = 3f * density
        progressBgPaint.color = colors.surfaceVariant
        canvas.drawRoundRect(RectF(16f * density, barTop, w - 16f * density, barTop + barH),
            barH / 2f, barH / 2f, progressBgPaint)
        progressPaint.color = colors.accent
        canvas.drawRoundRect(RectF(16f * density, barTop,
            16f * density + (w - 32f * density) * progress, barTop + barH), barH / 2f, barH / 2f, progressPaint)

        val titleY = headerHeight - 20f * density
        titlePaint.color = colors.text
        drawEllipsized(canvas, title, titlePaint, 16f * density, w - 72f * density, titleY)

        closeRect.set(w - 56f * density, headerHeight - 44f * density,
            w - 12f * density, headerHeight - 8f * density)
        ringPaint.color = colors.textMuted
        canvas.drawLine(closeRect.left + 12f * density, closeRect.top + 12f * density,
            closeRect.right - 12f * density, closeRect.bottom - 12f * density, ringPaint)
        canvas.drawLine(closeRect.right - 12f * density, closeRect.top + 12f * density,
            closeRect.left + 12f * density, closeRect.bottom - 12f * density, ringPaint)

        canvas.save()
        canvas.clipRect(0f, headerHeight, w, h)
        canvas.translate(0f, headerHeight - scrollY)
        var y = 20f * density
        val circleCx = 28f * density
        val textLeft = 52f * density
        val textRight = w - 16f * density

        for (step in steps) {
            val cy = y + 18f * density
            if (step.index > 1) {
                linePaint.color = colors.surfaceVariant
                canvas.drawLine(circleCx, cy - rowHeight + 20f * density, circleCx, cy - 14f * density, linePaint)
            }
            when (step.status) {
                StepStatus.DONE -> { circlePaint.color = colors.success; canvas.drawCircle(circleCx, cy, 9f * density, circlePaint) }
                StepStatus.ERROR -> { circlePaint.color = colors.danger; canvas.drawCircle(circleCx, cy, 9f * density, circlePaint) }
                StepStatus.WORKING -> {
                    ringPaint.color = colors.accent; ringPaint.strokeWidth = 2.5f * density
                    canvas.drawCircle(circleCx, cy, 9f * density, ringPaint)
                    circlePaint.color = (colors.accent and 0x00FFFFFF) or ((120 + 120 * pulse).toInt() shl 24)
                    canvas.drawCircle(circleCx, cy, 6f * density, circlePaint)
                }
                StepStatus.PENDING -> { ringPaint.color = colors.surfaceVariant; canvas.drawCircle(circleCx, cy, 9f * density, ringPaint) }
            }
            textPaint.color = if (step.status == StepStatus.PENDING) colors.textMuted else colors.text
            drawEllipsized(canvas, "الخطوة ${step.index}: ${step.text}", textPaint, textLeft, textRight, cy + 5f * density)
            mutedPaint.color = colors.textMuted
            drawEllipsized(canvas, if (step.durationMs > 0) "${step.durationMs}ms" else "",
                mutedPaint, textLeft, textRight, cy + 24f * density)
            if (expandedIndex == step.index && step.detail.isNotBlank()) {
                var dy = cy + 44f * density
                for (line in step.detail.split('\n').take(4)) {
                    drawEllipsized(canvas, line, mutedPaint, textLeft, textRight, dy)
                    dy += 16f * density
                }
                y += 60f * density
            }
            y += rowHeight
        }
        contentHeight = y
        canvas.restore()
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
                if (closeRect.contains(event.x, event.y)) { Haptics.tap(context); onClose?.invoke(); return true }
                var y = headerHeight - scrollY
                for (step in steps) {
                    if (event.y in y..(y + rowHeight) && event.x > 40f * density) {
                        expandedIndex = if (expandedIndex == step.index) -1 else step.index
                        Haptics.tap(context); invalidate(); return true
                    }
                    y += rowHeight
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                scrollY = (scrollY - event.y / 200f)
                    .coerceIn(0f, (contentHeight - height + headerHeight).coerceAtLeast(0f))
                invalidate(); return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopPulse(); handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }
}
