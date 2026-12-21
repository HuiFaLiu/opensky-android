package app.opensky.core

/**
 * Stabilizes live incremental ASR partial transcripts before triggering speculative early actions.
 *
 * Prevents false triggers from single-frame ASR flicker ("帮我打..." -> "帮我打开微...") by requiring
 * either:
 *  - Two consecutive partials agreeing on the same candidate dedupKey, OR
 *  - A clear continuation boundary (speech >= 350ms AND trailing clause text beyond the action target).
 */
class StreamingPartialStabilizer {
    private var lastCandidateKey: String? = null
    private var consecutiveHits: Int = 0
    private val dispatchedKeys = mutableSetOf<String>()
    private val dispatchedSteps = mutableListOf<ActionStep>()

    fun onPartial(partialText: String, speechDurationMs: Long): StreamingIntentGate.Decision {
        val raw = StreamingIntentGate.evaluatePartial(
            partialText = partialText,
            speechDurationMs = speechDurationMs,
            alreadyDispatchedKeys = dispatchedKeys
        )
        return when (raw) {
            is StreamingIntentGate.Decision.Blocked -> {
                lastCandidateKey = null
                consecutiveHits = 0
                raw
            }
            StreamingIntentGate.Decision.WaitMore -> {
                lastCandidateKey = null
                consecutiveHits = 0
                raw
            }
            is StreamingIntentGate.Decision.Dispatch -> {
                if (raw.dedupKey == lastCandidateKey) {
                    consecutiveHits += 1
                } else {
                    lastCandidateKey = raw.dedupKey
                    consecutiveHits = 1
                }
                val hasContinuationClause = when (raw.step.action) {
                    MobileAction.OPEN_APP -> {
                        val app = raw.step.text.orEmpty()
                        val idx = partialText.indexOf(app)
                        idx >= 0 && (partialText.length - (idx + app.length)) >= 2
                    }
                    else -> partialText.trim().length >= 5
                }
                if (consecutiveHits >= 2 || (speechDurationMs >= 350L && hasContinuationClause)) {
                    dispatchedKeys.add(raw.dedupKey)
                    dispatchedSteps.add(raw.step)
                    raw
                } else {
                    StreamingIntentGate.Decision.WaitMore
                }
            }
        }
    }

    fun dispatched(): List<ActionStep> = dispatchedSteps.toList()

    fun formatHint(): String = StreamingIntentGate.formatSpeculativeHint(dispatchedSteps)

    fun reset() {
        lastCandidateKey = null
        consecutiveHits = 0
        dispatchedKeys.clear()
        dispatchedSteps.clear()
    }
}
