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
        val upper = text.uppercase().trimEnd('!', '?', '.', ',')
        // P6: Do not blanket-filter common short UI words like OK / YES / NO.
        if (upper in SHORT_UI_ALLOWLIST) {
            return OcrFilterReason.KEPT
        }

        // P6: Classify standalone timers (00:18, 1:23:45) and ratios (50/100) structurally
        // instead of dropping full sentences that happen to contain ':' or '/'.
        if (STANDALONE_TIMER_OR_RATIO_REGEX.matches(text)) {
            return OcrFilterReason.TIMER_OR_RATIO
        }

        val letters = text.count { it.isLetter() }
        val digits = text.count { it.isDigit() }

        if (letters < minLetters) {
            return OcrFilterReason.TOO_FEW_LETTERS
        }
        if (digits > letters / maxDigitToLetterRatioDivisor) {
            return OcrFilterReason.TOO_MANY_DIGITS
        }
        // Only treat separator+digits as timer/ratio noise when the block is short label-like text
        // (e.g. "Time left 12:34", "Ammo left 24/30"), not multi-clause prose.
        val isShortTimerOrRatioLabel =
            (text.contains(":") || text.contains("/")) &&
                digits >= maxDigitsWithSeparator &&
                letters <= 16 &&
                (TIMER_TOKEN_REGEX.containsMatchIn(text) || RATIO_TOKEN_REGEX.containsMatchIn(text))
        if (isShortTimerOrRatioLabel) {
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
        private val SHORT_UI_ALLOWLIST = setOf("OK", "YES", "NO", "GO", "ON", "OFF")
        private val TIMER_TOKEN_REGEX = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b")
        private val RATIO_TOKEN_REGEX = Regex("\\b\\d{1,4}\\s*/\\s*\\d{1,4}\\b")
        private val STANDALONE_TIMER_OR_RATIO_REGEX =
            Regex("^\\s*(?:\\d{1,2}:\\d{2}(?::\\d{2})?|\\d{1,4}\\s*/\\s*\\d{1,4})\\s*$")

        /**
         * Matches Android `RectF.intersects(a, b)` semantics (strict positive overlap).
         */
        fun intersects(a: BoxBounds, b: BoxBounds): Boolean {
            return a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
        }
    }
}
