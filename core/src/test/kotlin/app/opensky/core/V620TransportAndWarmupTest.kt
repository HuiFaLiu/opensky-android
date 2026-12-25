package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class V620TransportAndWarmupTest {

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
    }

    @Test
    fun speculativeWarmupFiresAt200msAndCancelsOnSpeechResume() {
        val controller = SpeculativeWarmupController(
            triggerSilenceMs = 200L,
            minVoicedMs = 120L
        )
        assertFalse(controller.isWarmupActive)

        // Too little voiced speech even with sufficient silence -> NONE
        assertEquals(
            WarmupAction.NONE,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 80L, trailingSilenceMs = 250L)
        )
        assertFalse(controller.isWarmupActive)

        // Enough voiced speech, silence below threshold -> NONE
        assertEquals(
            WarmupAction.NONE,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 150L, trailingSilenceMs = 199L)
        )
        assertFalse(controller.isWarmupActive)

        // Reaches 200ms silence -> TRIGGER_WARMUP exactly once
        assertEquals(
            WarmupAction.TRIGGER_WARMUP,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 150L, trailingSilenceMs = 200L)
        )
        assertTrue(controller.isWarmupActive)

        // Subsequent silence while warmup is active -> NONE
        assertEquals(
            WarmupAction.NONE,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 150L, trailingSilenceMs = 250L)
        )
        assertEquals(
            WarmupAction.NONE,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 150L, trailingSilenceMs = 300L)
        )
        assertTrue(controller.isWarmupActive)

        // Speech resumes -> CANCEL_AND_DISCARD immediately
        assertEquals(
            WarmupAction.CANCEL_AND_DISCARD,
            controller.onAudioFrame(isVoiced = true, voicedDurationMs = 160L, trailingSilenceMs = 0L)
        )
        assertFalse(controller.isWarmupActive)

        // Subsequent 200ms silence can trigger warmup again
        assertEquals(
            WarmupAction.TRIGGER_WARMUP,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 200L, trailingSilenceMs = 200L)
        )
        assertTrue(controller.isWarmupActive)

        // onUtteranceCommitted() clears active warmup state
        controller.onUtteranceCommitted()
        assertFalse(controller.isWarmupActive)

        // Trigger again and verify reset() clears active warmup state
        assertEquals(
            WarmupAction.TRIGGER_WARMUP,
            controller.onAudioFrame(isVoiced = false, voicedDurationMs = 200L, trailingSilenceMs = 200L)
        )
        assertTrue(controller.isWarmupActive)
        controller.reset()
        assertFalse(controller.isWarmupActive)
    }

    @Test
    fun memoryRecallCacheHitsWithinEpochAndInvalidatesOnSteerOrGoalChange() {
        val state = TaskSessionState(goal = "打开淘宝搜索耳机", maxTurns = 10)
        val initialEpoch = state.steerEpoch

        // Cache miss before populate
        assertNull(state.getCachedMemoryRecall(goal = "打开淘宝搜索耳机", steerEpoch = initialEpoch))

        // Populate and hit on matching (goal, steerEpoch)
        state.putCachedMemoryRecall(
            goal = "打开淘宝搜索耳机",
            steerEpoch = initialEpoch,
            tail = "memory-tail-v1"
        )
        assertEquals(
            "memory-tail-v1",
            state.getCachedMemoryRecall(goal = "打开淘宝搜索耳机", steerEpoch = initialEpoch)
        )

        // Miss when goal changes
        assertNull(state.getCachedMemoryRecall(goal = "打开京东搜索耳机", steerEpoch = initialEpoch))

        // Miss when steerEpoch increments
        val nextEpoch = state.applyGoalPatch(
            kind = GoalPatchKind.ADD_CONSTRAINT,
            rawText = "只要黑色的"
        )
        assertNull(state.getCachedMemoryRecall(goal = "打开淘宝搜索耳机", steerEpoch = nextEpoch))

        // Re-populate for new epoch, then verify explicit invalidateMemoryRecallCache()
        state.putCachedMemoryRecall(
            goal = "打开淘宝搜索耳机",
            steerEpoch = nextEpoch,
            tail = "memory-tail-v2"
        )
        assertEquals(
            "memory-tail-v2",
            state.getCachedMemoryRecall(goal = "打开淘宝搜索耳机", steerEpoch = nextEpoch)
        )
        state.invalidateMemoryRecallCache()
        assertNull(state.getCachedMemoryRecall(goal = "打开淘宝搜索耳机", steerEpoch = nextEpoch))
    }

    @Test
    fun benchmarkV620TransportAndWarmupImprovesOverV610WithZeroAccuracyRegression() {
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

        val deltaVsV610 = String.format(
            Locale.US,
            "[delta v6.2.0 vs v6.1.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v620Report.meanTurnMs - v610Report.meanTurnMs,
            v620Report.p50TurnMs - v610Report.p50TurnMs,
            v620Report.p90TurnMs - v610Report.p90TurnMs
        )
        val deltaVsV570 = String.format(
            Locale.US,
            "[delta v6.2.0 vs v5.7.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v620Report.meanTurnMs - baselineReport.meanTurnMs,
            v620Report.p50TurnMs - baselineReport.p50TurnMs,
            v620Report.p90TurnMs - baselineReport.p90TurnMs
        )

        println(formatSummary(baselineReport))
        println(formatSummary(v610Report))
        println(formatSummary(v620Report))
        println(deltaVsV610)
        println(deltaVsV570)

        assertEquals(
            "v6.2.0 must achieve 100% success rate with zero accuracy regression",
            1.0,
            v620Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.2.0 meanTurnMs (${v620Report.meanTurnMs}) < v6.1.0 (${v610Report.meanTurnMs}) - 300.0",
            v620Report.meanTurnMs < v610Report.meanTurnMs - 300.0
        )
        assertTrue(
            "Expected v6.2.0 p90TurnMs (${v620Report.p90TurnMs}) < v6.1.0 (${v610Report.p90TurnMs})",
            v620Report.p90TurnMs < v610Report.p90TurnMs
        )
    }
}
