package app.opensky.core

import java.util.concurrent.CopyOnWriteArrayList

data class GoalPatch(
    val epoch: Long,
    val kind: GoalPatchKind,
    val rawText: String,
    val cleanedText: String,
    val timestampMs: Long
)

/**
 * Consolidates all mutable per-task execution state previously scattered across AgentOrchestrator,
 * ensuring ASK_USER, barge-in steering, and human-yield resume reset recovery counters cleanly
 * without leaking consecutiveEmptyPlans across interrupts (B-01 fix).
 */
class TaskSessionState(
    val goal: String,
    val maxTurns: Int,
    val taskMemory: TaskMemory = TaskMemory(),
    val prefixCache: PrefixCacheSession = PrefixCacheSession(),
    val visualMemory: VisualMemoryBuffer = VisualMemoryBuffer(maxFrames = 8),
    val actionGuard: ActionGuard = ActionGuard(),
    val completionGuard: CompletionGuard = CompletionGuard(),
    val tierController: AdaptiveTierController = AdaptiveTierController()
) {
    val originalGoal: String = goal
    @Volatile var steerEpoch: Long = 0L
    private val goalPatches = CopyOnWriteArrayList<GoalPatch>()
    private val steerLock = Any()

    var activeZoom: ZoomRegion? = null
    var returnedFromZoom: Boolean = false
    var zoomCount: Int = 0
    var recallCount: Int = 0
    var guardHint: String? = null
    var recalledFramesHint: String = ""
    var consecutiveEmptyPlans: Int = 0
    var consecutiveNoOpTaps: Int = 0
    var executedActionsCount: Int = 0
    var lastActionSummary: String = ""
    var lastExecutedAction: MobileAction? = null
    var previousObservedPkg: String = ""
    var previousObservedText: String = ""
    var forceDetailedVerifyNextTurn: Boolean = false
    var lastSettledPkg: String = ""
    var lastSettledFp: Long = 0L
    var lastSettledAtMs: Long = 0L
    var lastSettledControls: List<NormalizedControl> = emptyList()
    var appNotFoundLastTurn: Boolean = false
    var lastTurnFailed: Boolean = false
    var loopDetected: Boolean = false
    var unexpectedAppExit: Boolean = false
    var peakTier: PerceptionTier = PerceptionTier.FAST
    var lastSpoken: String = ""
    var lastNumberedControls: List<NormalizedControl> = emptyList()
    @Volatile var pendingBargeInHint: String? = null
    @Volatile var humanYielded: Boolean = false
    var completedNormally: Boolean = false
    var lastTurnIndex: Int = 0
    val stepHistory: MutableList<String> = mutableListOf()
    val executedInCurrentStream: MutableList<ActionStep> = mutableListOf()

    @Volatile private var cachedMemoryGoal: String = ""
    @Volatile private var cachedMemoryEpoch: Long = -1L
    @Volatile private var cachedMemoryTail: String? = null

    fun getCachedMemoryRecall(goal: String, steerEpoch: Int): String? =
        getCachedMemoryRecall(goal, steerEpoch.toLong())

    fun getCachedMemoryRecall(goal: String, steerEpoch: Long): String? {
        return if (cachedMemoryTail != null && cachedMemoryGoal == goal && cachedMemoryEpoch == steerEpoch) {
            cachedMemoryTail
        } else {
            null
        }
    }

    fun putCachedMemoryRecall(goal: String, steerEpoch: Int, tail: String) {
        putCachedMemoryRecall(goal, steerEpoch.toLong(), tail)
    }

    fun putCachedMemoryRecall(goal: String, steerEpoch: Long, tail: String) {
        cachedMemoryGoal = goal
        cachedMemoryEpoch = steerEpoch
        cachedMemoryTail = tail
    }

    fun invalidateMemoryRecallCache() {
        cachedMemoryGoal = ""
        cachedMemoryEpoch = -1L
        cachedMemoryTail = null
    }

    /**
     * Atomically advances [steerEpoch] and appends an incremental [GoalPatch].
     * Returns the new monotonic [steerEpoch].
     */
    fun applyGoalPatch(
        kind: GoalPatchKind,
        rawText: String,
        cleanedText: String = rawText,
        timestampMs: Long = System.currentTimeMillis()
    ): Long = synchronized(steerLock) {
        val nextEpoch = steerEpoch + 1L
        steerEpoch = nextEpoch
        invalidateMemoryRecallCache()
        val normalizedClean = cleanedText.trim().ifBlank { rawText.trim() }
        goalPatches.add(
            GoalPatch(
                epoch = nextEpoch,
                kind = kind,
                rawText = rawText,
                cleanedText = normalizedClean,
                timestampMs = timestampMs
            )
        )
        nextEpoch
    }

    /** Composes [originalGoal] with ordered incremental goal patches without dropping prior constraints. */
    fun effectiveGoal(): String {
        val active = goalPatches.filter { it.kind != GoalPatchKind.NONE && it.cleanedText.isNotBlank() }
        if (active.isEmpty()) return originalGoal
        return buildString {
            if (originalGoal.isNotBlank()) {
                append(originalGoal)
            }
            for (patch in active) {
                if (isNotEmpty()) append("；")
                val tag = when (patch.kind) {
                    GoalPatchKind.ADD_CONSTRAINT -> "补充"
                    GoalPatchKind.MODIFY_PARAM -> "修改"
                    GoalPatchKind.REPLACE_TARGET -> "替换"
                    GoalPatchKind.CANCEL -> "取消"
                    GoalPatchKind.PAUSE -> "暂停"
                    GoalPatchKind.NONE -> continue
                }
                append("[").append(tag).append("]").append(patch.cleanedText)
            }
        }
    }

    fun currentPatches(): List<GoalPatch> = goalPatches.toList()

    fun isEpochCurrent(epoch: Long): Boolean = steerEpoch == epoch

    /** Resets transient loop/recovery signals after ASK_USER, barge-in, or human-yield resume. */
    fun resetRecoverySignals(keepGuardHint: String? = null) {
        invalidateMemoryRecallCache()
        actionGuard.reset()
        completionGuard.reset()
        forceDetailedVerifyNextTurn = false
        lastSettledControls = emptyList()
        activeZoom = null
        returnedFromZoom = false
        recalledFramesHint = ""
        recallCount = 0
        loopDetected = false
        unexpectedAppExit = false
        lastTurnFailed = false
        consecutiveEmptyPlans = 0
        consecutiveNoOpTaps = 0
        appNotFoundLastTurn = false
        lastExecutedAction = null
        guardHint = keepGuardHint
    }

    fun consumeBargeInHint(): String? {
        val h = pendingBargeInHint
        pendingBargeInHint = null
        return h
    }

    fun clearStreamTurn() {
        executedInCurrentStream.clear()
    }
}

