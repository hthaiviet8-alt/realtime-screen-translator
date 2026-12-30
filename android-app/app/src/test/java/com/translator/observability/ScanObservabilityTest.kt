package com.translator.observability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanObservabilityTest {

    private data class LogEntry(
        val severity: LogSeverity,
        val tag: String,
        val message: String
    )

    @Test
    fun debugMode_emitsFullStructuredScanSummaryWithAllRequiredFields() {
        var nowMs = 100L
        val logs = mutableListOf<LogEntry>()
        val obs = ScanObservability(
            verboseEnabled = true,
            clockMs = { nowMs },
            sink = { sev, tag, msg -> logs.add(LogEntry(sev, tag, msg)) }
        )

        val sessionId = obs.startSession()
        val trace = obs.startScan(generation = 3L)
        trace.markCaptureStarted()
        nowMs = 140L
        trace.markCaptureFinished(frameTimestampNanos = 999_000L, droppedFrameCount = 2L)
        trace.markOcrStarted()
        nowMs = 260L
        trace.markOcrFinished(beforeFilter = 10, filtered = 4, remaining = 6)
        trace.markTranslateStarted()
        nowMs = 410L
        trace.markTranslateFinished()
        trace.markRenderStarted()
        nowMs = 435L
        trace.markRenderFinished(renderedBlocks = 5)
        val metrics = trace.finish(outcome = "SUCCESS")

        assertEquals(sessionId, metrics?.sessionId)
        assertEquals(1L, metrics?.scanId)
        assertEquals(3L, metrics?.generation)
        assertEquals(999_000L, metrics?.frameTimestampNanos)
        assertEquals(40L, metrics?.captureMs)
        assertEquals(120L, metrics?.ocrMs)
        assertEquals(150L, metrics?.translateMs)
        assertEquals(25L, metrics?.renderMs)
        assertEquals(335L, metrics?.totalMs)
        assertEquals(10, metrics?.blocksBeforeFilter)
        assertEquals(4, metrics?.blocksFiltered)
        assertEquals(5, metrics?.blocksRemaining)
        assertEquals(2L, metrics?.droppedFrameCount)

        val summary = logs.last()
        assertEquals(ScanObservability.TAG, summary.tag)
        assertEquals(LogSeverity.INFO, summary.severity)
        assertTrue(summary.message.contains("session_id=$sessionId"))
        assertTrue(summary.message.contains("scan_id=1"))
        assertTrue(summary.message.contains("generation=3"))
        assertTrue(summary.message.contains("frame_timestamp=999000"))
        assertTrue(summary.message.contains("capture_ms=40"))
        assertTrue(summary.message.contains("ocr_ms=120"))
        assertTrue(summary.message.contains("translate_ms=150"))
        assertTrue(summary.message.contains("render_ms=25"))
        assertTrue(summary.message.contains("total_ms=335"))
        assertTrue(summary.message.contains("block_before=10"))
        assertTrue(summary.message.contains("block_filtered=4"))
        assertTrue(summary.message.contains("block_remaining=5"))
        assertTrue(summary.message.contains("dropped_frame_count=2"))
        assertTrue(summary.message.contains("outcome=SUCCESS"))
    }

    @Test
    fun releaseMode_suppressesInfoLogsAndEmitsErrorsOnly() {
        val logs = mutableListOf<LogEntry>()
        val obs = ScanObservability(
            verboseEnabled = false,
            clockMs = { 50L },
            sink = { sev, tag, msg -> logs.add(LogEntry(sev, tag, msg)) }
        )

        obs.startSession()
        obs.logEvent("roi_toggle", "enabled=true")
        obs.startScan(generation = 1L).finish(outcome = "SUCCESS")
        assertTrue("Release mode must not emit INFO logs", logs.isEmpty())

        obs.startScan(generation = 2L).finish(outcome = "FAILED", reason = "ocr error", isError = true)
        obs.logError("border_error", "reason=sample_failed")

        assertEquals(2, logs.size)
        assertTrue(logs.all { it.severity == LogSeverity.ERROR })
        assertTrue(logs[0].message.contains("reason=ocr_error"))
        assertTrue(logs[1].message.contains("event=border_error"))
    }

    @Test
    fun finish_isIdempotentAndHandlesMissingStepsWithoutNegativeDurations() {
        var nowMs = 500L
        val logs = mutableListOf<LogEntry>()
        val obs = ScanObservability(
            verboseEnabled = true,
            clockMs = { nowMs },
            sink = { sev, tag, msg -> logs.add(LogEntry(sev, tag, msg)) }
        )

        val trace = obs.startScan(generation = 7L)
        nowMs = 450L // simulated clock regression
        val first = trace.finish(outcome = "CANCELLED", reason = "user_tap")
        val second = trace.finish(outcome = "SUCCESS")

        assertEquals(0L, first?.captureMs)
        assertEquals(0L, first?.ocrMs)
        assertEquals(0L, first?.translateMs)
        assertEquals(0L, first?.renderMs)
        assertEquals(0L, first?.totalMs)
        assertNull(second)
        assertEquals(1, logs.size)
        assertFalse(logs[0].message.contains("-"))
    }

    @Test
    fun startSession_resetsScanIdSequencePerSession() {
        val obs = ScanObservability(verboseEnabled = false, sink = { _, _, _ -> })
        val s1 = obs.startSession()
        assertEquals(1L, obs.startScan(1L).scanId)
        assertEquals(2L, obs.startScan(2L).scanId)

        val s2 = obs.startSession()
        assertTrue(s1 != s2)
        assertEquals(1L, obs.startScan(3L).scanId)
    }
}
