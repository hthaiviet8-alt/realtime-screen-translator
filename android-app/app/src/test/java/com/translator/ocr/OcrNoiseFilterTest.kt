package com.translator.ocr

import com.translator.border.BoxBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrNoiseFilterTest {

    private val filter = OcrNoiseFilter()
    private val defaultBox = BoxBounds(100, 100, 300, 160)

    @Test
    fun filtersPureNumbersAndTimersAndRatios() {
        assertEquals(OcrFilterReason.TOO_FEW_LETTERS, filter.evaluate("12345", defaultBox))
        assertEquals(OcrFilterReason.TOO_FEW_LETTERS, filter.evaluate("00:18", defaultBox))
        assertEquals(OcrFilterReason.TOO_FEW_LETTERS, filter.evaluate("50/100", defaultBox))
        assertEquals(OcrFilterReason.TOO_MANY_DIGITS, filter.evaluate("Time 12:34", defaultBox))
        assertEquals(OcrFilterReason.TIMER_OR_RATIO, filter.evaluate("Time left 12:34", defaultBox))
        assertEquals(OcrFilterReason.TIMER_OR_RATIO, filter.evaluate("Ammo left 24/30", defaultBox))
        assertEquals(OcrFilterReason.TOO_MANY_DIGITS, filter.evaluate("Level 9999", defaultBox))
    }

    @Test
    fun filtersVeryShortTokensAndKeepsDialogueAndShortUiButtons() {
        assertFalse(filter.shouldKeep("OK", defaultBox))
        assertFalse(filter.shouldKeep("HP", defaultBox))
        assertFalse(filter.shouldKeep("Go!", defaultBox))

        assertTrue(filter.shouldKeep("Cancel", defaultBox))
        assertTrue(filter.shouldKeep("Resume", defaultBox))
        assertTrue(filter.shouldKeep("When winter comes,\nwe move south.", defaultBox))
        assertEquals("When winter comes, we move south.", filter.normalizeText("When winter comes,\nwe move south."))
    }

    @Test
    fun excludesBlocksIntersectingFloatingBubbleByCoordinates() {
        val bubble = BoxBounds(20, 200, 140, 320)
        val overlapping = BoxBounds(100, 250, 300, 310)
        val separate = BoxBounds(150, 250, 350, 310)

        assertEquals(OcrFilterReason.INSIDE_BUBBLE, filter.evaluate("Continue Career", overlapping, bubble))
        assertEquals(OcrFilterReason.KEPT, filter.evaluate("Continue Career", separate, bubble))
    }

    @Test
    fun intersects_handlesEdgeTouchingAsNonOverlapping() {
        val a = BoxBounds(0, 0, 100, 100)
        val touching = BoxBounds(100, 0, 200, 100)
        val overlapping = BoxBounds(99, 50, 200, 100)

        assertFalse(OcrNoiseFilter.intersects(a, touching))
        assertTrue(OcrNoiseFilter.intersects(a, overlapping))
    }
}
