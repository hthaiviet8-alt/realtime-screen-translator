package com.translator.border

import com.translator.frame.CapturedFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class BorderSamplerTest {

    private class FakeFrame(
        override val width: Int,
        override val height: Int,
        override val timestampNanos: Long = 1L,
        override val pixelStride: Int = 4,
        override val rowStride: Int = width * pixelStride + 8 // intentionally include row padding
    ) : CapturedFrame {
        override val buffer: ByteBuffer = ByteBuffer.allocate(rowStride * height)
        override fun close() {}

        fun fillAll(r: Int, g: Int, b: Int) {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    setPixel(x, y, r, g, b)
                }
            }
        }

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, r: Int, g: Int, b: Int) {
            for (y in y0.coerceIn(0, height - 1)..y1.coerceIn(0, height - 1)) {
                for (x in x0.coerceIn(0, width - 1)..x1.coerceIn(0, width - 1)) {
                    setPixel(x, y, r, g, b)
                }
            }
        }

        private fun setPixel(x: Int, y: Int, r: Int, g: Int, b: Int) {
            val offset = y * rowStride + x * pixelStride
            buffer.put(offset, r.toByte())
            buffer.put(offset + 1, g.toByte())
            buffer.put(offset + 2, b.toByte())
            buffer.put(offset + 3, 255.toByte())
        }
    }

    @Test
    fun rgbToLuma_matchesExpectedFormula() {
        assertEquals(0, BorderSampler.rgbToLuma(0, 0, 0))
        assertEquals(255, BorderSampler.rgbToLuma(255, 255, 255))
        assertEquals((255 * 77) shr 8, BorderSampler.rgbToLuma(255, 0, 0))
        assertEquals((255 * 150) shr 8, BorderSampler.rgbToLuma(0, 255, 0))
        assertEquals((255 * 29) shr 8, BorderSampler.rgbToLuma(0, 0, 255))
    }

    @Test
    fun sample_clampsCoordinatesNearScreenEdgesWithoutCrashing() {
        val sampler = BorderSampler()
        val frame = FakeFrame(width = 64, height = 64)
        frame.fillAll(120, 120, 120)

        val edgeBox = BoxBounds(left = 0, top = 0, right = 63, bottom = 63)
        val sample = sampler.sampleFromFrame(frame, edgeBox)

        assertEquals(256, sample.top.size)
        assertEquals(256, sample.bottom.size)
        assertEquals(256, sample.left.size)
        assertEquals(256, sample.right.size)
        assertEquals(0.0, BorderSampler.normalizedDiff(sample.top, sample.bottom), 0.0001)
    }

    @Test
    fun evaluate_staysStableWhenUnchanged() {
        val sampler = BorderSampler(diffThreshold = 0.2)
        val box = BoxBounds(40, 40, 120, 80)
        val frame = FakeFrame(200, 160).apply { fillAll(30, 30, 30) }
        val base = sampler.sampleFromFrame(frame, box)
        val cur = sampler.sampleFromFrame(frame, box)

        val res = sampler.evaluate("b1", base, cur)
        assertEquals(BorderEvidenceState.STABLE, res.state)
        assertEquals(0, res.exceededRegions)
        assertEquals(0, res.consecutiveMultiRegionHits)
    }

    @Test
    fun evaluate_singleRegionChangeStaysSuspectAndNeverInvalid() {
        val sampler = BorderSampler(diffThreshold = 0.2)
        val box = BoxBounds(40, 40, 120, 80)
        val baseFrame = FakeFrame(200, 160).apply { fillAll(20, 20, 20) }
        val curFrame = FakeFrame(200, 160).apply {
            fillAll(20, 20, 20)
            // Change only the TOP border band (like a sparkle passing one edge)
            fillRect(30, 0, 140, 38, 255, 255, 255)
        }
        val base = sampler.sampleFromFrame(baseFrame, box)
        val cur = sampler.sampleFromFrame(curFrame, box)

        val r1 = sampler.evaluate("b1", base, cur)
        val r2 = sampler.evaluate("b1", base, cur)
        val r3 = sampler.evaluate("b1", base, cur)

        assertEquals(BorderEvidenceState.SUSPECT, r1.state)
        assertEquals(BorderEvidenceState.SUSPECT, r2.state)
        assertEquals(BorderEvidenceState.SUSPECT, r3.state)
        assertEquals(1, r3.exceededRegions)
        assertEquals(0, r3.consecutiveMultiRegionHits)
    }

    @Test
    fun evaluate_twoOrMoreRegionsNeedTwoConsecutiveChecksToBecomeInvalid() {
        val logs = mutableListOf<String>()
        val sampler = BorderSampler(
            diffThreshold = 0.2,
            logger = { event, _ -> logs.add(event) }
        )
        val box = BoxBounds(40, 40, 120, 80)
        val baseFrame = FakeFrame(200, 160).apply { fillAll(20, 20, 20) }
        val changedFrame = FakeFrame(200, 160).apply { fillAll(240, 240, 240) }
        val base = sampler.sampleFromFrame(baseFrame, box)
        val changed = sampler.sampleFromFrame(changedFrame, box)

        // 1st check: SUSPECT (not hidden yet)
        val first = sampler.evaluate("b1", base, changed)
        assertEquals(BorderEvidenceState.SUSPECT, first.state)
        assertEquals(4, first.exceededRegions)
        assertEquals(1, first.consecutiveMultiRegionHits)

        // 2nd consecutive check: INVALID -> hide + log evidence
        val second = sampler.evaluate("b1", base, changed)
        assertEquals(BorderEvidenceState.INVALID, second.state)
        assertEquals(2, second.consecutiveMultiRegionHits)
        assertTrue(logs.contains("border_suspect"))
        assertTrue(logs.contains("border_invalid"))
    }

    @Test
    fun evaluate_resetsConsecutiveCounterWhenSceneStabilizes() {
        val sampler = BorderSampler(diffThreshold = 0.2)
        val box = BoxBounds(40, 40, 120, 80)
        val baseFrame = FakeFrame(200, 160).apply { fillAll(10, 10, 10) }
        val changedFrame = FakeFrame(200, 160).apply { fillAll(240, 240, 240) }
        val base = sampler.sampleFromFrame(baseFrame, box)
        val changed = sampler.sampleFromFrame(changedFrame, box)

        // 1 hit -> SUSPECT (consecutive=1)
        assertEquals(BorderEvidenceState.SUSPECT, sampler.evaluate("b1", base, changed).state)
        // Stabilize -> STABLE (consecutive reset to 0)
        assertEquals(BorderEvidenceState.STABLE, sampler.evaluate("b1", base, base).state)
        // Next hit is back to SUSPECT (consecutive=1), NOT INVALID
        val afterReset = sampler.evaluate("b1", base, changed)
        assertEquals(BorderEvidenceState.SUSPECT, afterReset.state)
        assertEquals(1, afterReset.consecutiveMultiRegionHits)
    }
}
