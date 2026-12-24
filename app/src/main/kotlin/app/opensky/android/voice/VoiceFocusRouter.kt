package app.opensky.android.voice

import app.opensky.core.BargeInController
import app.opensky.core.IntentGateClass
import app.opensky.core.IntentGateContext
import app.opensky.core.IntentGatePolicy
import app.opensky.core.RiskEffect
import app.opensky.core.SessionMode
import app.opensky.core.StreamingIntentGate

/**
 * 7-state Overlay Mode shared between UI & VoiceFocusRouter (B-06 fix).
 */
enum class VoiceOverlayState {
    IDLE_ISLAND,
    LISTENING_STREAM,
    EXECUTING_COMPACT,
    HUMAN_YIELDED,
    NEED_INPUT_CLARIFY,
    HIGH_RISK_APPROVAL,
    COMPLETED_TOAST
}

enum class VoiceFocusTarget {
    NEW_COMMAND,
    TASK_BARGE_IN,
    RESUME_OR_STEER,
    CLARIFY_DIRECT_REPLY,
    APPROVAL_VOICE_GUARD
}

sealed interface RoutedVoiceOutcome {
    data class NewCommand(val text: String) : RoutedVoiceOutcome
    data class SpeculativeEarlyAction(val decision: StreamingIntentGate.Decision.Dispatch) : RoutedVoiceOutcome
    data class BargeIn(val decision: BargeInController.Decision) : RoutedVoiceOutcome
    data class ClarifyReply(val text: String, val matchedOptionIndex: Int?, val isFinal: Boolean) : RoutedVoiceOutcome
    data class ApprovalCancel(val utterance: String) : RoutedVoiceOutcome
    data class ApprovalConfirmLowRisk(val utterance: String) : RoutedVoiceOutcome
    data class ApprovalBlockedHighRisk(val reason: String) : RoutedVoiceOutcome
    object ResumeTask : RoutedVoiceOutcome
    object CancelTask : RoutedVoiceOutcome
    data class SilentDrop(val reason: String) : RoutedVoiceOutcome
    object Ignored : RoutedVoiceOutcome
}

/**
 * Single source of truth routing voice utterances by current Overlay state (B-06 fix).
 *
 * Guarantees:
 *  - In NEED_INPUT_CLARIFY: speech routes strictly to ClarifySheet (never swallowed by barge-in).
 *  - In HIGH_RISK_APPROVAL: voice cancel is ALWAYS allowed; voice approve is STRICTLY BLOCKED
 *    for high-risk PAY / DELETE / RUN actions or whenever [requireManualTap] == true.
 *  - In LISTENING_STREAM: speculative partial evaluation enforces `openAppOnly = true` + negation blocking.
 */
object VoiceFocusRouter {

    private val cancelCues = setOf(
        "取消", "别买", "别发", "别点", "别动", "换一个", "不要", "不要了", "算了", "停", "停下", "停止",
        "cancel", "stop", "no", "abort", "reject"
    )

    private val approveCues = setOf(
        "允许", "确认", "确定", "好的", "可以", "发吧", "继续", "同意", "是", "是的",
        "allow", "confirm", "yes", "ok", "okay", "approve", "proceed"
    )

    private val resumeCues = setOf(
        "继续", "好了", "接着做", "继续吧", "搞定了", "resume", "continue", "done"
    )

    private val urgentPartialCues = listOf(
        "停", "别点", "别买", "别发", "别动", "取消", "算了", "不要", "不对", "不是", "换成", "改成", "换一个",
        "stop", "cancel", "abort", "wait"
    )

    fun targetFor(state: VoiceOverlayState): VoiceFocusTarget = when (state) {
        VoiceOverlayState.IDLE_ISLAND,
        VoiceOverlayState.LISTENING_STREAM,
        VoiceOverlayState.COMPLETED_TOAST -> VoiceFocusTarget.NEW_COMMAND
        VoiceOverlayState.EXECUTING_COMPACT -> VoiceFocusTarget.TASK_BARGE_IN
        VoiceOverlayState.HUMAN_YIELDED -> VoiceFocusTarget.RESUME_OR_STEER
        VoiceOverlayState.NEED_INPUT_CLARIFY -> VoiceFocusTarget.CLARIFY_DIRECT_REPLY
        VoiceOverlayState.HIGH_RISK_APPROVAL -> VoiceFocusTarget.APPROVAL_VOICE_GUARD
    }

