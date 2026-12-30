package com.translator.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.ArrayDeque

class FrameCoordinatorTest {

    private class FakeFrame(
        override val width: Int,
        override val height: Int,
        override val timestampNanos: Long,
        override val pixelStride: Int = 4,
        override val rowStride: Int = width * pixelStride,
        override val buffer: ByteBuffer = ByteBuffer.allocate(rowStride * height)
    ) : CapturedFrame {
        var closeCalls = 0
        override fun close() {
            closeCalls++
        }
    }

    private fun queueSource(vararg frames: FakeFrame?): FrameSource {
        var index = 0
        return FrameSource { if (index >= frames.size) null else frames[index++] }
    }

    @Test
    fun pollCleanFrame_dropsStaleFramesAndAcceptsFirstNewerFrame() {
        val stale1 = FakeFrame(4, 4, timestampNanos = 90L)
        val stale2 = FakeFrame(4, 4, timestampNanos = 100L) // equal to minTs -> stale
        val clean = FakeFrame(4, 4, timestampNanos = 101L)
        val events = mutableListOf<String>()
        var nowMs = 0L

        val coordinator = FrameCoordinator(
            source = queueSource(stale1, stale2, clean),
            timeoutClockMs = { nowMs },
            sleepMs = { nowMs += it },
            logger = { event, _ -> events.add(event) }
        )

        val result = coordinator.pollCleanFrame(
            minTimestampNanos = 100L,
            timeoutMs = 200L,
            pollIntervalMs = 10L
        ) { frame ->
            frame.timestampNanos
        }

        assertEquals(FrameOutcome.ACQUIRED, result.outcome)
        assertEquals(101L, result.value)
        assertEquals(2, result.droppedCount)
        assertEquals(1, stale1.closeCalls)
        assertEquals(1, stale2.closeCalls)
        assertEquals(1, clean.closeCalls)

        val counters = coordinator.snapshotCounters()
        assertEquals(3L, counters.acquired)
        assertEquals(3L, counters.closed)
        assertEquals(2L, counters.dropped)
        assertTrue(events.contains("frame_acquired"))
        assertTrue(events.contains("frame_dropped"))
        assertTrue(events.contains("frame_closed"))
    }

    @Test
    fun pollCleanFrame_returnsTimeoutWhenOnlyStaleOrNullFramesArrive() {
        val stale = FakeFrame(4, 4, timestampNanos = 50L)
        var nowMs = 0L
        val coordinator = FrameCoordinator(
            source = queueSource(stale, null, null, null),
            timeoutClockMs = { nowMs },
            sleepMs = { nowMs += it }
        )

        val result = coordinator.pollCleanFrame(
            minTimestampNanos = 100L,
            timeoutMs = 40L,
            pollIntervalMs = 15L
        ) { it.width }

        assertEquals(FrameOutcome.TIMEOUT, result.outcome)
        assertNull(result.value)
        assertEquals(1, result.droppedCount)
        assertEquals(1, stale.closeCalls)
        val counters = coordinator.snapshotCounters()
        assertEquals(counters.acquired, counters.closed)
    }

    @Test
    fun pollCleanFrame_returnsCancelledImmediatelyWhenFlagSet() {
        val frame = FakeFrame(4, 4, timestampNanos = 500L)
        val coordinator = FrameCoordinator(source = queueSource(frame))

        val result = coordinator.pollCleanFrame(
            minTimestampNanos = 100L,
            timeoutMs = 100L,
            isCancelled = { true }
        ) { it.width }

        assertEquals(FrameOutcome.CANCELLED, result.outcome)
        assertEquals(0, frame.closeCalls)
        assertEquals(0L, coordinator.snapshotCounters().acquired)
    }

    @Test
    fun pollCleanFrame_closesFrameExactlyOnceEvenWhenExtractorThrowsOrDoubleCloses() {
        val frame = FakeFrame(4, 4, timestampNanos = 200L)
        val coordinator = FrameCoordinator(source = queueSource(frame))

        val result = coordinator.pollCleanFrame<Int>(
            minTimestampNanos = 100L,
            timeoutMs = 100L
        ) { f ->
            f.close() // simulate accidental extra close inside extractor
            throw IllegalStateException("boom")
        }

        assertEquals(FrameOutcome.ERROR, result.outcome)
        assertEquals("boom", result.errorMessage)
        assertEquals(1, frame.closeCalls)
        val counters = coordinator.snapshotCounters()
        assertEquals(1L, counters.acquired)
        assertEquals(1L, counters.closed)
    }

