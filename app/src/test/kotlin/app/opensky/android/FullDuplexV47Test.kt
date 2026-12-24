package app.opensky.android

import app.opensky.android.voice.RoutedVoiceOutcome
import app.opensky.android.voice.VoiceFocusRouter
import app.opensky.android.voice.VoiceFocusTarget
import app.opensky.android.voice.VoiceOverlayState
import app.opensky.core.AdaptiveEndpointPolicy
import app.opensky.core.BargeInController
import app.opensky.core.GoalPatchKind
import app.opensky.core.RiskEffect
import app.opensky.core.SelfRepairBuffer
import app.opensky.core.TaskSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for Sora v4.7.0 full-duplex steering, voice focus routing,
 * and adaptive endpointing + self-repair pipeline.
 *
 * Zero Robolectric, zero Android framework calls.
 */
class FullDuplexV47Test {

    @Test
    fun `VoiceFocusRouter routes urgent stop and repair cues cleanly in TASK_BARGE_IN state`() {
        assertEquals(
            VoiceFocusTarget.TASK_BARGE_IN,
            VoiceFocusRouter.targetFor(VoiceOverlayState.EXECUTING_COMPACT)
        )

        val stopOutcome = VoiceFocusRouter.route(
            state = VoiceOverlayState.EXECUTING_COMPACT,
            utterance = "停下",
            isFinal = true,
            activeGoal = "帮我点一杯美式",
            snrDb = 16f
        )
        assertTrue("Expected BargeIn outcome, got $stopOutcome", stopOutcome is RoutedVoiceOutcome.BargeIn)
        val stopDecision = (stopOutcome as RoutedVoiceOutcome.BargeIn).decision
        assertEquals(BargeInController.Action.HARD_STOP, stopDecision.action)
        assertEquals(GoalPatchKind.CANCEL, stopDecision.patchKind)

        val repairOutcome = VoiceFocusRouter.route(
            state = VoiceOverlayState.EXECUTING_COMPACT,
            utterance = "热拿铁……不对换成冰美式",
            isFinal = true,
            activeGoal = "帮我点热拿铁",
            snrDb = 16f
        )
        assertTrue("Expected BargeIn outcome, got $repairOutcome", repairOutcome is RoutedVoiceOutcome.BargeIn)
        val repairDecision = (repairOutcome as RoutedVoiceOutcome.BargeIn).decision
        assertEquals(BargeInController.Action.STEER_IN_PLACE, repairDecision.action)
        assertEquals(GoalPatchKind.REPLACE_TARGET, repairDecision.patchKind)
        assertEquals("换成冰美式", repairDecision.cleanedText)

        // Low-SNR ambient chatter during task execution must be ignored.
        val ambientOutcome = VoiceFocusRouter.route(
            state = VoiceOverlayState.EXECUTING_COMPACT,
            utterance = "吃饭了吗",
            isFinal = true,
            activeGoal = "帮我点一杯美式",
            snrDb = 15f
        )
        assertEquals(RoutedVoiceOutcome.Ignored, ambientOutcome)
    }

    @Test
    fun `VoiceFocusRouter preserves NEED_INPUT_CLARIFY direct reply behavior`() {
        assertEquals(
            VoiceFocusTarget.CLARIFY_DIRECT_REPLY,
            VoiceFocusRouter.targetFor(VoiceOverlayState.NEED_INPUT_CLARIFY)
        )

        val options = listOf("冰美式", "热拿铁", "燕麦奶拿铁")

        // Exact option reply is routed to ClarifySheet, never swallowed by barge-in.
        val optionReply = VoiceFocusRouter.route(
            state = VoiceOverlayState.NEED_INPUT_CLARIFY,
            utterance = "第二个",
            isFinal = true,
            clarifyOptions = options
        )
        assertTrue("Expected ClarifyReply, got $optionReply", optionReply is RoutedVoiceOutcome.ClarifyReply)
        val matched = optionReply as RoutedVoiceOutcome.ClarifyReply
        assertEquals(1, matched.matchedOptionIndex)
        assertTrue(matched.isFinal)

        // Even a stop-like phrase in NEED_INPUT_CLARIFY routes directly as ClarifyReply.
        val freeformReply = VoiceFocusRouter.route(
            state = VoiceOverlayState.NEED_INPUT_CLARIFY,
            utterance = "取消刚才那个备注",
            isFinal = false,
            clarifyOptions = options
        )
        assertTrue("Expected ClarifyReply, got $freeformReply", freeformReply is RoutedVoiceOutcome.ClarifyReply)
        assertFalse((freeformReply as RoutedVoiceOutcome.ClarifyReply).isFinal)
    }

    @Test
    fun `VoiceFocusRouter blocks high-risk voice approve while allowing voice cancel`() {
        val blockedPay = VoiceFocusRouter.route(
            state = VoiceOverlayState.HIGH_RISK_APPROVAL,
            utterance = "确认",
            isFinal = true,
            approvalRisk = RiskEffect.PAY,
            requireManualTap = true
        )
        assertTrue(blockedPay is RoutedVoiceOutcome.ApprovalBlockedHighRisk)

        val allowedCancel = VoiceFocusRouter.route(
            state = VoiceOverlayState.HIGH_RISK_APPROVAL,
            utterance = "取消",
            isFinal = true,
            approvalRisk = RiskEffect.PAY,
            requireManualTap = true
        )
        assertTrue(allowedCancel is RoutedVoiceOutcome.ApprovalCancel)
    }

