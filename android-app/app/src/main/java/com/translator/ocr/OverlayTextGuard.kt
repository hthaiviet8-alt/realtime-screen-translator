package com.translator.ocr

import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM post-OCR guard for Plan V3 (P1):
 * Compares OCR text obtained after hiding the overlay against the text currently
 * rendered on the overlay (normalized for case, whitespace, and punctuation).
 *
 * This is a supplemental safety check to reject frames that still contain the
 * app's own translated overlay text — it is not treated as absolute proof of a
 * clean frame.
 */
object OverlayTextGuard {

    private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}\\s]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun normalize(text: String): String =
        text.lowercase()
            .replace(NON_ALNUM_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    /**
     * Returns `true` when [ocrTexts] strongly matches [activeOverlayTexts] after
     * normalization, indicating the captured frame likely still contained the
     * rendered overlay text.
     */
    fun likelyContainsOverlayText(
        ocrTexts: List<String>,
        activeOverlayTexts: List<String>,
        similarityThreshold: Double = 0.85
    ): Boolean {
        val normOverlay = activeOverlayTexts.map(::normalize).filter { it.length >= 4 }
        if (normOverlay.isEmpty()) return false

        val normOcr = ocrTexts.map(::normalize).filter { it.length >= 4 }
        if (normOcr.isEmpty()) return false

        var matchedCount = 0
        for (ocr in normOcr) {
            val isDup = normOverlay.any { ov ->
                ocr == ov || similarity(ocr, ov) >= similarityThreshold
            }
            if (isDup) matchedCount++
        }

        // Consider the frame polluted if at least half of recognized blocks match
        // currently rendered overlay blocks.
        return matchedCount > 0 && matchedCount * 2 >= normOcr.size
    }

    internal fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - (levenshtein(a, b).toDouble() / maxLen.toDouble())
    }

    private fun levenshtein(a: String, b: String): Int {
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            curr.copyInto(prev)
        }
        return prev[b.length]
    }
}
