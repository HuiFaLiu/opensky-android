package app.opensky.core

/**
 * Pure-JVM StreamGuard (v3.0 M2) for true streaming-pipelined step execution.
 *
 * Guarantees:
 *  1. Strict `(attempt, offset)` ordering with an out-of-order buffer.
 *  2. Divergence detection across retries: if a retry attempt produces a different step at an
 *     already-dispatched offset, immediately aborts the stream and never replays executed steps.
 *  3. Truncation safety: if `finish_reason == "length"`, NEVER flushes partial/unverified tail steps.
 */
class StreamGuard(
    val attemptId: Long = 1L,
    private val previouslyDispatchedSteps: List<ActionStep> = emptyList(),
    private val onOrderedStep: (offset: Int, step: ActionStep) -> Unit = { _, _ -> },
    private val onDivergenceAbort: (reason: String) -> Unit = {}
) {
    private var nextExpectedOffset: Int = 0
    private val outOfOrderBuffer = sortedMapOf<Int, ActionStep>()
    private val committedSteps = mutableListOf<ActionStep>()

    var diverged: Boolean = false
        private set
    var divergenceReason: String = ""
        private set
    var truncatedByLength: Boolean = false
        private set

    fun onChunk(offset: Int, step: ActionStep, attempt: Long = attemptId): Boolean {
        if (diverged || truncatedByLength) return false
        if (attempt != attemptId || offset < 0) return false
        if (offset < nextExpectedOffset) return false

        outOfOrderBuffer[offset] = step
        drainOrdered()
        return !diverged
    }

    fun onFinishReason(reason: String?) {
        if (reason.equals("length", ignoreCase = true) || reason.equals("MAX_TOKENS", ignoreCase = true)) {
            truncatedByLength = true
            outOfOrderBuffer.clear()
        }
    }

    fun abortOnDivergence(reason: String) {
        if (diverged) return
        diverged = true
        divergenceReason = reason
        outOfOrderBuffer.clear()
        onDivergenceAbort(reason)
    }

    /** Returns only verified, in-order committed steps (drops any out-of-order tail on truncation or divergence). */
    fun finish(): List<ActionStep> {
        if (diverged || truncatedByLength) {
            outOfOrderBuffer.clear()
        }
        return committedSteps.toList()
    }

    private fun drainOrdered() {
        while (!diverged && outOfOrderBuffer.containsKey(nextExpectedOffset)) {
            val offset = nextExpectedOffset
            val step = outOfOrderBuffer.remove(offset) ?: break
            if (offset < previouslyDispatchedSteps.size) {
                val prior = previouslyDispatchedSteps[offset]
                if (!stepsEquivalent(prior, step)) {
                    abortOnDivergence("retry_prefix_divergence@offset=$offset expected=${prior.action} got=${step.action}")
                    return
                }
                // Already executed in prior attempt: record without re-dispatching!
                committedSteps.add(step)
                nextExpectedOffset += 1
                continue
            }
            committedSteps.add(step)
            nextExpectedOffset += 1
            onOrderedStep(offset, step)
        }
    }

    private fun stepsEquivalent(a: ActionStep, b: ActionStep): Boolean =
        a.action == b.action &&
            a.number == b.number &&
            a.text == b.text &&
            a.x == b.x &&
            a.y == b.y
}

/**
 * Gates speculative mid-stream execution so only safe, reversible step-1 actions can pipeline
 * while the VLM finishes streaming subsequent steps.
 */
object PipelineEligibilityGate {
    const val MAX_SPECULATIVE_CHAIN_STEPS = 3

    fun canSpeculativelyExecute(
        stepIndex: Int,
        step: ActionStep,
        isTargetVerified: Boolean
    ): Boolean {
        if (stepIndex != 0) return false
        if (step.effect != RiskEffect.NONE) return false
        return when (step.action) {
            MobileAction.OPEN_APP -> !step.text.isNullOrBlank()
            MobileAction.CLICK_NUMBER, MobileAction.TAP -> isTargetVerified
            MobileAction.CLICK_CONTROL -> !step.text.isNullOrBlank()
            MobileAction.SWIPE -> true
            MobileAction.SCROLL -> true
            MobileAction.PINCH -> true
            MobileAction.TYPE -> step.submit == false && !step.text.isNullOrBlank()
            else -> false
        }
    }

    /**
     * v6.4.0 multi-step same-screen speculative safety gate.
     * Allows deterministic, reversible continuations up to [MAX_SPECULATIVE_CHAIN_STEPS] steps
     * when package and frame stability hold.
     */
    fun canSpeculativelyExecuteSequenceStep(
        stepIndex: Int,
        step: ActionStep,
        previousStep: ActionStep?,
        isTargetVerified: Boolean,
        packageChanged: Boolean = false,
        staleFrameDetected: Boolean = false
    ): Boolean {
        if (stepIndex < 0 || stepIndex >= MAX_SPECULATIVE_CHAIN_STEPS) return false
        if (step.effect != RiskEffect.NONE) return false
        if (packageChanged || staleFrameDetected) return false
        if (stepIndex == 0) {
            return canSpeculativelyExecute(0, step, isTargetVerified)
        }
        val prev = previousStep ?: return false
        if (prev.effect != RiskEffect.NONE) return false
        when (prev.action) {
            MobileAction.OPEN_APP,
            MobileAction.DONE,
            MobileAction.ASK_USER,
            MobileAction.SYSTEM_ACTION,
            MobileAction.WAIT -> return false
            else -> Unit
        }
        return when (step.action) {
            MobileAction.TYPE -> step.submit == false && !step.text.isNullOrBlank()
            MobileAction.CLICK_CONTROL -> !step.text.isNullOrBlank()
            MobileAction.SWIPE, MobileAction.SCROLL -> true
            else -> false
        }
    }

    fun shouldInvalidateRemainingScreenCoords(executed: ActionStep, windowChanged: Boolean): Boolean =
        executed.action == MobileAction.OPEN_APP || windowChanged
}
