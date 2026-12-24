package app.opensky.core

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
    var activeZoom: ZoomRegion? = null
    var returnedFromZoom: Boolean = false
    var zoomCount: Int = 0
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

    /** Resets transient loop/recovery signals after ASK_USER, barge-in, or human-yield resume. */
    fun resetRecoverySignals(keepGuardHint: String? = null) {
        actionGuard.reset()
        completionGuard.reset()
        forceDetailedVerifyNextTurn = false
        lastSettledControls = emptyList()
        activeZoom = null
        returnedFromZoom = false
        recalledFramesHint = ""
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
