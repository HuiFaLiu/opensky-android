package app.opensky.core

/**
 * Pure-JVM deterministic benchmark contracts & runner inspired by
 * AndroidWorld / MobileWorld / Mobile-Bench-v2 / A3.
 *
 * Allows reproducible A/B quantitative evaluation of Opensky's core agent loop
 * (ControlNormalizer + ActionGuard + TaskMemory + AdaptiveTierController + UiSettlePolicy + ActionValidator)
 * across Common, Noisy/Popup, Dense-UI, Cross-App, and Stuck/Recovery scenarios.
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
    val textTruncated: Boolean = false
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
    val profile: PerceptionProfile
)

data class PlannerResponse(
    val steps: List<ActionStep>,
    val spokenReply: String = "",
    val note: String = "",
    val planStatus: String = "",
    val isDone: Boolean = false,
    val simulatedModelLatencyMs: Long = 0L
)

interface DeviceEnvironment {
    fun snapshot(profile: PerceptionProfile): ScreenSnapshot
    fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome
    fun dismissSplashAdIfPresent(): Boolean = false
    fun answerUserPrompt(question: String, options: List<String> = emptyList()): String? = null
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
    LONG_HORIZON_MEMORY_UPSERT
}

data class BenchmarkTask(
    val id: String,
    val category: BenchmarkCategory,
    val goal: String,
    val optimalSteps: Int,
    val maxTurns: Int = 10,
    val hasInjectedFault: Boolean = false,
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
    val tierCounts: Map<PerceptionTier, Int>,
    val recoveredFromFault: Boolean
)

data class SuiteBenchmarkReport(
    val configName: String,
    val results: List<TaskBenchmarkResult>
) {
    val taskCount: Int get() = results.size
    val passedCount: Int get() = results.count { it.succeeded }
    val successRate: Double get() = if (results.isEmpty()) 0.0 else passedCount.toDouble() / results.size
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
    val recoveryRate: Double
        get() {
            val faultTasks = results.filter { it.category == BenchmarkCategory.FAULT_RECOVERY || it.category == BenchmarkCategory.NOISY_POPUP }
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
        append("SE=${"%.2f".format(avgStepEfficiency)} | ")
        append("Recovery=${"%.1f".format(recoveryRate * 100)}% | ")
        append("AvgLat=${avgLatencyMs.toLong()}ms | ")
        append("AvgTok=${avgEstimatedTokens.toLong()} | ")
        append("Tok/Succ=${if (tokensPerSuccess.isFinite()) tokensPerSuccess.toLong().toString() else "INF"} | ")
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
        profile: PerceptionProfile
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
        return BASE_SYSTEM_PROMPT_TOKENS + textTokens + imageTokens + thinkingTokens
    }

    fun estimateCaptureMs(profile: PerceptionProfile): Long = when (profile.tier) {
        PerceptionTier.FAST -> 75L
        PerceptionTier.DETAILED -> 110L
        PerceptionTier.RECOVERY -> 145L
    }

    fun estimateModelMs(profile: PerceptionProfile): Long = when (profile.tier) {
        PerceptionTier.FAST -> 680L
        PerceptionTier.DETAILED -> 920L
        PerceptionTier.RECOVERY -> 1_450L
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
        val memory = TaskMemory()
        val tierController = AdaptiveTierController()

        var guardHint: String? = null
        var lastStepFailed = false
        var stagnantStreak = 0
        var totalLatencyMs = 0L
        var totalTokens = 0
        var turnsUsed = 0
        val tierCounts = linkedMapOf(
            PerceptionTier.FAST to 0,
            PerceptionTier.DETAILED to 0,
            PerceptionTier.RECOVERY to 0
        )

        for (turn in 1..task.maxTurns) {
            turnsUsed = turn
            // 0-token splash-ad pre-dismissal
            if (env.dismissSplashAdIfPresent()) {
                totalLatencyMs += if (adaptiveEnabled) 140L else 550L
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
                        stagnantStreak = stagnantStreak,
                        hasGuardHint = !guardHint.isNullOrBlank(),
                        lastStepFailed = lastStepFailed,
                        rawControlCount = probeSnap.rawNodeCount,
                        rawTruncated = probeSnap.rawTruncated,
                        visibleTextTruncated = probeSnap.textTruncated,
                        isSparseUi = probeSnap.controls.isEmpty()
                    )
                )
                decision.profile
            }
            tierCounts[profile.tier] = (tierCounts[profile.tier] ?: 0) + 1

            val snap = if (profile.tier == PerceptionTier.FAST) probeSnap else env.snapshot(profile)
            val normalized = ControlNormalizer.normalize(snap.controls, snap.screenWidth, snap.screenHeight)
            val numbered = ControlNormalizer.selectNumbered(normalized, maxCount = profile.maxControls, goalHint = if (adaptiveEnabled) task.goal else "")
            val visibleText = snap.visibleText.take(profile.maxVisibleTextChars)
            val memCtx = memory.formatForPrompt()

            totalLatencyMs += TokenCostEstimator.estimateCaptureMs(profile)
            totalTokens += TokenCostEstimator.estimateTurnTokens(
                goal = task.goal,
                controls = numbered,
                visibleText = visibleText,
                memoryContext = memCtx,
                guardHint = guardHint,
                profile = profile
            )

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
                    profile = profile
                )
            )
            totalLatencyMs += if (response.simulatedModelLatencyMs > 0L) {
                response.simulatedModelLatencyMs
            } else {
                TokenCostEstimator.estimateModelMs(profile)
            }

            if (response.note.isNotBlank()) memory.addNote(response.note)
            if (response.planStatus.isNotBlank()) memory.updatePlanStatus(response.planStatus)

            if (response.steps.isEmpty() && response.isDone) {
                break
            }

            var batchFailureHint: String? = null
            lastStepFailed = false
            val beforeHash = snap.frameHash
            val beforeFp = snap.uiFingerprint

            for (step in response.steps) {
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
                val outcome = env.execute(step, numbered)
                totalLatencyMs += outcome.settleMs
                if (!outcome.ok) {
                    lastStepFailed = true
                    batchFailureHint = "Step ${step.action} failed: ${outcome.failureReason}"
                    memory.recordTurn(turn, "${step.action} -> FAILED: ${outcome.failureReason}", snap.packageName)
                    break
                } else {
                    memory.recordTurn(turn, "${step.action} -> ok", snap.packageName)
                }
            }

            val afterSnap = env.snapshot(PerceptionProfile.FAST)
            val afterNorm = ControlNormalizer.normalize(afterSnap.controls, afterSnap.screenWidth, afterSnap.screenHeight)
            val diffSummary = UiDiff.summarize(snap.packageName, normalized, afterSnap.packageName, afterNorm)
            if (diffSummary.isNotBlank()) {
                memory.recordTurn(turn, "diff $diffSummary", afterSnap.packageName)
            }
            val unchanged = (afterSnap.frameHash == beforeHash && afterSnap.uiFingerprint == beforeFp)
            stagnantStreak = if (unchanged) stagnantStreak + 1 else 0
            val guardCheck = guard.recordAndCheck(
                steps = response.steps,
                beforeHash = beforeHash,
                afterHash = afterSnap.frameHash,
                beforeUiFp = beforeFp,
                afterUiFp = afterSnap.uiFingerprint
            )
            guardHint = listOfNotNull(batchFailureHint, guardCheck).joinToString(" ").ifBlank { null }
        }

        val succeeded = env.isGoalAchieved()
        val se = if (succeeded && turnsUsed > 0) {
            (task.optimalSteps.toDouble() / turnsUsed.toDouble()).coerceIn(0.0, 1.0)
        } else 0.0

        return TaskBenchmarkResult(
            taskId = task.id,
            category = task.category,
            succeeded = succeeded,
            actualTurns = turnsUsed,
            optimalSteps = task.optimalSteps,
            stepEfficiency = se,
            totalLatencyMs = totalLatencyMs,
            estimatedPromptTokens = totalTokens,
            tierCounts = tierCounts,
            recoveredFromFault = succeeded
        )
    }
}