    @Test
    fun readPixelLuma_respectsRowStridePaddingAndClamping() {
        val width = 2
        val height = 2
        val pixelStride = 4
        val rowStride = 12 // 4 bytes padding per row
        val buffer = ByteBuffer.allocate(rowStride * height)

        // (0,0) = white (255,255,255)
        buffer.put(0, 255.toByte()); buffer.put(1, 255.toByte()); buffer.put(2, 255.toByte())
        // (1,1) at offset = 1*12 + 1*4 = 16 -> pure red (255,0,0)
        buffer.put(16, 255.toByte()); buffer.put(17, 0.toByte()); buffer.put(18, 0.toByte())

        assertEquals(255, FrameCoordinator.readPixelLuma(buffer, width, height, rowStride, pixelStride, 0, 0))
        // Clamped out-of-bounds (-5, -5) -> (0,0)
        assertEquals(255, FrameCoordinator.readPixelLuma(buffer, width, height, rowStride, pixelStride, -5, -5))
        // (255 * 77) >> 8 = 19635 >> 8 = 76
        assertEquals(76, FrameCoordinator.readPixelLuma(buffer, width, height, rowStride, pixelStride, 1, 1))
        // Clamped out-of-bounds (99, 99) -> (1,1)
        assertEquals(76, FrameCoordinator.readPixelLuma(buffer, width, height, rowStride, pixelStride, 99, 99))
    }

    @Test
    fun pollCleanFrame_returnsStaleFallbackOnTimeoutWhenEnabled() {
        val stale1 = FakeFrame(4, 4, timestampNanos = 50L)
        val stale2 = FakeFrame(8, 8, timestampNanos = 80L)
        val discarded = mutableListOf<Long>()
        var nowMs = 0L

        val coordinator = FrameCoordinator(
            source = queueSource(stale1, stale2, null, null),
            timeoutClockMs = { nowMs },
            sleepMs = { nowMs += it }
        )

        val result = coordinator.pollCleanFrame(
            minTimestampNanos = 100L,
            timeoutMs = 40L,
            pollIntervalMs = 15L,
            allowStaleFallbackOnTimeout = true,
            onDiscardFallback = { discarded.add(it) }
        ) { it.timestampNanos }

        assertEquals(FrameOutcome.ACQUIRED, result.outcome)
        assertEquals(80L, result.value)
        assertEquals(2, result.droppedCount)
        assertEquals(listOf(50L), discarded)
        assertEquals(1, stale1.closeCalls)
        assertEquals(1, stale2.closeCalls)
        val counters = coordinator.snapshotCounters()
        assertEquals(counters.acquired, counters.closed)
    }

    @Test
    fun pollCleanFrame_discardsStaleFallbackWhenCleanFrameArrivesLater() {
        val stale = FakeFrame(4, 4, timestampNanos = 50L)
        val clean = FakeFrame(4, 4, timestampNanos = 150L)
        val discarded = mutableListOf<Long>()
        var nowMs = 0L

        val coordinator = FrameCoordinator(
            source = queueSource(stale, clean),
            timeoutClockMs = { nowMs },
            sleepMs = { nowMs += it }
        )

        val result = coordinator.pollCleanFrame(
            minTimestampNanos = 100L,
            timeoutMs = 100L,
            pollIntervalMs = 10L,
            allowStaleFallbackOnTimeout = true,
            onDiscardFallback = { discarded.add(it) }
        ) { it.timestampNanos }

        assertEquals(FrameOutcome.ACQUIRED, result.outcome)
        assertEquals(150L, result.value)
        assertEquals(1, result.droppedCount)
        assertEquals(listOf(50L), discarded)
        assertEquals(1, stale.closeCalls)
        assertEquals(1, clean.closeCalls)
        val counters = coordinator.snapshotCounters()
        assertEquals(counters.acquired, counters.closed)
    }
}
