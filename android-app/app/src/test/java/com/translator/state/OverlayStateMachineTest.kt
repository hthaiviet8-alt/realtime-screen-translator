package com.translator.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayStateMachineTest {

    @Test
    fun bubbleTap_followsIdleScanningShowingCycleAndIgnoresDuplicateTapWhileScanning() {
        val sm = OverlayStateMachine()
        assertEquals(OverlayState.IDLE, sm.state)

        val (a1, gen1) = sm.onBubbleTap()
        assertEquals(BubbleUiAction.START_SCAN, a1)
        assertEquals(OverlayState.SCANNING, sm.state)

        // Duplicate tap during SCANNING is ignored
        val (a2, gen2) = sm.onBubbleTap()
        assertEquals(BubbleUiAction.NONE, a2)
        assertEquals(gen1, gen2)
        assertEquals(OverlayState.SCANNING, sm.state)

        // Success -> SHOWING
        val ok = sm.onScanFinished(gen1, ScanResult.SUCCESS, blockCount = 3)
        assertTrue(ok.applied)
        assertEquals(OverlayState.SHOWING, sm.state)

        // Tap while SHOWING -> CLEAR_OVERLAY & IDLE
        val (a3, gen3) = sm.onBubbleTap()
        assertEquals(BubbleUiAction.CLEAR_OVERLAY, a3)
        assertEquals(OverlayState.IDLE, sm.state)
        assertTrue(gen3 > gen1)
    }

    @Test
    fun scanFinished_ignoresStaleGenerationResults() {
        val sm = OverlayStateMachine()
        val (_, gen1) = sm.onBubbleTap()
        sm.cancelOrReset(ResetReason.SCREEN_OFF)
        assertEquals(OverlayState.IDLE, sm.state)

        // Start a new scan (gen2)
        val (_, gen2) = sm.onBubbleTap()
        assertTrue(gen2 > gen1)

        // Stale gen1 SUCCESS must be ignored completely
        val stale = sm.onScanFinished(gen1, ScanResult.SUCCESS, blockCount = 5)
        assertFalse(stale.applied)
        assertEquals(OverlayState.SCANNING, sm.state)

        // Current gen2 EMPTY transitions cleanly to IDLE with no hint
        val cur = sm.onScanFinished(gen2, ScanResult.EMPTY)
        assertTrue(cur.applied)
        assertFalse(cur.shouldShowRescanHint)
        assertEquals(OverlayState.IDLE, sm.state)
    }

    @Test
    fun scanFinished_failedTimeoutCancelledAllReturnToIdle() {
        val sm = OverlayStateMachine()

        for (result in listOf(ScanResult.EMPTY, ScanResult.FAILED, ScanResult.TIMEOUT, ScanResult.CANCELLED)) {
            val (_, gen) = sm.onBubbleTap()
            assertEquals(OverlayState.SCANNING, sm.state)
            val out = sm.onScanFinished(gen, result)
            assertTrue(out.applied)
            assertEquals(OverlayState.IDLE, sm.state)
            assertFalse(out.shouldShowRescanHint)
        }
    }

    @Test
    fun cancelOrReset_fromScanningPreventsLaterSuccessFromChangingState() {
        val sm = OverlayStateMachine()
        val (_, gen1) = sm.onBubbleTap()

        val cancelled = sm.cancelOrReset(ResetReason.PROJECTION_STOPPED)
        assertTrue(cancelled.applied)
        assertEquals(OverlayState.IDLE, sm.state)

        val late = sm.onScanFinished(gen1, ScanResult.SUCCESS, blockCount = 2)
        assertFalse(late.applied)
        assertEquals(OverlayState.IDLE, sm.state)
    }

    @Test
    fun rescanHint_singleInitialBlockInvalidatedTriggersHintAndMovesToIdle() {
        val sm = OverlayStateMachine()
        val (_, gen) = sm.onBubbleTap()
        sm.onScanFinished(gen, ScanResult.SUCCESS, blockCount = 1)

        val out = sm.onBlocksInvalidated(newlyInvalidated = 1, remainingCount = 0)
        assertTrue(out.applied)
        assertEquals(OverlayState.IDLE, out.newState)
        assertTrue(out.shouldShowRescanHint)
    }

    @Test
    fun rescanHint_cumulativeInvalidationOver50PercentTriggersOnce() {
        val sm = OverlayStateMachine()
        val (_, gen) = sm.onBubbleTap()
        sm.onScanFinished(gen, ScanResult.SUCCESS, blockCount = 3)

        // 1 of 3 invalidated -> no hint yet (needs >=2 and >50%)
        val first = sm.onBlocksInvalidated(newlyInvalidated = 1, remainingCount = 2)
        assertEquals(OverlayState.SHOWING, first.newState)
        assertFalse(first.shouldShowRescanHint)

        // 2 of 3 invalidated -> >=2 and 66% > 50% -> hint!
        val second = sm.onBlocksInvalidated(newlyInvalidated = 1, remainingCount = 1)
        assertEquals(OverlayState.SHOWING, second.newState)
        assertTrue(second.shouldShowRescanHint)

        // 3rd invalidated -> remaining 0 -> moves to IDLE, hint NOT duplicated
        val third = sm.onBlocksInvalidated(newlyInvalidated = 1, remainingCount = 0)
        assertEquals(OverlayState.IDLE, third.newState)
        assertFalse(third.shouldShowRescanHint)
    }

    @Test
    fun shouldSuggestRescan_boundaryCases() {
        // 0 initial -> false
        assertFalse(OverlayStateMachine.shouldSuggestRescan(0, 0, 0))
        // 1 initial, 1 invalidated -> true
        assertTrue(OverlayStateMachine.shouldSuggestRescan(1, 1, 0))
        // 4 initial, 2 invalidated, 2 remaining -> exactly 50%, NOT > 50% -> false
        assertFalse(OverlayStateMachine.shouldSuggestRescan(4, 2, 2))
        // 4 initial, 3 invalidated, 1 remaining -> 75% > 50% -> true
        assertTrue(OverlayStateMachine.shouldSuggestRescan(4, 3, 1))
        // 2 initial, 2 invalidated, 0 remaining -> >=2 and 0 remaining -> true
        assertTrue(OverlayStateMachine.shouldSuggestRescan(2, 2, 0))
        // 5 initial, 1 invalidated, 4 remaining -> <2 invalidated -> false
        assertFalse(OverlayStateMachine.shouldSuggestRescan(5, 1, 4))
    }
}
