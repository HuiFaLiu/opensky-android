package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticTurnDetectorTest {

    private class FakeTurnDetector(
        override val name: String = "onnx_mock",
        private val block: (TurnDetectorInput) -> TurnDetectorOutput
    ) : SemanticTurnDetector {
        override fun predict(input: TurnDetectorInput): TurnDetectorOutput = block(input)
    }

    @Test
    fun highConfidenceOnnxFinished_isAccepted() {
        val mockOutput = TurnDetectorOutput(
            state = TurnState.FINISHED,
            completionProb = 0.91f,
            recommendedHoldMs = 700L,
            shouldCommit = true,
            source = "onnx_mock"
        )
        val gated = ConfidenceGatedTurnDetector(
            primary = FakeTurnDetector { mockOutput },
            fallback = RuleSemanticTurnDetector(),
            minPrimaryConfidence = 0.65f
        )

        val result = gated.predict(
            TurnDetectorInput(
                partialText = "帮我打开微信",
                silenceDurationMs = 750L,
                speechDurationMs = 1200L
            )
        )

        assertEquals(mockOutput, result)
        assertEquals("onnx_mock", result.source)
    }

    @Test
    fun highConfidenceOnnxUnfinished_isAccepted() {
        val mockOutput = TurnDetectorOutput(
            state = TurnState.UNFINISHED,
            completionProb = 0.12f,
            recommendedHoldMs = 1500L,
            shouldCommit = false,
            source = "onnx_mock"
        )
        val gated = ConfidenceGatedTurnDetector(
            primary = FakeTurnDetector { mockOutput },
            fallback = RuleSemanticTurnDetector(),
            minPrimaryConfidence = 0.65f
        )

        val result = gated.predict(
            TurnDetectorInput(
                partialText = "帮我打开",
                silenceDurationMs = 900L,
                speechDurationMs = 800L
            )
        )

        assertEquals(mockOutput, result)
        assertEquals(TurnState.UNFINISHED, result.state)
        assertFalse(result.shouldCommit)
    }

    @Test
    fun lowConfidenceOnnx_fallsBackToRules() {
        val lowConfidenceOutput = TurnDetectorOutput(
            state = TurnState.FINISHED,
            completionProb = 0.55f,
            recommendedHoldMs = 600L,
            shouldCommit = true,
            source = "onnx_mock"
        )
        val gated = ConfidenceGatedTurnDetector(
            primary = FakeTurnDetector { lowConfidenceOutput },
            fallback = RuleSemanticTurnDetector(),
            minPrimaryConfidence = 0.65f
        )

        val result = gated.predict(
            TurnDetectorInput(
                partialText = "帮我打开",
                silenceDurationMs = 900L,
                speechDurationMs = 800L
            )
        )

        assertEquals("rule_fallback", result.source)
        assertEquals(TurnState.UNFINISHED, result.state)
        assertFalse(result.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.INCOMPLETE_CLAUSE_HOLD_MS, result.recommendedHoldMs)
    }

    @Test
    fun throwingOnnx_fallsBackSafelyWithoutCrashing() {
        val throwingPrimary = FakeTurnDetector {
            throw IllegalStateException("ONNX runtime session crashed")
        }
        val gated = ConfidenceGatedTurnDetector(
            primary = throwingPrimary,
            fallback = RuleSemanticTurnDetector(),
            minPrimaryConfidence = 0.65f
        )

        val result = gated.predict(
            TurnDetectorInput(
                partialText = "帮我点热拿铁，不对换成冰美式",
                silenceDurationMs = 1000L,
                speechDurationMs = 2000L
            )
        )

        assertEquals("rule_fallback", result.source)
        assertEquals(TurnState.WAIT_REPAIR, result.state)
        assertFalse(result.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.REPAIR_MARKER_HOLD_MS, result.recommendedHoldMs)
    }

    @Test
    fun nullPrimary_delegatesToRuleFallback() {
        val gated = ConfidenceGatedTurnDetector(
            primary = null,
            fallback = RuleSemanticTurnDetector()
        )

        val result = gated.predict(
            TurnDetectorInput(
                partialText = "打开设置",
                silenceDurationMs = 900L,
                speechDurationMs = 800L
            )
        )

        assertEquals("rule_fallback", result.source)
        assertEquals(TurnState.FINISHED, result.state)
        assertTrue(result.shouldCommit)
    }

    @Test
    fun mandarinUnfinishedClause_classifiedCorrectly() {
        val detector = RuleSemanticTurnDetector()

        val result = detector.predict(
            TurnDetectorInput(
                partialText = "帮我打开",
                silenceDurationMs = 1000L,
                speechDurationMs = 700L
            )
        )

        assertEquals(TurnState.UNFINISHED, result.state)
        assertTrue(result.completionProb < 0.35f)
        assertFalse(result.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.INCOMPLETE_CLAUSE_HOLD_MS, result.recommendedHoldMs)
        assertEquals("rule_fallback", result.source)
    }

    @Test
    fun mandarinRepairMarker_classifiedCorrectly() {
        val detector = RuleSemanticTurnDetector()

        val waiting = detector.predict(
            TurnDetectorInput(
                partialText = "定明天7点，不对",
                silenceDurationMs = 1200L,
                speechDurationMs = 1500L
            )
        )
        assertEquals(TurnState.WAIT_REPAIR, waiting.state)
        assertTrue(waiting.completionProb < 0.35f)
        assertFalse(waiting.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.REPAIR_MARKER_HOLD_MS, waiting.recommendedHoldMs)

        val committedAfterHold = detector.predict(
            TurnDetectorInput(
                partialText = "定明天7点，不对8点",
                silenceDurationMs = 1700L,
                speechDurationMs = 2200L
            )
        )
        assertEquals(TurnState.WAIT_REPAIR, committedAfterHold.state)
        assertTrue(committedAfterHold.shouldCommit)
    }

    @Test
    fun mandarinCompleteClause_classifiedCorrectly() {
        val detector = RuleSemanticTurnDetector()

        val waiting = detector.predict(
            TurnDetectorInput(
                partialText = "查一下明天天气",
                silenceDurationMs = 500L,
                speechDurationMs = 1100L
            )
        )
        assertEquals(TurnState.FINISHED, waiting.state)
        assertTrue(waiting.completionProb >= 0.8f)
        assertFalse(waiting.shouldCommit)
        assertEquals(AdaptiveEndpointPolicy.DEFAULT_HOLD_MS, waiting.recommendedHoldMs)

        val committed = detector.predict(
            TurnDetectorInput(
                partialText = "查一下明天天气",
                silenceDurationMs = 900L,
                speechDurationMs = 1100L
            )
        )
        assertEquals(TurnState.FINISHED, committed.state)
        assertTrue(committed.shouldCommit)
        assertEquals("rule_fallback", committed.source)
    }

    @Test
    fun serverFinal_alwaysCommitsAsFinished() {
        val detector = RuleSemanticTurnDetector()

        val result = detector.predict(
            TurnDetectorInput(
                partialText = "帮我打开",
                silenceDurationMs = 0L,
                speechDurationMs = 500L,
                isFinalFromServer = true
            )
        )

        assertEquals(TurnState.FINISHED, result.state)
        assertTrue(result.shouldCommit)
        assertEquals(0L, result.recommendedHoldMs)
    }

    @Test
    fun nanConfidenceOnnx_fallsBackSafely() {
        val nanPrimary = FakeTurnDetector {
            TurnDetectorOutput(
                state = TurnState.FINISHED,
                completionProb = Float.NaN,
                recommendedHoldMs = 100L,
                shouldCommit = true,
                source = "onnx_mock"
            )
        }
        val gated = ConfidenceGatedTurnDetector(
            primary = nanPrimary,
            fallback = RuleSemanticTurnDetector(),
            minPrimaryConfidence = 0.65f
        )

        val result = gated.predict(
            TurnDetectorInput(
                partialText = "帮我打开",
                silenceDurationMs = 500L,
                speechDurationMs = 800L
            )
        )

        assertEquals("rule_fallback", result.source)
        assertEquals(TurnState.UNFINISHED, result.state)
        assertFalse(result.shouldCommit)
    }
}
