package app.opensky.core

/**
 * Stabilizes live incremental ASR partial transcripts before triggering speculative early actions.
 *
 * v3.0 R-03 hardening: enforces `openAppOnly = true` so speculative live dictation ONLY pre-launches
 * OPEN_APP (with an Undo chip), never issuing irreversible SCROLL/BACK/RECALL_SCREEN mid-sentence.
 */
class StreamingPartialStabilizer(
    private val minHoldSpeechMs: Long = 350L,
    private val requireConsecutiveHits: Int = 2,
    private val suppressIncompleteClauses: Boolean = true
) {
    private var lastCandidateKey: String? = null
    private var consecutiveHits: Int = 0
    private val dispatchedKeys = mutableSetOf<String>()
    private val dispatchedSteps = mutableListOf<ActionStep>()

    @JvmOverloads
    fun onPartial(
        partialText: String,
        speechDurationMs: Long,
        silenceDurationMs: Long = 0L
    ): StreamingIntentGate.Decision {
        if (suppressIncompleteClauses && AdaptiveEndpointPolicy.findDanglingTail(partialText) != null) {
            lastCandidateKey = null
            consecutiveHits = 0
            return StreamingIntentGate.Decision.WaitMore
        }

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
                val meetsHold = speechDurationMs >= minHoldSpeechMs &&
                    (hasContinuationClause || silenceDurationMs >= AdaptiveEndpointPolicy.DEFAULT_HOLD_MS)
                if (consecutiveHits >= requireConsecutiveHits || meetsHold) {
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

    companion object {
        /** Safer v4.6.0 preset that avoids speculative launches at ~300ms during unfinished clauses. */
        fun conservative(): StreamingPartialStabilizer = StreamingPartialStabilizer(
            minHoldSpeechMs = AdaptiveEndpointPolicy.DEFAULT_HOLD_MS,
            requireConsecutiveHits = 3,
            suppressIncompleteClauses = true
        )
    }
}
