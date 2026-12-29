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
    val bgLuminance: Int // 0..255
)

/**
 * Full-screen transparent overlay view with NO background color.
 * Uses StaticLayout so long translated sentences wrap neatly inside the original text box
 * with a crisp adaptive outline/stroke for readability on any background.
 */
class TransparentOverlayView(context: Context) : View(context) {

    private var blocks: List<TranslatedBlock> = emptyList()

    private val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 5f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun updateBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        postInvalidate()
    }

    fun clear() {
        blocks = emptyList()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Intentionally NO canvas background color drawn.
        for (block in blocks) {
            val boxWidth = block.bounds.width().toInt().coerceAtLeast(160)
                .coerceAtMost((width - block.bounds.left.toInt()).coerceAtLeast(160))

            // Auto-fit font size based on line height / bounding box size
            val approxLines = (block.text.length / 28f).coerceAtLeast(1f)
            val estFontSize = ((block.bounds.height() / approxLines) * 0.72f).coerceIn(24f, 44f)
            strokePaint.textSize = estFontSize
            fillPaint.textSize = estFontSize

            val isLightBg = block.bgLuminance > 128
            fillPaint.color = if (isLightBg) Color.parseColor("#111111") else Color.WHITE
            strokePaint.color = if (isLightBg) Color.WHITE else Color.BLACK

            val strokeLayout = StaticLayout.Builder
                .obtain(block.text, 0, block.text.length, strokePaint, boxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()

            val fillLayout = StaticLayout.Builder
                .obtain(block.text, 0, block.text.length, fillPaint, boxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()

            canvas.save()
            canvas.translate(block.bounds.left.coerceAtLeast(8f), block.bounds.top.coerceAtLeast(8f))
            strokeLayout.draw(canvas)
            fillLayout.draw(canvas)
            canvas.restore()
        }
    }
}
