package com.translator.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

data class TranslatedBlock(
    val text: String,
    val bounds: RectF,
    val bgLuminance: Int // 0..255
)

/**
 * Full-screen transparent overlay view with NO background color.
 * Draws translated text using the target-language typeface with a crisp adaptive outline.
 */
class TransparentOverlayView(context: Context) : View(context) {

    private var blocks: List<TranslatedBlock> = emptyList()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 4f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
            val fontSize = (block.bounds.height() * 0.82f).coerceAtLeast(24f)
            strokePaint.textSize = fontSize
            fillPaint.textSize = fontSize

            val isLightBg = block.bgLuminance > 128
            fillPaint.color = if (isLightBg) Color.parseColor("#111111") else Color.WHITE
            strokePaint.color = if (isLightBg) Color.WHITE else Color.BLACK

            val baselineY = block.bounds.top + fontSize
            canvas.drawText(block.text, block.bounds.left, baselineY, strokePaint)
            canvas.drawText(block.text, block.bounds.left, baselineY, fillPaint)
        }
    }
}
