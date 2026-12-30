package com.translator.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayTextGuardTest {

    @Test
    fun normalize_stripsCasePunctuationAndExtraWhitespace() {
        assertEquals("xin chào thế giới", OverlayTextGuard.normalize("  Xin, chào! Thế... giới? "))
    }

    @Test
    fun likelyContainsOverlayText_returnsTrueForExactAndNearDuplicateOverlay() {
        val active = listOf("Chào mừng bạn trở lại", "Nhấn để tiếp tục")
        val ocrExact = listOf("chào mừng bạn trở lại", "nhấn để tiếp tục")
        val ocrNear = listOf("Chào mừng bạn trở lạ", "Nhấn để tiếp tục!")

        assertTrue(OverlayTextGuard.likelyContainsOverlayText(ocrExact, active))
        assertTrue(OverlayTextGuard.likelyContainsOverlayText(ocrNear, active))
    }

    @Test
    fun likelyContainsOverlayText_returnsFalseForFreshSourceTextOrEmptyOverlay() {
        val active = listOf("Chào mừng bạn trở lại")
        val ocrFresh = listOf("Welcome back to the game", "Press Start to continue")

        assertFalse(OverlayTextGuard.likelyContainsOverlayText(ocrFresh, active))
        assertFalse(OverlayTextGuard.likelyContainsOverlayText(ocrFresh, emptyList()))
    }
}
