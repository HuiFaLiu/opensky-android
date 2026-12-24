package app.opensky.android.voice

import app.opensky.core.IntentGateContext
import app.opensky.core.IntentGateDecision
import app.opensky.core.IntentGatePolicy

/**
 * Pluggable intent-gate backend SPI.
 *
 * Phase 3 can drop in a `bge-small-zh-v1.5` INT8 ONNX implementation behind this interface
 * and return `null` whenever the model is unavailable or below confidence threshold.
 */
interface IntentClassifierBackend {
    val name: String
    fun classify(text: String, ctx: IntentGateContext): IntentGateDecision?
}

/**
 * Zero-bloat default backend delegating directly to [IntentGatePolicy.evaluate].
 */
class RuleBasedFallbackIntentClassifier : IntentClassifierBackend {
    override val name: String = "rule_based_intent_gate_policy_v1"

    override fun classify(text: String, ctx: IntentGateContext): IntentGateDecision =
        IntentGatePolicy.evaluate(rawText = text, ctx = ctx)
}

/**
 * Coordinates an optional neural [primary] backend with deterministic fallback to [fallback].
 */
class OnDeviceIntentClassifier(
    private val primary: IntentClassifierBackend? = null,
    private val fallback: IntentClassifierBackend = RuleBasedFallbackIntentClassifier()
) {
    val activeBackendName: String
        get() = primary?.name ?: fallback.name

    fun classify(text: String, ctx: IntentGateContext): IntentGateDecision {
        val primaryResult = primary?.let { backend ->
            runCatching { backend.classify(text, ctx) }.getOrNull()
        }
        return primaryResult ?: fallback.classify(text, ctx) ?: IntentGatePolicy.evaluate(rawText = text, ctx = ctx)
    }
}
