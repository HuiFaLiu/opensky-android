package app.opensky.android.agent

import app.opensky.android.OpenskyAccessibilityService
import app.opensky.android.OverlayCallbacks
import app.opensky.android.PrefsStore
import app.opensky.android.backend.ActionBackend
import app.opensky.core.ActionLeaseKind
import app.opensky.core.ActionStep
import app.opensky.core.ArbiterState
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import app.opensky.core.PipelineEligibilityGate
import app.opensky.core.RiskClassifier
import app.opensky.core.RiskDegradationPolicy
import app.opensky.core.RiskEffect
import app.opensky.core.TaskSessionState
import app.opensky.core.UiDiff
import kotlinx.coroutines.delay

data class StepExecResult(
    val ok: Boolean,
    val summary: String,
    val abortedByUser: Boolean = false,
    val yieldedToHuman: Boolean = false,
    val yieldReason: String? = null
)

/**
 * Unified Step Execution Pipeline (v3.0 M3):
 *  - RiskClassifier + Approval gating (PAY/DELETE/RUN require manual tap, never voice approve)
 *  - HumanPriorityArbiter action lease acquisition + 250ms post-release grace
 *  - ActionBackend dispatch (NativeA11yBackend or optional ShizukuActionBackend)
 *  - Post-action UI diff + consecutive no-op tap detection -> RiskDegradationPolicy -> HUMAN_YIELDED
 *  - StreamGuard / PipelineEligibilityGate validation for mid-SSE speculative step execution
 */
