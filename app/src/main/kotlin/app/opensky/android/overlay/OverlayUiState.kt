package app.opensky.android.overlay

import app.opensky.android.ResponseCardState
import app.opensky.android.StepPillItem
import app.opensky.android.voice.VoiceFocusTarget
import app.opensky.android.voice.VoiceOverlayState
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionTier
import app.opensky.core.RiskEffect
import app.opensky.core.TakeoverReason

enum class OverlayMode {
    IDLE,
    LISTENING,
    THINKING,
    ACTING,
    CLARIFY,
    APPROVAL,
    HUMAN_YIELDED,
    STALL_PAUSED
}

enum class GlowMood { WORKING, THINKING, WAITING_CONFIRM, SUCCESS, ERROR }

sealed interface SheetContent {
    object None : SheetContent
    data class VoiceInput(
        val stableText: String,
        val tentativeText: String,
        val speculativeLabel: String? = null,
        val transportBadge: String = "",
        val keyboardMode: Boolean = false
    ) : SheetContent

    data class TimelineDrawer(
        val currentStep: Int,
        val totalSteps: Int,
        val tier: PerceptionTier?,
        val steps: List<StepPillItem>,
        val steerDraft: String = ""
    ) : SheetContent

    data class Clarify(
        val question: String,
        val options: List<String>,
        val timeoutMs: Long,
        val voiceDraft: String = "",
        val matchedOptionIndex: Int? = null
    ) : SheetContent

    data class Approval(
        val title: String,
        val detail: String,
        val risk: RiskEffect,
        val requireManualTap: Boolean,
        val timeoutMs: Long = 24_000L
    ) : SheetContent

    data class CompletionToast(
        val card: ResponseCardState,
        val autoDismissMs: Long,
        val expanded: Boolean = false
    ) : SheetContent
}

object CompletionResultPresentationPolicy {
    const val SHORT_AUTO_DISMISS_MS = 5_000L
    const val LONG_AUTO_DISMISS_MS = 8_000L
    const val EXPAND_CHAR_THRESHOLD = 60

    fun shouldShowExpandAffordance(body: String): Boolean {
        val trimmed = body.trim()
        return trimmed.length > EXPAND_CHAR_THRESHOLD || trimmed.contains('\n')
    }

    fun resolveAutoDismissMs(body: String, expanded: Boolean): Long {
        if (expanded) return 0L
        return if (shouldShowExpandAffordance(body)) LONG_AUTO_DISMISS_MS else SHORT_AUTO_DISMISS_MS
    }
}

data class OverlayUiSnapshot(
    val mode: OverlayMode = OverlayMode.IDLE,
    val statusText: String = "",
    val stepIndex: Int = 0,
    val totalSteps: Int = 0,
    val tier: PerceptionTier? = null,
    val glowMood: GlowMood = GlowMood.WORKING,
    val sheet: SheetContent = SheetContent.None,
    val systemIslandPromoted: Boolean = false,
    val preferNativeIsland: Boolean = false,
    val yieldReason: TakeoverReason? = null,
    val isSecurityBarrier: Boolean = false,
    val somControls: List<NormalizedControl> = emptyList(),
    val ownAppForeground: Boolean = false,
    val deltaBannerText: String? = null,
    val deltaBannerEpoch: Long = 0L
) {
    fun toVoiceOverlayState(): VoiceOverlayState = when (mode) {
        OverlayMode.IDLE -> if (sheet is SheetContent.CompletionToast) {
            VoiceOverlayState.COMPLETED_TOAST
        } else {
            VoiceOverlayState.IDLE_ISLAND
        }
        OverlayMode.LISTENING -> VoiceOverlayState.LISTENING_STREAM
        OverlayMode.THINKING, OverlayMode.ACTING -> VoiceOverlayState.EXECUTING_COMPACT
        OverlayMode.CLARIFY -> VoiceOverlayState.NEED_INPUT_CLARIFY
        OverlayMode.APPROVAL -> VoiceOverlayState.HIGH_RISK_APPROVAL
        OverlayMode.HUMAN_YIELDED, OverlayMode.STALL_PAUSED -> VoiceOverlayState.HUMAN_YIELDED
    }

    val voiceFocus: VoiceFocusTarget
        get() = when (mode) {
            OverlayMode.IDLE, OverlayMode.LISTENING -> VoiceFocusTarget.NEW_COMMAND
            OverlayMode.THINKING, OverlayMode.ACTING -> VoiceFocusTarget.TASK_BARGE_IN
            OverlayMode.CLARIFY -> VoiceFocusTarget.CLARIFY_DIRECT_REPLY
            OverlayMode.APPROVAL -> VoiceFocusTarget.APPROVAL_VOICE_GUARD
            OverlayMode.HUMAN_YIELDED, OverlayMode.STALL_PAUSED -> VoiceFocusTarget.RESUME_OR_STEER
        }
}
