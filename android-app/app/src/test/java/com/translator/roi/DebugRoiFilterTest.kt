package com.translator.roi

import com.translator.border.BoxBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugRoiFilterTest {

    @Test
    fun toggle_flipsStateAndLogsEveryChangeWithSource() {
        val events = mutableListOf<Pair<String, String>>()
        val filter = DebugRoiFilter(logger = { ev, detail -> events.add(ev to detail) })

        assertFalse(filter.enabled)

        assertTrue(filter.toggle("bubble_long_press"))
        assertTrue(filter.enabled)
        assertFalse(filter.toggle("notification_action"))
        assertFalse(filter.enabled)

        assertEquals(2, events.size)
        assertEquals("roi_debug_changed", events[0].first)
        assertTrue(events[0].second.contains("enabled=true"))
        assertTrue(events[0].second.contains("source=bubble_long_press"))
        assertTrue(events[1].second.contains("enabled=false"))
        assertTrue(events[1].second.contains("source=notification_action"))
    }

    @Test
    fun allowsBlock_passesEverythingWhenDisabled() {
        val filter = DebugRoiFilter(initialEnabled = false)
        val topHud = BoxBounds(10, 10, 200, 50)

        assertTrue(filter.allowsBlock(topHud, screenWidth = 1080, screenHeight = 2400))
    }

    @Test
    fun allowsBlock_filtersTopHudAndKeepsDialogueRegionWhenEnabled() {
        val filter = DebugRoiFilter(
            roi = NormalizedRoi(left = 0.05f, top = 0.45f, right = 0.95f, bottom = 0.95f),
            initialEnabled = true
        )
        val topHud = BoxBounds(100, 80, 400, 140)
        val dialogue = BoxBounds(120, 1500, 960, 1700)

        assertFalse(filter.allowsBlock(topHud, screenWidth = 1080, screenHeight = 2400))
        assertTrue(filter.allowsBlock(dialogue, screenWidth = 1080, screenHeight = 2400))
    }

    @Test
    fun pixelBounds_scalesAcrossPortraitAndLandscape() {
        val roi = NormalizedRoi(left = 0.1f, top = 0.5f, right = 0.9f, bottom = 0.9f)

        assertEquals(BoxBounds(100, 1000, 900, 1800), roi.toPixelBounds(1000, 2000))
        assertEquals(BoxBounds(200, 500, 1800, 900), roi.toPixelBounds(2000, 1000))
    }
}
