package com.translator.roi

import com.translator.border.BoxBounds
import kotlin.math.roundToInt

/**
 * Normalized rectangle in `[0f..1f]` screen coordinates so the debug ROI
 * adapts cleanly across portrait and landscape orientations.
 */
data class NormalizedRoi(
    val left: Float = 0.05f,
    val top: Float = 0.45f,
    val right: Float = 0.95f,
    val bottom: Float = 0.95f
) {
    init {
        require(left in 0f..1f && right in 0f..1f && left < right) {
            "Invalid horizontal ROI bounds: left=$left right=$right"
        }
        require(top in 0f..1f && bottom in 0f..1f && top < bottom) {
            "Invalid vertical ROI bounds: top=$top bottom=$bottom"
        }
    }

    fun toPixelBounds(screenWidth: Int, screenHeight: Int): BoxBounds {
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)
        return BoxBounds(
            left = (left * w).roundToInt().coerceIn(0, w - 1),
            top = (top * h).roundToInt().coerceIn(0, h - 1),
            right = (right * w).roundToInt().coerceIn(1, w),
            bottom = (bottom * h).roundToInt().coerceIn(1, h)
        )
    }

    fun formatCompact(): String =
        "(%.2f,%.2f,%.2f,%.2f)".format(left, top, right, bottom)
}

/**
 * Pure-JVM debug ROI toggle and filter used in G1.6 to benchmark whether restricting
 * OCR to the lower dialogue region reduces junk blocks during gameplay.
 *
 * Every state change is emitted through [logger] so benchmark logs always record
 * whether debug ROI was enabled.
 */
class DebugRoiFilter(
    val roi: NormalizedRoi = NormalizedRoi(),
    initialEnabled: Boolean = false,
    private val logger: (event: String, details: String) -> Unit = { _, _ -> }
) {
    @Volatile
    var enabled: Boolean = initialEnabled
        private set

    fun toggle(source: String): Boolean {
        return setEnabled(!enabled, source)
    }

    fun setEnabled(newValue: Boolean, source: String): Boolean {
        enabled = newValue
        logger(
            "roi_debug_changed",
            "enabled=$enabled source=$source rect=${roi.formatCompact()}"
        )
        return enabled
    }

    fun pixelBounds(screenWidth: Int, screenHeight: Int): BoxBounds =
        roi.toPixelBounds(screenWidth, screenHeight)

    /**
     * Returns true when ROI filtering is disabled OR when the block's center point
     * falls inside the active ROI bounds.
     */
    fun allowsBlock(box: BoxBounds, screenWidth: Int, screenHeight: Int): Boolean {
        if (!enabled) return true
        val active = roi.toPixelBounds(screenWidth, screenHeight)
        val centerX = (box.left + box.right) / 2
        val centerY = (box.top + box.bottom) / 2
        return centerX in active.left..active.right && centerY in active.top..active.bottom
    }
}
