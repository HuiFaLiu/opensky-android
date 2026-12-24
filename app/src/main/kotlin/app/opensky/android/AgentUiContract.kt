package app.opensky.android

import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionTier
import app.opensky.core.RiskEffect

enum class StepBadgeState { RUNNING, DONE, BLOCKED, ERROR }

data class StepPillItem(
    val label: String,
    val state: StepBadgeState
)

data class ResponseCardState(
    val title: String,
    val body: String,
    val routeBadge: String,
    val traces: List<StepPillItem> = emptyList(),
    val latencyMs: Long? = null,
    val isError: Boolean = false,
    val isProgress: Boolean = false,
    val isCompletion: Boolean = false
)

interface OverlayCallbacks {
    fun updateStatus(message: String, isWorking: Boolean = false)
    fun showResponseCard(card: ResponseCardState)
    fun clearResponseCard()
    fun showNumberBadges(controls: List<NormalizedControl>)
    fun hideNumberBadges()
    fun showVisualLabel(text: String, nx: Int, ny: Int)
    fun showPointerRing(nx: Int, ny: Int) {}
    fun showActionFeedback(nx: Int, ny: Int, label: String? = null, batchIndex: Int? = null) = showPointerRing(nx, ny)
    fun showSwipeFeedback(x1: Int, y1: Int, x2: Int, y2: Int) {}
    fun updateLiveVisual(active: Boolean) {}
    fun setExecutionCompactMode(active: Boolean, statusText: String = "") {}
    fun onStepProgress(currentStep: Int, totalSteps: Int, stepText: String, tier: PerceptionTier? = null) {}
    suspend fun <T> withBarHiddenIfOverlapping(nx: Int, ny: Int, block: suspend () -> T): T
    suspend fun <T> withOverlayHiddenForCapture(block: suspend () -> T): T = block()
    suspend fun requestApproval(
        title: String,
        detail: String,
        risk: RiskEffect,
        requireManualTap: Boolean = false
    ): Boolean
    suspend fun askUserClarification(
        question: String,
        options: List<String> = emptyList(),
        timeoutMs: Long = 60_000L
    ): String? = null
}
