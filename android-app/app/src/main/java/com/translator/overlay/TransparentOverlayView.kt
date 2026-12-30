package com.translator.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

data class TranslatedBlock(
    val text: String,
    val bounds: RectF,
    val bgLuminance: Int, // 0..255
    val isFallback: Boolean = false
)

/**
 * Full-screen transparent overlay view with NO background color.
 * Uses StaticLayout for clean wrapping and bold, readable target-language text
 * with a thick contrasting outline so every letter pops cleanly over any game UI.
 */
class TransparentOverlayView(context: Context) : View(context) {

    private var blocks: List<TranslatedBlock> = emptyList()
    private var debugRoiRect: RectF? = null

    private val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    // Debug-only stroke indicator for G1.6 ROI mode (no fill/background color).
    private val debugRoiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(160, 0, 229, 255)
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(18f, 12f), 0f)
    }

    fun updateBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        pendingRenderLog = newBlocks.isNotEmpty()
        postInvalidate()
    }

    private var pendingRenderLog = false

    fun setDebugRoiBounds(rect: RectF?) {
        debugRoiRect = rect
        postInvalidate()
    }

    fun clear() {
        blocks = emptyList()
        pendingRenderLog = false
        postInvalidate()
    }

    fun hasBlocks(): Boolean = blocks.isNotEmpty()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Intentionally NO canvas background color drawn.
        debugRoiRect?.let { roi ->
            canvas.drawRect(roi, debugRoiPaint)
        }
        if (pendingRenderLog && blocks.isNotEmpty()) {
            pendingRenderLog = false
            android.util.Log.i(
                "LatencyProbe",
                "translation_rendered ts_ns=${android.os.SystemClock.elapsedRealtimeNanos()} blocks=${blocks.size}"
            )
        }
        for (block in blocks) {
            val boxWidth = block.bounds.width().toInt().coerceAtLeast(200)
                .coerceAtMost((width - block.bounds.left.toInt() - 12).coerceAtLeast(200))

            // P6: Fit text size against actual block bounds using real StaticLayout measurement.
            val targetHeight = block.bounds.height().coerceAtLeast(32f)
            var fontSize = targetHeight.coerceIn(24f, 54f)
            var fillLayout: StaticLayout
            while (true) {
                fillPaint.textSize = fontSize
                fillLayout = StaticLayout.Builder
                    .obtain(block.text, 0, block.text.length, fillPaint, boxWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(2f, 1.05f)
                    .setIncludePad(false)
                    .build()
                if (fillLayout.height <= targetHeight * 1.15f || fontSize <= 24f) {
                    break
                }
                fontSize = (fontSize - 3f).coerceAtLeast(24f)
            }
            strokePaint.textSize = fontSize
            strokePaint.strokeWidth = (fontSize * 0.18f).coerceIn(5f, 10f)

            val isLightBg = block.bgLuminance > 135
            val alpha = if (block.isFallback) 180 else 255
            fillPaint.color = if (isLightBg) Color.parseColor("#111111") else Color.WHITE
            strokePaint.color = if (isLightBg) Color.WHITE else Color.BLACK
            fillPaint.alpha = alpha
            strokePaint.alpha = alpha

            val strokeLayout = StaticLayout.Builder
                .obtain(block.text, 0, block.text.length, strokePaint, boxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2f, 1.05f)
                .setIncludePad(false)
                .build()

            val drawX = block.bounds.left.coerceIn(12f, (width - boxWidth - 8).coerceAtLeast(12).toFloat())
            val drawY = block.bounds.top.coerceAtLeast(12f)

            canvas.save()
            canvas.translate(drawX, drawY)
            strokeLayout.draw(canvas)
            fillLayout.draw(canvas)
            canvas.restore()
        }
    }
}
