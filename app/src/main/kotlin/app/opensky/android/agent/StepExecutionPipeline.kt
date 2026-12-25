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
import app.opensky.core.UiSettlePolicy
import kotlinx.coroutines.delay

data class StepExecResult(
    val ok: Boolean,
    val summary: String,
    val abortedByUser: Boolean = false,
    val yieldedToHuman: Boolean = false,
    val yieldReason: String? = null,
    val stalled: Boolean = false,
    val afterControls: List<NormalizedControl>? = null,
    val afterFrameHash: Long = 0L,
    val execMs: Long = 0L,
    val settleMs: Long = 0L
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
    private var lastScreenshotFrameHash: Long = 0L
    private var lastScreenshotPkg: String = ""
    private var lastScreenshotAtMs: Long = 0L
    private var lastTapDispatchAtMs: Long = 0L

    data class AdaptiveSettleBudget(
        val initialDelayMs: Long,
        val quietWindowMs: Long,
        val maxCapMs: Long,
        val requireTargetPackageAndNonBlank: Boolean = false
    )

    companion object {
        const val CLICK_QUIET_WINDOW_MS = 60L
        const val CLICK_MAX_SETTLE_MS = 450L
        const val SWIPE_INITIAL_DELAY_MS = 120L
        const val SWIPE_QUIET_WINDOW_MS = 60L
        const val SWIPE_MAX_SETTLE_MS = 550L
        const val OPEN_APP_MAX_SETTLE_MS = 1800L
        const val DENSE_KEYPAD_MIN_INTERVAL_MS = 180L
        const val DENSE_KEYPAD_MAX_INTERVAL_MS = 260L

        internal const val MIN_WAIT_MS = 150L
        internal const val MAX_WAIT_MS = 500L
        internal const val DEFAULT_WAIT_MS = 280L
        internal const val DEFAULT_PINCH_DURATION_MS = 280L
        internal const val MIN_PINCH_DURATION_MS = 180L
        internal const val MAX_PINCH_DURATION_MS = 650L
        internal const val PINCH_SETTLE_MAX_WAIT_MS = 240L
        internal const val BACK_SETTLE_MAX_WAIT_MS = 220L
        internal const val SWIPE_INITIAL_GRACE_MS = SWIPE_INITIAL_DELAY_MS
        internal const val SWIPE_SETTLE_QUIET_MS = SWIPE_QUIET_WINDOW_MS
        internal const val SWIPE_SETTLE_MAX_WAIT_MS = SWIPE_MAX_SETTLE_MS
        internal const val BATCH_INTER_TAP_MIN_INTERVAL_MS = 200L
        internal const val SETTINGS_TOP_SLIDER_ZONE_Y = 180
        internal const val SAFE_SWIPE_TOP_Y = 260
        internal const val SAFE_SWIPE_BOTTOM_Y = 820
        internal const val SEEKBAR_AVOID_PADDING = 24
        internal const val SEEKBAR_CLEARANCE_Y = 36

        fun computeAdaptiveSettleBudget(actionType: MobileAction): AdaptiveSettleBudget = when (actionType) {
            MobileAction.CLICK_NUMBER,
            MobileAction.CLICK_CONTROL,
            MobileAction.TAP -> AdaptiveSettleBudget(
                initialDelayMs = 0L,
                quietWindowMs = CLICK_QUIET_WINDOW_MS,
                maxCapMs = CLICK_MAX_SETTLE_MS,
                requireTargetPackageAndNonBlank = false
            )
            MobileAction.SWIPE,
            MobileAction.SCROLL -> AdaptiveSettleBudget(
                initialDelayMs = SWIPE_INITIAL_DELAY_MS,
                quietWindowMs = SWIPE_QUIET_WINDOW_MS,
                maxCapMs = SWIPE_MAX_SETTLE_MS,
                requireTargetPackageAndNonBlank = false
            )
            MobileAction.OPEN_APP -> AdaptiveSettleBudget(
                initialDelayMs = 0L,
                quietWindowMs = CLICK_QUIET_WINDOW_MS,
                maxCapMs = OPEN_APP_MAX_SETTLE_MS,
                requireTargetPackageAndNonBlank = true
            )
            else -> AdaptiveSettleBudget(
                initialDelayMs = 0L,
                quietWindowMs = CLICK_QUIET_WINDOW_MS,
                maxCapMs = CLICK_MAX_SETTLE_MS,
                requireTargetPackageAndNonBlank = false
            )
        }

        fun clampDenseKeypadIntervalMs(requestedMs: Long): Long =
            requestedMs.coerceIn(DENSE_KEYPAD_MIN_INTERVAL_MS, DENSE_KEYPAD_MAX_INTERVAL_MS)

        internal fun clampWaitDurationMs(durationMs: Int?): Long =
            (durationMs?.toLong() ?: DEFAULT_WAIT_MS).coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
    }

    fun resetTaskState() {
        lastScreenshotFp = 0L
        lastScreenshotFrameHash = 0L
        lastScreenshotPkg = ""
        lastScreenshotAtMs = 0L
        lastTapDispatchAtMs = 0L
    }

    fun canPipelineDuringStream(step: ActionStep, controls: List<NormalizedControl>, executedCount: Int): Boolean {
        if (executedCount > 0) return false
        val targetLabel = step.number?.let { num -> controls.getOrNull(num - 1)?.name } ?: step.text
        val risk = RiskClassifier.assess(step, targetLabel, prefs.approvalMode)
        if (risk.requiresApproval) return false
        val verified = when (step.action) {
            MobileAction.OPEN_APP -> !step.text.isNullOrBlank()
            else -> step.number?.let { it in 1..controls.size } ?: (step.x != null && step.y != null)
        }
        return PipelineEligibilityGate.canSpeculativelyExecute(executedCount, step, verified)
    }

    fun canContinueSpeculativeChain(
        stepIndex: Int,
        step: ActionStep,
        previousStep: ActionStep?,
        isTargetVerified: Boolean,
        packageChanged: Boolean,
        staleFrameDetected: Boolean
    ): Boolean = PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
        stepIndex = stepIndex,
        step = step,
        previousStep = previousStep,
        isTargetVerified = isTargetVerified,
        packageChanged = packageChanged,
        staleFrameDetected = staleFrameDetected
    )

    /**
     * Finalizes a speculatively executed Step-0 when the full plan turns out to be single-step
     * (`isLastInBatch == true`), populating `lastSettled*` cache so the next turn avoids stale
     * transitional frames and redundant control tree captures.
     */
    suspend fun finalizeSpeculativeLastStep(
        step: ActionStep,
        svc: OpenskyAccessibilityService,
        sessionState: TaskSessionState,
        priorResult: StepExecResult
    ): StepExecResult {
        if (!priorResult.ok || priorResult.afterControls != null) return priorResult
        val settleStartNs = System.nanoTime()
        val quietMs = if (step.action == MobileAction.TYPE) 70L else 90L
        svc.waitForUiQuiet(quietMs = quietMs, maxWaitMs = 260L)
        val afterPkg = svc.currentPackageName()
        val afterFp = svc.fastUiFingerprint()
        val afterControls = svc.captureControls(maxNodesOverride = 120)
        if (afterPkg.isNotBlank()) {
            svc.humanPriorityArbiter.updateObservationContext(pkg = afterPkg, treeHash = afterFp.toString())
        }
        sessionState.lastSettledPkg = afterPkg
        sessionState.lastSettledFp = afterFp
        sessionState.lastSettledAtMs = System.currentTimeMillis()
        sessionState.lastSettledControls = afterControls
        val extraSettleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
        return priorResult.copy(afterControls = afterControls, settleMs = priorResult.settleMs + extraSettleMs)
    }

    suspend fun executeStep(
        step: ActionStep,
        svc: OpenskyAccessibilityService,
        controls: List<NormalizedControl>,
        sessionState: TaskSessionState,
        isLastInBatch: Boolean = true,
        batchIndex: Int? = null,
        isEpochValid: () -> Boolean = { true }
    ): StepExecResult {
        val arbiter = svc.humanPriorityArbiter
        if (arbiter.state != ArbiterState.AGENT_ACTIVE) {
            return StepExecResult(false, "已让权给人工操作", yieldedToHuman = true, yieldReason = "人工介入中")
        }
        if (!isEpochValid()) {
            return StepExecResult(false, "已跳过过期步骤（用户已插话转向）", abortedByUser = true)
        }

        val targetLabel = step.number?.let { num -> controls.getOrNull(num - 1)?.name } ?: step.text
        val assessment = RiskClassifier.assess(step, targetLabel, prefs.approvalMode)
        if (assessment.requiresApproval) {
            val isHighRisk = assessment.effect in setOf(RiskEffect.PAY, RiskEffect.DELETE, RiskEffect.RUN)
            val approved = callbacks.requestApproval(
                title = StepDescriber.describe(step, controls),
                detail = assessment.reason,
                risk = assessment.effect,
                requireManualTap = isHighRisk
            )
            if (!approved) {
                return StepExecResult(false, "用户拒绝执行：${StepDescriber.describe(step, controls)}", abortedByUser = true)
            }
            if (!isEpochValid()) {
                return StepExecResult(false, "已跳过过期步骤（用户已插话转向）", abortedByUser = true)
            }
        }

        val beforePkg = svc.currentPackageName()
        val beforeFp = svc.fastUiFingerprint()
        val beforeRawTextHash = svc.rawVisibleTextHash()
        val isTapLikeEarly = step.action in setOf(MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL)
        val beforeFrameHash = if (isTapLikeEarly && isLastInBatch && (sessionState.consecutiveNoOpTaps >= 1 || controls.size <= 40)) {
            svc.captureFrameHash()
        } else 0L
        if (step.action == MobileAction.TYPE) {
            // Short settle if IME is already open, else allow focus animation to settle
            delay(if (svc.isSoftKeyboardVisible()) 35L else 95L)
            if (arbiter.state != ArbiterState.AGENT_ACTIVE) {
                return StepExecResult(false, "已让权给人工操作", yieldedToHuman = true, yieldReason = "人工介入中")
            }
            if (!isEpochValid()) {
                return StepExecResult(false, "已跳过过期步骤（用户已插话转向）", abortedByUser = true)
            }
        }

        // Guard against screenshot storms: dedupe repeated system take_screenshot on the same screen/cooldown
        val stepStartMs = System.currentTimeMillis()
        if (step.action == MobileAction.SYSTEM_ACTION &&
            step.text.orEmpty().trim().lowercase() == "take_screenshot"
        ) {
            val now = System.currentTimeMillis()
            val curFrameHash = svc.captureFrameHash()
            val hashMatches = curFrameHash == 0L || lastScreenshotFrameHash == 0L ||
                java.lang.Long.bitCount(curFrameHash xor lastScreenshotFrameHash) <= 2
            val sameScreen = (beforePkg == lastScreenshotPkg && beforeFp != 0L && beforeFp == lastScreenshotFp && hashMatches)
            val withinCooldown = beforePkg == lastScreenshotPkg && (now - lastScreenshotAtMs) < 3_500L
            if (sameScreen || withinCooldown) {
                val msg = "当前页面已截屏并保存至相册，无需重复截屏，请直接继续下一步（如总结或切换应用）。"
                sessionState.taskMemory.addNote("screenshot=已保存($beforePkg)")
                sessionState.guardHint = msg
                TaskTraceRecorder.recordStep(
                    action = step.action.name,
                    target = "take_screenshot",
                    durationMs = System.currentTimeMillis() - stepStartMs,
                    ok = true,
                    note = "dedup_skipped"
                )
                return StepExecResult(true, "已跳过重复截屏（当前页面已保存）")
            }
        }

        val leaseKind = when (step.action) {
            MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL -> ActionLeaseKind.TAP
            MobileAction.LONG_PRESS -> ActionLeaseKind.LONG_PRESS
            MobileAction.SWIPE, MobileAction.SCROLL, MobileAction.PINCH -> ActionLeaseKind.SWIPE
            MobileAction.TYPE -> ActionLeaseKind.TYPE_TEXT
            MobileAction.OPEN_APP -> ActionLeaseKind.OPEN_APP
            MobileAction.SYSTEM_ACTION -> ActionLeaseKind.SYSTEM_ACTION
            else -> ActionLeaseKind.NODE_CLICK
        }

        val leaseDurationMs = when (leaseKind) {
            ActionLeaseKind.OPEN_APP -> 600L
            ActionLeaseKind.SYSTEM_ACTION -> 500L
            ActionLeaseKind.TYPE_TEXT -> 900L
            ActionLeaseKind.SWIPE -> maxOf(280L, (step.durationMs?.toLong() ?: 260L) + 80L)
            ActionLeaseKind.LONG_PRESS -> maxOf(450L, (step.durationMs?.toLong() ?: 650L) + 80L)
            else -> 220L
        }
        val resolvedTargetPkg = if (step.action == MobileAction.OPEN_APP) {
            svc.resolveAppPackage(step.text.orEmpty())
        } else null
        if (!isEpochValid()) {
            return StepExecResult(false, "已跳过过期步骤（用户已插话转向）", abortedByUser = true)
        }
        val lease = arbiter.acquireActionLease(
            kind = leaseKind,
            durationMs = leaseDurationMs,
            targetPkg = resolvedTargetPkg
        )

        if (isTapLikeEarly && (batchIndex != null && batchIndex > 0 || !isLastInBatch) && lastTapDispatchAtMs > 0L) {
            val minIntervalMs = clampDenseKeypadIntervalMs(BATCH_INTER_TAP_MIN_INTERVAL_MS)
            val elapsedMs = System.currentTimeMillis() - lastTapDispatchAtMs
            if (elapsedMs in 0L until minIntervalMs) {
                delay(minIntervalMs - elapsedMs)
                if (!isEpochValid()) {
                    return StepExecResult(false, "已跳过过期步骤（用户已插话转向）", abortedByUser = true)
                }
            }
        }
        val execStartNs = System.nanoTime()
        val ok = try {
            if (!isEpochValid()) {
                return StepExecResult(false, "已跳过过期步骤（用户已插话转向）", abortedByUser = true)
            }
            if (isTapLikeEarly) {
                lastTapDispatchAtMs = System.currentTimeMillis()
            }
            dispatchToBackend(step, svc, controls, batchIndex)
        } finally {
            // Keep OPEN_APP launch grace intact so cold app starts (e.g. Mi Notes / Edge) don't trip takeover
            if (leaseKind != ActionLeaseKind.OPEN_APP) {
                arbiter.shortenTouchLeaseAfterGestureComplete(lease.leaseId)
            }
        }
        val execMs = ((System.nanoTime() - execStartNs) / 1_000_000L).coerceAtLeast(0L)

        if (!ok) {
            val failSummary = "执行失败：${StepDescriber.describe(step, controls)}"
            TaskTraceRecorder.recordStep(
                action = step.action.name,
                target = targetLabel.orEmpty(),
                rawX = step.x,
                rawY = step.y,
                durationMs = System.currentTimeMillis() - stepStartMs,
                ok = false,
                note = failSummary
            )
            TaskTraceRecorder.recordAnomaly(TraceAnomalyKind.STEP_FAILED, failSummary, severity = "WARNING")
            return StepExecResult(false, failSummary, execMs = execMs)
        }

        if (step.action == MobileAction.SYSTEM_ACTION) {
            val sysCmd = step.text.orEmpty().trim()
            if (sysCmd.equals("take_screenshot", ignoreCase = true)) {
                lastScreenshotPkg = beforePkg
                lastScreenshotFp = beforeFp
                lastScreenshotFrameHash = svc.captureFrameHash()
                lastScreenshotAtMs = System.currentTimeMillis()
                sessionState.taskMemory.addNote("screenshot=已保存至相册($beforePkg)")
                TaskTraceRecorder.recordStep(
                    action = step.action.name,
                    target = "take_screenshot",
                    durationMs = System.currentTimeMillis() - stepStartMs,
                    ok = true
                )
                return StepExecResult(true, "已截屏并保存至相册（无需重复截屏）", execMs = execMs)
            }
            if (sysCmd.startsWith("clipboard_copy:", ignoreCase = true)) {
                val copiedVal = sysCmd.substringAfter(':').trim()
                if (copiedVal.isNotEmpty()) {
                    sessionState.taskMemory.captureFact("copied", copiedVal, sourcePkg = beforePkg, turn = sessionState.lastTurnIndex)
                }
            }
        }

        val settleStartNs = System.nanoTime()
        val settleBudget = computeAdaptiveSettleBudget(step.action)
        val settle = UiSettlePolicy.forAction(
            action = step.action,
            isDeepLinkOrNav = step.action == MobileAction.OPEN_APP || step.action == MobileAction.SYSTEM_ACTION,
            isLastInBatch = isLastInBatch
        )
        val isTapLike = step.action in setOf(MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL)
        if (isTapLike) {
            if (!isLastInBatch) {
                // Guarantee minimum inter-tap cadence (clamped to 180-260ms) on dense keypads (e.g. Calculator) so synthetic taps never coalesce/drop
                delay(clampDenseKeypadIntervalMs(BATCH_INTER_TAP_MIN_INTERVAL_MS))
            } else {
                if (settleBudget.initialDelayMs > 0L) {
                    delay(settleBudget.initialDelayMs)
                }
                svc.waitForUiQuiet(
                    quietMs = settleBudget.quietWindowMs,
                    maxWaitMs = settleBudget.maxCapMs
                )
            }
            var afterPkg = svc.currentPackageName()
            var afterFp = svc.fastUiFingerprint()
            var afterRawTextHash = svc.rawVisibleTextHash()
            var treeStatic = (afterPkg == beforePkg && afterFp == beforeFp)
            var rawTextStatic = (afterRawTextHash == beforeRawTextHash)
            if (!isLastInBatch) {
                if (!treeStatic || !rawTextStatic) {
                    sessionState.consecutiveNoOpTaps = 0
                    if (afterPkg.isNotBlank()) {
                        arbiter.updateObservationContext(pkg = afterPkg, treeHash = afterFp.toString())
                    }
                }
                TaskTraceRecorder.recordStep(
                    action = step.action.name,
                    target = targetLabel.orEmpty(),
                    rawX = step.x,
                    rawY = step.y,
                    durationMs = System.currentTimeMillis() - stepStartMs,
                    ok = true,
                    note = if (treeStatic && rawTextStatic) "batch_mid;ui_static" else "batch_mid"
                )
                return StepExecResult(
                    true,
                    StepDescriber.describe(step, controls),
                    afterControls = null,
                    execMs = execMs,
                    settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
                )
            }
            var afterControls = svc.captureControls(maxNodesOverride = 120)
            var batchReadbackNote = ""
            if (batchIndex != null && batchIndex > 0 && rawTextStatic && beforeRawTextHash != 0L) {
                val isDenseKeypadContext = afterPkg.contains("calc", ignoreCase = true) ||
                    afterControls.any { it.role == "edittext" || it.className.contains("EditText", ignoreCase = true) }
                if (isDenseKeypadContext) {
                    // Post-batch text readback verification: re-check after a short quiet window to catch late/missed digits
                    svc.waitForUiQuiet(
                        quietMs = settleBudget.quietWindowMs,
                        maxWaitMs = minOf(settleBudget.maxCapMs, DENSE_KEYPAD_MAX_INTERVAL_MS)
                    )
                    afterPkg = svc.currentPackageName()
                    afterFp = svc.fastUiFingerprint()
                    afterRawTextHash = svc.rawVisibleTextHash()
                    treeStatic = (afterPkg == beforePkg && afterFp == beforeFp)
                    rawTextStatic = (afterRawTextHash == beforeRawTextHash)
                    afterControls = svc.captureControls(maxNodesOverride = 120)
                    if (rawTextStatic) {
                        batchReadbackNote = "batch_text_readback_unchanged"
                    }
                }
            }
            var capturedAfterFrameHash = 0L
            if (treeStatic && rawTextStatic && controls.isNotEmpty()) {
                val afterFrameHash = if (beforeFrameHash != 0L) svc.captureFrameHash() else 0L
                capturedAfterFrameHash = afterFrameHash
                val pixelChanged = beforeFrameHash != 0L && afterFrameHash != 0L &&
                    java.lang.Long.bitCount(beforeFrameHash xor afterFrameHash) > 2
                if (pixelChanged) {
                    sessionState.consecutiveNoOpTaps = 0
                } else {
                    sessionState.consecutiveNoOpTaps++
                    if (sessionState.consecutiveNoOpTaps >= 5) {
                        arbiter.pauseForNoOpStall("consecutive_no_op_taps=${sessionState.consecutiveNoOpTaps}")
                        TaskTraceRecorder.recordStep(
                            action = step.action.name,
                            target = targetLabel.orEmpty(),
                            rawX = step.x,
                            rawY = step.y,
                            durationMs = System.currentTimeMillis() - stepStartMs,
                            ok = false,
                            stalled = true,
                            note = "consecutive_no_op_taps=${sessionState.consecutiveNoOpTaps}"
                        )
                        TaskTraceRecorder.recordAnomaly(
                            TraceAnomalyKind.STAGNANT_LOOP,
                            "连续 ${sessionState.consecutiveNoOpTaps} 次点击无响应，已暂停",
                            severity = "CRITICAL"
                        )
                        return StepExecResult(
                            ok = false,
                            summary = "页面连续点击无变化，已暂停待重试",
                            yieldedToHuman = true,
                            yieldReason = "页面无响应",
                            stalled = true,
                            execMs = execMs,
                            settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
                        )
                    }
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
            val traceNote = listOfNotNull(
                if (treeStatic && rawTextStatic) "ui_static" else null,
                batchReadbackNote.takeIf { it.isNotEmpty() }
            ).joinToString(";")
            TaskTraceRecorder.recordStep(
                action = step.action.name,
                target = targetLabel.orEmpty(),
                rawX = step.x,
                rawY = step.y,
                durationMs = System.currentTimeMillis() - stepStartMs,
                ok = true,
                note = traceNote
            )
            return StepExecResult(
                true,
                StepDescriber.describe(step, controls),
                afterControls = afterControls,
                afterFrameHash = capturedAfterFrameHash,
                execMs = execMs,
                settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
            )
        }

        if (step.action == MobileAction.OPEN_APP) {
            val openDeadlineMs = System.currentTimeMillis() + settleBudget.maxCapMs
            val switched = svc.waitForPackageForeground(
                targetPkg = resolvedTargetPkg,
                beforePkg = beforePkg,
                timeoutMs = settleBudget.maxCapMs
            )
            if (switched && settleBudget.requireTargetPackageAndNonBlank) {
                val remainingMs = (openDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
                if (remainingMs > 0L) {
                    svc.waitForUiQuiet(
                        quietMs = settleBudget.quietWindowMs,
                        maxWaitMs = remainingMs
                    )
                    if (svc.captureFrameHash() == 0L) {
                        val postQuietRemainingMs = (openDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
                        if (postQuietRemainingMs > 0L) {
                            delay(minOf(settleBudget.quietWindowMs, postQuietRemainingMs))
                        }
                    }
                }
            }
            val afterPkg = svc.currentPackageName()
            if (afterPkg.isNotBlank() && afterPkg != svc.packageName) {
                arbiter.updateObservationContext(pkg = afterPkg)
                sessionState.taskMemory.recordVisitedPackage(afterPkg)
            }
            val afterControls = svc.captureControls(maxNodesOverride = 120)
            if (!switched) {
                TaskTraceRecorder.recordStep(
                    action = step.action.name,
                    target = targetLabel.orEmpty(),
                    durationMs = System.currentTimeMillis() - stepStartMs,
                    ok = false,
                    note = "pkg_unchanged:$afterPkg"
                )
                TaskTraceRecorder.recordAnomaly(
                    TraceAnomalyKind.STEP_FAILED,
                    "OPEN_APP(${step.text.orEmpty()}) 前台未切换，当前=$afterPkg",
                    severity = "WARNING"
                )
                return StepExecResult(
                    ok = false,
                    summary = "已尝试打开 ${step.text.orEmpty()}，但前台应用未切换（当前：$afterPkg）",
                    afterControls = afterControls,
                    execMs = execMs,
                    settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
                )
            }
            sessionState.consecutiveNoOpTaps = 0
            sessionState.lastSettledPkg = afterPkg
            sessionState.lastSettledFp = svc.fastUiFingerprint()
            sessionState.lastSettledAtMs = System.currentTimeMillis()
            sessionState.lastSettledControls = afterControls
            TaskTraceRecorder.recordStep(
                action = step.action.name,
                target = targetLabel.orEmpty(),
                durationMs = System.currentTimeMillis() - stepStartMs,
                ok = true,
                note = "switched_to:$afterPkg"
            )
            return StepExecResult(
                true,
                StepDescriber.describe(step, controls),
                afterControls = afterControls,
                execMs = execMs,
                settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
            )
        }

        if (step.action == MobileAction.PINCH) {
            val scale = step.scale ?: when (step.text?.lowercase()?.trim()) {
                "out", "zoom_out", "缩小" -> 0.5f
                else -> 1.8f
            }
            val pinchLabel = if (scale >= 1.0f) "双指放大" else "双指缩小"
            delay(160L)
            svc.waitForUiQuiet(quietMs = 70L, maxWaitMs = PINCH_SETTLE_MAX_WAIT_MS)
            val afterPkg = svc.currentPackageName()
            if (afterPkg.isNotBlank() && afterPkg != svc.packageName) {
                arbiter.updateObservationContext(pkg = afterPkg)
            }
            val afterControls = if (isLastInBatch) {
                svc.captureControls(maxNodesOverride = 120)
            } else null
            TaskTraceRecorder.recordStep(
                action = step.action.name,
                target = pinchLabel,
                rawX = step.x,
                rawY = step.y,
                durationMs = System.currentTimeMillis() - stepStartMs,
                ok = true
            )
            return StepExecResult(
                true,
                pinchLabel,
                afterControls = afterControls,
                execMs = execMs,
                settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
            )
        }

        if (step.action == MobileAction.SWIPE || step.action == MobileAction.SCROLL) {
            if (isLastInBatch) {
                if (settleBudget.initialDelayMs > 0L) {
                    delay(settleBudget.initialDelayMs)
                }
                svc.waitForUiQuiet(
                    quietMs = settleBudget.quietWindowMs,
                    maxWaitMs = settleBudget.maxCapMs
                )
            } else {
                delay(180L)
            }
            val afterPkg = svc.currentPackageName()
            if (afterPkg.isNotBlank() && afterPkg != svc.packageName) {
                arbiter.updateObservationContext(pkg = afterPkg)
            }
            val afterControls = if (isLastInBatch) {
                svc.captureControls(maxNodesOverride = 70)
            } else null
            val summary = StepDescriber.describe(step, controls)
            TaskTraceRecorder.recordStep(
                action = step.action.name,
                target = targetLabel.orEmpty(),
                rawX = step.x,
                rawY = step.y,
                durationMs = System.currentTimeMillis() - stepStartMs,
                ok = true
            )
            return StepExecResult(
                true,
                summary,
                afterControls = afterControls,
                execMs = execMs,
                settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
            )
        }

        if (step.action == MobileAction.SYSTEM_ACTION && isLastInBatch) {
            delay(90L)
            svc.waitForUiQuiet(quietMs = 60L, maxWaitMs = BACK_SETTLE_MAX_WAIT_MS)
        }
        if (step.action == MobileAction.TYPE && isLastInBatch && settle.maxSettleMs > 0L) {
            val tightenedQuietMs = ((settle.noChangeTimeoutMs * 3L) / 4L).coerceIn(80L, 190L)
            val tightenedMaxWaitMs = ((settle.maxSettleMs * 3L) / 4L).coerceAtLeast(280L)
            svc.waitForUiQuiet(
                quietMs = tightenedQuietMs,
                maxWaitMs = tightenedMaxWaitMs
            )
        }
        var summary = StepDescriber.describe(step, controls)
        if (step.action == MobileAction.TYPE && step.submit && svc.lastTypeSubmitFailed) {
            sessionState.guardHint = "文字已输入但回车未能提交！严禁再次点击输入框或重复输入。请直接点击输入框最右侧的蓝色发送/搜索图标（或软键盘右下角搜索键）；若被软键盘遮挡，请先执行 system_action(\"back\") 收起键盘后再点击发送按钮。"
            sessionState.forceDetailedVerifyNextTurn = true
            summary = "$summary（已输入，待点击发送）"
            TaskTraceRecorder.recordAnomaly(
                TraceAnomalyKind.IME_SUBMIT_FAILED,
                "TYPE submit=true 后 ACTION_IME_ENTER 未能提交，当前应用=$beforePkg",
                severity = "WARNING"
            )
        }
        val afterPkg = svc.currentPackageName()
        if (afterPkg.isNotBlank() && afterPkg != svc.packageName) {
            arbiter.updateObservationContext(pkg = afterPkg)
        }
        val afterControls = if (isLastInBatch && step.action == MobileAction.TYPE) {
            svc.captureControls(maxNodesOverride = 120)
        } else null
        TaskTraceRecorder.recordStep(
            action = step.action.name,
            target = targetLabel.orEmpty(),
            rawX = step.x,
            rawY = step.y,
            durationMs = System.currentTimeMillis() - stepStartMs,
            ok = true,
            note = if (step.action == MobileAction.TYPE && step.submit && svc.lastTypeSubmitFailed) "ime_submit_failed" else ""
        )
        return StepExecResult(
            true,
            summary,
            afterControls = afterControls,
            execMs = execMs,
            settleMs = ((System.nanoTime() - settleStartNs) / 1_000_000L).coerceAtLeast(0L)
        )
    }

    private suspend fun dispatchToBackend(
        step: ActionStep,
        svc: OpenskyAccessibilityService,
        controls: List<NormalizedControl>,
        batchIndex: Int? = null
    ): Boolean {
        return when (step.action) {
            MobileAction.TAP -> {
                val rawX = step.x ?: return false
                val rawY = step.y ?: return false
                val snapped = if (!svc.isDominantNonNativeSurface()) {
                    val (sw, sh) = svc.screenSize()
                    app.opensky.core.ControlNormalizer.snapTapTarget(
                        controls, rawX, rawY, screenWidth = sw, screenHeight = sh
                    )
                } else null
                val nx = snapped?.centerX?.coerceIn(0, 1000) ?: rawX
                val ny = snapped?.centerY?.coerceIn(0, 1000) ?: rawY
                if (snapped != null && (nx != rawX || ny != rawY)) {
                    SoraLog.snap(rawX, rawY, nx, ny, snapped.name)
                    TaskTraceRecorder.recordAnomaly(
                        TraceAnomalyKind.TAP_SNAP_OVERRIDE,
                        "raw=($rawX,$rawY) -> snapped=($nx,$ny) [${snapped.role}:${snapped.name}]",
                        severity = "INFO"
                    )
                }
                val label = snapped?.name?.takeIf { it.isNotBlank() }?.take(14) ?: step.text?.take(14)
                callbacks.showActionFeedback(nx, ny, label = label, batchIndex = batchIndex)
                (snapped != null && svc.clickNodeDirect(snapped.id)) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.LONG_PRESS -> {
                val nx = step.x ?: return false
                val ny = step.y ?: return false
                callbacks.showActionFeedback(nx, ny, label = step.text?.take(14), batchIndex = batchIndex)
                callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, (step.durationMs ?: 650).toLong()) }
            }
            MobileAction.CLICK_NUMBER -> {
                val idx = step.number ?: return false
                val ctrl = controls.getOrNull(idx - 1) ?: return false
                val nx = ctrl.centerX.coerceIn(0, 1000)
                val ny = ctrl.centerY.coerceIn(0, 1000)
                callbacks.showActionFeedback(nx, ny, label = ctrl.name.take(14), batchIndex = batchIndex)
                svc.clickNodeDirect(ctrl.id) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.CLICK_CONTROL -> {
                val target = step.text?.trim().orEmpty()
                if (target.isEmpty()) return false
                var ctrl = app.opensky.core.ControlNormalizer.findUniqueByName(controls, target)
                if (ctrl == null) {
                    for (attempt in 0 until 3) {
                        if (attempt > 0) delay(180L)
                        val liveControls = svc.captureControls(namedSearch = true, updateTierSignals = false)
                        ctrl = app.opensky.core.ControlNormalizer.findUniqueByName(liveControls, target)
                        if (ctrl != null) break
                    }
                }
                val found = ctrl ?: return false
                val nx = found.centerX.coerceIn(0, 1000)
                val ny = found.centerY.coerceIn(0, 1000)
                callbacks.showActionFeedback(nx, ny, label = found.name.take(14), batchIndex = batchIndex)
                svc.clickNodeDirect(found.id) ||
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { backend.tapNormalized(nx, ny, 55L) }
            }
            MobileAction.POINT_CONTROL -> {
                val target = step.text?.trim().orEmpty()
                if (target.isEmpty()) return false
                val ctrl = app.opensky.core.ControlNormalizer.findUniqueByName(controls, target) ?: return false
                val nx = ctrl.centerX.coerceIn(0, 1000)
                val ny = ctrl.centerY.coerceIn(0, 1000)
                callbacks.showActionFeedback(nx, ny, label = ctrl.name.take(14), batchIndex = batchIndex)
                callbacks.showVisualLabel(ctrl.name, nx, ny)
                true
            }
            MobileAction.SWIPE -> {
                val rawX1 = step.x ?: return false
                val rawY1 = step.y ?: return false
                val rawX2 = step.x2 ?: return false
                val rawY2 = step.y2 ?: return false
                val adjusted = adjustSwipeForSeekBarSafety(
                    x1 = rawX1,
                    y1 = rawY1,
                    x2 = rawX2,
                    y2 = rawY2,
                    controls = controls,
                    currentPkg = svc.currentPackageName()
                )
                val x1 = adjusted[0]
                val y1 = adjusted[1]
                val x2 = adjusted[2]
                val y2 = adjusted[3]
                val swipeDurationMs = (step.durationMs ?: 260).coerceIn(220, 360).toLong()
                callbacks.showSwipeFeedback(x1, y1, x2, y2)
                backend.swipeNormalized(x1, y1, x2, y2, swipeDurationMs, holdAtEndMs = 90L)
            }
            MobileAction.PINCH -> {
                val scale = step.scale ?: when (step.text?.lowercase()?.trim()) {
                    "out", "zoom_out", "缩小" -> 0.5f
                    else -> 1.8f
                }
                val cx = step.x ?: 500
                val cy = step.y ?: 500
                val label = if (scale >= 1.0f) "双指放大" else "双指缩小"
                callbacks.showActionFeedback(cx, cy, label = label, batchIndex = batchIndex)
                svc.pinchNormalized(
                    cxNorm = cx,
                    cyNorm = cy,
                    scale = scale,
                    durationMs = (step.durationMs?.toLong() ?: DEFAULT_PINCH_DURATION_MS)
                        .coerceIn(MIN_PINCH_DURATION_MS, MAX_PINCH_DURATION_MS)
                )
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
            MobileAction.WAIT -> { delay(clampWaitDurationMs(step.durationMs)); true }
            MobileAction.ZOOM, MobileAction.ASK_USER, MobileAction.RECALL_SCREEN, MobileAction.DONE -> true
        }
    }

    internal fun adjustSwipeForSeekBarSafety(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        controls: List<NormalizedControl>,
        currentPkg: String
    ): IntArray {
        val dx = kotlin.math.abs(x2 - x1)
        val dy = kotlin.math.abs(y2 - y1)
        if (dy <= dx || dy < 80) return intArrayOf(x1, y1, x2, y2)

        var ay1 = y1
        var ay2 = y2
        val minX = minOf(x1, x2)
        val maxX = maxOf(x1, x2)

        val seekBars = controls.filter { c ->
            c.role == "seekbar" ||
                c.role == "slider" ||
                c.className.contains("SeekBar", ignoreCase = true) ||
                c.className.contains("Slider", ignoreCase = true)
        }

        for (sb in seekBars) {
            val sbLeft = sb.left.toInt() - SEEKBAR_AVOID_PADDING
            val sbRight = (sb.left + sb.width).toInt() + SEEKBAR_AVOID_PADDING
            val sbTop = sb.top.toInt() - SEEKBAR_AVOID_PADDING
            val sbBottom = (sb.top + sb.height).toInt() + SEEKBAR_AVOID_PADDING
            val xOverlaps = maxX >= sbLeft && minX <= sbRight
            val minY = minOf(ay1, ay2)
            val maxY = maxOf(ay1, ay2)
            val yOverlaps = maxY >= sbTop && minY <= sbBottom
            if (xOverlaps && yOverlaps) {
                val span = maxOf(160, kotlin.math.abs(ay2 - ay1))
                val goingUp = ay2 < ay1
                if (sbBottom <= 500) {
                    val safeTop = maxOf(SAFE_SWIPE_TOP_Y, sbBottom + SEEKBAR_CLEARANCE_Y).coerceAtMost(700)
                    val safeBottom = (safeTop + span).coerceAtMost(880)
                    if (goingUp) {
                        ay2 = safeTop
                        ay1 = safeBottom
                    } else {
                        ay1 = safeTop
                        ay2 = safeBottom
                    }
                } else {
                    val safeBottom = minOf(SAFE_SWIPE_BOTTOM_Y, sbTop - SEEKBAR_CLEARANCE_Y).coerceAtLeast(360)
                    val safeTop = (safeBottom - span).coerceAtLeast(SAFE_SWIPE_TOP_Y)
                    if (goingUp) {
                        ay2 = safeTop
                        ay1 = safeBottom
                    } else {
                        ay1 = safeTop
                        ay2 = safeBottom
                    }
                }
            }
        }

        val isSettings = currentPkg.contains("settings", ignoreCase = true)
        if (isSettings && minOf(ay1, ay2) < SETTINGS_TOP_SLIDER_ZONE_Y) {
            val span = maxOf(160, kotlin.math.abs(ay2 - ay1))
            val goingUp = ay2 < ay1
            val safeTop = SAFE_SWIPE_TOP_Y
            val safeBottom = (safeTop + span).coerceAtMost(880)
            if (goingUp) {
                ay2 = safeTop
                ay1 = safeBottom
            } else {
                ay1 = safeTop
                ay2 = safeBottom
            }
        }

        return intArrayOf(
            x1.coerceIn(0, 1000),
            ay1.coerceIn(0, 1000),
            x2.coerceIn(0, 1000),
            ay2.coerceIn(0, 1000)
        )
    }
}