    @Test
    fun `BargeInController and TaskSessionState multi-patch steering updates effectiveGoal and steerEpoch`() {
        val session = TaskSessionState(goal = "帮我定明早闹钟", maxTurns = 12)
        assertEquals("帮我定明早闹钟", session.originalGoal)
        assertEquals(0L, session.steerEpoch)
        assertEquals("帮我定明早闹钟", session.effectiveGoal())

        // Patch 1: "顺便改到7点半"
        val patch1Raw = "顺便改到7点半"
        val d1 = BargeInController.classifyInterrupt(
            utterance = patch1Raw,
            activeGoal = session.effectiveGoal(),
            snrDb = 16f
        )
        assertEquals(BargeInController.Action.STEER_IN_PLACE, d1.action)
        assertEquals(GoalPatchKind.MODIFY_PARAM, d1.patchKind)
        val epoch1 = session.applyGoalPatch(
            kind = d1.patchKind,
            rawText = patch1Raw,
            cleanedText = d1.cleanedText,
            timestampMs = 1_000L
        )
        assertEquals(1L, epoch1)
        assertEquals(1L, session.steerEpoch)
        assertEquals("帮我定明早闹钟", session.originalGoal)
        assertTrue(session.effectiveGoal().contains("帮我定明早闹钟"))
        assertTrue(session.effectiveGoal().contains("7点半"))

        // Patch 2: "不对改到8点"
        val patch2Raw = "不对改到8点"
        val d2 = BargeInController.classifyInterrupt(
            utterance = patch2Raw,
            activeGoal = session.effectiveGoal(),
            snrDb = 16f
        )
        assertEquals(BargeInController.Action.STEER_IN_PLACE, d2.action)
        assertEquals(GoalPatchKind.MODIFY_PARAM, d2.patchKind)
        assertEquals("改到8点", d2.cleanedText)
        val epoch2 = session.applyGoalPatch(
            kind = d2.patchKind,
            rawText = patch2Raw,
            cleanedText = d2.cleanedText,
            timestampMs = 2_000L
        )
        assertTrue("steerEpoch must strictly increase", epoch2 > epoch1)
        assertEquals(2L, session.steerEpoch)
        assertFalse(session.isEpochCurrent(epoch1))
        assertTrue(session.isEpochCurrent(epoch2))

        // Original goal remains intact while effectiveGoal composes all patches in order.
        assertEquals("帮我定明早闹钟", session.originalGoal)
        val effective = session.effectiveGoal()
        assertTrue(effective.startsWith("帮我定明早闹钟"))
        assertTrue(effective.contains("顺便改到7点半"))
        assertTrue(effective.contains("改到8点"))
        assertEquals(2, session.currentPatches().size)
    }

    @Test
    fun `AdaptiveEndpointPolicy and SelfRepairBuffer combined pipeline handles Mandarin voice commands`() {
        val repairBuffer = SelfRepairBuffer()

        // 1. Dangling particle pauses until INCOMPLETE_CLAUSE_HOLD_MS.
        val danglingText = "帮我查一下明天去北京的"
        val holdDangling = AdaptiveEndpointPolicy.evaluate(
            partialText = danglingText,
            silenceDurationMs = 1_000L,
            speechDurationMs = 900L
        )
        assertFalse(holdDangling.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.INCOMPLETE_CLAUSE_HOLD_MS, holdDangling.requiredSilenceMs)

        val commitComplete = AdaptiveEndpointPolicy.evaluate(
            partialText = "帮我查一下明天去北京的高铁票",
            silenceDurationMs = 900L,
            speechDurationMs = 1_200L
        )
        assertTrue(commitComplete.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.DEFAULT_HOLD_MS, commitComplete.requiredSilenceMs)

        // 2. Active repair marker extends hold to REPAIR_MARKER_HOLD_MS, then SelfRepairBuffer resolves chained repair.
        val chainedUtterance = "定明天7点，不对8点，还是7点半吧"
        val holdRepair = AdaptiveEndpointPolicy.evaluate(
            partialText = chainedUtterance,
            silenceDurationMs = 1_200L,
            speechDurationMs = 1_500L
        )
        assertFalse(holdRepair.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.REPAIR_MARKER_HOLD_MS, holdRepair.requiredSilenceMs)

        val commitRepair = AdaptiveEndpointPolicy.evaluate(
            partialText = chainedUtterance,
            silenceDurationMs = AdaptiveEndpointPolicy.REPAIR_MARKER_HOLD_MS,
            speechDurationMs = 1_500L
        )
        assertTrue(commitRepair.shouldCommit)

        repairBuffer.update(chainedUtterance)
        val repaired = repairBuffer.resolve()
        assertTrue(repaired.repairApplied)
        assertFalse(repaired.requiresConfirmation)
        assertEquals("定明天7点半", repaired.resolvedText)

        // 3. Hard ceiling guarantees eventual commit even on incomplete clause.
        val ceilingDecision = AdaptiveEndpointPolicy.evaluate(
            partialText = "帮我打开",
            silenceDurationMs = AdaptiveEndpointPolicy.HARD_CEILING_MS,
            speechDurationMs = 600L
        )
        assertTrue(ceilingDecision.shouldCommit)
        assertEquals("hard_ceiling", ceilingDecision.reason)

        // 4. Destructive verb after self-repair is flagged for confirmation.
        val destructiveRepair = SelfRepairBuffer.resolve("帮我把微信，不对，删除微信聊天记录")
        assertTrue(destructiveRepair.repairApplied)
        assertTrue(destructiveRepair.requiresConfirmation)
        assertTrue(destructiveRepair.detectedDestructiveVerbs.contains("删除"))
    }
}
