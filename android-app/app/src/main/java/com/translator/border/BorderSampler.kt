package com.translator.border

import com.translator.frame.CapturedFrame
import com.translator.frame.FrameCoordinator
import kotlin.math.abs

data class BoxBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

enum class BorderEvidenceState {
    STABLE,
    SUSPECT,
    INVALID
}

data class RegionDiffs(
    val top: Double,
    val bottom: Double,
    val left: Double,
    val right: Double
) {
    val average: Double get() = (top + bottom + left + right) / 4.0

    fun exceededCount(threshold: Double): Int {
        var c = 0
        if (top > threshold) c++
        if (bottom > threshold) c++
        if (left > threshold) c++
        if (right > threshold) c++
        return c
    }

    fun formatEvidence(): String =
        "top=${"%.3f".format(top)} bottom=${"%.3f".format(bottom)} " +
            "left=${"%.3f".format(left)} right=${"%.3f".format(right)} " +
            "avg=${"%.3f".format(average)}"
}

/**
 * Immutable 4-region grayscale border baseline (`16x16` samples per region by default).
 */
class BorderSample(
    val top: ByteArray,
    val bottom: ByteArray,
    val left: ByteArray,
    val right: ByteArray
)

data class BorderCheckResult(
    val blockId: String,
    val state: BorderEvidenceState,
    val diffs: RegionDiffs,
    val exceededRegions: Int,
    val consecutiveMultiRegionHits: Int
)

/**
 * Pure JVM BorderSampler v2 (Plan v3.2 G1.2).
 *
 * - Divides each block's outer border into 4 regions (top, bottom, left, right).
 * - Samples a `16x16` grayscale grid per region using `(R*77 + G*150 + B*29) >> 8`, clamped to frame bounds.
 * - Produces evidence states:
 *   - `STABLE`: no region exceeds threshold and average is within threshold.
 *   - `SUSPECT`: 1 region exceeds threshold, or average exceeds threshold, or >=2 regions exceed on the 1st check.
 *   - `INVALID`: >=2 regions exceed threshold in 2 consecutive checks.
 * - Only `INVALID` blocks should be hidden.
 */
