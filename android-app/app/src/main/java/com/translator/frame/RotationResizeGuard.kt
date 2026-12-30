package com.translator.frame

enum class ResizeCheckResult {
    READY,
    AWAITING_SIZE_MATCH,
    REQUIRES_RESTART
}

/**
 * Pure JVM guard tracking VirtualDisplay resize verification after screen rotation
 * (Plan v3.2 Section 1.6 & G1.4).
 *
 * Ensures no scan uses stale-sized frames after rotation, and flags restart-required
 * if resize fails or frame dimensions do not match within [verifyTimeoutMs].
 */
class RotationResizeGuard(
    private val verifyTimeoutMs: Long = DEFAULT_VERIFY_TIMEOUT_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    var expectedWidth: Int = 0
        private set
    var expectedHeight: Int = 0
        private set
    var awaitingResizeMatch: Boolean = false
        private set
    var requiresRestart: Boolean = false
        private set

    private var resizeStartMs: Long = 0L

    fun onProjectionStarted(width: Int, height: Int) {
        expectedWidth = width
        expectedHeight = height
        awaitingResizeMatch = false
        requiresRestart = false
        resizeStartMs = 0L
    }

    fun hasDimensionChanged(newWidth: Int, newHeight: Int): Boolean =
        newWidth != expectedWidth || newHeight != expectedHeight

    fun onResizeRequested(
        newWidth: Int,
        newHeight: Int,
        resizeSucceeded: Boolean
    ): ResizeCheckResult {
        expectedWidth = newWidth
        expectedHeight = newHeight
        if (!resizeSucceeded || newWidth <= 0 || newHeight <= 0) {
            awaitingResizeMatch = false
            requiresRestart = true
            return ResizeCheckResult.REQUIRES_RESTART
        }
        awaitingResizeMatch = true
        requiresRestart = false
        resizeStartMs = clockMs()
        return ResizeCheckResult.AWAITING_SIZE_MATCH
    }

    fun canStartScan(): Boolean = !requiresRestart && !awaitingResizeMatch

    /**
     * Checks an observed frame's dimensions against the expected post-rotation size.
     */
    fun onFrameDimensions(width: Int, height: Int): ResizeCheckResult {
        if (requiresRestart) return ResizeCheckResult.REQUIRES_RESTART
        if (!awaitingResizeMatch) {
            return if (expectedWidth > 0 && expectedHeight > 0 &&
                (width != expectedWidth || height != expectedHeight)
            ) {
                ResizeCheckResult.AWAITING_SIZE_MATCH
            } else {
                ResizeCheckResult.READY
            }
        }

        if (width == expectedWidth && height == expectedHeight) {
            awaitingResizeMatch = false
            return ResizeCheckResult.READY
        }

        return if (clockMs() - resizeStartMs >= verifyTimeoutMs) {
            awaitingResizeMatch = false
            requiresRestart = true
            ResizeCheckResult.REQUIRES_RESTART
        } else {
            ResizeCheckResult.AWAITING_SIZE_MATCH
        }
    }

    fun onVerificationTimeout(): ResizeCheckResult {
        if (awaitingResizeMatch) {
            awaitingResizeMatch = false
            requiresRestart = true
            return ResizeCheckResult.REQUIRES_RESTART
        }
        return if (requiresRestart) ResizeCheckResult.REQUIRES_RESTART else ResizeCheckResult.READY
    }

    companion object {
        const val DEFAULT_VERIFY_TIMEOUT_MS = 1500L
        const val RESTART_REQUIRED_MESSAGE = "Cần bắt đầu lại phiên chụp"
    }
}
