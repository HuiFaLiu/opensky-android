package app.opensky.core

import kotlin.math.max

/** Semantic completeness state predicted for a partial speech utterance. */
enum class TurnState {
    FINISHED,
    UNFINISHED,
    WAIT_REPAIR
}

/** Input features for semantic turn detection. */
data class TurnDetectorInput(
    val partialText: String,
    val silenceDurationMs: Long,
    val speechDurationMs: Long,
    val isFinalFromServer: Boolean = false
)

/** Output decision produced by a [SemanticTurnDetector]. */
data class TurnDetectorOutput(
    val state: TurnState,
    val completionProb: Float,
    val recommendedHoldMs: Long,
    val shouldCommit: Boolean,
    val source: String
)

/** Predicts whether the user has finished speaking, paused mid-clause, or is self-repairing. */
interface SemanticTurnDetector {
    val name: String
    fun predict(input: TurnDetectorInput): TurnDetectorOutput
}

/**
 * Deterministic rule-based turn detector backed by [AdaptiveEndpointPolicy].
 */
class RuleSemanticTurnDetector : SemanticTurnDetector {

    override val name: String = "rule_fallback"

    override fun predict(input: TurnDetectorInput): TurnDetectorOutput {
        val decision = AdaptiveEndpointPolicy.evaluate(
            partialText = input.partialText,
            silenceDurationMs = input.silenceDurationMs,
            speechDurationMs = input.speechDurationMs,
            isFinalFromServer = input.isFinalFromServer
        )

        val (state, completionProb) = classify(input, decision.reason)

        return TurnDetectorOutput(
            state = state,
            completionProb = completionProb,
            recommendedHoldMs = decision.requiredSilenceMs,
            shouldCommit = decision.shouldCommit,
            source = name
        )
    }

    private fun classify(input: TurnDetectorInput, reason: String): Pair<TurnState, Float> {
        return when {
            reason == "empty_text" -> TurnState.UNFINISHED to 0.05f
            reason == "server_final" -> TurnState.FINISHED to 0.99f
            reason.startsWith("repair_marker:") -> TurnState.WAIT_REPAIR to 0.15f
            reason.startsWith("incomplete_clause:") -> TurnState.UNFINISHED to 0.20f
            reason == "hard_ceiling" -> {
                val trimmed = input.partialText.trim()
                when {
                    AdaptiveEndpointPolicy.findRepairMarker(trimmed) != null -> TurnState.WAIT_REPAIR to 0.15f
                    AdaptiveEndpointPolicy.findDanglingTail(trimmed) != null -> TurnState.UNFINISHED to 0.20f
                    else -> TurnState.FINISHED to 0.85f
                }
            }
            else -> {
                val prob = if (input.speechDurationMs in 1..199L) 0.78f else 0.88f
                TurnState.FINISHED to prob
            }
        }
    }
}

/**
 * Delegates to a [primary] detector (e.g. on-device ONNX model) when it succeeds with
 * sufficient confidence, otherwise falls back seamlessly to [fallback].
 */
class ConfidenceGatedTurnDetector(
    private val primary: SemanticTurnDetector? = null,
    private val fallback: SemanticTurnDetector = RuleSemanticTurnDetector(),
    private val minPrimaryConfidence: Float = 0.65f
) : SemanticTurnDetector {

    override val name: String = "confidence_gated"

    override fun predict(input: TurnDetectorInput): TurnDetectorOutput {
        val primaryDetector = primary ?: return fallback.predict(input)

        val candidate = runCatching { primaryDetector.predict(input) }.getOrNull()
            ?: return fallback.predict(input)

        val p = candidate.completionProb
        val isHighConfidence = p.isFinite() && max(p, 1f - p) >= minPrimaryConfidence

        return if (isHighConfidence) {
            candidate
        } else {
            fallback.predict(input)
        }
    }
}
