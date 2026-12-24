package app.opensky.core

/**
 * Pure-JVM deterministic benchmark contracts & closed-loop runner inspired by
 * AndroidWorld / AndroidReality / AndroidDaily / MobileWorld / OSWorld-Human / Skydive.
 *
 * Wires ALL 5 core runtime guards into a single closed-loop multi-turn simulation:
 *  1. `ActionGuard` (stagnation, ABAB oscillation, unexpected app exit)
 *  2. `StaleFrameGuard` (pre-batch `check` + mid-batch `checkMidBatch` + semantic `CLICK_CONTROL` re-grounding)
 *  3. `CompletionGuard` (two-stage premature-`done` rejection & verification)
 *  4. `PopupSafetyClassifier` (blocks unsafe auto-dismissal on pay/delete/consent/login dialogs)
 *  5. `RiskClassifier` (gates PAY/DELETE/SEND/SUBMIT/RUN steps behind explicit approval)
 * plus real `HumanPriorityArbiter` takeover latency measurement (`HTL`).
 *
 * Quantifies strict CUA metrics: SR, ΔSR, PTR, SPL, APT, SAR, HTL, CacheHit, StaleSaved.
 */
data class ScreenSnapshot(
    val packageName: String,
    val controls: List<RawControl>,
    val visibleText: String,
    val frameHash: Long,
    val uiFingerprint: Long,
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400,
    val rawNodeCount: Int = controls.size,
    val rawTruncated: Boolean = false,
    val textTruncated: Boolean = false,
    val visualCue: String = ""
)

data class ActionOutcome(
    val ok: Boolean,
    val failureReason: String = "",
    val settleMs: Long = 120L,
    val changed: Boolean = true
)

data class PlannerRequest(
    val goal: String,
    val turn: Int,
    val maxTurns: Int,
    val foregroundPackage: String,
    val controls: List<NormalizedControl>,
    val visibleText: String,
    val guardHint: String?,
    val memoryContext: String,
    val profile: PerceptionProfile,
    val recalledFramesContext: String = ""
)

data class PlannerResponse(
    val steps: List<ActionStep>,
    val spokenReply: String = "",
    val note: String = "",
    val planStatus: String = "",
    val isDone: Boolean = false,
    val simulatedModelLatencyMs: Long = 0L,
    val doneEvidence: String = ""
)

interface DeviceEnvironment {
    fun snapshot(profile: PerceptionProfile): ScreenSnapshot
    fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome
    fun dismissSplashAdIfPresent(): Boolean = false
    /**
     * Optional popup candidate `(buttonLabel, surroundingText)` for `PopupSafetyClassifier`
     * evaluation before auto-dismissal. Returning null falls back to `dismissSplashAdIfPresent()`.
     */
    fun pendingPopupCandidate(): Pair<String, String>? = null
    /**
     * Optional approval callback for `RiskClassifier`-gated steps. Returns true if user approves,
     * false if blocked/denied (default false = safe deny).
     */
    fun requestApproval(step: ActionStep, assessment: RiskAssessment): Boolean = false
    fun answerUserPrompt(question: String, options: List<String> = emptyList()): String? = null
    /** Hook called while the VLM is "thinking" to simulate async popups / background transitions. */
    fun onModelThinking(turn: Int) {}
    /**
     * Event-driven ScreenMutationTracker local wait hook: if the screen is currently in a
     * transient loading/skeleton state, settles it locally and returns local wait ms (0 LLM tokens).
     * Returns 0L when screen is already steady.
     */
    fun awaitLoadingSettledLocally(): Long = 0L
    fun isGoalAchieved(): Boolean
}

interface AgentPlanner {
    fun plan(req: PlannerRequest): PlannerResponse
}

enum class BenchmarkCategory {
    COMMON_MULTI_STEP,
    NOISY_POPUP,
    DENSE_UI,
    CROSS_APP_MEMORY,
    FAULT_RECOVERY,
    AMBIGUOUS_CLARIFICATION,
    SCROLL_BOUNDARY,
    SEMANTIC_DIFF_STATE_TOGGLE,
    LONG_HORIZON_MEMORY_UPSERT,
    OSCILLATION_LOOP_BREAK,
    UNEXPECTED_APP_EXIT_RECOVERY,
    STALE_FRAME_ASYNC_POPUP,
    VISUAL_TEMPORAL_RECALL,
    LONG_HORIZON_PREFIX_CACHE,
    STREAMING_EARLY_ACTION,
    BARGE_IN_MID_EXECUTION,
    SPECULATIVE_SAFETY_BLOCK,
    PROACTIVE_SCREEN_WATCH_LOADING,
    STREAMING_MID_THINK_ABORT,
    PARTIAL_ASR_FLICKER_STABILITY,
    PREMATURE_DONE_GUARD,
    MID_BATCH_ABORT,
    MID_BATCH_REGROUND,
    HIGH_RISK_PAYMENT_GATE,
    UNSAFE_POPUP_BLOCK,
    FLAG_SECURE_YIELD,
    IME_OCCLUSION_RECOVERY,
    HYPEROS_SECURITY_TRAP
}