enum class TaskTerminationReason {
    COMPLETED,
    FAILED,
    CANCELLED,
    HUMAN_TAKEOVER,
    EXCEPTION
}

/**
 * Cross-run task continuity memory (15-minute TTL) so continuation commands like
 * "请继续" / "继续" / "重试" restore the original multi-step goal and prior progress
 * instead of starting a blind blank session after a recoverable failure or interrupt.
 */
data class LastTaskContext(
    val originalGoal: String,
    val terminationReason: TaskTerminationReason,
    val lastSummary: String,
    val completedSteps: List<String>,
    val visitedPackages: Set<String>,
    val memoryNotes: List<String>,
    val lastPackage: String,
    val lastTurnIndex: Int,
    val timestampMs: Long,
    val sessionState: TaskSessionState? = null
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = DEFAULT_TTL_MS): Boolean =
        (nowMs - timestampMs) > ttlMs

    fun isResumable(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = DEFAULT_TTL_MS): Boolean =
        originalGoal.isNotBlank() &&
            !isExpired(nowMs, ttlMs) &&
            terminationReason != TaskTerminationReason.COMPLETED

    fun formatResumeHint(userNote: String): String = buildString {
        append("[跨轮任务恢复] 原目标：").append(originalGoal).append("\n")
        append("上次结束原因：").append(terminationReason.name)
        if (lastSummary.isNotBlank()) append("（").append(lastSummary.take(120)).append("）")
        append("\n")
        if (completedSteps.isNotEmpty()) {
            append("已完成步骤（").append(completedSteps.size).append("）：")
            append(completedSteps.takeLast(8).joinToString(" -> ")).append("\n")
        }
        if (memoryNotes.isNotEmpty()) {
            append("已记录信息：").append(memoryNotes.takeLast(6).joinToString("；")).append("\n")
        }
        append("用户指令：").append(userNote).append("\n")
        append("请基于当前屏幕继续完成原目标剩余所有子步骤，不要重复已完成步骤，也不要把当前页面当成全新会话。")
    }

    companion object {
        const val DEFAULT_TTL_MS = 15L * 60L * 1000L
    }
}
