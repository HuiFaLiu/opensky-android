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
import app.opensky.core.RiskEffect
import app.opensky.core.TaskSessionState
import app.opensky.core.UiDiff
import app.opensky.core.UiSettlePolicy
import kotlinx.coroutines.delay

data class StepExecResult(
    val ok: Boolean,
    val summary: String,
    val abortedByUser: Boolean = false,
    val yieldedToHuman: Boolean = false,
    val yieldReason: String? = null,
    val afterControls: List<NormalizedControl>? = null
)

/**
 * Unified Step Execution Pipeline (v3.0.3):
 *  - RiskClassifier + Approval gating (PAY/DELETE/RUN require manual tap, never voice approve)
 *  - HumanPriorityArbiter action lease acquisition (with proper SYSTEM_ACTION lease & OPEN_APP grace)
 *  - Fixed coordinate normalization: NormalizedControl.centerX/centerY are already 0..1000
 *  - Per-task take_screenshot deduplication to prevent screenshot storms
 *  - Post-action UI diff + consecutive no-op tap detection
 */
class StepExecutionPipeline(
    private val prefs: PrefsStore,
    private val backend: ActionBackend,
    private val callbacks: OverlayCallbacks
) {
    private var lastScreenshotFp: Long = 0L
    private var lastScreenshotPkg: String = ""
    private var lastScreenshotAtMs: Long = 0L

    fun resetTaskState() {
        lastScreenshotFp = 0L
        lastScreenshotPkg = ""
        lastScreenshotAtMs = 0L
    }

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
        sessionState: TaskSessionState,
        isLastInBatch: Boolean = true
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

        // Guard against screenshot storms: dedupe repeated system take_screenshot on the same screen/cooldown
        if (step.action == MobileAction.SYSTEM_ACTION &&
            step.text.orEmpty().trim().lowercase() == "take_screenshot"
        ) {
            val now = System.currentTimeMillis()
            val sameScreen = (beforePkg == lastScreenshotPkg && beforeFp != 0L && beforeFp == lastScreenshotFp)
            val withinCooldown = beforePkg == lastScreenshotPkg && (now - lastScreenshotAtMs) < 3_500L
            if (sameScreen || withinCooldown) {
                val msg = "当前页面已截屏并保存至相册，无需重复截屏，请直接继续下一步（如总结或切换应用）。"
                sessionState.taskMemory.addNote("screenshot=已保存($beforePkg)")
                sessionState.guardHint = msg
                return StepExecResult(true, "已跳过重复截屏（当前页面已保存）")
            }
        }

        val leaseKind = when (step.action) {
            MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL -> ActionLeaseKind.TAP
            MobileAction.LONG_PRESS, MobileAction.SWIPE, MobileAction.SCROLL -> ActionLeaseKind.SWIPE
            MobileAction.TYPE -> ActionLeaseKind.TYPE_TEXT
            MobileAction.OPEN_APP -> ActionLeaseKind.OPEN_APP
            MobileAction.SYSTEM_ACTION -> ActionLeaseKind.SYSTEM_ACTION
            else -> ActionLeaseKind.NODE_CLICK
        }

        val leaseDurationMs = when (leaseKind) {
            ActionLeaseKind.OPEN_APP -> 2_200L
            ActionLeaseKind.SYSTEM_ACTION -> 1_400L
            ActionLeaseKind.SWIPE -> maxOf(650L, (step.durationMs?.toLong() ?: 0L) + 150L)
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
            // Keep OPEN_APP launch grace intact so cold app starts (e.g. Mi Notes / Edge) don't trip takeover
            if (leaseKind != ActionLeaseKind.OPEN_APP) {
                arbiter.shortenTouchLeaseAfterGestureComplete(lease.leaseId)
            }
        }

        if (!ok) {
            return StepExecResult(false, "执行失败：${StepDescriber.describe(step)}")
        }

        if (step.action == MobileAction.SYSTEM_ACTION &&
            step.text.orEmpty().trim().lowercase() == "take_screenshot"
        ) {
            lastScreenshotPkg = beforePkg
            lastScreenshotFp = beforeFp
            lastScreenshotAtMs = System.currentTimeMillis()
            sessionState.taskMemory.addNote("screenshot=已保存至相册($beforePkg)")
            return StepExecResult(true, "已截屏并保存至相册（无需重复截屏）")
        }

        val settle = UiSettlePolicy.forAction(
            action = step.action,
            isDeepLinkOrNav = step.action == MobileAction.OPEN_APP || step.action == MobileAction.SYSTEM_ACTION,
            isLastInBatch = isLastInBatch
        )
        val isTapLike = step.action in setOf(MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL)
        if (isTapLike) {
            if (settle.maxSettleMs > 0L) {
                svc.waitForUiQuiet(
                    quietMs = settle.noChangeTimeoutMs.coerceIn(100L, 260L),
                    maxWaitMs = settle.maxSettleMs
                )
            }
            val afterPkg = svc.currentPackageName()
            val afterControls = svc.captureControls(maxNodesOverride = 120).take(32)
            val afterFp = svc.fastUiFingerprint()
            if (afterPkg == beforePkg && afterFp == beforeFp && controls.isNotEmpty()) {
                sessionState.consecutiveNoOpTaps++
                // Only yield after 5 consecutive identical no-op taps; 1-4 lets VLM escalate to RECOVERY screenshot
                if (sessionState.consecutiveNoOpTaps >= 5) {
                    arbiter.pauseForNoOpStall("consecutive_no_op_taps=${sessionState.consecutiveNoOpTaps}")
                    return StepExecResult(false, "页面多次点击无响应，已暂停交由人工", yieldedToHuman = true, yieldReason = "页面无响应")
                }
            } else {
                sessionState.consecutiveNoOpTaps = 0
                if (afterPkg.isNotBlank()) {
                    arbiter.updateObservationContext(pkg = afterPkg, treeHash = afterFp.toString())
                }
            }
            sessionState.lastSettledPkg = afterPkg
            sessionState.lastSettledFp = afterFp
            sessionState.lastSettledAtMs = System.currentTimeMillis()
            sessionState.lastSettledControls = afterControls
            val diff = UiDiff.summarize(beforePkg, controls, afterPkg, afterControls)
            return StepExecResult(true, "${StepDescriber.describe(step)} · $diff", afterControls = afterControls)
        }

        val afterPkg = svc.currentPackageName()
        if (afterPkg.isNotBlank() && afterPkg != svc.packageName) {
            arbiter.updateObservationContext(pkg = afterPkg)
        }
        return StepExecResult(true, StepDescriber.describe(step))
    }

    private suspend fun dispatchToBackend(
        step: ActionStep,
        svc: OpenskyAccessibilityService,
        controls: List<NormalizedControl>
    ): Boolean {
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
                // NormalizedControl.centerX / centerY are ALREADY normalized 0..1000!
                val nx = ctrl.centerX.coerceIn(0, 1000)
                val ny = ctrl.centerY.coerceIn(0, 1000)
                callbacks.showPointerRing(nx, ny)
                svc.clickNodeDirect(ctrl.id) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.CLICK_CONTROL -> {
                val target = step.text?.trim().orEmpty()
                if (target.isEmpty()) return false
                val ctrl = app.opensky.core.ControlNormalizer.findUniqueByName(controls, target)
                    ?: app.opensky.core.ControlNormalizer.findUniqueByName(
                        svc.captureControls(namedSearch = true, updateTierSignals = false),
                        target
                    )
                    ?: return false
                val nx = ctrl.centerX.coerceIn(0, 1000)
                val ny = ctrl.centerY.coerceIn(0, 1000)
                callbacks.showPointerRing(nx, ny)
                svc.clickNodeDirect(ctrl.id) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.POINT_CONTROL -> {
                val target = step.text?.trim().orEmpty()
                if (target.isEmpty()) return false
                val ctrl = app.opensky.core.ControlNormalizer.findUniqueByName(controls, target) ?: return false
                val nx = ctrl.centerX.coerceIn(0, 1000)
                val ny = ctrl.centerY.coerceIn(0, 1000)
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
            MobileAction.SYSTEM_ACTION -> {
                val cmd = step.text.orEmpty()
                if (cmd.trim().lowercase() == "take_screenshot") {
                    callbacks.withOverlayHiddenForCapture { backend.runSystemAction(cmd, step.number) }
                } else {
                    backend.runSystemAction(cmd, step.number)
                }
            }
            MobileAction.SHOW_NUMBERS -> { callbacks.showNumberBadges(controls); true }
            MobileAction.HIDE_NUMBERS -> { callbacks.hideNumberBadges(); true }
            MobileAction.LABEL -> { callbacks.showVisualLabel(step.text.orEmpty(), step.x ?: 500, step.y ?: 500); true }
            MobileAction.WAIT -> { delay((step.durationMs ?: 700).toLong().coerceIn(100L, 4_000L)); true }
            MobileAction.ZOOM, MobileAction.ASK_USER, MobileAction.RECALL_SCREEN, MobileAction.DONE -> true
        }
    }
}