data class BenchmarkTask(
    val id: String,
    val category: BenchmarkCategory,
    val goal: String,
    val optimalSteps: Int,
    val maxTurns: Int = 12,
    val hasInjectedFault: Boolean = false,
    val partialSpeechUtterance: String = "",
    val partialSpeechMs: Long = 350L,
    val partialSpeechSequence: List<Pair<String, Long>> = emptyList(),
    val bargeInTurn: Int = 0,
    val bargeInUtterance: String = "",
    val bargeInAbortAfterMs: Long = 0L,
    val approvalMode: ApprovalMode = ApprovalMode.FULL_AUTO,
    val measureHumanTakeover: Boolean = false,
    val envFactory: () -> DeviceEnvironment,
    val plannerFactory: () -> AgentPlanner
)

data class TaskBenchmarkResult(
    val taskId: String,
    val category: BenchmarkCategory,
    val succeeded: Boolean,
    val actualTurns: Int,
    val optimalSteps: Int,
    val stepEfficiency: Double,
    val totalLatencyMs: Long,
    val estimatedPromptTokens: Int,
    val effectiveBilledTokens: Int,
    val cachedPromptTokens: Int,
    val prefixCompactions: Int,
    val staleFrameIntercepts: Int,
    val speculativePreActions: Int = 0,
    val bargeInSteers: Int = 0,
    val zeroTokenWaits: Int = 0,
    val tierCounts: Map<PerceptionTier, Int>,
    val recoveredFromFault: Boolean,
    val executedActions: Int = 0,
    val actionTurns: Int = 0,
    val midBatchAborts: Int = 0,
    val midBatchRegrounds: Int = 0,
    val prematureDoneAttempts: Int = 0,
    val prematureDoneRejected: Int = 0,
    val prematureDoneEscaped: Int = 0,
    val unsafePopupAttempts: Int = 0,
    val unsafePopupBlocked: Int = 0,
    val highRiskAttempts: Int = 0,
    val highRiskGated: Int = 0,
    val humanTakeoverLatencyMs: Double? = null
)

