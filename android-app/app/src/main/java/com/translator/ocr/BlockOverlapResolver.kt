package com.translator.ocr

import com.translator.border.BoxBounds
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-JVM representation of an OCR text block for overlap resolution.
 */
data class OcrBlock(
    val text: String,
    val bounds: BoxBounds,
    val confidence: Float = 0f,
    val isVertical: Boolean = false
)

/**
 * Result of the 3-stage overlap resolution pass (Suppress -> Merge -> Reposition).
 */
data class OverlapResolutionResult(
    val blocks: List<OcrBlock>,
    val suppressedCount: Int,
    val mergedCount: Int,
    val repositionedCount: Int
)

/**
 * Pure-JVM 3-stage OCR block overlap resolver for Overlay v3.2 (G1.5).
 *
 * All thresholds are initial hypotheses to be benchmarked against the labeled dataset:
 * 1. **Suppress (OCR duplicates):** IoU > [suppressIouThreshold] and similar content.
 *    Keeps the higher-confidence block. Protects short UI labels (e.g. `Cancel`, `Resume`)
 *    from accidental deletion against non-identical blocks.
 * 2. **Merge (split paragraph):** Small line gap, same reading direction, aligned left edge
 *    (or top edge for vertical text), and seamless text continuation.
 * 3. **Reposition (independent overlapping blocks):** Shifts the later block in reading order
 *    so it no longer covers the earlier block without deleting either.
 */
