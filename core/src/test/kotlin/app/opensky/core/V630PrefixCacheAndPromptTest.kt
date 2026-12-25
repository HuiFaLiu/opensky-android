package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class V630PrefixCacheAndPromptTest {

    companion object {
        val V610_LOCAL_PIPELINE = StageLatencyProfile.V570_BASELINE.copy(
            name = "v6.1.0-local",
            a11yMs = 65L,
            frameHashCollisionMs = 0L,
            swipePreSleepMs = 0L,
            pinchDurationMs = 280L,
            preCaptureSavingsMs = 120L
        )
        val V620_TRANSPORT = V610_LOCAL_PIPELINE.copy(
            name = "v6.2.0-transport",
            promptMs = 22L,
            sseDrainMs = 60L,
            preCaptureSavingsMs = 140L
        )
        val V630_PROMPT_CACHE = V620_TRANSPORT.copy(
            name = "v6.3.0-prompt-cache",
            promptMs = 14L,
            ttftMs = 680L,
            decodeMs = 460L
        )
    }

    @Test
    fun prefixRemains100PercentByteIdenticalAcross15TurnsAndBatchEvictsOnTurn16() {
        assertEquals(16, PrefixCacheSession.BATCH_EVICTION_STRIDE)

        val session = PrefixCacheSession()
        var snapshotAtTurn5: String? = null

        for (turn in 1..15) {
            assertFalse(
                "Turn $turn must not trigger batch eviction",
                session.shouldBatchEvict(turn)
            )
            val evicted = session.recordTurnAndMaybeBatchEvict(
                turnIndex = turn,
                textInstruction = "Step $turn: inspect UI and perform action",
                imageTokenTag = "<img_t$turn>"
            )
            assertFalse(
                "recordTurnAndMaybeBatchEvict must return false on turn $turn",
                evicted
            )
            if (turn == 5) {
                snapshotAtTurn5 = session.stablePrefixSnapshot(5)
                assertTrue(
                    "Snapshot at turn 5 should be non-empty",
                    snapshotAtTurn5.isNotEmpty()
                )
            } else if (turn > 5) {
                assertEquals(
                    "Prefix up to turn 5 must remain 100% byte-identical after turn $turn",
                    snapshotAtTurn5,
                    session.stablePrefixSnapshot(5)
                )
            }
        }

        assertTrue(
            "Text instruction must precede image token tag for optimal prefix caching",
            session.isTextBeforeImageOrdered()
        )

        assertTrue(
            "Turn 16 must satisfy shouldBatchEvict",
            session.shouldBatchEvict(16)
        )
        val evictedOnTurn16 = session.recordTurnAndMaybeBatchEvict(
            turnIndex = 16,
            textInstruction = "Step 16: complete task",
            imageTokenTag = "<img_t16>"
        )
        assertTrue(
            "recordTurnAndMaybeBatchEvict must return true on turn 16",
            evictedOnTurn16
        )
        assertEquals(16, session.lastBatchEvictionTurn)
    }

    @Test
    fun benchmarkV630PromptAndCacheImprovesOverV620WithZeroAccuracyRegression() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        assertEquals("Expected all 22 benchmark scenarios", 22, scenarios.size)

        val baselineReport = LatencyAccuracyHarness.runSuite(
            profile = StageLatencyProfile.V570_BASELINE,
            scenarios = scenarios
        )
        val v610Report = LatencyAccuracyHarness.runSuite(
            profile = V610_LOCAL_PIPELINE,
            scenarios = scenarios
        )
        val v620Report = LatencyAccuracyHarness.runSuite(
            profile = V620_TRANSPORT,
            scenarios = scenarios
        )
        val v630Report = LatencyAccuracyHarness.runSuite(
            profile = V630_PROMPT_CACHE,
            scenarios = scenarios
        )

        fun formatSummary(report: HarnessSuiteReport): String = String.format(
            Locale.US,
            "[%s] SR=%.1f%% (%d/%d) | meanTurn=%.1fms | p50=%dms | p90=%dms",
            report.profileName,
            report.successRate * 100.0,
            report.passedScenarios,
            report.totalScenarios,
            report.meanTurnMs,
            report.p50TurnMs,
            report.p90TurnMs
        )

        val deltaVsV620 = String.format(
            Locale.US,
            "[delta v6.3.0 vs v6.2.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v630Report.meanTurnMs - v620Report.meanTurnMs,
            v630Report.p50TurnMs - v620Report.p50TurnMs,
            v630Report.p90TurnMs - v620Report.p90TurnMs
        )
        val deltaVsV570 = String.format(
            Locale.US,
            "[delta v6.3.0 vs v5.7.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v630Report.meanTurnMs - baselineReport.meanTurnMs,
            v630Report.p50TurnMs - baselineReport.p50TurnMs,
            v630Report.p90TurnMs - baselineReport.p90TurnMs
        )

        println(formatSummary(baselineReport))
        println(formatSummary(v610Report))
        println(formatSummary(v620Report))
        println(formatSummary(v630Report))
        println(deltaVsV620)
        println(deltaVsV570)

        assertEquals(
            "v6.3.0 must achieve 100% success rate with zero accuracy regression",
            1.0,
            v630Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.3.0 meanTurnMs (${v630Report.meanTurnMs}) < v6.2.0 (${v620Report.meanTurnMs}) - 300.0",
            v630Report.meanTurnMs < v620Report.meanTurnMs - 300.0
        )
        assertTrue(
            "Expected v6.3.0 p90TurnMs (${v630Report.p90TurnMs}) < v620Report (${v620Report.p90TurnMs})",
            v630Report.p90TurnMs < v620Report.p90TurnMs
        )
    }
}