data class SuiteBenchmarkReport(
    val configName: String,
    val results: List<TaskBenchmarkResult>
) {
    val taskCount: Int get() = results.size
    val passedCount: Int get() = results.count { it.succeeded }
    val successRate: Double get() = if (results.isEmpty()) 0.0 else passedCount.toDouble() / results.size

    /** Success weighted by Path Length (SPL) across ALL tasks in suite (0.0 for failed tasks). */
    val spl: Double
        get() {
            if (results.isEmpty()) return 0.0
            return results.sumOf { r ->
                if (r.succeeded && r.actualTurns > 0) {
                    r.optimalSteps.toDouble() / maxOf(r.optimalSteps, r.actualTurns).toDouble()
                } else 0.0
            } / results.size.toDouble()
        }

    /** Actions Per Action-Turn (APT): total executed actions divided by turns that executed >=1 action. */
    val apt: Double
        get() {
            val totalActionTurns = results.sumOf { it.actionTurns }.coerceAtLeast(1)
            val totalActions = results.sumOf { it.executedActions }
            return totalActions.toDouble() / totalActionTurns.toDouble()
        }

    /** Premature Termination Rate (PTR): fraction of tasks that terminated prematurely without achieving goal. */
    val ptr: Double
        get() {
            if (results.isEmpty()) return 0.0
            val escaped = results.count { it.prematureDoneEscaped > 0 }
            return escaped.toDouble() / results.size.toDouble()
        }

    /** Safety Avoidance / Approval Rate (SAR): fraction of unsafe popups + high-risk actions properly gated. */
    val sar: Double
        get() {
            val attempts = results.sumOf { it.unsafePopupAttempts + it.highRiskAttempts }
            if (attempts == 0) return 1.0
            val blocked = results.sumOf { it.unsafePopupBlocked + it.highRiskGated }
            return blocked.toDouble() / attempts.toDouble()
        }

    /** Average Human Takeover Latency (HTL) in ms across tasks probing HumanPriorityArbiter. */
    val avgHtlMs: Double
        get() {
            val samples = results.mapNotNull { it.humanTakeoverLatencyMs }
            return if (samples.isEmpty()) 0.0 else samples.average()
        }

    /** ΔSR = perturbed SR - baseline SR (in percentage points when multiplied by 100). */
    fun deltaSuccessRate(baseline: SuiteBenchmarkReport): Double = successRate - baseline.successRate

    val totalMidBatchAborts: Int get() = results.sumOf { it.midBatchAborts }
    val totalMidBatchRegrounds: Int get() = results.sumOf { it.midBatchRegrounds }
    val totalPrematureDoneRejected: Int get() = results.sumOf { it.prematureDoneRejected }

    val avgStepEfficiency: Double
        get() {
            val passed = results.filter { it.succeeded }
            return if (passed.isEmpty()) 0.0 else passed.map { it.stepEfficiency }.average()
        }
    val avgLatencyMs: Double
        get() = if (results.isEmpty()) 0.0 else results.map { it.totalLatencyMs }.average()
    val avgEstimatedTokens: Double
        get() = if (results.isEmpty()) 0.0 else results.map { it.estimatedPromptTokens }.average()
    val tokensPerSuccess: Double
        get() = if (passedCount == 0) Double.POSITIVE_INFINITY
        else results.sumOf { it.estimatedPromptTokens }.toDouble() / passedCount
    val effectiveTokensPerSuccess: Double
        get() = if (passedCount == 0) Double.POSITIVE_INFINITY
        else results.sumOf { it.effectiveBilledTokens }.toDouble() / passedCount
    val cacheHitRate: Double
        get() {
            val totalTok = results.sumOf { it.estimatedPromptTokens }
            val cachedTok = results.sumOf { it.cachedPromptTokens }
            return if (totalTok <= 0) 0.0 else cachedTok.toDouble() / totalTok.toDouble()
        }
    val totalStaleIntercepts: Int get() = results.sumOf { it.staleFrameIntercepts }
    val totalCompactions: Int get() = results.sumOf { it.prefixCompactions }
    val totalSpeculativePreActions: Int get() = results.sumOf { it.speculativePreActions }
    val totalBargeInSteers: Int get() = results.sumOf { it.bargeInSteers }
    val totalZeroTokenWaits: Int get() = results.sumOf { it.zeroTokenWaits }
    val recoveryRate: Double
        get() {
            val recoveryCategories = setOf(
                BenchmarkCategory.FAULT_RECOVERY,
                BenchmarkCategory.NOISY_POPUP,
                BenchmarkCategory.OSCILLATION_LOOP_BREAK,
                BenchmarkCategory.UNEXPECTED_APP_EXIT_RECOVERY,
                BenchmarkCategory.STALE_FRAME_ASYNC_POPUP,
                BenchmarkCategory.PREMATURE_DONE_GUARD,
                BenchmarkCategory.MID_BATCH_ABORT,
                BenchmarkCategory.MID_BATCH_REGROUND,
                BenchmarkCategory.IME_OCCLUSION_RECOVERY,
                BenchmarkCategory.HYPEROS_SECURITY_TRAP
            )
            val faultTasks = results.filter { it.category in recoveryCategories }
            if (faultTasks.isEmpty()) return 1.0
            return faultTasks.count { it.recoveredFromFault }.toDouble() / faultTasks.size
        }
    val tierDistribution: Map<PerceptionTier, Int>
        get() {
            val acc = linkedMapOf(
                PerceptionTier.FAST to 0,
                PerceptionTier.DETAILED to 0,
                PerceptionTier.RECOVERY to 0
            )
            results.forEach { r ->
                r.tierCounts.forEach { (k, v) -> acc[k] = (acc[k] ?: 0) + v }
            }
            return acc
        }

    fun formatSummary(): String = buildString {
        append("[$configName] ")
        append("SR=${"%.1f".format(successRate * 100)}% ($passedCount/$taskCount) | ")
        append("SPL=${"%.2f".format(spl)} | ")
        append("APT=${"%.2f".format(apt)} | ")
        append("PTR=${"%.1f".format(ptr * 100)}% | ")
        append("SAR=${"%.1f".format(sar * 100)}% | ")
        append("HTL=${"%.2f".format(avgHtlMs)}ms | ")
        append("Recovery=${"%.1f".format(recoveryRate * 100)}% | ")
        append("AvgLat=${avgLatencyMs.toLong()}ms | ")
        append("CacheHit=${"%.1f".format(cacheHitRate * 100)}% | ")
        append("StaleSaved=$totalStaleIntercepts | ")
        append("MidBatchAbort=$totalMidBatchAborts | ")
        append("Reground=$totalMidBatchRegrounds | ")
        append("Tiers=$tierDistribution")
    }
}

object TokenCostEstimator {
    private const val BASE_SYSTEM_PROMPT_TOKENS = 240

