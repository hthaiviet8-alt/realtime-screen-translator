package com.translator.ocr

import com.translator.border.BoxBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockOverlapResolverTest {

    private val resolver = BlockOverlapResolver()

    @Test
    fun suppress_keepsHigherConfidenceDuplicateWithHighIou() {
        val low = OcrBlock("Hello world again", BoxBounds(10, 10, 210, 60), confidence = 0.62f)
        val high = OcrBlock("Hello world again", BoxBounds(12, 11, 208, 59), confidence = 0.94f)

        val result = resolver.resolve(listOf(low, high))

        assertEquals(1, result.blocks.size)
        assertEquals(1, result.suppressedCount)
        assertEquals(0, result.mergedCount)
        assertEquals(0.94f, result.blocks[0].confidence, 0.001f)
    }

    @Test
    fun suppress_doesNotDropNonIdenticalShortBlocks() {
        val cancel = OcrBlock("Cancel", BoxBounds(10, 10, 110, 50), confidence = 0.9f)
        val cancelAlt = OcrBlock("Cancel!", BoxBounds(12, 10, 112, 50), confidence = 0.8f)

        val result = resolver.resolve(listOf(cancel, cancelAlt))

        assertEquals(2, result.blocks.size)
        assertEquals(0, result.suppressedCount)
        assertTrue(result.blocks.any { it.text == "Cancel" })
        assertTrue(result.blocks.any { it.text == "Cancel!" })
    }

    @Test
    fun merge_combinesSplitParagraphWithAlignedLeftAndSmallGap() {
        val line1 = OcrBlock("When winter comes", BoxBounds(40, 100, 320, 136), confidence = 0.9f)
        val line2 = OcrBlock("the cold wind blows.", BoxBounds(44, 146, 330, 182), confidence = 0.88f)

        val result = resolver.resolve(listOf(line1, line2))

        assertEquals(1, result.blocks.size)
        assertEquals(1, result.mergedCount)
        assertEquals("When winter comes the cold wind blows.", result.blocks[0].text)
        assertEquals(BoxBounds(40, 100, 330, 182), result.blocks[0].bounds)
    }

    @Test
    fun merge_respectsReadingDirectionAndTerminalPunctuation() {
        val horizontal = OcrBlock("First sentence.", BoxBounds(40, 100, 300, 136), isVertical = false)
        val nextSentence = OcrBlock("second line here", BoxBounds(40, 144, 300, 180), isVertical = false)
        val vertical = OcrBlock("vertical line text", BoxBounds(40, 144, 300, 180), isVertical = true)

        assertEquals(2, resolver.resolve(listOf(horizontal, nextSentence)).blocks.size)
        assertEquals(0, resolver.resolve(listOf(horizontal, vertical)).mergedCount)
    }

    @Test
    fun merge_handlesHyphenatedContinuation() {
        val line1 = OcrBlock("Unfor-", BoxBounds(40, 100, 180, 136))
        val line2 = OcrBlock("tunately it rained.", BoxBounds(40, 144, 280, 180))

        val result = resolver.resolve(listOf(line1, line2))

        assertEquals(1, result.blocks.size)
        assertEquals(1, result.mergedCount)
        assertEquals("Unfortunately it rained.", result.blocks[0].text)
    }

    @Test
    fun cancelAndResume_adjacentButtonsAreBothPreserved() {
        val cancel = OcrBlock("Cancel", BoxBounds(100, 500, 220, 548), confidence = 0.9f)
        val resume = OcrBlock("Resume", BoxBounds(240, 500, 360, 548), confidence = 0.92f)

        val result = resolver.resolve(listOf(cancel, resume))

        assertEquals(2, result.blocks.size)
        assertEquals(0, result.suppressedCount)
        assertEquals(0, result.mergedCount)
        assertEquals(0, result.repositionedCount)
    }

    @Test
    fun cancelAndResume_stackedOrSlightlyOverlappingAreRepositionedNotDeleted() {
        val cancel = OcrBlock("Cancel", BoxBounds(100, 500, 220, 548), confidence = 0.9f)
        val resume = OcrBlock("Resume", BoxBounds(110, 536, 230, 584), confidence = 0.92f)

        val result = resolver.resolve(listOf(cancel, resume), screenHeight = 1080)

        assertEquals(2, result.blocks.size)
        assertEquals(0, result.suppressedCount)
        assertEquals(0, result.mergedCount)
        assertEquals(1, result.repositionedCount)
        assertFalse(resolver.hasMeaningfulOverlap(result.blocks[0].bounds, result.blocks[1].bounds))
    }

    @Test
    fun hasMeaningfulOverlap_returnsFalseWhenOnlyOneAxisOverlaps() {
        val top = BoxBounds(10, 10, 100, 50)
        val below = BoxBounds(10, 60, 100, 100)
        val beside = BoxBounds(120, 10, 220, 50)

        assertFalse(resolver.hasMeaningfulOverlap(top, below))
        assertFalse(resolver.hasMeaningfulOverlap(top, beside))
        assertTrue(resolver.hasMeaningfulOverlap(top, BoxBounds(50, 30, 150, 70)))
    }
}
