package com.translator.observability

import java.util.concurrent.atomic.AtomicLong

/**
 * Severity level for structured observability logs (G1.9).
 *
 * In debug builds both [INFO] and [ERROR] are emitted to logcat.
 * In release builds only [ERROR] is emitted to avoid noisy logs.
 */
enum class LogSeverity {
    INFO,
    ERROR
}

/**
 * Immutable snapshot of per-scan structured metrics emitted at scan completion (G1.9).
 *
 * Deliberately excludes raw screen/OCR text to respect privacy rules (Section 8).
 */
data class ScanMetrics(
    val sessionId: String,
    val scanId: Long,
    val generation: Long,
    val frameTimestampNanos: Long,
    val captureMs: Long,
    val ocrMs: Long,
    val translateMs: Long,
    val renderMs: Long,
    val totalMs: Long,
    val blocksBeforeFilter: Int,
    val blocksFiltered: Int,
    val blocksRemaining: Int,
    val droppedFrameCount: Long,
    val outcome: String,
    val reason: String? = null
) {
    fun toLogMessage(): String = buildString {
        append("session_id=").append(sessionId)
        append(" scan_id=").append(scanId)
        append(" generation=").append(generation)
        append(" frame_timestamp=").append(frameTimestampNanos)
        append(" capture_ms=").append(captureMs)
        append(" ocr_ms=").append(ocrMs)
        append(" translate_ms=").append(translateMs)
        append(" render_ms=").append(renderMs)
        append(" total_ms=").append(totalMs)
        append(" block_before=").append(blocksBeforeFilter)
        append(" block_filtered=").append(blocksFiltered)
        append(" block_remaining=").append(blocksRemaining)
        append(" dropped_frame_count=").append(droppedFrameCount)
        append(" outcome=").append(outcome)
        if (!reason.isNullOrBlank()) {
            append(" reason=").append(reason.replace(' ', '_'))
        }
    }
}

/**
 * Tracks step durations and block counts for a single scan lifecycle.
 * Thread-safe enough for handoff from captureExecutor -> main handler via synchronized methods.
 */
class ScanTrace internal constructor(
    val sessionId: String,
    val scanId: Long,
    val generation: Long,
    private val startMs: Long,
    private val clockMs: () -> Long,
    private val onFinish: (ScanMetrics, LogSeverity) -> Unit
) {
    private var captureStartMs: Long = startMs
    private var captureDoneMs: Long? = null
    private var ocrStartMs: Long? = null
    private var ocrDoneMs: Long? = null
    private var translateStartMs: Long? = null
    private var translateDoneMs: Long? = null
    private var renderStartMs: Long? = null
    private var renderDoneMs: Long? = null

    private var frameTimestampNanos: Long = 0L
    private var droppedFrameCount: Long = 0L
    private var blocksBeforeFilter: Int = 0
    private var blocksFiltered: Int = 0
    private var blocksRemaining: Int = 0
    private var finished: Boolean = false

    @Synchronized
    fun markCaptureStarted() {
        captureStartMs = clockMs()
    }

    @Synchronized
    fun markCaptureFinished(frameTimestampNanos: Long, droppedFrameCount: Long) {
        this.frameTimestampNanos = frameTimestampNanos
        this.droppedFrameCount = droppedFrameCount
        captureDoneMs = clockMs()
    }

    @Synchronized
    fun markOcrStarted() {
        ocrStartMs = clockMs()
    }

    @Synchronized
    fun markOcrFinished(beforeFilter: Int, filtered: Int, remaining: Int) {
        blocksBeforeFilter = beforeFilter
        blocksFiltered = filtered
        blocksRemaining = remaining
        ocrDoneMs = clockMs()
    }

    @Synchronized
    fun markTranslateStarted() {
        translateStartMs = clockMs()
    }

    @Synchronized
    fun markTranslateFinished() {
        translateDoneMs = clockMs()
    }

    @Synchronized
    fun markRenderStarted() {
        renderStartMs = clockMs()
    }

    @Synchronized
    fun markRenderFinished(renderedBlocks: Int) {
        blocksRemaining = renderedBlocks
        renderDoneMs = clockMs()
    }

    @Synchronized
    fun finish(outcome: String, reason: String? = null, isError: Boolean = false): ScanMetrics? {
        if (finished) return null
        finished = true
        val endMs = clockMs()
        val metrics = ScanMetrics(
            sessionId = sessionId,
            scanId = scanId,
            generation = generation,
            frameTimestampNanos = frameTimestampNanos,
            captureMs = elapsed(captureStartMs, captureDoneMs),
            ocrMs = elapsed(ocrStartMs, ocrDoneMs),
            translateMs = elapsed(translateStartMs, translateDoneMs),
            renderMs = elapsed(renderStartMs, renderDoneMs),
            totalMs = (endMs - startMs).coerceAtLeast(0L),
            blocksBeforeFilter = blocksBeforeFilter,
            blocksFiltered = blocksFiltered,
            blocksRemaining = blocksRemaining,
            droppedFrameCount = droppedFrameCount,
            outcome = outcome,
            reason = reason
        )
        val severity = if (isError) LogSeverity.ERROR else LogSeverity.INFO
        onFinish(metrics, severity)
        return metrics
    }

    private fun elapsed(start: Long?, end: Long?): Long {
        if (start == null || end == null) return 0L
        return (end - start).coerceAtLeast(0L)
    }
}

/**
 * Compact structured observability logger for Overlay v3.2 (G1.9).
 *
 * - Unified tag: [TAG]
 * - Local logcat only (no network telemetry).
 * - Full scan summaries in debug builds; errors only in release builds.
 * - Never logs screen content or translated text.
 */
class ScanObservability(
    private val verboseEnabled: Boolean,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sink: (severity: LogSeverity, tag: String, message: String) -> Unit
) {
    private val sessionSeq = AtomicLong(0L)
    private val scanSeq = AtomicLong(0L)

    @Volatile
    var currentSessionId: String = "s0"
        private set

    fun startSession(prefix: String = "s"): String {
        val id = "$prefix${sessionSeq.incrementAndGet()}"
        currentSessionId = id
        scanSeq.set(0L)
        if (verboseEnabled) {
            sink(LogSeverity.INFO, TAG, "event=session_start session_id=$id")
        }
        return id
    }

    fun startScan(generation: Long): ScanTrace {
        val scanId = scanSeq.incrementAndGet()
        val sessionId = currentSessionId
        return ScanTrace(
            sessionId = sessionId,
            scanId = scanId,
            generation = generation,
            startMs = clockMs(),
            clockMs = clockMs,
            onFinish = { metrics, severity ->
                if (severity == LogSeverity.ERROR || verboseEnabled) {
                    sink(severity, TAG, "event=scan_summary ${metrics.toLogMessage()}")
                }
            }
        )
    }

    fun logEvent(event: String, details: String) {
        if (!verboseEnabled) return
        sink(LogSeverity.INFO, TAG, "event=$event session_id=$currentSessionId $details")
    }

    fun logError(event: String, details: String) {
        sink(LogSeverity.ERROR, TAG, "event=$event session_id=$currentSessionId $details")
    }

    companion object {
        const val TAG = "TranslatorObs"
    }
}
