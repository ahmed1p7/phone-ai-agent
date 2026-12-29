package com.eiko.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View

/**
 * Eiko-Dive 1.3 — شريحة تأكيد المخاطر: تنزلق من الأسفل قبل أي إجراء حساس
 * (إرسال/دفع/حذف/مكالمة): Cancel رمادي / Allow أحمر-برتقالي، ومهلة 10
 * ثوانٍ تلغي تلقائياً. الرد يصل مرة واحدة عبر onDecision.
 */
class RiskSheet(context: Context) : View(context) {
    var colors: OverlayManager.Palette = OverlayManager.Palette.DARK
        set(value) { field = value; invalidate() }
    var timeoutMs: Long = 10_000L
    var onDecision: ((Boolean) -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val cancelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val allowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val cancelRect = RectF()
    private val allowRect = RectF()

    private var title = ""
    private var message = ""
    private var bodyLayout: StaticLayout? = null
    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null
    private var deadline = 0L
    private var decided = false
    private var sheetTop = 0f
    private var slideProgress = 0f

    init {
        titlePaint.textSize = 18f * density
        titlePaint.isFakeBoldText = true
        bodyPaint.textSize = 14f * density
        hintPaint.textSize = 12f * density
        btnTextPaint.textSize = 15f * density
        btnTextPaint.isFakeBoldText = true
        btnTextPaint.textAlign = Paint.Align.CENTER
    }

    fun bind(sheetTitle: String, sheetMessage: String) {
        title = sheetTitle; message = sheetMessage; decided = false
        rebuildLayout(); invalidate()
    }

    private fun rebuildLayout() {
        val width = (context.resources.displayMetrics.widthPixels - 32 * density).toInt()
        if (width <= 0) return
        bodyLayout = StaticLayout.Builder
            .obtain(message, 0, message.length, bodyPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_OPPOSITE)
            .setLineSpacing(0f, 1.25f)
            .setIncludePad(false)
            .build()
    }

    fun present() {
        decided = false
        deadline = System.currentTimeMillis() + timeoutMs
        slideProgress = 0f
        startTicks(); invalidate()
    }

    private fun startTicks() {
        stopTicks()
        val r = object : Runnable {
            override fun run() {
                val left = deadline - System.currentTimeMillis()
                slideProgress = (slideProgress + 0.18f).coerceAtMost(1f)
                invalidate()
                if (left <= 0) finish(false) else handler.postDelayed(this, 100L)
            }
        }
        tickRunnable = r
        handler.post(r)
    }

    private fun stopTicks() { tickRunnable?.let { handler.removeCallbacks(it) }; tickRunnable = null }

    private fun finish(allow: Boolean) {
        if (decided) return
        decided = true
        stopTicks()
        onDecision?.invoke(allow)
    }

    fun remainingSeconds(): Int =
        ((deadline - System.currentTimeMillis() + 999) / 1000L).toInt().coerceAtLeast(0)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return

        scrimPaint.color = 0x000000.toInt() or ((120 * slideProgress).toInt() shl 24)
        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        val pad = 16f * density
        val sheetHeight = measureSheetHeight()
        val targetTop = h - sheetHeight - 24f * density
        sheetTop = h + (targetTop - h) * slideProgress

        val radius = 16f * density
        sheetPaint.color = colors.surface
        canvas.drawRoundRect(RectF(8f * density, sheetTop, w - 8f * density, h - 8f * density),
            radius, radius, sheetPaint)

        val handleW = 36f * density
        scrimPaint.color = colors.textMuted
        scrimPaint.alpha = 120
        canvas.drawRoundRect(RectF(w / 2f - handleW / 2f, sheetTop + 8 * density,
            w / 2f + handleW / 2f, sheetTop + 11 * density), 2f * density, 2f * density, scrimPaint)
        scrimPaint.alpha = 255

        var y = sheetTop + 26f * density
        titlePaint.color = colors.text
        canvas.drawText(title, pad, y, titlePaint)
        y += 14f * density

        bodyPaint.color = colors.textMuted
        bodyLayout?.let {
            canvas.save(); canvas.translate(pad, y); it.draw(canvas); canvas.restore()
            y += it.height
        }
        y += 12f * density

        hintPaint.color = colors.textMuted
        canvas.drawText("سيُلغى تلقائياً خلال ${remainingSeconds()} ثوانٍ", pad, y, hintPaint)

        val btnH = 48f * density
        val btnTop = h - 8f * density - btnH - 16f * density
        val gap = 12f * density
        val btnW = (w - pad * 2 - gap) / 2f
        cancelRect.set(pad, btnTop, pad + btnW, btnTop + btnH)
        allowRect.set(pad + btnW + gap, btnTop, pad + btnW + gap + btnW, btnTop + btnH)

        val btnRadius = 8f * density
        cancelPaint.color = colors.surfaceVariant
        canvas.drawRoundRect(cancelRect, btnRadius, btnRadius, cancelPaint)
        allowPaint.color = colors.danger
        canvas.drawRoundRect(allowRect, btnRadius, btnRadius, allowPaint)

        btnTextPaint.color = colors.text
        drawCentered(canvas, "إلغاء", cancelRect, btnTextPaint)
        btnTextPaint.color = 0xFFFFFFFF.toInt()
        drawCentered(canvas, "السماح", allowRect, btnTextPaint)
    }

    private fun measureSheetHeight(): Float {
        var h = 26f * density
        h += 26f * density
        h += (bodyLayout?.height ?: (14f * density * 3)).toFloat()
        h += 34f * density
        h += 48f * density + 24f * density
        return h
    }

    private fun drawCentered(canvas: Canvas, text: String, rect: RectF, paint: TextPaint) {
        val baseline = rect.centerY() - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                if (cancelRect.contains(event.x, event.y)) { Haptics.tap(context); finish(false); return true }
                if (allowRect.contains(event.x, event.y)) { Haptics.tap(context); finish(true); return true }
                if (event.y < sheetTop) { finish(false); return true }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopTicks(); handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }
}