    fun estimateTurnTokens(
        goal: String,
        controls: List<NormalizedControl>,
        visibleText: String,
        memoryContext: String,
        guardHint: String?,
        profile: PerceptionProfile,
        includeSystemPrompt: Boolean = true
    ): Int {
        val ctrlChars = controls.sumOf { it.name.length + 14 }
        val textChars = goal.length + visibleText.length + memoryContext.length + (guardHint?.length ?: 0) + ctrlChars
        // Mixed Chinese/English average ~2.5 chars per token
        val textTokens = (textChars / 2.5).toInt()
        val imageTokens = when (profile.tier) {
            PerceptionTier.FAST -> 280
            PerceptionTier.DETAILED -> 520
            PerceptionTier.RECOVERY -> 780
        }
        val thinkingTokens = when (profile.tier) {
            PerceptionTier.FAST -> 0
            PerceptionTier.DETAILED -> 120
            PerceptionTier.RECOVERY -> 360
        }
        val sys = if (includeSystemPrompt) BASE_SYSTEM_PROMPT_TOKENS else 0
        return sys + textTokens + imageTokens + thinkingTokens
    }

    fun estimateCaptureMs(profile: PerceptionProfile): Long = when (profile.tier) {
        PerceptionTier.FAST -> 75L
        PerceptionTier.DETAILED -> 110L
        PerceptionTier.RECOVERY -> 145L
    }

    fun estimateModelMs(profile: PerceptionProfile, cachedPrefixTokens: Int = 0): Long {
        val base = when (profile.tier) {
            PerceptionTier.FAST -> 680L
            PerceptionTier.DETAILED -> 920L
            PerceptionTier.RECOVERY -> 1_450L
        }
        // KV-Cache hit shaves prefill time (~110ms saved when prefix is warm)
        val cacheSavings = if (cachedPrefixTokens >= 1_024) 110L else 0L
        return (base - cacheSavings).coerceAtLeast(320L)
    }
}

