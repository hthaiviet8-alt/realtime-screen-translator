package com.translator.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RotationResizeGuardTest {

    @Test
    fun onProjectionStarted_allowsScanning() {
        val guard = RotationResizeGuard()
        guard.onProjectionStarted(1080, 2400)

        assertTrue(guard.canStartScan())
        assertEquals(ResizeCheckResult.READY, guard.onFrameDimensions(1080, 2400))
    }

    @Test
    fun onResizeSucceeded_blocksScanUntilMatchingFrameArrives() {
        var nowMs = 100L
        val guard = RotationResizeGuard(verifyTimeoutMs = 1500L, clockMs = { nowMs })
        guard.onProjectionStarted(1080, 2400)

        assertTrue(guard.hasDimensionChanged(2400, 1080))
        val req = guard.onResizeRequested(2400, 1080, resizeSucceeded = true)
        assertEquals(ResizeCheckResult.AWAITING_SIZE_MATCH, req)
        assertFalse(guard.canStartScan())

        // Stale portrait frame arrives before timeout -> still awaiting
        nowMs = 500L
        assertEquals(ResizeCheckResult.AWAITING_SIZE_MATCH, guard.onFrameDimensions(1080, 2400))
        assertFalse(guard.canStartScan())

        // Matching landscape frame arrives -> READY!
        nowMs = 600L
        assertEquals(ResizeCheckResult.READY, guard.onFrameDimensions(2400, 1080))
        assertTrue(guard.canStartScan())
    }

    @Test
    fun onResizeFailure_immediatelyRequiresRestart() {
        val guard = RotationResizeGuard()
        guard.onProjectionStarted(1080, 2400)

        val res = guard.onResizeRequested(2400, 1080, resizeSucceeded = false)
        assertEquals(ResizeCheckResult.REQUIRES_RESTART, res)
        assertTrue(guard.requiresRestart)
        assertFalse(guard.canStartScan())
    }

    @Test
    fun mismatchedFramePastTimeout_requiresRestart() {
        var nowMs = 0L
        val guard = RotationResizeGuard(verifyTimeoutMs = 1000L, clockMs = { nowMs })
        guard.onProjectionStarted(1080, 2400)
        guard.onResizeRequested(2400, 1080, resizeSucceeded = true)

        nowMs = 999L
        assertEquals(ResizeCheckResult.AWAITING_SIZE_MATCH, guard.onFrameDimensions(1080, 2400))
        assertFalse(guard.requiresRestart)

        nowMs = 1000L
        assertEquals(ResizeCheckResult.REQUIRES_RESTART, guard.onFrameDimensions(1080, 2400))
        assertTrue(guard.requiresRestart)
        assertFalse(guard.canStartScan())
    }

    @Test
    fun rapidSecondRotation_onlyMatchesLatestDimensions() {
        var nowMs = 0L
        val guard = RotationResizeGuard(verifyTimeoutMs = 1500L, clockMs = { nowMs })
        guard.onProjectionStarted(1080, 2400)

        guard.onResizeRequested(2400, 1080, resizeSucceeded = true)
        nowMs = 200L
        // Rotate back to portrait before landscape frame arrives
        guard.onResizeRequested(1080, 2400, resizeSucceeded = true)

        assertEquals(ResizeCheckResult.AWAITING_SIZE_MATCH, guard.onFrameDimensions(2400, 1080))
        assertEquals(ResizeCheckResult.READY, guard.onFrameDimensions(1080, 2400))
        assertTrue(guard.canStartScan())
    }

    @Test
    fun restartProjection_clearsRequiresRestartFlag() {
        val guard = RotationResizeGuard()
        guard.onProjectionStarted(1080, 2400)
        guard.onResizeRequested(2400, 1080, resizeSucceeded = false)
        assertFalse(guard.canStartScan())

        guard.onProjectionStarted(2400, 1080)
        assertFalse(guard.requiresRestart)
        assertTrue(guard.canStartScan())
    }
}