    fun route(
        state: VoiceOverlayState,
        utterance: String,
        isFinal: Boolean,
        activeGoal: String = "",
        snrDb: Float = 15f,
        wakePrefix: String = "Sora",
        clarifyOptions: List<String> = emptyList(),
        approvalRisk: RiskEffect = RiskEffect.NONE,
        requireManualTap: Boolean = false,
        speechDurationMs: Long = 0L,
        dispatchedEarlyKeys: Set<String> = emptySet(),
        musicActive: Boolean = false,
        isAgentRunning: Boolean = false,
        foregroundPackage: String? = null
    ): RoutedVoiceOutcome {
        val cleaned = utterance.trim().trim('，', '。', '！', '？', ',', '.', '!', '?').trim()
        if (cleaned.isEmpty()) return RoutedVoiceOutcome.Ignored
        val lower = cleaned.lowercase()

        return when (targetFor(state)) {
            VoiceFocusTarget.NEW_COMMAND -> {
                if (!isFinal) {
                    val gate = StreamingIntentGate.evaluatePartial(
                        partialText = cleaned,
                        speechDurationMs = speechDurationMs,
                        alreadyDispatchedKeys = dispatchedEarlyKeys,
                        openAppOnly = true
                    )
                    if (gate is StreamingIntentGate.Decision.Dispatch) {
                        RoutedVoiceOutcome.SpeculativeEarlyAction(gate)
                    } else {
                        RoutedVoiceOutcome.Ignored
                    }
                } else {
                    val gate = IntentGatePolicy.evaluate(
                        rawText = cleaned,
                        ctx = IntentGateContext(
                            mode = SessionMode.ARMED,
                            foregroundPackage = foregroundPackage,
                            isAgentRunning = isAgentRunning,
                            musicPlaybackActive = musicActive,
                            snrDb = snrDb,
                            isFinal = true,
                            speechDurationMs = speechDurationMs
                        )
                    )
                    when (gate.intent) {
                        IntentGateClass.AMBIENT_IGNORE,
                        IntentGateClass.WAIT_MORE -> RoutedVoiceOutcome.SilentDrop(gate.reason)
                        else -> RoutedVoiceOutcome.NewCommand(cleaned)
                    }
                }
            }

            VoiceFocusTarget.TASK_BARGE_IN -> {
                if (!isFinal && urgentPartialCues.none { lower.contains(it) }) {
                    return RoutedVoiceOutcome.Ignored
                }
                val dec = BargeInController.classifyInterrupt(
                    utterance = cleaned,
                    activeGoal = activeGoal,
                    snrDb = snrDb,
                    wakePrefix = wakePrefix,
                    minControlSnrDb = if (musicActive) 14f else 10f
                )
                if (dec.action == BargeInController.Action.IGNORE) {
                    RoutedVoiceOutcome.Ignored
                } else {
                    RoutedVoiceOutcome.BargeIn(dec)
                }
            }

            VoiceFocusTarget.CLARIFY_DIRECT_REPLY -> {
                val matchedIdx = matchClarifyOption(cleaned, clarifyOptions)
                RoutedVoiceOutcome.ClarifyReply(
                    text = cleaned,
                    matchedOptionIndex = matchedIdx,
                    isFinal = isFinal
                )
            }

            VoiceFocusTarget.APPROVAL_VOICE_GUARD -> {
                if (cancelCues.any { lower == it || lower.startsWith(it) }) {
                    return RoutedVoiceOutcome.ApprovalCancel(cleaned)
                }
                if (approveCues.any { lower == it || lower.startsWith(it) }) {
                    val highRisk = requireManualTap ||
                        approvalRisk == RiskEffect.PAY ||
                        approvalRisk == RiskEffect.DELETE ||
                        approvalRisk == RiskEffect.RUN
                    return if (highRisk) {
                        RoutedVoiceOutcome.ApprovalBlockedHighRisk("manual_tap_required:${approvalRisk.name}")
                    } else {
                        RoutedVoiceOutcome.ApprovalConfirmLowRisk(cleaned)
                    }
                }
                RoutedVoiceOutcome.Ignored
            }

            VoiceFocusTarget.RESUME_OR_STEER -> {
                if (!isFinal) return RoutedVoiceOutcome.Ignored
                if (cancelCues.any { lower == it }) return RoutedVoiceOutcome.CancelTask
                if (resumeCues.any { lower == it || lower.startsWith(it) }) return RoutedVoiceOutcome.ResumeTask
                val dec = BargeInController.classifyInterrupt(
                    utterance = cleaned,
                    activeGoal = activeGoal,
                    snrDb = snrDb,
                    wakePrefix = wakePrefix,
                    minControlSnrDb = if (musicActive) 14f else 10f
                )
                if (dec.action == BargeInController.Action.STEER_IN_PLACE) {
                    RoutedVoiceOutcome.BargeIn(dec)
                } else {
                    RoutedVoiceOutcome.Ignored
                }
            }
        }
    }

    private fun matchClarifyOption(utterance: String, options: List<String>): Int? {
        if (options.isEmpty()) return null
        val lower = utterance.lowercase()
        options.forEachIndexed { idx, opt ->
            val optLower = opt.trim().lowercase()
            if (optLower.isNotEmpty() && (lower == optLower || lower.contains(optLower) || optLower.contains(lower))) {
                return idx
            }
        }
        // Ordinal cues ("第一个", "第二个", "选1")
        val ordinals = listOf("第一" to 0, "第二" to 1, "第三" to 2, "第四" to 3, "选1" to 0, "选2" to 1, "选3" to 2)
        for ((cue, idx) in ordinals) {
            if (lower.contains(cue) && idx < options.size) return idx
        }
        return null
    }
}
