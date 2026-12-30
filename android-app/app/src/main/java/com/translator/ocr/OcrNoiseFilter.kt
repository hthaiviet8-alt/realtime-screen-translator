package com.translator.ocr

import com.translator.border.BoxBounds

/**
 * Reason an OCR candidate block was dropped by [OcrNoiseFilter].
 */
enum class OcrFilterReason {
    KEPT,
    INSIDE_BUBBLE,
    TOO_FEW_LETTERS,
    TOO_MANY_DIGITS,
    TIMER_OR_RATIO
}

/**
 * Pure-JVM OCR noise filter extracted from `FloatingTranslatorService` (G1.10).
 *
 * Preserves the exact filtering rules used in production so unit tests and
 * local replay benchmarks exercise the identical code path:
 * - Excludes blocks overlapping the floating bubble coordinates.
 * - Drops pure numbers, timers (e.g. `00:18`), ratios (e.g. `50/100`), and very short tokens (< 4 letters).
 * - Keeps short UI words like `Cancel` and `Resume` (6 letters).
 */
class OcrNoiseFilter(
    private val minLetters: Int = 4,
    private val maxDigitToLetterRatioDivisor: Int = 2,
    private val maxDigitsWithSeparator: Int = 2
) {

    fun normalizeText(rawText: String): String = rawText.replace("\n", " ").trim()

    fun evaluate(
        rawText: String,
        bounds: BoxBounds,
        bubbleBounds: BoxBounds? = null
    ): OcrFilterReason {
        if (bubbleBounds != null && intersects(bubbleBounds, bounds)) {
            return OcrFilterReason.INSIDE_BUBBLE
        }
        val text = normalizeText(rawText)
        val letters = text.count { it.isLetter() }
        val digits = text.count { it.isDigit() }
        val hasTimerOrRatio = text.contains(":") || text.contains("/")

        if (letters < minLetters) {
            return OcrFilterReason.TOO_FEW_LETTERS
        }
        if (digits > letters / maxDigitToLetterRatioDivisor) {
            return OcrFilterReason.TOO_MANY_DIGITS
        }
        if (hasTimerOrRatio && digits >= maxDigitsWithSeparator) {
            return OcrFilterReason.TIMER_OR_RATIO
        }
        return OcrFilterReason.KEPT
    }

    fun shouldKeep(
        rawText: String,
        bounds: BoxBounds,
        bubbleBounds: BoxBounds? = null
    ): Boolean = evaluate(rawText, bounds, bubbleBounds) == OcrFilterReason.KEPT

    companion object {
        /**
         * Matches Android `RectF.intersects(a, b)` semantics (strict positive overlap).
         */
        fun intersects(a: BoxBounds, b: BoxBounds): Boolean {
            return a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
        }
    }
}