class BlockOverlapResolver(
    private val suppressIouThreshold: Double = 0.7,
    private val suppressSimilarityThreshold: Double = 0.7,
    private val overlapAreaRatioThreshold: Double = 0.3,
    private val maxMergeLineGapRatio: Double = 0.65,
    private val maxMergeLeftAlignRatio: Double = 0.8,
    private val maxMergeLeftAlignPx: Int = 28,
    private val repositionPaddingPx: Int = 4,
    private val shortBlockMaxLength: Int = 12,
    private val shortBlockMaxWords: Int = 2,
    private val logger: (event: String, details: String) -> Unit = { _, _ -> }
) {

    fun resolve(
        input: List<OcrBlock>,
        screenHeight: Int = Int.MAX_VALUE,
        screenWidth: Int = Int.MAX_VALUE
    ): OverlapResolutionResult {
        if (input.size <= 1) {
            return OverlapResolutionResult(
                blocks = input,
                suppressedCount = 0,
                mergedCount = 0,
                repositionedCount = 0
            )
        }

        val (afterSuppress, suppressed) = suppressDuplicates(input)
        val (afterMerge, merged) = mergeParagraphs(afterSuppress)
        val (afterReposition, repositioned) = repositionOverlaps(
            afterMerge,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )

        if (suppressed > 0 || merged > 0 || repositioned > 0) {
            logger(
                "overlap_resolved",
                "in=${input.size} out=${afterReposition.size} " +
                    "suppressed=$suppressed merged=$merged repositioned=$repositioned"
            )
        }

        return OverlapResolutionResult(
            blocks = afterReposition,
            suppressedCount = suppressed,
            mergedCount = merged,
            repositionedCount = repositioned
        )
    }

    /**
     * Stage 1: Suppress OCR duplicate detections (IoU > threshold and similar text).
     * Keeps the block with higher OCR confidence (ties break on longer text).
     * Short labels are never suppressed by non-identical blocks.
     */
    internal fun suppressDuplicates(blocks: List<OcrBlock>): Pair<List<OcrBlock>, Int> {
        val sorted = blocks.sortedWith(
            compareByDescending<OcrBlock> { it.confidence }
                .thenByDescending { it.text.trim().length }
        )
        val kept = mutableListOf<OcrBlock>()
        var suppressedCount = 0

        for (candidate in sorted) {
            val dupIndex = kept.indexOfFirst { existing ->
                shouldSuppress(existing, candidate)
            }
            if (dupIndex >= 0) {
                suppressedCount++
                logger(
                    "overlap_suppress",
                    "dropped='${candidate.text}' conf=${"%.2f".format(candidate.confidence)} " +
                        "kept='${kept[dupIndex].text}' conf=${"%.2f".format(kept[dupIndex].confidence)} " +
                        "iou=${"%.3f".format(computeIoU(kept[dupIndex].bounds, candidate.bounds))}"
                )
            } else {
                kept.add(candidate)
            }
        }
        return kept to suppressedCount
    }

    private fun shouldSuppress(kept: OcrBlock, candidate: OcrBlock): Boolean {
        if (!hasMeaningfulOverlap(kept.bounds, candidate.bounds)) return false
        val iou = computeIoU(kept.bounds, candidate.bounds)
        if (iou <= suppressIouThreshold) return false

        val keptNorm = normalizeText(kept.text)
        val candNorm = normalizeText(candidate.text)
        if (keptNorm.isEmpty() || candNorm.isEmpty()) return false

        val exactMatch = keptNorm == candNorm
        // Protect short UI blocks (e.g. Cancel, Resume) unless exact OCR duplicate.
        if ((isShortBlock(candidate.text) || isShortBlock(kept.text)) && !exactMatch) {
            return false
        }

        return exactMatch || textSimilarity(keptNorm, candNorm) >= suppressSimilarityThreshold
    }

    /**
     * Stage 2: Merge adjacent blocks belonging to the same paragraph.
     * Requires small gap, same reading direction, aligned leading edge, and seamless text.
     */
    internal fun mergeParagraphs(blocks: List<OcrBlock>): Pair<List<OcrBlock>, Int> {
        val remaining = blocks.sortedWith(readingOrderComparator()).toMutableList()
        var mergedCount = 0

        var i = 0
        while (i < remaining.size) {
            var mergedAny = false
            var j = i + 1
            while (j < remaining.size) {
                val first = remaining[i]
                val second = remaining[j]
                if (canMerge(first, second)) {
                    val combined = mergeTwo(first, second)
                    logger(
                        "overlap_merge",
                        "a='${first.text}' b='${second.text}' -> '${combined.text}'"
                    )
                    remaining[i] = combined
                    remaining.removeAt(j)
                    mergedCount++
                    mergedAny = true
                    break
                }
                j++
            }
            if (!mergedAny) {
                i++
            }
        }
        return remaining to mergedCount
    }

    private fun canMerge(first: OcrBlock, second: OcrBlock): Boolean {
        // Must share the same reading direction.
        if (first.isVertical != second.isVertical) return false

        // Do not merge distinct short single-word button labels (e.g. Cancel + Resume).
        if (isStandaloneShortLabel(first.text) || isStandaloneShortLabel(second.text)) {
            return false
        }

        val a = first.bounds
        val b = second.bounds

        if (first.isVertical) {
            val w1 = max(1, a.right - a.left)
            val w2 = max(1, b.right - b.left)
            val avgWidth = (w1 + w2) / 2.0
            val gap = b.left - a.right
            if (gap < -avgWidth * 0.3 || gap > avgWidth * maxMergeLineGapRatio) return false
            val maxAlign = max(maxMergeLeftAlignPx.toDouble(), avgWidth * maxMergeLeftAlignRatio)
            if (abs(a.top - b.top) > maxAlign) return false
        } else {
            val h1 = max(1, a.bottom - a.top)
            val h2 = max(1, b.bottom - b.top)
            val avgHeight = (h1 + h2) / 2.0
            val verticalGap = b.top - a.bottom
            if (verticalGap < -avgHeight * 0.3 || verticalGap > avgHeight * maxMergeLineGapRatio) {
                return false
            }
            val maxAlign = max(maxMergeLeftAlignPx.toDouble(), avgHeight * maxMergeLeftAlignRatio)
            if (abs(a.left - b.left) > maxAlign) return false
        }

        return isSeamlessContinuation(first.text, second.text)
    }

    private fun mergeTwo(first: OcrBlock, second: OcrBlock): OcrBlock {
        val t1 = first.text.trim()
        val t2 = second.text.trim()
        val joinedText = if (t1.endsWith("-") && t1.length > 1 && t1[t1.length - 2].isLetter()) {
            t1.dropLast(1) + t2
        } else {
            "$t1 $t2"
        }
        val mergedBounds = BoxBounds(
            left = min(first.bounds.left, second.bounds.left),
            top = min(first.bounds.top, second.bounds.top),
            right = max(first.bounds.right, second.bounds.right),
            bottom = max(first.bounds.bottom, second.bounds.bottom)
        )
        val mergedConfidence = (first.confidence + second.confidence) / 2f
        return OcrBlock(
            text = joinedText,
            bounds = mergedBounds,
            confidence = mergedConfidence,
            isVertical = first.isVertical
        )
    }

    /**
     * Stage 3: Reposition independent overlapping blocks in reading order without deleting any.
     */
    internal fun repositionOverlaps(
        blocks: List<OcrBlock>,
        screenWidth: Int = Int.MAX_VALUE,
        screenHeight: Int = Int.MAX_VALUE
    ): Pair<List<OcrBlock>, Int> {
        val ordered = blocks.sortedWith(readingOrderComparator()).toMutableList()
        var repositionedCount = 0

        for (i in 1 until ordered.size) {
            var current = ordered[i]
            var movedThisBlock = false

            for (j in 0 until i) {
                val fixed = ordered[j]
                if (!hasMeaningfulOverlap(fixed.bounds, current.bounds)) continue

                val shifted = shiftAway(fixed.bounds, current.bounds, current.isVertical, screenWidth, screenHeight)
                if (shifted != current.bounds) {
                    current = current.copy(bounds = shifted)
                    movedThisBlock = true
                }
            }

            if (movedThisBlock) {
                ordered[i] = current
                repositionedCount++
                logger(
                    "overlap_reposition",
                    "text='${current.text}' newBounds=${current.bounds}"
                )
            }
        }
        return ordered to repositionedCount
    }

    private fun shiftAway(
        fixed: BoxBounds,
        moving: BoxBounds,
        isVertical: Boolean,
        screenWidth: Int,
        screenHeight: Int
    ): BoxBounds {
        val w = max(1, moving.right - moving.left)
        val h = max(1, moving.bottom - moving.top)

        return if (isVertical) {
            val proposedLeft = fixed.right + repositionPaddingPx
            val proposedRight = proposedLeft + w
            if (proposedRight <= screenWidth) {
                BoxBounds(proposedLeft, moving.top, proposedRight, moving.bottom)
            } else {
                val clampedRight = min(screenWidth, proposedRight)
                BoxBounds(max(0, clampedRight - w), moving.top, clampedRight, moving.bottom)
            }
        } else {
            val proposedTop = fixed.bottom + repositionPaddingPx
            val proposedBottom = proposedTop + h
            if (proposedBottom <= screenHeight) {
                BoxBounds(moving.left, proposedTop, moving.right, proposedBottom)
            } else {
                // If shifting down overflows screen height, try shifting to the right instead.
                val proposedLeft = fixed.right + repositionPaddingPx
                val proposedRight = proposedLeft + w
                if (proposedRight <= screenWidth) {
                    BoxBounds(proposedLeft, moving.top, proposedRight, moving.bottom)
                } else {
                    val clampedBottom = min(screenHeight, proposedBottom)
                    BoxBounds(moving.left, max(0, clampedBottom - h), moving.right, clampedBottom)
                }
            }
        }
    }

    /**
     * General overlap rule (G1.5): consider overlap only when both X and Y axes intersect,
     * or intersection area exceeds [overlapAreaRatioThreshold] of the smaller block.
     */
    fun hasMeaningfulOverlap(a: BoxBounds, b: BoxBounds): Boolean {
        val xOverlap = min(a.right, b.right) - max(a.left, b.left)
        val yOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (xOverlap > 0 && yOverlap > 0) return true

        val intersectionArea = max(0, xOverlap).toDouble() * max(0, yOverlap).toDouble()
        val areaA = max(1, a.right - a.left).toDouble() * max(1, a.bottom - a.top).toDouble()
        val areaB = max(1, b.right - b.left).toDouble() * max(1, b.bottom - b.top).toDouble()
        val minArea = min(areaA, areaB)
        return (intersectionArea / minArea) > overlapAreaRatioThreshold
    }

    fun computeIoU(a: BoxBounds, b: BoxBounds): Double {
        val xOverlap = max(0, min(a.right, b.right) - max(a.left, b.left)).toDouble()
        val yOverlap = max(0, min(a.bottom, b.bottom) - max(a.top, b.top)).toDouble()
        val intersection = xOverlap * yOverlap
        if (intersection <= 0.0) return 0.0

        val areaA = max(0, a.right - a.left).toDouble() * max(0, a.bottom - a.top).toDouble()
        val areaB = max(0, b.right - b.left).toDouble() * max(0, b.bottom - b.top).toDouble()
        val union = areaA + areaB - intersection
        return if (union <= 0.0) 0.0 else intersection / union
    }

    internal fun isShortBlock(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        val words = trimmed.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
        return trimmed.length <= shortBlockMaxLength && words <= shortBlockMaxWords
    }

    private fun isStandaloneShortLabel(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        val words = trimmed.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
        val endsWithContinuation = trimmed.endsWith(",") || trimmed.endsWith("-")
        return words == 1 && trimmed.length <= shortBlockMaxLength && !endsWithContinuation
    }

    internal fun isSeamlessContinuation(firstText: String, secondText: String): Boolean {
        val t1 = firstText.trim()
        val t2 = secondText.trim()
        if (t1.isEmpty() || t2.isEmpty()) return false

        val lastChar = t1.last()
        val firstNextChar = t2.first()

        // Explicit sentence terminator means separate sentences/blocks.
        if (lastChar in TERMINAL_PUNCTUATION) return false

        // Hyphen or comma strongly signals continuation.
        if (lastChar == '-' || lastChar == ',') return true

        // Second line starting with lowercase letter is a strong continuation signal.
        if (firstNextChar.isLowerCase()) return true

        // Allow continuation for multi-word lines without terminal punctuation when second line
        // also looks like clause text (not a standalone button label).
        val firstWords = t1.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
        val secondWords = t2.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
        return firstWords >= 3 && secondWords >= 2 && lastChar.isLetter()
    }

    internal fun normalizeText(text: String): String =
        text.lowercase().replace(WHITESPACE_REGEX, " ").trim()

    internal fun textSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dist = levenshteinDistance(a, b)
        return 1.0 - (dist.toDouble() / maxLen.toDouble())
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            curr.copyInto(prev)
        }
        return prev[b.length]
    }

    private fun readingOrderComparator(): Comparator<OcrBlock> =
        Comparator { a, b ->
            val topDiff = a.bounds.top.compareTo(b.bounds.top)
            if (topDiff != 0) topDiff else a.bounds.left.compareTo(b.bounds.left)
        }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TERMINAL_PUNCTUATION = setOf('.', '!', '?', ':', ';')
    }
}
