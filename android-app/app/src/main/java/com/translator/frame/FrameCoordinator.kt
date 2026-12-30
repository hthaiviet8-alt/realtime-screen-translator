package com.translator.frame

import java.nio.ByteBuffer

/**
 * Abstraction over a single captured RGBA_8888 frame.
 * Implementations must make [close] idempotent.
 */
interface CapturedFrame : AutoCloseable {
    val width: Int
    val height: Int
    val timestampNanos: Long
    val pixelStride: Int
    val rowStride: Int
    val buffer: ByteBuffer
}

/**
 * Source of frames owned exclusively by [FrameCoordinator].
 * In production this wraps [android.media.ImageReader]; in JVM unit tests it is a fake source.
 */
fun interface FrameSource {
    fun acquireLatest(): CapturedFrame?
}

enum class FrameOutcome {
    ACQUIRED,
    TIMEOUT,
    CANCELLED,
    ERROR
}

data class FrameResult<T>(
    val outcome: FrameOutcome,
    val value: T? = null,
    val timestampNanos: Long = 0L,
    val droppedCount: Int = 0,
    val errorMessage: String? = null
)

data class FrameCounters(
    val acquired: Long,
    val closed: Long,
    val dropped: Long
)

/**
 * Single owner of frame acquisition and disposal (Plan v3.2 Sections 1.2, 1.3, 1.4).
 *
 * - Only [FrameCoordinator] calls [FrameSource.acquireLatest] and [CapturedFrame.close].
 * - Consumers never receive a raw [CapturedFrame] or [ByteBuffer] outside the extractor callback.
 * - Every acquired frame is closed exactly once inside a `finally` block.
 * - Clean-frame gate rejects stale frames whose `timestampNanos <= minTimestampNanos`.
 */