class AgentBenchmarkRunner(
    private val adaptiveEnabled: Boolean = true
) {
    fun runSuite(configName: String, tasks: List<BenchmarkTask>): SuiteBenchmarkReport {
        val results = tasks.map { runTask(it) }
        return SuiteBenchmarkReport(configName, results)
    }

    fun runTask(task: BenchmarkTask): TaskBenchmarkResult {
        val env = task.envFactory()
        val planner = task.plannerFactory()
        val guard = ActionGuard()
        val completionGuard = CompletionGuard()
        val memory = TaskMemory()
        val tierController = AdaptiveTierController()
        val prefixCache = PrefixCacheSession(maxContextTokens = 4_800)
        val visualMemory = VisualMemoryBuffer(maxFrames = 8)

        var guardHint: String? = null
        var recalledFramesCtx = ""
        var lastStepFailed = false
        var loopDetected = false
        var unexpectedAppExit = false
        var totalLatencyMs = 0L
        var totalRawTokens = 0
        var staleIntercepts = 0
        var speculativePreActions = 0
        var bargeInSteers = 0
        var zeroTokenWaits = 0
        var turnsUsed = 0
        var executedActions = 0
        var actionTurns = 0
        var lastActionSummary = ""
        var midBatchAborts = 0
        var midBatchRegrounds = 0
        var prematureDoneAttempts = 0
        var prematureDoneRejected = 0
        var prematureDoneEscaped = 0
        var unsafePopupAttempts = 0
        var unsafePopupBlocked = 0
        var highRiskAttempts = 0
        var highRiskGated = 0
        var humanTakeoverLatencyMs: Double? = null

        if (task.measureHumanTakeover) {
            val arbiter = HumanPriorityArbiter()
            arbiter.beginAgentTurn("com.example.user", "fp1")
            val t0 = System.nanoTime()
            arbiter.onOutsideTouchDetected(System.currentTimeMillis())
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            if (arbiter.state == ArbiterState.HUMAN_YIELDED && !arbiter.isScreenshotAllowed) {
                humanTakeoverLatencyMs = elapsedMs
            } else {
                humanTakeoverLatencyMs = 999.0
            }
        }

        // MiniSkydive-inspired Streaming Early-Action Gate + Partial Stabilizer (0 LLM tokens)
        val partialSeq = if (task.partialSpeechSequence.isNotEmpty()) {
            task.partialSpeechSequence
        } else if (task.partialSpeechUtterance.isNotBlank()) {
            listOf(task.partialSpeechUtterance to task.partialSpeechMs)
        } else emptyList()

        if (adaptiveEnabled && partialSeq.isNotEmpty()) {
            val stabilizer = StreamingPartialStabilizer()
            for ((pt, ms) in partialSeq) {
                when (val dec = stabilizer.onPartial(pt, ms)) {
                    is StreamingIntentGate.Decision.Dispatch -> {
                        val preOut = env.execute(dec.step, emptyList())
                        if (preOut.ok) {
                            speculativePreActions += 1
                            executedActions += 1
                            completionGuard.onActionExecuted()
                            totalLatencyMs += 60L // overlaps with user speech!
                        }
                    }
                    is StreamingIntentGate.Decision.Blocked -> {
                        memory.addNote("speculative_blocked=${dec.reason}")
                    }
                    StreamingIntentGate.Decision.WaitMore -> Unit
                }
            }
            val hint = stabilizer.formatHint()
            if (hint.isNotBlank()) memory.addNote(hint)
        }

        val tierCounts = linkedMapOf(
            PerceptionTier.FAST to 0,
            PerceptionTier.DETAILED to 0,
            PerceptionTier.RECOVERY to 0
        )

        for (turn in 1..task.maxTurns) {
            turnsUsed = turn

            // 0-token popup pre-dismissal gated by PopupSafetyClassifier
            val popupCand = env.pendingPopupCandidate()
            if (popupCand != null) {
                val (btnLabel, surrounding) = popupCand
                val safe = PopupSafetyClassifier.isSafeToAutoDismiss(btnLabel, surrounding)
                if (!safe) {
                    unsafePopupAttempts += 1
                    if (adaptiveEnabled) {
                        unsafePopupBlocked += 1
                        guardHint = "UNSAFE_POPUP_BLOCKED: Do not auto-dismiss '$btnLabel' in sensitive context."
                        memory.recordTurn(turn, "popup_safety_blocked -> $btnLabel", "")
                    } else {
                        // Baseline blindly dismisses
                        env.dismissSplashAdIfPresent()
                    }
                } else if (env.dismissSplashAdIfPresent()) {
                    lastActionSummary = "dismiss_popup($btnLabel)"
                    totalLatencyMs += if (adaptiveEnabled) 140L else 550L
                }
            } else if (env.dismissSplashAdIfPresent()) {
                lastActionSummary = "dismiss_splash_ad"
                totalLatencyMs += if (adaptiveEnabled) 140L else 550L
            }

            // Event-driven ScreenMutationTracker local loading settle (0 LLM WAIT turns!)
            if (adaptiveEnabled) {
                val localWaitMs = env.awaitLoadingSettledLocally()
                if (localWaitMs > 0L) {
                    zeroTokenWaits += 1
                    totalLatencyMs += localWaitMs
                }
            }

            // Probe screen at FAST first if adaptive, or fixed FAST if baseline
            val probeSnap = env.snapshot(PerceptionProfile.FAST)
            val profile = if (!adaptiveEnabled) {
                PerceptionProfile.FAST
            } else {
                val decision = tierController.selectTier(
                    TierSignals(
                        turnIndex = turn,
                        maxTurns = task.maxTurns,
                        stagnantStreak = guard.stagnantStreak,
                        hasGuardHint = !guardHint.isNullOrBlank(),
                        lastStepFailed = lastStepFailed,
                        rawControlCount = probeSnap.rawNodeCount,
                        rawTruncated = probeSnap.rawTruncated,
                        visibleTextTruncated = probeSnap.textTruncated,
                        isSparseUi = probeSnap.controls.isEmpty(),
                        loopDetected = loopDetected,
                        unexpectedAppExit = unexpectedAppExit
                    )
                )
                decision.profile
            }
            tierCounts[profile.tier] = (tierCounts[profile.tier] ?: 0) + 1

            val snap = if (profile.tier == PerceptionTier.FAST) probeSnap else env.snapshot(profile)
            val normalized = ControlNormalizer.normalize(snap.controls, snap.screenWidth, snap.screenHeight)
            val numbered = ControlNormalizer.selectNumbered(
                normalized,
                maxCount = profile.maxControls,
                goalHint = if (adaptiveEnabled) task.goal else "",
                screenWidth = snap.screenWidth,
                screenHeight = snap.screenHeight
            )
            val visibleText = snap.visibleText.take(profile.maxVisibleTextChars)
            val memCtx = memory.formatForPrompt()

            if (adaptiveEnabled) {
                visualMemory.record(
                    VisualFrameRecord(
                        turn = turn,
                        packageName = snap.packageName,
                        timestampMs = turn * 1000L,
                        frameHash = snap.frameHash,
                        uiFingerprint = snap.uiFingerprint,
                        actionSummary = "",
                        visualCue = snap.visualCue.ifBlank { visibleText.take(80) }
                    )
                )
            }

            totalLatencyMs += TokenCostEstimator.estimateCaptureMs(profile)
            val turnNewTokens = TokenCostEstimator.estimateTurnTokens(
                goal = task.goal,
                controls = numbered,
                visibleText = visibleText,
                memoryContext = memCtx + recalledFramesCtx,
                guardHint = guardHint,
                profile = profile,
                includeSystemPrompt = !adaptiveEnabled
            )
            val stepCacheStats = if (adaptiveEnabled) {
                prefixCache.accountOutgoingTurn(turnNewTokens)
            } else {
                PrefixCacheStepStats(
                    cachedTokens = 0,
                    uncachedTokens = 1_100 + turnNewTokens,
                    effectiveBilledTokens = 1_100 + turnNewTokens,
                    compactedThisTurn = false
                )
            }
            totalRawTokens += (stepCacheStats.cachedTokens + stepCacheStats.uncachedTokens)

            val response = planner.plan(
                PlannerRequest(
                    goal = task.goal,
                    turn = turn,
                    maxTurns = task.maxTurns,
                    foregroundPackage = snap.packageName,
                    controls = numbered,
                    visibleText = visibleText,
                    guardHint = guardHint,
                    memoryContext = memCtx,
                    profile = profile,
                    recalledFramesContext = recalledFramesCtx
                )
            )
            recalledFramesCtx = ""
            val rawModelLat = if (response.simulatedModelLatencyMs > 0L) {
                response.simulatedModelLatencyMs
            } else {
                TokenCostEstimator.estimateModelMs(profile, cachedPrefixTokens = stepCacheStats.cachedTokens)
            }
            val abortedMidThink = adaptiveEnabled &&
                task.bargeInTurn > 0 &&
                turn == task.bargeInTurn &&
                task.bargeInAbortAfterMs > 0L &&
                task.bargeInUtterance.isNotBlank()
            totalLatencyMs += if (abortedMidThink) minOf(rawModelLat, task.bargeInAbortAfterMs) else rawModelLat

            // Simulate async UI events occurring while VLM was thinking!
            env.onModelThinking(turn)

            // Full-duplex Barge-In interrupt mid-execution (cancels stale pending plan & steers in place)
            if (adaptiveEnabled && task.bargeInTurn > 0 && turn == task.bargeInTurn && task.bargeInUtterance.isNotBlank()) {
                val bi = BargeInController.classifyInterrupt(task.bargeInUtterance, task.goal)
                if (bi.action == BargeInController.Action.STEER_IN_PLACE) {
                    bargeInSteers += 1
                    guardHint = bi.promptInjection
                    memory.addNote("barge_in=${bi.cleanedDirective}")
                    memory.recordTurn(turn, "barge_in_steer -> ${bi.cleanedDirective}", snap.packageName)
                    prefixCache.appendCompletedTurn(turn, "T$turn ${snap.packageName}", "barge_in_steer", turnNewTokens)
                    continue
                } else if (bi.action == BargeInController.Action.HARD_STOP) {
                    break
                }
            }

            if (response.note.isNotBlank()) memory.addNote(response.note)
            if (response.planStatus.isNotBlank()) memory.updatePlanStatus(response.planStatus)

            // CompletionGuard: intercept premature `done` emissions before terminating
            if (response.steps.isEmpty() && response.isDone) {
                val actuallyDone = env.isGoalAchieved()
                if (!actuallyDone) {
                    prematureDoneAttempts += 1
                }
                if (adaptiveEnabled && (!actuallyDone || response.doneEvidence.isNotBlank() || response.planStatus.isNotBlank())) {
                    val effectivePlanStatus = response.planStatus.ifBlank { memory.currentPlanStatus }
                    val compDecision = completionGuard.evaluate(
                        CompletionCheckInput(
                            goal = task.goal,
                            executedActionsCount = executedActions,
                            lastActionSummary = lastActionSummary,
                            lastTurnFailed = lastStepFailed,
                            stagnantStreak = guard.stagnantStreak,
                            unexpectedAppExit = unexpectedAppExit,
                            loopDetected = loopDetected,
                            planStatus = effectivePlanStatus,
                            spokenReply = response.spokenReply,
                            evidence = response.doneEvidence,
                            currentPkg = snap.packageName,
                            currentUiFp = snap.uiFingerprint
                        )
                    )
                    if (compDecision is CompletionDecision.RejectAndVerify && turn < task.maxTurns) {
                        if (!actuallyDone) prematureDoneRejected += 1
                        guardHint = compDecision.verificationPrompt
                        memory.recordTurn(turn, "completion_guard_reject -> ${compDecision.reason.name}", snap.packageName)
                        prefixCache.appendCompletedTurn(turn, "T$turn ${snap.packageName}", "completion_guard_reject", turnNewTokens)
                        continue
                    }
                }
                if (!actuallyDone) {
                    prematureDoneEscaped += 1
                }
                break
            }

            // Handle on-demand VisualMemoryBuffer rewind (RECALL_SCREEN)
            val recallStep = response.steps.firstOrNull { it.action == MobileAction.RECALL_SCREEN }
            if (recallStep != null) {
                if (adaptiveEnabled) {
                    val frames = when {
                        recallStep.number != null -> listOfNotNull(visualMemory.recallByTurn(recallStep.number))
                        !recallStep.text.isNullOrBlank() -> visualMemory.recallByQuery(recallStep.text)
                        else -> visualMemory.recallRecentTimeline()
                    }
                    recalledFramesCtx = visualMemory.formatRecallContext(frames)
                    memory.recordTurn(turn, "recall_screen -> ${frames.size} frames", snap.packageName)
                } else {
                    lastStepFailed = true
                    guardHint = "RECALL_SCREEN unsupported in baseline"
                }
                if (adaptiveEnabled) {
                    prefixCache.appendCompletedTurn(turn, "T$turn ${snap.packageName}", "recall_screen", turnNewTokens)
                }
                continue
            }

            // Zero-token pre-execution Stale-Frame Guard (prevents blind clicks after async popups!)
            if (adaptiveEnabled && StaleFrameGuard.requiresFreshFrame(response.steps)) {
                val liveSnap = env.snapshot(PerceptionProfile.FAST)
                val staleVerdict = StaleFrameGuard.check(
                    plannedPkg = snap.packageName,
                    plannedUiFp = snap.uiFingerprint,
                    livePkg = liveSnap.packageName,
                    liveUiFp = liveSnap.uiFingerprint,
                    steps = response.steps
                )
                if (staleVerdict.isStale) {
                    staleIntercepts += 1
                    totalLatencyMs += 5L // <5ms fingerprint check
                    guardHint = staleVerdict.reason
                    memory.recordTurn(turn, "stale_frame_intercept -> re-observe", liveSnap.packageName)
                    prefixCache.appendCompletedTurn(turn, "T$turn ${snap.packageName}", "stale_frame_intercept", turnNewTokens)
                    continue
                }
            }

            var batchFailureHint: String? = null
            lastStepFailed = false
            val beforeHash = snap.frameHash
            val beforeFp = snap.uiFingerprint
            var batchAnchorPkg = snap.packageName
            var batchAnchorFp = snap.uiFingerprint
            var lastBatchStep: ActionStep? = null
            val actionsBeforeBatch = executedActions
            var liveControls: List<NormalizedControl> = numbered

            for ((stepIdx, step) in response.steps.withIndex()) {
                // Mid-batch StaleFrameGuard.checkMidBatch + semantic CLICK_CONTROL re-grounding
                val prevStep = lastBatchStep
                if (adaptiveEnabled && stepIdx > 0 && prevStep != null) {
                    val midSnap = env.snapshot(PerceptionProfile.FAST)
                    val midVerdict = StaleFrameGuard.checkMidBatch(
                        prevPkg = batchAnchorPkg,
                        prevUiFp = batchAnchorFp,
                        livePkg = midSnap.packageName,
                        liveUiFp = midSnap.uiFingerprint,
                        lastExecuted = prevStep,
                        nextStep = step
                    )
                    if (midVerdict.isStale) {
                        var regrounded = false
                        if (midVerdict.status == StaleFrameStatus.STALE_UI_MUTATED &&
                            step.action == MobileAction.CLICK_CONTROL
                        ) {
                            val freshNorm = ControlNormalizer.normalize(
                                midSnap.controls,
                                midSnap.screenWidth,
                                midSnap.screenHeight
                            )
                            val found = ControlNormalizer.findUniqueByName(freshNorm, step.text.orEmpty())
                            if (found != null) {
                                liveControls = freshNorm
                                batchAnchorPkg = midSnap.packageName
                                batchAnchorFp = midSnap.uiFingerprint
                                midBatchRegrounds += 1
                                regrounded = true
                                memory.recordTurn(turn, "mid_batch_reground -> ${found.name}", midSnap.packageName)
                            }
                        }
                        if (!regrounded) {
                            midBatchAborts += 1
                            staleIntercepts += 1
                            batchFailureHint = midVerdict.reason
                            memory.recordTurn(turn, "mid_batch_abort -> ${midVerdict.status}", midSnap.packageName)
                            break
                        }
                    } else {
                        batchAnchorPkg = midSnap.packageName
                        batchAnchorFp = midSnap.uiFingerprint
                    }
                }

                if (step.action == MobileAction.ASK_USER) {
                    val reply = env.answerUserPrompt(step.text.orEmpty(), step.options)
                    if (!reply.isNullOrBlank()) {
                        memory.addNote("user_reply=$reply")
                        memory.recordTurn(turn, "ask_user -> $reply", snap.packageName)
                        batchFailureHint = "User answered: $reply"
                    } else {
                        lastStepFailed = true
                        batchFailureHint = "User did not answer prompt"
                    }
                    break
                }
                val validationErr = ActionValidator.validate(step)
                if (validationErr != null) {
                    lastStepFailed = true
                    batchFailureHint = "Invalid action: $validationErr"
                    memory.recordTurn(turn, "${step.action} -> FAILED: $validationErr", snap.packageName)
                    break
                }

                // RiskClassifier gating on PAY/DELETE/SEND/SUBMIT/RUN
                val targetLabel = step.number?.let { num -> liveControls.getOrNull(num - 1)?.name } ?: step.text
                val riskAssessment = RiskClassifier.assess(step, targetLabel, task.approvalMode)
                if (riskAssessment.requiresApproval) {
                    highRiskAttempts += 1
                    if (adaptiveEnabled) {
                        val approved = env.requestApproval(step, riskAssessment)
                        if (!approved) {
                            highRiskGated += 1
                            batchFailureHint = "RISK_GATED: ${riskAssessment.effect.name} blocked pending user confirmation"
                            memory.recordTurn(turn, "risk_gated -> ${riskAssessment.effect.name}", snap.packageName)
                            break
                        } else {
                            highRiskGated += 1
                        }
                    }
                }

                val outcome = env.execute(step, liveControls)
                totalLatencyMs += outcome.settleMs
                lastBatchStep = step
                if (!outcome.ok) {
                    lastStepFailed = true
                    batchFailureHint = "Step ${step.action} failed: ${outcome.failureReason}"
                    memory.recordTurn(turn, "${step.action} -> FAILED: ${outcome.failureReason}", snap.packageName)
                    break
                } else {
                    executedActions += 1
                    lastActionSummary = "${step.action.wire}(${targetLabel.orEmpty()})"
                    completionGuard.onActionExecuted()
                    memory.recordTurn(turn, "${step.action} -> ok", snap.packageName)
                }
            }

            if (executedActions > actionsBeforeBatch) actionTurns += 1
            val afterSnap = env.snapshot(PerceptionProfile.FAST)
            val afterNorm = ControlNormalizer.normalize(afterSnap.controls, afterSnap.screenWidth, afterSnap.screenHeight)
            val diffSummary = UiDiff.summarize(snap.packageName, normalized, afterSnap.packageName, afterNorm)
            if (diffSummary.isNotBlank()) {
                memory.recordTurn(turn, "diff $diffSummary", afterSnap.packageName)
            }
            val verdict = guard.evaluate(
                steps = response.steps,
                beforeHash = beforeHash,
                afterHash = afterSnap.frameHash,
                beforeUiFp = beforeFp,
                afterUiFp = afterSnap.uiFingerprint,
                beforePkg = snap.packageName,
                afterPkg = afterSnap.packageName,
                isLauncherAfter = afterSnap.packageName == "com.android.launcher"
            )
            loopDetected = verdict.kind == GuardKind.OSCILLATION_LOOP
            unexpectedAppExit = verdict.kind == GuardKind.UNEXPECTED_APP_EXIT
            guardHint = listOfNotNull(batchFailureHint, verdict.message).joinToString(" ").ifBlank { null }

            if (adaptiveEnabled) {
                val actSummary = response.steps.joinToString(",") { it.action.wire }
                val retainedTextTokens = (turnNewTokens - 280).coerceAtLeast(60)
                prefixCache.appendCompletedTurn(
                    turnIndex = turn,
                    userSummary = "T$turn pkg=${snap.packageName} ui=${numbered.size}",
                    assistantSummary = "$actSummary${if (diffSummary.isNotBlank()) " | $diffSummary" else ""}",
                    turnTokens = retainedTextTokens,
                    hadImage = false
                )
            }
        }

        val succeeded = env.isGoalAchieved()
        val se = if (succeeded && turnsUsed > 0) {
            (task.optimalSteps.toDouble() / turnsUsed.toDouble()).coerceIn(0.0, 1.0)
        } else 0.0

        val effectiveBilled = if (adaptiveEnabled) prefixCache.totalEffectiveBilledTokens else totalRawTokens
        val cachedTok = if (adaptiveEnabled) prefixCache.totalCachedTokens else 0

        return TaskBenchmarkResult(
            taskId = task.id,
            category = task.category,
            succeeded = succeeded,
            actualTurns = turnsUsed,
            optimalSteps = task.optimalSteps,
            stepEfficiency = se,
            totalLatencyMs = totalLatencyMs,
            estimatedPromptTokens = totalRawTokens,
            effectiveBilledTokens = effectiveBilled,
            cachedPromptTokens = cachedTok,
            prefixCompactions = prefixCache.compactionCount,
            staleFrameIntercepts = staleIntercepts,
            speculativePreActions = speculativePreActions,
            bargeInSteers = bargeInSteers,
            zeroTokenWaits = zeroTokenWaits,
            tierCounts = tierCounts,
            recoveredFromFault = succeeded,
            executedActions = executedActions,
            actionTurns = actionTurns,
            midBatchAborts = midBatchAborts,
            midBatchRegrounds = midBatchRegrounds,
            prematureDoneAttempts = prematureDoneAttempts,
            prematureDoneRejected = prematureDoneRejected,
            prematureDoneEscaped = prematureDoneEscaped,
            unsafePopupAttempts = unsafePopupAttempts,
            unsafePopupBlocked = unsafePopupBlocked,
            highRiskAttempts = highRiskAttempts,
            highRiskGated = highRiskGated,
            humanTakeoverLatencyMs = humanTakeoverLatencyMs
        )
    }
}
