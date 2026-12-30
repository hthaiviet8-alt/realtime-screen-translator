package com.translator.state

/**
 * Overlay UI state (Plan v3.2 Section 2.1).
 * `CANCELLED` is intentionally NOT part of this enum — it is a [ScanResult].
 */
enum class OverlayState {
    IDLE,
    SCANNING,
    SHOWING
}

/**
 * Outcome of a single scan lifecycle (Plan v3.2 Section 2.2).
 */
enum class ScanResult {
    SUCCESS,
    EMPTY,
    FAILED,
    CANCELLED,
    TIMEOUT
}

enum class BubbleUiAction {
    NONE,
    START_SCAN,
    CLEAR_OVERLAY
}

enum class ResetReason {
    USER_STOP,
    ALL_BLOCKS_INVALID,
    SCREEN_OFF,
    PROJECTION_STOPPED,
    ROTATION,
    SAMPLER_ERROR
}

data class TransitionOutcome(
    val newState: OverlayState,
    val generation: Long,
    val applied: Boolean,
    val shouldShowRescanHint: Boolean = false
)

/**
 * Pure JVM state machine implementing Plan v3.2 Sections 2.1–2.3 and G1.3 rescan hint rules.
 */
class OverlayStateMachine {

    var state: OverlayState = OverlayState.IDLE
        private set

    var generation: Long = 0L
        private set

    var initialBlockCount: Int = 0
        private set

    var invalidatedBlockCount: Int = 0
        private set

    private var rescanHintShownForBatch = false

    fun onBubbleTap(): Pair<BubbleUiAction, Long> {
        return when (state) {
            OverlayState.IDLE -> {
                val gen = ++generation
                state = OverlayState.SCANNING
                initialBlockCount = 0
                invalidatedBlockCount = 0
                rescanHintShownForBatch = false
                BubbleUiAction.START_SCAN to gen
            }
            OverlayState.SCANNING -> {
                // Ignore duplicate taps while scanning (do not restart or cancel).
                BubbleUiAction.NONE to generation
            }
            OverlayState.SHOWING -> {
                val gen = ++generation
                state = OverlayState.IDLE
                initialBlockCount = 0
                invalidatedBlockCount = 0
                rescanHintShownForBatch = false
                BubbleUiAction.CLEAR_OVERLAY to gen
            }
        }
    }

    /**
     * Completes an active scan if and only if [scanGen] matches the current [generation]
     * and the machine is currently in [OverlayState.SCANNING].
     */
    fun onScanFinished(
        scanGen: Long,
        result: ScanResult,
        blockCount: Int = 0
    ): TransitionOutcome {
        if (scanGen != generation || state != OverlayState.SCANNING) {
            return TransitionOutcome(state, generation, applied = false)
        }

        return when (result) {
            ScanResult.SUCCESS -> {
                if (blockCount <= 0) {
                    state = OverlayState.IDLE
                    initialBlockCount = 0
                    invalidatedBlockCount = 0
                    rescanHintShownForBatch = false
                    TransitionOutcome(state, generation, applied = true)
                } else {
                    state = OverlayState.SHOWING
                    initialBlockCount = blockCount
                    invalidatedBlockCount = 0
                    rescanHintShownForBatch = false
                    TransitionOutcome(state, generation, applied = true)
                }
            }
            ScanResult.EMPTY,
            ScanResult.FAILED,
            ScanResult.TIMEOUT,
            ScanResult.CANCELLED -> {
                state = OverlayState.IDLE
                initialBlockCount = 0
                invalidatedBlockCount = 0
                rescanHintShownForBatch = false
                TransitionOutcome(state, generation, applied = true)
            }
        }
    }

    /**
     * Explicitly cancels an active scan or clears showing blocks due to a lifecycle event.
     * Increments [generation] so any in-flight callbacks are invalidated immediately.
     */
    fun cancelOrReset(reason: ResetReason): TransitionOutcome {
        if (state == OverlayState.IDLE) {
            return TransitionOutcome(state, generation, applied = false)
        }
        val showHint = reason == ResetReason.ALL_BLOCKS_INVALID &&
            !rescanHintShownForBatch &&
            shouldSuggestRescan(
                initialCount = initialBlockCount,
                invalidatedCount = invalidatedBlockCount,
                remainingCount = 0
            )
        generation++
        state = OverlayState.IDLE
        initialBlockCount = 0
        invalidatedBlockCount = 0
        rescanHintShownForBatch = false
        return TransitionOutcome(
            newState = state,
            generation = generation,
            applied = true,
            shouldShowRescanHint = showHint
        )
    }

    /**
     * Records blocks invalidated by BorderSampler during [OverlayState.SHOWING].
     * Transitions to [OverlayState.IDLE] when `remainingCount == 0`.
     */
    fun onBlocksInvalidated(newlyInvalidated: Int, remainingCount: Int): TransitionOutcome {
        if (state != OverlayState.SHOWING || newlyInvalidated <= 0) {
            return TransitionOutcome(state, generation, applied = false)
        }

        invalidatedBlockCount += newlyInvalidated
        val shouldHint = !rescanHintShownForBatch && shouldSuggestRescan(
            initialCount = initialBlockCount,
            invalidatedCount = invalidatedBlockCount,
            remainingCount = remainingCount
        )

        if (remainingCount <= 0) {
            // Transition to IDLE first before caller displays the hint.
            generation++
            state = OverlayState.IDLE
            initialBlockCount = 0
            invalidatedBlockCount = 0
            rescanHintShownForBatch = false
            return TransitionOutcome(
                newState = state,
                generation = generation,
                applied = true,
                shouldShowRescanHint = shouldHint
            )
        }

        if (shouldHint) {
            rescanHintShownForBatch = true
        }
        return TransitionOutcome(
            newState = state,
            generation = generation,
            applied = true,
            shouldShowRescanHint = shouldHint
        )
    }

    companion object {
        const val RESCAN_HINT_TEXT = "Màn hình đã đổi, chạm Dịch để quét lại"

        /**
         * G1.3 rescan hint rule:
         * - `invalidatedCount >= 2` AND (`invalidatedCount / initialCount > 0.5` OR `remainingCount == 0`), OR
         * - `initialCount == 1` AND `invalidatedCount >= 1`.
         */
        fun shouldSuggestRescan(
            initialCount: Int,
            invalidatedCount: Int,
            remainingCount: Int
        ): Boolean {
            if (initialCount <= 0 || invalidatedCount <= 0) return false
            if (initialCount == 1) return true
            val ratioExceeded = invalidatedCount * 2 > initialCount
            return invalidatedCount >= 2 && (ratioExceeded || remainingCount <= 0)
        }
    }
}
