package com.translator.replay

import com.translator.border.BoxBounds
import com.translator.state.OverlayState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class ReplayHarnessTest {

    @Test
    fun syntheticDataset_replaysNormalDialoguePopupSparkleAndAdjacentButtons() {
        val cases = listOf(
            // Group A: normal dialogue stays valid
            ReplayFrameCase(
                id = "syn_a1",
                group = ReplayScenarioGroup.A,
                width = 1080,
                height = 1920,
                candidates = listOf(
                    ReplayBlockCandidate(
                        id = "dlg",
                        text = "When winter comes we move south",
                        bounds = BoxBounds(100, 1400, 960, 1520),
                        expectedKeepAfterFilter = true,
                        expectedValidAfterBorder = true
                    ),
                    ReplayBlockCandidate(
                        id = "timer",
                        text = "00:18",
                        bounds = BoxBounds(900, 40, 1020, 90),
                        expectedKeepAfterFilter = false,
                        expectedValidAfterBorder = false
                    )
                ),
                baselineLuma = { _, _ -> 30 },
                followUpLumas = listOf({ _, _ -> 32 }, { _, _ -> 31 }),
                expectedFinalState = OverlayState.SHOWING
            ),
            // Group D: popup fully changes border across 2 ticks -> invalidated & IDLE
            ReplayFrameCase(
                id = "syn_d1",
                group = ReplayScenarioGroup.D,
                width = 1080,
                height = 1920,
                candidates = listOf(
                    ReplayBlockCandidate(
                        id = "bg_dlg",
                        text = "Continue Career",
                        bounds = BoxBounds(300, 800, 780, 900),
                        expectedKeepAfterFilter = true,
                        expectedValidAfterBorder = false
                    )
                ),
                baselineLuma = { _, _ -> 20 },
                followUpLumas = listOf({ _, _ -> 240 }, { _, _ -> 240 }),
                expectedFinalState = OverlayState.IDLE
            ),
            // Group F: single-edge sparkle stays SUSPECT, never hidden
            ReplayFrameCase(
                id = "syn_f1",
                group = ReplayScenarioGroup.F,
                width = 1080,
                height = 1920,
                candidates = listOf(
                    ReplayBlockCandidate(
                        id = "sparkle_dlg",
                        text = "Stay sharp and watch the road",
                        bounds = BoxBounds(200, 1200, 880, 1320),
                        expectedKeepAfterFilter = true,
                        expectedValidAfterBorder = true
                    )
                ),
                baselineLuma = { _, _ -> 25 },
                followUpLumas = listOf(
                    { _, y -> if (y < 1198) 250 else 25 },
                    { _, y -> if (y < 1198) 250 else 25 }
                ),
                expectedFinalState = OverlayState.SHOWING
            ),
            // Group H: Cancel and Resume side-by-side both survive
            ReplayFrameCase(
                id = "syn_h1",
                group = ReplayScenarioGroup.H,
                width = 1080,
                height = 1920,
                candidates = listOf(
                    ReplayBlockCandidate(
                        id = "cancel",
                        text = "Cancel",
                        bounds = BoxBounds(160, 1500, 420, 1590),
                        expectedKeepAfterFilter = true,
                        expectedValidAfterBorder = true
                    ),
                    ReplayBlockCandidate(
                        id = "resume",
                        text = "Resume",
                        bounds = BoxBounds(640, 1500, 900, 1590),
                        expectedKeepAfterFilter = true,
                        expectedValidAfterBorder = true
                    )
                ),
                baselineLuma = { _, _ -> 40 },
                followUpLumas = listOf({ _, _ -> 40 }),
                expectedFinalState = OverlayState.SHOWING
            )
        )

        val report = ReplayHarness().run(cases)
        println(report.toFormattedSummary())

        assertEquals(4, report.totalFrames)
        assertEquals(0, report.falseHideCount)
        assertEquals(0, report.falseKeepCount)
        assertEquals(0, report.bboxErrorCount)
        assertEquals(0, report.stateMismatchCount)
        assertEquals(0.0, report.falseHideRate, 0.0001)
        assertEquals(0.0, report.falseKeepRate, 0.0001)
        assertTrue(report.p95LatencyMs >= 0.0)
    }

    @Test
    fun computeP95_returnsExpectedPercentile() {
        val values = (1..20).map { it.toDouble() }
        assertEquals(19.0, ReplayHarness.computeP95(values), 0.0001)
        assertEquals(0.0, ReplayHarness.computeP95(emptyList()), 0.0001)
    }

    @Test
    fun localDataset_runsWhenPresentInGitignoredDirectory() {
        val configuredPath = System.getProperty("replay.dataset.dir")
        val dir = if (!configuredPath.isNullOrBlank()) {
            File(configuredPath)
        } else {
            File("replay-dataset")
        }
        assumeTrue("No local replay dataset at ${dir.path}; skipping local replay", dir.exists())

        val cases = ReplayHarness.loadFromDirectory(dir)
        assumeTrue("Local replay manifest.tsv is empty or missing", cases.isNotEmpty())

        val report = ReplayHarness().run(cases)
        println(report.toFormattedSummary())
        assertTrue(report.totalFrames > 0)
    }
}
