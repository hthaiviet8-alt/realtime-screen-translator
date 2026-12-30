package com.translator.translator

/**
 * Per-block translation outcome tracked for G1.8 fallback display and logging.
 */
enum class TranslationBlockOutcome {
    TRANSLATED,
    FALLBACK_FAILED,
    FALLBACK_TIMEOUT,
    FALLBACK_MODEL_UNAVAILABLE
}

/**
 * Text content and visual marker state resolved for an overlay block.
 */
data class BlockDisplayContent(
    val text: String,
    val isFallback: Boolean,
    val outcome: TranslationBlockOutcome
)

/**
 * Pure-JVM policy controlling fallback rendering when translation fails or times out (G1.8).
 *
 * - When [enabled] is `true`, displays the original OCR text prefixed with [FALLBACK_PREFIX]
 *   and flagged `isFallback = true` so the overlay renders it slightly dimmed (no background fill).
 * - When [enabled] is `false` (via debug toggle), failed/timed-out blocks are omitted.
 * - Logs both toggle changes and per-scan fallback block counts.
 */
class TranslationFallbackPolicy(
    initialEnabled: Boolean = true,
    private val logger: (event: String, details: String) -> Unit = { _, _ -> }
) {
    @Volatile
    var enabled: Boolean = initialEnabled
        private set

    fun toggle(source: String): Boolean = setEnabled(!enabled, source)

    fun setEnabled(newValue: Boolean, source: String): Boolean {
        enabled = newValue
        logger("fallback_setting_changed", "enabled=$enabled source=$source")
        return enabled
    }

    fun resolveFailure(rawText: String, isTimeout: Boolean): BlockDisplayContent? {
        if (!enabled) return null
        val outcome = if (isTimeout) {
            TranslationBlockOutcome.FALLBACK_TIMEOUT
        } else {
            TranslationBlockOutcome.FALLBACK_FAILED
        }
        return BlockDisplayContent(
            text = "$FALLBACK_PREFIX $rawText",
            isFallback = true,
            outcome = outcome
        )
    }

    fun resolveModelUnavailable(rawText: String): BlockDisplayContent? {
        if (!enabled) return null
        return BlockDisplayContent(
            text = "$MODEL_LOADING_PREFIX $rawText",
            isFallback = true,
            outcome = TranslationBlockOutcome.FALLBACK_MODEL_UNAVAILABLE
        )
    }

    fun logScanSummary(
        generation: Long,
        totalBlocks: Int,
        fallbackBlocks: Int,
        failedCount: Int,
        timeoutCount: Int
    ) {
        logger(
            "fallback_summary",
            "gen=$generation total=$totalBlocks fallback=$fallbackBlocks " +
                "failed=$failedCount timeout=$timeoutCount enabled=$enabled"
        )
    }

    companion object {
        const val FALLBACK_PREFIX = "[OCR]"
        const val MODEL_LOADING_PREFIX = "[Tải gói]"
    }
}
