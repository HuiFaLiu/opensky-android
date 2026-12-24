package app.opensky.core.duplex

import app.opensky.core.ActionJournal
import app.opensky.core.BargeInController
import app.opensky.core.CompensationOp
import app.opensky.core.ConfidenceGatedTurnDetector
import app.opensky.core.DeltaFeedbackFormatter
import app.opensky.core.GoalPatchKind
import app.opensky.core.ReversibilityTier
import app.opensky.core.RuleSemanticTurnDetector
import app.opensky.core.SemanticTurnDetector
import app.opensky.core.TurnDetectorInput
import app.opensky.core.TurnDetectorOutput
import app.opensky.core.TurnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM JUnit4 integration tests for Sora v4.8.0 speculative action rollback,
 * confidence-gated semantic turn detection, and delta feedback formatting.
 */
class RollbackAndTurnIntegrationTest {

    @Test
    fun `speculative open_app rollback supersedes stale entry and launches replacement app`() {
        val journal = ActionJournal()
        val recorded = journal.record(
            epoch = 0L,
            actionName = "open_app",
            target = "抖音",
            timestampMs = 1_000L
        )
        assertEquals(ReversibilityTier.TIER1_REVERSIBLE, recorded.tier)
        assertFalse(recorded.superseded)
        assertTrue(ActionJournal.isSpeculativeExecutionAllowed("open_app", "抖音"))

        val steerDecision = BargeInController.classifyInterrupt(
            utterance = "不对，打开小红书",
            activeGoal = "打开抖音",
            snrDb = 18f
        )
        assertEquals(BargeInController.Action.STEER_IN_PLACE, steerDecision.action)
        assertEquals(GoalPatchKind.REPLACE_TARGET, steerDecision.patchKind)

        val plan = journal.planRollbackOnSteer(
            staleEpoch = 0L,
            newEpoch = 1L,
            patchKind = steerDecision.patchKind,
            replacementTarget = "小红书"
        )

        assertFalse(plan.blockedIrreversible)
        assertEquals(1, plan.supersededEntries.size)
        assertEquals("抖音", plan.supersededEntries.first().target)
        assertTrue(plan.supersededEntries.first().superseded)
        assertTrue(journal.entries().first().superseded)

        assertEquals(1, plan.compensations.size)
        val comp = plan.compensations.first()
        assertEquals(CompensationOp.LAUNCH_REPLACEMENT_APP, comp.op)
        assertEquals("小红书", comp.target)
    }

    @Test
    fun `tier2 irreversible actions block speculation and require user confirm on rollback`() {
        val riskyTargets = listOf(
            "pay" to "order_123",
            "tap" to "付款",
            "tap" to "删除"
        )

        for ((actionName, target) in riskyTargets) {
            assertEquals(
                "Expected TIER2_IRREVERSIBLE for $actionName($target)",
                ReversibilityTier.TIER2_IRREVERSIBLE,
                ActionJournal.classifyActionTier(actionName, target)
            )
            assertFalse(
                "Speculative execution must be blocked for $actionName($target)",
                ActionJournal.isSpeculativeExecutionAllowed(actionName, target)
            )

            val journal = ActionJournal()
            journal.record(
                epoch = 0L,
                actionName = actionName,
                target = target,
                timestampMs = 2_000L
            )
            val plan = journal.planRollbackOnSteer(
                staleEpoch = 0L,
                newEpoch = 1L,
                patchKind = GoalPatchKind.CANCEL
            )

            assertTrue("Expected blockedIrreversible for $actionName($target)", plan.blockedIrreversible)
            assertTrue(
                "Expected REQUIRE_USER_CONFIRM compensation for $actionName($target)",
                plan.compensations.any { it.op == CompensationOp.REQUIRE_USER_CONFIRM && it.target == target }
            )
        }
    }

    @Test
    fun `ConfidenceGatedTurnDetector falls back to rule detector when primary ONNX detector throws`() {
        val failingOnnxDetector = object : SemanticTurnDetector {
            override val name: String = "mock_onnx_failing"
            override fun predict(input: TurnDetectorInput): TurnDetectorOutput {
                throw IllegalStateException("ONNX runtime unavailable")
            }
        }

        val detector = ConfidenceGatedTurnDetector(
            primary = failingOnnxDetector,
            fallback = RuleSemanticTurnDetector(),
            minPrimaryConfidence = 0.65f
        )

        val unfinished = detector.predict(
            TurnDetectorInput(
                partialText = "帮我查一下明天去北京的",
                silenceDurationMs = 900L,
                speechDurationMs = 1_400L
            )
        )
        assertEquals(TurnState.UNFINISHED, unfinished.state)
        assertEquals("rule_fallback", unfinished.source)
        assertFalse(unfinished.shouldCommit)

        val finished = detector.predict(
            TurnDetectorInput(
                partialText = "今天天气怎么样",
                silenceDurationMs = 900L,
                speechDurationMs = 1_100L
            )
        )
        assertEquals(TurnState.FINISHED, finished.state)
        assertEquals("rule_fallback", finished.source)
        assertTrue(finished.shouldCommit)

        val waitRepair = detector.predict(
            TurnDetectorInput(
                partialText = "打开抖音不对",
                silenceDurationMs = 900L,
                speechDurationMs = 1_200L
            )
        )
        assertEquals(TurnState.WAIT_REPAIR, waitRepair.state)
        assertEquals("rule_fallback", waitRepair.source)
        assertFalse(waitRepair.shouldCommit)
    }

    @Test
    fun `DeltaFeedbackFormatter emits crisp echo for replace and suppresses backchannels`() {
        val modified = DeltaFeedbackFormatter.format(
            patchKind = GoalPatchKind.REPLACE_TARGET,
            cleanedText = "换成冰美式"
        )
        assertTrue(modified.shouldSpeak)
        assertEquals("已改成冰美式", modified.shortSpokenEcho)
        assertEquals("已改为：冰美式", modified.islandBadgeText)

        for (backchannel in listOf("嗯", "got it")) {
            assertTrue(
                "Expected backchannel detection for '$backchannel'",
                DeltaFeedbackFormatter.isBackchannel(backchannel)
            )
            val feedback = DeltaFeedbackFormatter.format(
                patchKind = GoalPatchKind.MODIFY_PARAM,
                cleanedText = backchannel
            )
            assertFalse("Backchannel '$backchannel' must not speak", feedback.shouldSpeak)
            assertEquals("", feedback.islandBadgeText)
            assertEquals("", feedback.shortSpokenEcho)
        }
    }
}
