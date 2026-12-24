package app.opensky.android

import app.opensky.core.AdaptiveEndpointPolicy
import app.opensky.core.ConfidenceGatedTurnDetector
import app.opensky.core.RuleSemanticTurnDetector
import app.opensky.core.SelfRepairBuffer
import app.opensky.core.TurnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInputDuplexWiringTest {

    @Test
    fun incompleteTrailingUtterance_extendsTimeoutAndReportsUnfinished() {
        val turnDetector = ConfidenceGatedTurnDetector(RuleSemanticTurnDetector())
        val eval = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "帮我打开",
            silenceDurationMs = 900L,
            speechDurationMs = 600L,
            snrDb = 16f,
            isBargeIn = false,
            isFinalFromServer = false,
            endpointPolicy = AdaptiveEndpointPolicy,
            turnDetector = turnDetector
        )

        assertEquals(TurnState.UNFINISHED, eval.turnOutput.state)
        assertEquals(AdaptiveEndpointPolicy.INCOMPLETE_CLAUSE_HOLD_MS, eval.adaptiveSilenceTimeoutMs)
        assertTrue(eval.adaptiveSilenceTimeoutMs > AdaptiveEndpointPolicy.DEFAULT_HOLD_MS)
        assertFalse("Incomplete tail must not commit at 900ms silence", eval.shouldCommit)
        assertTrue(eval.targetEndpointFrames > 30)
    }

    @Test
    fun completeCommand_usesShorterTimeoutAndCommitsCrisply() {
        val turnDetector = ConfidenceGatedTurnDetector(RuleSemanticTurnDetector())
        val eval = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "帮我打开微信",
            silenceDurationMs = 900L,
            speechDurationMs = 800L,
            snrDb = 16f,
            isBargeIn = false,
            isFinalFromServer = false,
            endpointPolicy = AdaptiveEndpointPolicy,
            turnDetector = turnDetector
        )

        assertEquals(TurnState.FINISHED, eval.turnOutput.state)
        assertEquals(AdaptiveEndpointPolicy.DEFAULT_HOLD_MS, eval.adaptiveSilenceTimeoutMs)
        assertTrue("Complete command should commit at 900ms silence", eval.shouldCommit)
    }

    @Test
    fun incompleteVsComplete_timeoutOrderingAndBargeInAdjustment() {
        val incomplete = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "帮我打开微信然后",
            silenceDurationMs = 900L,
            speechDurationMs = 900L
        )
        val complete = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "打开小红书",
            silenceDurationMs = 900L,
            speechDurationMs = 900L
        )
        val bargeInComplete = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "取消",
            silenceDurationMs = 720L,
            speechDurationMs = 500L,
            isBargeIn = true
        )
        val lowSnrComplete = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "打开小红书",
            silenceDurationMs = 900L,
            speechDurationMs = 900L,
            snrDb = 5f
        )

        assertTrue(incomplete.adaptiveSilenceTimeoutMs > complete.adaptiveSilenceTimeoutMs)
        assertTrue(bargeInComplete.adaptiveSilenceTimeoutMs < complete.adaptiveSilenceTimeoutMs)
        assertTrue(bargeInComplete.shouldCommit)
        assertTrue(lowSnrComplete.adaptiveSilenceTimeoutMs > complete.adaptiveSilenceTimeoutMs)
        assertFalse(lowSnrComplete.shouldCommit)
    }

    @Test
    fun mandarinSelfRepair_isResolvedCleanlyBeforeDispatch() {
        val buffer = SelfRepairBuffer()
        val result = VoiceDuplexPipelineHelper.feedAndResolveRepair(
            buffer = buffer,
            transcript = "帮我打开微信不对打开小红书"
        )

        assertTrue(result.repairApplied)
        assertEquals("打开小红书", result.resolvedText)
    }

    @Test
    fun repairMarkerInPartial_reportsWaitRepairAndExtendsHold() {
        val eval = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = "帮我打开微信不对",
            silenceDurationMs = 1200L,
            speechDurationMs = 1100L
        )

        assertEquals(TurnState.WAIT_REPAIR, eval.turnOutput.state)
        assertEquals(AdaptiveEndpointPolicy.REPAIR_MARKER_HOLD_MS, eval.adaptiveSilenceTimeoutMs)
        assertFalse(eval.shouldCommit)
    }

    @Test
    fun resetBuffer_betweenUtterancesLeavesZeroBleedOver() {
        val buffer = SelfRepairBuffer()
        val first = VoiceDuplexPipelineHelper.feedAndResolveRepair(
            buffer = buffer,
            transcript = "帮我打开微信不对打开小红书"
        )
        assertEquals("打开小红书", first.resolvedText)

        VoiceDuplexPipelineHelper.resetBuffer(buffer)
        assertEquals("", buffer.raw())
        assertEquals("", buffer.resolve().resolvedText)

        val second = VoiceDuplexPipelineHelper.feedAndResolveRepair(
            buffer = buffer,
            transcript = "查询今天天气"
        )
        assertFalse(second.repairApplied)
        assertEquals("查询今天天气", second.resolvedText)
    }
}
