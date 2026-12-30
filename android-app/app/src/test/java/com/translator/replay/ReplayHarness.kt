package com.translator.replay

import com.translator.border.BorderEvidenceState
import com.translator.border.BorderSampler
import com.translator.border.BoxBounds
import com.translator.ocr.BlockOverlapResolver
import com.translator.ocr.OcrBlock
import com.translator.ocr.OcrNoiseFilter
import com.translator.state.OverlayState
import com.translator.state.OverlayStateMachine
import com.translator.state.ScanResult
import java.io.File
import kotlin.math.ceil

/**
 * Dataset scenario groups from Plan v3.2 Section 7.1.
 */
enum class ReplayScenarioGroup {
    A, // Normal dialogue
    B, // Multi-line dialogue
    C, // Small text
    D, // Popup and menu
    E, // Moving background
    F, // Text occlusion effects (sparkle, rain, light)
    G, // Text near screen edge
    H  // Multiple adjacent blocks
}

/**
 * Single OCR candidate block inside a replay frame with manual ground-truth labels.
 */
data class ReplayBlockCandidate(
    val id: String,
    val text: String,
    val bounds: BoxBounds,
    val confidence: Float = 0.9f,
    val isVertical: Boolean = false,
    val expectedKeepAfterFilter: Boolean,
    val expectedValidAfterBorder: Boolean = expectedKeepAfterFilter
)

/**
 * Replay test case representing a baseline frame plus 0..N follow-up frames
 * for evaluating `OcrNoiseFilter`, `BlockOverlapResolver`, `BorderSampler`, and `OverlayStateMachine`.
 */
data class ReplayFrameCase(
    val id: String,
    val group: ReplayScenarioGroup,
    val width: Int,
    val height: Int,
    val bubbleBounds: BoxBounds? = null,
    val candidates: List<ReplayBlockCandidate>,
    val baselineLuma: (x: Int, y: Int) -> Int,
    val followUpLumas: List<(x: Int, y: Int) -> Int> = emptyList(),
    val expectedFinalState: OverlayState? = null
)

data class ReplayFrameOutcome(
    val id: String,
    val group: ReplayScenarioGroup,
    val latencyMs: Double,
    val keptBlockTexts: List<String>,
    val hiddenBlockTexts: List<String>,
    val finalState: OverlayState,
    val falseHides: Int,
    val falseKeeps: Int,
    val bboxErrors: Int,
    val stateMismatch: Boolean
)

data class ReplayReport(
    val totalFrames: Int,
    val totalValidExpected: Int,
    val totalInvalidExpected: Int,
    val falseHideCount: Int,
    val falseKeepCount: Int,
    val bboxErrorCount: Int,
    val stateMismatchCount: Int,
    val avgLatencyMs: Double,
    val p95LatencyMs: Double,
    val perFrame: List<ReplayFrameOutcome>
) {
    val falseHideRate: Double
        get() = if (totalValidExpected == 0) 0.0 else falseHideCount.toDouble() / totalValidExpected

    val falseKeepRate: Double
        get() = if (totalInvalidExpected == 0) 0.0 else falseKeepCount.toDouble() / totalInvalidExpected

    fun toFormattedSummary(): String = buildString {
        appendLine("=== Replay Report (G1.11) ===")
        appendLine("frames=$totalFrames valid_expected=$totalValidExpected invalid_expected=$totalInvalidExpected")
        appendLine("false_hide=$falseHideCount (${"%.2f".format(falseHideRate * 100)}%)")
        appendLine("false_keep=$falseKeepCount (${"%.2f".format(falseKeepRate * 100)}%)")
        appendLine("bbox_errors=$bboxErrorCount state_mismatches=$stateMismatchCount")
        appendLine("latency_avg_ms=${"%.3f".format(avgLatencyMs)} latency_p95_ms=${"%.3f".format(p95LatencyMs)}")
    }
}

/**
 * Local debug replay runner (Plan v3.2 G1.11).
 *
 * Lives under `src/test` so neither test code nor replay datasets ever ship in release APKs.
 * Real frame datasets (30–50 frames) stay strictly local in a gitignored directory.
 */