class FrameCoordinator(
    private val source: FrameSource,
    private val timeoutClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    private val logger: (event: String, details: String) -> Unit = { _, _ -> }
) {
    private val lock = Any()
    private var acquiredCount = 0L
    private var closedCount = 0L
    private var droppedCount = 0L

    /**
     * Polls until a frame with `timestampNanos > minTimestampNanos` is acquired,
     * [timeoutMs] expires, or [isCancelled] returns true.
     *
     * Must be called off the main thread when [timeoutMs] > 0.
     */
    fun <T> pollCleanFrame(
        minTimestampNanos: Long,
        timeoutMs: Long,
        pollIntervalMs: Long = 16L,
        isCancelled: () -> Boolean = { false },
        allowStaleFallbackOnTimeout: Boolean = false,
        onDiscardFallback: (T) -> Unit = {},
        extractor: (CapturedFrame) -> T
    ): FrameResult<T> {
        val deadlineMs = timeoutClockMs() + timeoutMs.coerceAtLeast(0L)
        var localDropped = 0
        var hasStaleFallback = false
        var staleFallbackValue: T? = null
        var staleFallbackTimestamp = 0L

        fun clearStaleFallback() {
            if (hasStaleFallback) {
                val old = staleFallbackValue
                staleFallbackValue = null
                hasStaleFallback = false
                staleFallbackTimestamp = 0L
                if (old != null) {
                    try { onDiscardFallback(old) } catch (_: Throwable) {}
                }
            }
        }

        while (true) {
            if (isCancelled()) {
                clearStaleFallback()
                return FrameResult(
                    outcome = FrameOutcome.CANCELLED,
                    droppedCount = localDropped
                )
            }

            val attempt = synchronized(lock) {
                acquireAndProcessLocked(
                    minTimestampNanos = minTimestampNanos,
                    acceptAnyTimestamp = false,
                    captureStaleFallback = allowStaleFallbackOnTimeout,
                    extractor = extractor
                )
            }

            when (attempt.status) {
                AttemptStatus.OK -> {
                    clearStaleFallback()
                    return FrameResult(
                        outcome = FrameOutcome.ACQUIRED,
                        value = attempt.value,
                        timestampNanos = attempt.timestampNanos,
                        droppedCount = localDropped
                    )
                }
                AttemptStatus.DROPPED_STALE -> {
                    localDropped++
                    if (allowStaleFallbackOnTimeout && attempt.value != null) {
                        clearStaleFallback()
                        staleFallbackValue = attempt.value
                        staleFallbackTimestamp = attempt.timestampNanos
                        hasStaleFallback = true
                    }
                }
                AttemptStatus.NO_FRAME -> {
                    // Wait until next poll interval or timeout.
                }
                AttemptStatus.ERROR -> {
                    clearStaleFallback()
                    return FrameResult(
                        outcome = FrameOutcome.ERROR,
                        droppedCount = localDropped,
                        errorMessage = attempt.errorMessage
                    )
                }
            }

            val remaining = deadlineMs - timeoutClockMs()
            if (remaining <= 0L) {
                if (hasStaleFallback && staleFallbackValue != null) {
                    val value = staleFallbackValue
                    val ts = staleFallbackTimestamp
                    staleFallbackValue = null
                    hasStaleFallback = false
                    logger(
                        "frame_fallback_stale",
                        "ts=$ts dropped_frame_count=$localDropped"
                    )
                    return FrameResult(
                        outcome = FrameOutcome.ACQUIRED,
                        value = value,
                        timestampNanos = ts,
                        droppedCount = localDropped
                    )
                }
                return FrameResult(
                    outcome = FrameOutcome.TIMEOUT,
                    droppedCount = localDropped
                )
            }

            try {
                sleepMs(minOf(pollIntervalMs.coerceAtLeast(1L), remaining))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                clearStaleFallback()
                return FrameResult(
                    outcome = FrameOutcome.CANCELLED,
                    droppedCount = localDropped
                )
            }
        }
    }

    /**
     * Single-shot non-blocking read of the latest available frame (e.g. for background BorderSampler).
     * Still enforces single ownership and guaranteed single close.
     */
    fun <T> withLatestFrame(
        isCancelled: () -> Boolean = { false },
        extractor: (CapturedFrame) -> T
    ): FrameResult<T> {
        if (isCancelled()) {
            return FrameResult(outcome = FrameOutcome.CANCELLED)
        }
        val attempt = synchronized(lock) {
            acquireAndProcessLocked(
                minTimestampNanos = Long.MIN_VALUE,
                acceptAnyTimestamp = true,
                extractor = extractor
            )
        }
        return when (attempt.status) {
            AttemptStatus.OK -> FrameResult(
                outcome = FrameOutcome.ACQUIRED,
                value = attempt.value,
                timestampNanos = attempt.timestampNanos
            )
            AttemptStatus.NO_FRAME, AttemptStatus.DROPPED_STALE -> FrameResult(
                outcome = FrameOutcome.TIMEOUT
            )
            AttemptStatus.ERROR -> FrameResult(
                outcome = FrameOutcome.ERROR,
                errorMessage = attempt.errorMessage
            )
        }
    }

    fun snapshotCounters(): FrameCounters = synchronized(lock) {
        FrameCounters(
            acquired = acquiredCount,
            closed = closedCount,
            dropped = droppedCount
        )
    }

    private enum class AttemptStatus { OK, NO_FRAME, DROPPED_STALE, ERROR }

    private class AttemptResult<T>(
        val status: AttemptStatus,
        val value: T? = null,
        val timestampNanos: Long = 0L,
        val errorMessage: String? = null
    )

    private fun <T> acquireAndProcessLocked(
        minTimestampNanos: Long,
        acceptAnyTimestamp: Boolean,
        captureStaleFallback: Boolean = false,
        extractor: (CapturedFrame) -> T
    ): AttemptResult<T> {
        val rawFrame = try {
            source.acquireLatest()
        } catch (t: Throwable) {
            logger("frame_error", "acquireLatest failed: ${t::class.java.simpleName}: ${t.message}")
            return AttemptResult(AttemptStatus.ERROR, errorMessage = t.message ?: t::class.java.simpleName)
        } ?: return AttemptResult(AttemptStatus.NO_FRAME)

        acquiredCount++
        val ts = rawFrame.timestampNanos
        val frame = IdempotentFrame(rawFrame) {
            closedCount++
            logger("frame_closed", "ts=$ts acquired=$acquiredCount closed=$closedCount")
        }
        logger(
            "frame_acquired",
            "ts=$ts size=${frame.width}x${frame.height} rowStride=${frame.rowStride} " +
                "acquired=$acquiredCount closed=$closedCount"
        )

        return try {
            if (!acceptAnyTimestamp && ts <= minTimestampNanos) {
                droppedCount++
                logger(
                    "frame_dropped",
                    "ts=$ts minTs=$minTimestampNanos dropped_frame_count=$droppedCount"
                )
                val fallback = if (captureStaleFallback) {
                    frame.buffer.rewind()
                    extractor(frame)
                } else {
                    null
                }
                AttemptResult(AttemptStatus.DROPPED_STALE, value = fallback, timestampNanos = ts)
            } else {
                frame.buffer.rewind()
                val extracted = extractor(frame)
                AttemptResult(AttemptStatus.OK, value = extracted, timestampNanos = ts)
            }
        } catch (t: Throwable) {
            logger("frame_error", "extractor failed: ${t::class.java.simpleName}: ${t.message}")
            AttemptResult(AttemptStatus.ERROR, errorMessage = t.message ?: t::class.java.simpleName)
        } finally {
            try {
                frame.closeOnce()
            } catch (t: Throwable) {
                logger("frame_error", "close failed: ${t::class.java.simpleName}: ${t.message}")
            }
        }
    }

    private class IdempotentFrame(
        private val delegate: CapturedFrame,
        private val onClosed: () -> Unit
    ) : CapturedFrame by delegate {
        private var isClosed = false

        fun closeOnce(): Boolean {
            if (isClosed) return false
            isClosed = true
            try {
                delegate.close()
            } finally {
                onClosed()
            }
            return true
        }

        override fun close() {
            closeOnce()
        }
    }

    companion object {
        /**
         * Computes the byte offset in an RGBA_8888 buffer respecting [rowStride] and [pixelStride],
         * clamping coordinates into `[0, width - 1] x [0, height - 1]`.
         */
        fun pixelOffset(width: Int, height: Int, rowStride: Int, pixelStride: Int, x: Int, y: Int): Int {
            val cx = x.coerceIn(0, (width - 1).coerceAtLeast(0))
            val cy = y.coerceIn(0, (height - 1).coerceAtLeast(0))
            return cy * rowStride + cx * pixelStride
        }

        /**
         * Computes perceived luma (0..255) directly from an RGBA_8888 buffer using
         * `luma = (R*77 + G*150 + B*29) >> 8`.
         */
        fun readPixelLuma(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
            x: Int,
            y: Int
        ): Int {
            if (width <= 0 || height <= 0) return 0
            val offset = pixelOffset(width, height, rowStride, pixelStride, x, y)
            if (offset < 0 || offset + 2 >= buffer.limit()) return 0
            val r = buffer.get(offset).toInt() and 0xFF
            val g = buffer.get(offset + 1).toInt() and 0xFF
            val b = buffer.get(offset + 2).toInt() and 0xFF
            return (r * 77 + g * 150 + b * 29) shr 8
        }
    }
}