class StepExecutionPipeline(
    private val prefs: PrefsStore,
    private val backend: ActionBackend,
    private val callbacks: OverlayCallbacks
) {
    fun canPipelineDuringStream(step: ActionStep, controls: List<NormalizedControl>, executedCount: Int): Boolean {
        if (executedCount > 0) return false
        val targetLabel = step.number?.let { num -> controls.getOrNull(num - 1)?.name } ?: step.text
        val risk = RiskClassifier.assess(step, targetLabel, prefs.approvalMode)
        if (risk.requiresApproval) return false
        val verified = step.number?.let { it in 1..controls.size } ?: (step.x != null && step.y != null)
        return PipelineEligibilityGate.canSpeculativelyExecute(executedCount, step, verified)
    }

    suspend fun executeStep(
        step: ActionStep,
        svc: OpenskyAccessibilityService,
        controls: List<NormalizedControl>,
        sessionState: TaskSessionState
    ): StepExecResult {
        val arbiter = svc.humanPriorityArbiter
        if (arbiter.state != ArbiterState.AGENT_ACTIVE) {
            return StepExecResult(false, "已让权给人工操作", yieldedToHuman = true, yieldReason = "人工介入中")
        }

        val targetLabel = step.number?.let { num -> controls.getOrNull(num - 1)?.name } ?: step.text
        val assessment = RiskClassifier.assess(step, targetLabel, prefs.approvalMode)
        if (assessment.requiresApproval) {
            val isHighRisk = assessment.effect in setOf(RiskEffect.PAY, RiskEffect.DELETE, RiskEffect.RUN)
            val approved = callbacks.requestApproval(
                title = StepDescriber.describe(step),
                detail = assessment.reason,
                risk = assessment.effect,
                requireManualTap = isHighRisk
            )
            if (!approved) {
                return StepExecResult(false, "用户拒绝执行：${StepDescriber.describe(step)}", abortedByUser = true)
            }
        }

        val beforePkg = svc.currentPackageName()
        val beforeFp = svc.fastUiFingerprint()
        val leaseKind = when (step.action) {
            MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL -> ActionLeaseKind.TAP
            MobileAction.LONG_PRESS, MobileAction.SWIPE, MobileAction.SCROLL -> ActionLeaseKind.SWIPE
            MobileAction.TYPE -> ActionLeaseKind.TYPE_TEXT
            MobileAction.OPEN_APP -> ActionLeaseKind.OPEN_APP
            else -> ActionLeaseKind.NODE_CLICK
        }

        val leaseDurationMs = when (leaseKind) {
            ActionLeaseKind.OPEN_APP -> 1_800L
            ActionLeaseKind.SYSTEM_ACTION -> 900L
            else -> 650L
        }
        val lease = arbiter.acquireActionLease(
            kind = leaseKind,
            durationMs = leaseDurationMs,
            targetPkg = null
        )

        val ok = try {
            dispatchToBackend(step, svc, controls)
        } finally {
            arbiter.shortenTouchLeaseAfterGestureComplete(lease.leaseId)
        }

        if (!ok) {
            return StepExecResult(false, "执行失败：${StepDescriber.describe(step)}")
        }

        val isTapLike = step.action in setOf(MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL)
        if (isTapLike) {
            svc.waitForUiQuiet(quietMs = 180L, maxWaitMs = 700L)
            val afterPkg = svc.currentPackageName()
            val afterControls = svc.captureControls(maxNodesOverride = 120).take(32)
            val afterFp = svc.fastUiFingerprint()
            if (afterPkg == beforePkg && afterFp == beforeFp && controls.isNotEmpty()) {
                sessionState.consecutiveNoOpTaps++
                val deg = RiskDegradationPolicy.evaluate(
                    consecutiveNoOpTaps = sessionState.consecutiveNoOpTaps
                )
                if (deg is RiskDegradationPolicy.DegradationDecision.YieldToHuman) {
                    arbiter.onSecurityBarrierDetected(deg.userMessageZh)
                    return StepExecResult(false, deg.userMessageZh, yieldedToHuman = true, yieldReason = deg.userMessageZh)
                }
            } else {
                sessionState.consecutiveNoOpTaps = 0
                if (afterPkg.isNotBlank()) {
                    arbiter.updateObservationContext(pkg = afterPkg, treeHash = afterFp.toString())
                }
            }
            val diff = UiDiff.summarize(beforePkg, controls, afterPkg, afterControls)
            return StepExecResult(true, "${StepDescriber.describe(step)} · $diff")
        }

        return StepExecResult(true, StepDescriber.describe(step))
    }

    private suspend fun dispatchToBackend(
        step: ActionStep,
        svc: OpenskyAccessibilityService,
        controls: List<NormalizedControl>
    ): Boolean {
        val (sw, sh) = svc.screenSize()
        fun pxToNormX(px: Int): Int = if (sw > 0) ((px * 1000) / sw).coerceIn(0, 1000) else 500
        fun pxToNormY(py: Int): Int = if (sh > 0) ((py * 1000) / sh).coerceIn(0, 1000) else 500

        return when (step.action) {
            MobileAction.TAP -> {
                val nx = step.x ?: return false
                val ny = step.y ?: return false
                callbacks.showPointerRing(nx, ny)
                callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.LONG_PRESS -> {
                val nx = step.x ?: return false
                val ny = step.y ?: return false
                callbacks.showPointerRing(nx, ny)
                callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, (step.durationMs ?: 650).toLong()) }
            }
            MobileAction.CLICK_NUMBER -> {
                val idx = step.number ?: return false
                val ctrl = controls.getOrNull(idx - 1) ?: return false
                val nx = pxToNormX(ctrl.centerX)
                val ny = pxToNormY(ctrl.centerY)
                callbacks.showPointerRing(nx, ny)
                svc.clickNodeDirect(ctrl.id) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.CLICK_CONTROL -> {
                val target = step.text?.trim().orEmpty()
                val ctrl = controls.firstOrNull { it.name.contains(target, ignoreCase = true) } ?: return false
                val nx = pxToNormX(ctrl.centerX)
                val ny = pxToNormY(ctrl.centerY)
                callbacks.showPointerRing(nx, ny)
                svc.clickNodeDirect(ctrl.id) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.POINT_CONTROL -> {
                val target = step.text?.trim().orEmpty()
                val ctrl = controls.firstOrNull { it.name.contains(target, ignoreCase = true) } ?: return false
                val nx = pxToNormX(ctrl.centerX)
                val ny = pxToNormY(ctrl.centerY)
                callbacks.showPointerRing(nx, ny)
                callbacks.showVisualLabel(ctrl.name, nx, ny)
                true
            }
            MobileAction.SWIPE -> {
                val x1 = step.x ?: return false
                val y1 = step.y ?: return false
                val x2 = step.x2 ?: return false
                val y2 = step.y2 ?: return false
                backend.swipeNormalized(x1, y1, x2, y2, (step.durationMs ?: 260).toLong())
            }
            MobileAction.SCROLL -> backend.scrollByDy(step.dy ?: 420)
            MobileAction.TYPE -> backend.typeText(step.text.orEmpty(), step.submit)
            MobileAction.OPEN_APP -> backend.openApp(step.text.orEmpty())
            MobileAction.SYSTEM_ACTION -> backend.runSystemAction(step.text.orEmpty(), step.number)
            MobileAction.SHOW_NUMBERS -> { callbacks.showNumberBadges(controls); true }
            MobileAction.HIDE_NUMBERS -> { callbacks.hideNumberBadges(); true }
            MobileAction.LABEL -> { callbacks.showVisualLabel(step.text.orEmpty(), step.x ?: 500, step.y ?: 500); true }
            MobileAction.WAIT -> { delay((step.durationMs ?: 700).toLong().coerceIn(100L, 4_000L)); true }
            MobileAction.ZOOM, MobileAction.ASK_USER, MobileAction.RECALL_SCREEN, MobileAction.DONE -> true
        }
    }
}