class ReplayHarness(
    private val noiseFilter: OcrNoiseFilter = OcrNoiseFilter(),
    private val overlapResolver: BlockOverlapResolver = BlockOverlapResolver(),
    private val borderSampler: BorderSampler = BorderSampler(),
    private val clockNanos: () -> Long = { System.nanoTime() }
) {

    fun run(cases: List<ReplayFrameCase>): ReplayReport {
        var totalValid = 0
        var totalInvalid = 0
        var falseHides = 0
        var falseKeeps = 0
        var bboxErrors = 0
        var stateMismatches = 0
        val latenciesMs = mutableListOf<Double>()
        val outcomes = mutableListOf<ReplayFrameOutcome>()

        for (frame in cases) {
            val startNs = clockNanos()
            val outcome = runSingle(frame)
            val elapsedMs = (clockNanos() - startNs).coerceAtLeast(0L) / 1_000_000.0
            latenciesMs.add(elapsedMs)

            for (candidate in frame.candidates) {
                if (candidate.expectedKeepAfterFilter && candidate.expectedValidAfterBorder) {
                    totalValid++
                } else {
                    totalInvalid++
                }
            }
            falseHides += outcome.falseHides
            falseKeeps += outcome.falseKeeps
            bboxErrors += outcome.bboxErrors
            if (outcome.stateMismatch) stateMismatches++
            outcomes.add(outcome.copy(latencyMs = elapsedMs))
        }

        val avgMs = if (latenciesMs.isEmpty()) 0.0 else latenciesMs.average()
        val p95Ms = computeP95(latenciesMs)
        return ReplayReport(
            totalFrames = cases.size,
            totalValidExpected = totalValid,
            totalInvalidExpected = totalInvalid,
            falseHideCount = falseHides,
            falseKeepCount = falseKeeps,
            bboxErrorCount = bboxErrors,
            stateMismatchCount = stateMismatches,
            avgLatencyMs = avgMs,
            p95LatencyMs = p95Ms,
            perFrame = outcomes
        )
    }

    private fun runSingle(frame: ReplayFrameCase): ReplayFrameOutcome {
        val stateMachine = OverlayStateMachine()
        val (_, gen) = stateMachine.onBubbleTap()

        // Stage 1: OCR noise filtering
        val filtered = frame.candidates.mapNotNull { candidate ->
            if (!noiseFilter.shouldKeep(candidate.text, candidate.bounds, frame.bubbleBounds)) {
                null
            } else {
                OcrBlock(
                    text = noiseFilter.normalizeText(candidate.text),
                    bounds = candidate.bounds,
                    confidence = candidate.confidence,
                    isVertical = candidate.isVertical
                )
            }
        }

        // Stage 2: 3-stage overlap resolution
        val resolvedBlocks = overlapResolver.resolve(
            filtered,
            screenWidth = frame.width,
            screenHeight = frame.height
        ).blocks

        if (resolvedBlocks.isEmpty()) {
            stateMachine.onScanFinished(gen, ScanResult.EMPTY, 0)
        } else {
            stateMachine.onScanFinished(gen, ScanResult.SUCCESS, resolvedBlocks.size)
        }

        // Stage 3: BorderSampler baseline + follow-up ticks
        borderSampler.reset()
        val activeBlocks = resolvedBlocks.mapIndexed { idx, block ->
            val id = "${frame.id}_b$idx"
            val baseline = borderSampler.sample(frame.width, frame.height, block.bounds, frame.baselineLuma)
            Triple(id, block, baseline)
        }.toMutableList()
        val hiddenTexts = mutableListOf<String>()

        for (followUp in frame.followUpLumas) {
            if (activeBlocks.isEmpty()) break
            var removed = 0
            val iter = activeBlocks.iterator()
            while (iter.hasNext()) {
                val (id, block, baseline) = iter.next()
                val cur = borderSampler.sample(frame.width, frame.height, block.bounds, followUp)
                val check = borderSampler.evaluate(id, baseline, cur)
                if (check.state == BorderEvidenceState.INVALID) {
                    iter.remove()
                    hiddenTexts.add(block.text)
                    removed++
                }
            }
            if (removed > 0) {
                stateMachine.onBlocksInvalidated(removed, activeBlocks.size)
            }
        }

        // Compare against manual ground-truth labels
        val visibleByNormText = activeBlocks.associateBy { it.second.text.lowercase() }
        var frameFalseHides = 0
        var frameFalseKeeps = 0
        var frameBboxErrors = 0

        for (candidate in frame.candidates) {
            val normText = noiseFilter.normalizeText(candidate.text).lowercase()
            val expectedVisible = candidate.expectedKeepAfterFilter && candidate.expectedValidAfterBorder
            val matched = visibleByNormText[normText]
            if (expectedVisible && matched == null) {
                frameFalseHides++
            } else if (!expectedVisible && matched != null) {
                frameFalseKeeps++
            } else if (expectedVisible && matched != null && matched.second.bounds != candidate.bounds) {
                // Bbox shifted outside the labeled ground-truth box
                if (computeIou(matched.second.bounds, candidate.bounds) < 0.8) {
                    frameBboxErrors++
                }
            }
        }

        val stateMismatch = frame.expectedFinalState != null && stateMachine.state != frame.expectedFinalState
        return ReplayFrameOutcome(
            id = frame.id,
            group = frame.group,
            latencyMs = 0.0,
            keptBlockTexts = activeBlocks.map { it.second.text },
            hiddenBlockTexts = hiddenTexts,
            finalState = stateMachine.state,
            falseHides = frameFalseHides,
            falseKeeps = frameFalseKeeps,
            bboxErrors = frameBboxErrors,
            stateMismatch = stateMismatch
        )
    }

    companion object {
        internal fun computeP95(values: List<Double>): Double {
            if (values.isEmpty()) return 0.0
            val sorted = values.sorted()
            val index = (ceil(0.95 * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[index]
        }

        private fun computeIou(a: BoxBounds, b: BoxBounds): Double {
            val interLeft = maxOf(a.left, b.left)
            val interTop = maxOf(a.top, b.top)
            val interRight = minOf(a.right, b.right)
            val interBottom = minOf(a.bottom, b.bottom)
            if (interLeft >= interRight || interTop >= interBottom) return 0.0
            val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
            val areaA = (a.right - a.left).coerceAtLeast(0).toLong() * (a.bottom - a.top).coerceAtLeast(0).toLong()
            val areaB = (b.right - b.left).coerceAtLeast(0).toLong() * (b.bottom - b.top).coerceAtLeast(0).toLong()
            val union = areaA + areaB - interArea
            return if (union <= 0L) 0.0 else interArea.toDouble() / union.toDouble()
        }

        /**
         * Loads a local replay dataset directory containing `manifest.tsv` with columns:
         * `frame_id\tgroup\twidth\theight\tblock_id\ttext\tleft\ttop\tright\tbottom\tconf\texpected_keep\texpected_valid\tbase_luma\tfollowup_lumas`
         *
         * `followup_lumas` is a comma-separated list of flat luma values (0..255) for quick local labeling.
         */
        fun loadFromDirectory(dir: File): List<ReplayFrameCase> {
            val manifest = File(dir, "manifest.tsv")
            if (!manifest.exists()) return emptyList()

            val grouped = linkedMapOf<String, MutableList<List<String>>>()
            manifest.forEachLine { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("frame_id\t")) return@forEachLine
                val cols = line.split('\t')
                if (cols.size < 14) return@forEachLine
                grouped.getOrPut(cols[0]) { mutableListOf() }.add(cols)
            }

            return grouped.map { (frameId, rows) ->
                val first = rows.first()
                val group = ReplayScenarioGroup.valueOf(first[1].uppercase())
                val width = first[2].toInt()
                val height = first[3].toInt()
                val baseLuma = first[13].toInt().coerceIn(0, 255)
                val followUpCol = first.getOrNull(14).orEmpty()
                val followUps = followUpCol.split(',')
                    .mapNotNull { it.trim().toIntOrNull()?.coerceIn(0, 255) }
                    .map { luma -> { _: Int, _: Int -> luma } }

                val candidates = rows.map { cols ->
                    ReplayBlockCandidate(
                        id = cols[4],
                        text = cols[5],
                        bounds = BoxBounds(
                            cols[6].toInt(),
                            cols[7].toInt(),
                            cols[8].toInt(),
                            cols[9].toInt()
                        ),
                        confidence = cols[10].toFloat(),
                        expectedKeepAfterFilter = cols[11].toBooleanStrict(),
                        expectedValidAfterBorder = cols[12].toBooleanStrict()
                    )
                }

                ReplayFrameCase(
                    id = frameId,
                    group = group,
                    width = width,
                    height = height,
                    candidates = candidates,
                    baselineLuma = { _, _ -> baseLuma },
                    followUpLumas = followUps
                )
            }
        }
    }
}