class BorderSampler(
    private val sampleSize: Int = DEFAULT_SAMPLE_SIZE,
    private val marginPx: Int = DEFAULT_MARGIN_PX,
    private val bandThicknessPx: Int = DEFAULT_BAND_THICKNESS_PX,
    val diffThreshold: Double = DEFAULT_DIFF_THRESHOLD,
    private val requiredConsecutiveChecks: Int = DEFAULT_REQUIRED_CONSECUTIVE,
    private val logger: (event: String, details: String) -> Unit = { _, _ -> }
) {
    private val consecutiveHitsByBlock = mutableMapOf<String, Int>()

    fun reset() {
        consecutiveHitsByBlock.clear()
    }

    fun removeBlock(blockId: String) {
        consecutiveHitsByBlock.remove(blockId)
    }

    fun sampleFromFrame(frame: CapturedFrame, bounds: BoxBounds): BorderSample =
        sample(frame.width, frame.height, bounds) { x, y ->
            FrameCoordinator.readPixelLuma(
                buffer = frame.buffer,
                width = frame.width,
                height = frame.height,
                rowStride = frame.rowStride,
                pixelStride = frame.pixelStride,
                x = x,
                y = y
            )
        }

    fun sample(
        frameWidth: Int,
        frameHeight: Int,
        bounds: BoxBounds,
        readLuma: (x: Int, y: Int) -> Int
    ): BorderSample {
        require(frameWidth > 0 && frameHeight > 0) {
            "Invalid frame dimensions: ${frameWidth}x${frameHeight}"
        }
        val maxX = frameWidth - 1
        val maxY = frameHeight - 1

        val topSample = sampleRegion(
            x0 = bounds.left,
            y0 = bounds.top - marginPx - bandThicknessPx,
            x1 = bounds.right,
            y1 = bounds.top - marginPx,
            maxX = maxX,
            maxY = maxY,
            readLuma = readLuma
        )
        val bottomSample = sampleRegion(
            x0 = bounds.left,
            y0 = bounds.bottom + marginPx,
            x1 = bounds.right,
            y1 = bounds.bottom + marginPx + bandThicknessPx,
            maxX = maxX,
            maxY = maxY,
            readLuma = readLuma
        )
        val leftSample = sampleRegion(
            x0 = bounds.left - marginPx - bandThicknessPx,
            y0 = bounds.top,
            x1 = bounds.left - marginPx,
            y1 = bounds.bottom,
            maxX = maxX,
            maxY = maxY,
            readLuma = readLuma
        )
        val rightSample = sampleRegion(
            x0 = bounds.right + marginPx,
            y0 = bounds.top,
            x1 = bounds.right + marginPx + bandThicknessPx,
            y1 = bounds.bottom,
            maxX = maxX,
            maxY = maxY,
            readLuma = readLuma
        )

        return BorderSample(topSample, bottomSample, leftSample, rightSample)
    }

    fun evaluate(
        blockId: String,
        baseline: BorderSample,
        current: BorderSample
    ): BorderCheckResult {
        val diffs = RegionDiffs(
            top = normalizedDiff(baseline.top, current.top),
            bottom = normalizedDiff(baseline.bottom, current.bottom),
            left = normalizedDiff(baseline.left, current.left),
            right = normalizedDiff(baseline.right, current.right)
        )
        val exceeded = diffs.exceededCount(diffThreshold)

        val consecutive = if (exceeded >= 2) {
            (consecutiveHitsByBlock[blockId] ?: 0) + 1
        } else {
            0
        }
        consecutiveHitsByBlock[blockId] = consecutive

        val state = when {
            exceeded >= 2 && consecutive >= requiredConsecutiveChecks -> BorderEvidenceState.INVALID
            exceeded >= 1 || diffs.average > diffThreshold -> BorderEvidenceState.SUSPECT
            else -> BorderEvidenceState.STABLE
        }

        if (state == BorderEvidenceState.INVALID) {
            logger(
                "border_invalid",
                "block=$blockId threshold=$diffThreshold exceeded=$exceeded " +
                    "consecutive=$consecutive ${diffs.formatEvidence()}"
            )
            consecutiveHitsByBlock.remove(blockId)
        } else if (state == BorderEvidenceState.SUSPECT) {
            logger(
                "border_suspect",
                "block=$blockId threshold=$diffThreshold exceeded=$exceeded " +
                    "consecutive=$consecutive ${diffs.formatEvidence()}"
            )
        }

        return BorderCheckResult(
            blockId = blockId,
            state = state,
            diffs = diffs,
            exceededRegions = exceeded,
            consecutiveMultiRegionHits = consecutive
        )
    }

    private fun sampleRegion(
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        maxX: Int,
        maxY: Int,
        readLuma: (x: Int, y: Int) -> Int
    ): ByteArray {
        val out = ByteArray(sampleSize * sampleSize)
        val minX = minOf(x0, x1)
        val hiX = maxOf(x0, x1)
        val minY = minOf(y0, y1)
        val hiY = maxOf(y0, y1)
        val spanX = (hiX - minX).toDouble()
        val spanY = (hiY - minY).toDouble()
        val denom = (sampleSize - 1).coerceAtLeast(1).toDouble()

        var idx = 0
        for (row in 0 until sampleSize) {
            val y = (minY + (spanY * row) / denom).toInt().coerceIn(0, maxY)
            for (col in 0 until sampleSize) {
                val x = (minX + (spanX * col) / denom).toInt().coerceIn(0, maxX)
                out[idx++] = readLuma(x, y).coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    companion object {
        const val DEFAULT_SAMPLE_SIZE = 16
        const val DEFAULT_MARGIN_PX = 6
        const val DEFAULT_BAND_THICKNESS_PX = 12
        const val DEFAULT_DIFF_THRESHOLD = 0.2
        const val DEFAULT_REQUIRED_CONSECUTIVE = 2

        fun rgbToLuma(r: Int, g: Int, b: Int): Int =
            ((r and 0xFF) * 77 + (g and 0xFF) * 150 + (b and 0xFF) * 29) shr 8

        fun normalizedDiff(a: ByteArray, b: ByteArray): Double {
            val n = minOf(a.size, b.size)
            if (n == 0) return 0.0
            var sum = 0L
            for (i in 0 until n) {
                val va = a[i].toInt() and 0xFF
                val vb = b[i].toInt() and 0xFF
                sum += abs(va - vb)
            }
            return sum.toDouble() / (n * 255.0)
        }
    }
}
