package app.opensky.core

/**
 * Stabilizes live incremental ASR partial transcripts before triggering speculative early actions.
 *
 * v3.0 R-03 hardening: enforces `openAppOnly = true` so speculative live dictation ONLY pre-launches
 * OPEN_APP (with an Undo chip), never issuing irreversible SCROLL/BACK/RECALL_SCREEN mid-sentence.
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
            alreadyDispatchedKeys = dispatchedKeys,
            openAppOnly = true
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
