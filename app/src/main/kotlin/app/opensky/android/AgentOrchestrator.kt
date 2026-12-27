package app.opensky.android

import app.opensky.android.agent.McpJsonRpcClient
import app.opensky.android.agent.ProtocolFirstRouter
import app.opensky.android.agent.ProtocolRouteDecision
import app.opensky.android.agent.StepDescriber
import app.opensky.android.agent.StepExecutionPipeline
import app.opensky.android.agent.TurnObservationManager
import app.opensky.android.backend.ActionBackend
import app.opensky.android.backend.NativeA11yBackend
import app.opensky.android.backend.ShizukuActionBackend
import app.opensky.android.memory.MemoryStore
import app.opensky.android.memory.ReplayCachePersistence
import app.opensky.core.ActionJournal
import app.opensky.core.ActionStep
import app.opensky.core.ActionValidator
import app.opensky.core.AntiFakeExplainGuard
import app.opensky.core.AsrTextPostProcessor
import app.opensky.core.EpisodicMemoryIndex
import app.opensky.core.FullDuplexVoiceRouter
import app.opensky.core.StructuredTaskLedger
import app.opensky.core.GoalTemplateNormalizer
import app.opensky.core.MidFlightDecision
import app.opensky.core.ReplayControlFingerprint
import app.opensky.core.ReplayRoute
import app.opensky.core.ReplaySafetyGate
import app.opensky.core.TransitionEdge
import app.opensky.core.TransitionReplayCache
import app.opensky.core.ArbiterState
import app.opensky.core.BargeInController
import app.opensky.core.ActionLeaseKind
import app.opensky.core.CandidateActionCoder
import app.opensky.core.CompensationOp
import app.opensky.core.ConversationMemory
import app.opensky.core.DecodeProtocolMode
import app.opensky.core.DeltaFeedbackFormatter
import app.opensky.core.GuardSeverity
import app.opensky.core.HumanPriorityArbiter
import app.opensky.core.HumanYieldListener
import app.opensky.core.LocalCommandRouter
import app.opensky.core.LoopCorrectionAdvisor
import app.opensky.core.LoopIntervention
import app.opensky.core.MemoryFormatter
import app.opensky.core.MemoryRetriever
import app.opensky.core.MemorySource
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionTier
import app.opensky.core.PipelineEligibilityGate
import app.opensky.core.PlanOutcome
import app.opensky.core.RiskClassifier
import app.opensky.core.RiskEffect
import app.opensky.core.SavedWorkflow
import app.opensky.core.SessionGuard
import app.opensky.core.StaleFrameGuard
import app.opensky.core.StaleFrameStatus
import app.opensky.core.TakeoverReason
import app.opensky.core.TaskSessionState
import app.opensky.core.TierSignals
import app.opensky.core.ExecutionTier
import app.opensky.core.TurnLatencySample
import app.opensky.core.TurnLatencyTelemetry
import app.opensky.core.VisionSkipInput
import app.opensky.core.VisionSkipPolicy
import app.opensky.core.VoiceReplyMode
import app.opensky.core.WorkflowCommandKind
import app.opensky.core.ZoomMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Slim AgentOrchestrator (v3.0.3):
 *  - Single source of truth on TaskSessionState (taskMemory, actionGuard, tierController, prefixCache)
 *  - Properly wired ActionGuard.evaluate(), TaskMemory persistence, StaleFrameGuard, ZoomMapper, RECALL_SCREEN
 *  - Proper truncation retry hint + done-bundling protection
 */
class AgentOrchestrator(
    private val prefs: PrefsStore,
    private val aiClient: VisionAiClient,
    private val callbacks: OverlayCallbacks,
    private val voiceOutput: VoiceOutputManager? = null,
    private val backendOverride: ActionBackend? = null,
    private val memoryStore: MemoryStore? = null
) {
    val router = LocalCommandRouter()
    val latencyTelemetry = TurnLatencyTelemetry()
    private val protocolRouter = ProtocolFirstRouter(router, prefs, McpJsonRpcClient())
    private val conversationMemory = ConversationMemory(maxTurns = 12)
    private val sessionGuard = SessionGuard()
    private val actionJournal = ActionJournal()
    private val loopCorrectionAdvisor = LoopCorrectionAdvisor()
    private val fullDuplexVoiceRouter = FullDuplexVoiceRouter()
    private val episodicMemoryIndex = EpisodicMemoryIndex()
    private val structuredTaskLedger = StructuredTaskLedger()
    private val fallbackArbiter = HumanPriorityArbiter()
    private val observationManager = TurnObservationManager(prefs, callbacks)
    private val memoryRetriever = MemoryRetriever()
    private val transitionReplayCache = TransitionReplayCache(maxEntries = 256)
    @Volatile private var replayPersistence: ReplayCachePersistence? = null
    @Volatile private var replayCacheLoaded: Boolean = false
    @Volatile private var lazyMemoryStore: MemoryStore? = null
    @Volatile private var currentStableProfileFactIds: Set<String> = emptySet()

    private val activeBackend: ActionBackend by lazy {
        backendOverride ?: ShizukuActionBackend(
            enabledProvider = { prefs.shizukuBackendEnabled },
            fallback = NativeA11yBackend { OpenskyAccessibilityService.instance }
        )
    }
    private val pipeline: StepExecutionPipeline by lazy {
        StepExecutionPipeline(prefs, activeBackend, callbacks)
    }

    val humanPriorityArbiter: HumanPriorityArbiter
        get() = OpenskyAccessibilityService.instance?.humanPriorityArbiter ?: fallbackArbiter

    private var sessionState = TaskSessionState(goal = "", maxTurns = 10)
    @Volatile private var activeTurnIndex: Int = 0
    @Volatile var yieldListener: HumanYieldListener? = null
        set(value) {
            field = value
            fallbackArbiter.listener = value
            OpenskyAccessibilityService.instance?.humanPriorityArbiter?.listener = value
        }
    @Volatile private var running: Boolean = false
    @Volatile private var lastInputFromVoice: Boolean = false
    @Volatile private var speculativePreActionHint: String? = null
    @Volatile private var pendingBargeInInjection: String? = null
    @Volatile private var lastPausedGoal: String? = null
    @Volatile private var lastTaskContext: app.opensky.core.LastTaskContext? = null
    @Volatile private var lastTaskSessionState: TaskSessionState? = null
    @Volatile private var lastCompletedTaskContext: String = ""
    @Volatile private var activePlanJob: Job? = null
    @Volatile private var activeSpeculativeJob: Job? = null
    private val prewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionEpochCounter = java.util.concurrent.atomic.AtomicLong(0L)
    val currentSessionEpochId: Long get() = sessionEpochCounter.get()
    @Volatile private var voicePrewarmJob: Job? = null

    private val resumeExactPhrases = setOf(
        "继续", "接着做", "继续吧", "继续执行", "继续任务", "继续上一个任务",
        "执行上一个任务", "继续刚才的任务", "继续刚才的", "恢复任务", "恢复刚才的任务",
        "继续刚才", "接着刚才做", "重试", "再试一次", "重新执行", "重新试一下",
        "继续完成", "接着完成", "继续弄", "接着弄", "继续刚才那个", "继续上一个",
        "continue", "resume", "go on", "keep going", "retry", "try again"
    )

    fun isResumeIntent(rawInput: String): Boolean {
        var cleaned = router.stripGreeting(rawInput)
            .trim(' ', '，', '。', '！', '？', ',', '.', '!', '?')
            .lowercase()
        for (prefix in listOf("请帮我", "麻烦帮我", "帮我", "麻烦", "请")) {
            if (cleaned.startsWith(prefix) && cleaned.length > prefix.length) {
                cleaned = cleaned.removePrefix(prefix).trim()
            }
        }
        cleaned = cleaned.trimEnd('吧', '啊', '呀', '哦', '噢', '哈', '嘛', '了', ' ')
        return cleaned in resumeExactPhrases
    }

    private fun saveResumableContext(
        goal: String,
        reason: app.opensky.core.TaskTerminationReason,
        failureDetail: String = ""
    ) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty() || isResumeIntent(cleanGoal)) return
        lastPausedGoal = cleanGoal
        lastTaskSessionState = sessionState
        lastTaskContext = app.opensky.core.LastTaskContext(
            originalGoal = cleanGoal,
            terminationReason = reason,
            lastSummary = failureDetail.ifBlank { sessionState.lastActionSummary },
            completedSteps = sessionState.stepHistory.takeLast(8),
            visitedPackages = sessionState.taskMemory.visitedPackages(),
            memoryNotes = sessionState.taskMemory.allNotes(),
            lastPackage = sessionState.lastSettledPkg.ifBlank { sessionState.previousObservedPkg },
            lastTurnIndex = sessionState.lastTurnIndex,
            timestampMs = System.currentTimeMillis(),
            sessionState = sessionState
        )
    }

    private fun syncRuntimeBindings(svc: OpenskyAccessibilityService?) {
        val listener = yieldListener
        val touchEnabled = prefs.humanFirstEnabled
        fallbackArbiter.listener = listener
        fallbackArbiter.touchYieldEnabled = touchEnabled
        if (svc != null) {
            svc.humanPriorityArbiter.listener = listener
            svc.humanPriorityArbiter.touchYieldEnabled = touchEnabled
            svc.humanFirstEnabled = touchEnabled
            svc.privacyDenylistPackages = prefs.privacyDenylistPackages
        }
    }

    fun consumePausedGoal(): String? {
        val ctx = lastTaskContext?.takeIf { it.isResumable() }
        val g = lastPausedGoal ?: ctx?.originalGoal
        lastPausedGoal = null
        return g
    }

    fun setSpeculativePreActionHint(hint: String) {
        speculativePreActionHint = hint.takeIf { it.isNotBlank() }
    }

    private fun resolveMemoryStore(context: android.content.Context? = null): MemoryStore? {
        memoryStore?.let { return it }
        lazyMemoryStore?.let { return it }
        val appCtx = context?.applicationContext ?: OpenskyAccessibilityService.instance?.applicationContext ?: return null
        return synchronized(this) {
            lazyMemoryStore ?: runCatching { MemoryStore.shared(appCtx) }.getOrNull().also { lazyMemoryStore = it }
        }
    }

    private fun resolveReplayPersistence(context: android.content.Context? = null): ReplayCachePersistence? {
        replayPersistence?.let { return it }
        val appCtx = context?.applicationContext ?: OpenskyAccessibilityService.instance?.applicationContext ?: return null
        return synchronized(this) {
            replayPersistence ?: runCatching {
                ReplayCachePersistence.createEncrypted(java.io.File(appCtx.filesDir, "sora_transition_replay.dat"))
            }.onFailure { err ->
                app.opensky.android.agent.SoraLog.info(
                    "REPLAY",
                    "ENCRYPTED_PERSISTENCE_UNAVAILABLE err=${err.javaClass.simpleName} fallback=disabled"
                )
            }.getOrNull()?.also { replayPersistence = it }
        }
    }

    private fun ensureReplayCacheLoaded(context: android.content.Context? = null) {
        if (replayCacheLoaded) return
        synchronized(this) {
            if (replayCacheLoaded) return
            val persistence = resolveReplayPersistence(context) ?: return
            runCatching { persistence.loadInto(transitionReplayCache) }
            replayCacheLoaded = true
        }
    }

    private fun ingestUserPreferenceUtterance(utterance: String, context: android.content.Context? = null) {
        if (utterance.isBlank()) return
        val store = resolveMemoryStore(context) ?: return
        runCatching {
            store.ingestUserUtterance(
                utterance = utterance,
                source = MemorySource.USER_EXPLICIT,
                privacyDenylistPackages = prefs.privacyDenylistPackages,
                foregroundPackage = OpenskyAccessibilityService.instance?.currentPackageName().orEmpty()
            )
        }
    }

    private fun refreshStableProfile(context: android.content.Context? = null): String {
        val store = resolveMemoryStore(context)
        val activeFacts = runCatching { store?.activeFacts().orEmpty() }.getOrDefault(emptyList())
        return runCatching {
            val snapshot = MemoryFormatter.buildStableProfile(
                facts = activeFacts,
                legacyFreeTextPrefs = prefs.userPreferences
            )
            currentStableProfileFactIds = snapshot.includedFactIds.toSet()
            snapshot.profileText
        }.getOrElse {
            currentStableProfileFactIds = emptySet()
            prefs.userPreferences
        }
    }

    fun isTaskRunning(): Boolean = running
    fun currentSessionToken(): Long = sessionGuard.currentToken()
    fun currentGoal(): String = sessionState.goal

    fun submitMidFlightVoice(utterance: String): MidFlightDecision = fullDuplexVoiceRouter.submitMidFlight(utterance)
    fun pollNextChainedTask(): String? = fullDuplexVoiceRouter.pollNextChainedTask()

    /** Cancels in-flight VLM / speculative jobs immediately on physical human takeover (<100ms). */
    fun abortInFlightForHumanYield() {
        activePlanJob?.cancel()
        activeSpeculativeJob?.cancel()
    }

    fun cancelActiveTask() {
        sessionEpochCounter.incrementAndGet()
        if (sessionState.goal.isNotBlank() && !isResumeIntent(sessionState.goal)) {
            saveResumableContext(sessionState.goal, app.opensky.core.TaskTerminationReason.CANCELLED)
        }
        running = false
        voiceOutput?.stop(clearCooldownForBargeIn = true)
        sessionState.pendingBargeInHint = null
        pendingBargeInInjection = null
        sessionState.activeZoom = null
        speculativePreActionHint = null
        activePlanJob?.cancel()
        activeSpeculativeJob?.cancel()
        sessionGuard.cancel()
        actionJournal.clear()
        humanPriorityArbiter.forceIdle()
        callbacks.hideNumberBadges()
        callbacks.setExecutionCompactMode(false)
        callbacks.updateStatus("已停止任务", isWorking = false)
    }

    fun applyBargeInDecision(
        decision: BargeInController.Decision,
        rawUtterance: String = decision.cleanedDirective
    ) {
        if (decision.action != BargeInController.Action.IGNORE) {
            voiceOutput?.stop(clearCooldownForBargeIn = true)
        }
        when (decision.action) {
            BargeInController.Action.HARD_STOP -> cancelActiveTask()
            BargeInController.Action.STEER_IN_PLACE -> {
                sessionEpochCounter.incrementAndGet()
                val patchText = decision.cleanedText.ifBlank { decision.cleanedDirective }
                val staleEpoch = sessionState.steerEpoch
                val newEpoch = sessionState.applyGoalPatch(
                    kind = decision.patchKind,
                    rawText = rawUtterance.ifBlank { patchText },
                    cleanedText = patchText
                )
                val rollback = actionJournal.planRollbackOnSteer(
                    staleEpoch = staleEpoch,
                    newEpoch = newEpoch,
                    patchKind = decision.patchKind,
                    replacementTarget = patchText
                )
                // Cancel in-flight jobs first so no stale action races with rollback or confirmation pause.
                activePlanJob?.cancel()
                activeSpeculativeJob?.cancel()
                sessionState.pendingBargeInHint = patchText
                val baseInjection = decision.promptInjection.takeIf { it.isNotBlank() }
                val confirmTag = if (rollback.blockedIrreversible) {
                    val irreversibleTargets = rollback.compensations
                        .filter { it.op == CompensationOp.REQUIRE_USER_CONFIRM }
                        .joinToString { it.target.ifBlank { "unknown" } }
                    "[ROLLBACK_CONFIRM_REQUIRED: irreversible_targets=$irreversibleTargets]"
                } else {
                    null
                }
                val rollbackTag = if (rollback.supersededEntries.isNotEmpty()) {
                    "[ROLLBACK_CONTEXT: superseded=${rollback.supersededEntries.size}, compensations=${rollback.compensations.joinToString { "${it.op.name}:${it.target}" }}]"
                } else {
                    null
                }
                pendingBargeInInjection = listOfNotNull(baseInjection, rollbackTag, confirmTag)
                    .joinToString("\n")
                    .ifBlank { null }
                ingestUserPreferenceUtterance(rawUtterance.ifBlank { patchText })
                val stableProfileText = refreshStableProfile()
                sessionState.prefixCache.setSemiStaticContext(
                    goal = sessionState.effectiveGoal(),
                    customInstructions = stableProfileText
                )
                sessionState.prefixCache.appendInterruptedByUser(
                    turnIndex = activeTurnIndex,
                    reason = if (rollback.blockedIrreversible) "$patchText [ROLLBACK_CONFIRM_REQUIRED]" else patchText
                )
                if (rollback.blockedIrreversible) {
                    sessionGuard.cancel()
                    running = false
                    humanPriorityArbiter.forceIdle()
                    callbacks.hideNumberBadges()
                    callbacks.setExecutionCompactMode(false)
                    callbacks.updateStatus("检测到不可逆操作 · 请确认后再继续", isWorking = false)
                    callbacks.showResponseCard(
                        ResponseCardState(
                            title = "需要确认不可逆操作",
                            body = "在收到你的新指令「$patchText」前，已执行可能不可逆的步骤。任务已暂停，请确认当前状态后再决定是否继续。",
                            routeBadge = "安全确认",
                            isError = true
                        )
                    )
                    voiceOutput?.speakMilestone("已暂停，刚才的不可逆操作需要你确认")
                    return
                }
                val svc = OpenskyAccessibilityService.instance
                if (svc != null && rollback.compensations.isNotEmpty()) {
                    for (step in rollback.compensations) {
                        runCatching {
                            when (step.op) {
                                CompensationOp.PRESS_BACK -> {
                                    humanPriorityArbiter.acquireActionLease(ActionLeaseKind.SYSTEM_ACTION, 350L)
                                    svc.runSystemAction("back")
                                }
                                CompensationOp.LAUNCH_REPLACEMENT_APP -> {
                                    if (step.target.isNotBlank()) {
                                        humanPriorityArbiter.acquireActionLease(ActionLeaseKind.OPEN_APP, 1_500L)
                                        svc.openAppByName(step.target)
                                    }
                                    Unit
                                }
                                CompensationOp.CLEAR_INPUT,
                                CompensationOp.REQUIRE_USER_CONFIRM,
                                CompensationOp.NONE -> Unit
                            }
                        }
                    }
                }
                val delta = DeltaFeedbackFormatter.format(decision.patchKind, patchText)
                if (delta.islandBadgeText.isNotBlank()) {
                    callbacks.updateStatus(delta.islandBadgeText, isWorking = true)
                }
                if (delta.shouldSpeak && delta.shortSpokenEcho.isNotBlank()) {
                    voiceOutput?.speakMilestone(delta.shortSpokenEcho)
                }
            }
            BargeInController.Action.IGNORE -> Unit
        }
    }

    fun handleBargeInInterrupt(
        utterance: String,
        snrDb: Float = 15f,
        musicActive: Boolean = false
    ): BargeInController.Decision {
        val decision = BargeInController.classifyInterrupt(
            utterance = utterance,
            activeGoal = sessionState.effectiveGoal(),
            snrDb = snrDb,
            wakePrefix = prefs.wakeWord,
            minControlSnrDb = if (musicActive) 14f else 10f
        )
        applyBargeInDecision(decision, rawUtterance = utterance)
        return decision
    }

    suspend fun resumePausedTask(goal: String, resumeHint: String) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return
        activePlanJob?.cancel()
        activeSpeculativeJob?.cancel()
        lastTaskSessionState?.takeIf { it.goal == cleanGoal }?.let { savedState ->
            if (sessionState.goal != cleanGoal) sessionState = savedState
        }
        val token = sessionGuard.beginSession()
        sessionEpochCounter.incrementAndGet()
        running = true
        lastPausedGoal = null
        syncRuntimeBindings(OpenskyAccessibilityService.instance)
        speculativePreActionHint = resumeHint
        val t0 = System.currentTimeMillis()
        try {
            runVisionAgentLoop(cleanGoal, token, t0, isResume = true)
        } finally {
            speculativePreActionHint = null
            if (sessionGuard.isCurrent(token)) {
                running = false
                if (humanPriorityArbiter.state == app.opensky.core.ArbiterState.AGENT_ACTIVE) {
                    humanPriorityArbiter.forceIdle()
                }
            }
        }
    }

    suspend fun handleInput(rawInput: String, fromVoice: Boolean = false) {
        val input = rawInput.trim()
        if (input.isEmpty()) return
        lastInputFromVoice = fromVoice
        prefs.recordCommandHistory(input)

        if (isResumeIntent(input)) {
            val ctx = lastTaskContext?.takeIf { it.isResumable() }
            val resumeGoal = ctx?.originalGoal ?: lastPausedGoal
            if (!resumeGoal.isNullOrBlank()) {
                lastTaskSessionState?.takeIf { it.goal == resumeGoal }?.let { savedState ->
                    sessionState = savedState
                }
                val acc = OpenskyAccessibilityService.instance
                val yieldHint = humanPriorityArbiter.resumeFromYield(
                    afterPkg = acc?.currentPackageName().orEmpty(),
                    afterTreeHash = acc?.fastUiFingerprint()?.toString().orEmpty(),
                    userNote = input
                )
                val resumeHint = listOfNotNull(
                    ctx?.formatResumeHint(input)?.takeIf { it.isNotBlank() },
                    yieldHint.takeIf { it.isNotBlank() }
                ).joinToString("\n")
                resumePausedTask(resumeGoal, resumeHint)
                return
            }
            finishError("没有可继续的任务", "最近 15 分钟内没有未完成或暂停的任务，请直接说出完整指令。")
            return
        }

        val token = sessionGuard.beginSession()
        sessionEpochCounter.incrementAndGet()
        running = true
        lastPausedGoal = null
        syncRuntimeBindings(OpenskyAccessibilityService.instance)
        val t0 = System.currentTimeMillis()
        try {
            val fgPkg = OpenskyAccessibilityService.instance?.currentPackageName()
            when (
                val route = protocolRouter.route(
                    rawInput = input,
                    fromVoice = fromVoice,
                    sessionMode = app.opensky.core.SessionMode.ARMED,
                    foregroundPackage = fgPkg
                )
            ) {
                is ProtocolRouteDecision.WorkflowAction -> handleWorkflowAction(route, t0)
                is ProtocolRouteDecision.McpHandled -> {
                    finishSuccess("MCP · ${route.serverName}/${route.toolName}", route.output, "MCP 协议直达", t0)
                }
                is ProtocolRouteDecision.LocalAction -> {
                    val overlayOnly = route.steps.all {
                        it.action in setOf(MobileAction.LABEL, MobileAction.SHOW_NUMBERS, MobileAction.HIDE_NUMBERS, MobileAction.WAIT)
                    }
                    val svc = OpenskyAccessibilityService.instance
                    if (svc == null && !overlayOnly) {
                        finishError("无障碍未开启", "请先在系统设置中开启 Sora 无障碍服务。")
                        return
                    }
                    sessionState = TaskSessionState(goal = input, maxTurns = 1)
                    pipeline.resetTaskState()
                    val pills = mutableListOf<StepPillItem>()
                    var allLocalOk = true
                    var lastFailReason = ""
                    if (svc != null) {
                        humanPriorityArbiter.beginAgentTurn(
                            foregroundPkg = svc.currentPackageName(),
                            launchGraceMs = 500L
                        )
                        try {
                            val controls = svc.captureControls(maxNodesOverride = 120).take(32)
                            for (step in route.steps) {
                                val res = pipeline.executeStep(step, svc, controls, sessionState)
                                pills.add(StepPillItem(res.summary, if (res.ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                                if (!res.ok) {
                                    allLocalOk = false
                                    lastFailReason = res.summary
                                    break
                                }
                            }
                        } finally {
                            if (humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE) {
                                humanPriorityArbiter.forceIdle()
                            }
                        }
                    } else {
                        for (step in route.steps) {
                            when (step.action) {
                                MobileAction.LABEL -> callbacks.showVisualLabel(step.text.orEmpty(), step.x ?: 500, step.y ?: 500)
                                MobileAction.HIDE_NUMBERS -> callbacks.hideNumberBadges()
                                MobileAction.WAIT -> delay((step.durationMs ?: 300).toLong().coerceIn(50L, 2_000L))
                                else -> Unit
                            }
                            pills.add(StepPillItem(route.summary, StepBadgeState.DONE))
                        }
                    }
                    if (allLocalOk) {
                        val t0Sample = TurnLatencySample(
                            turn = 0,
                            tier = ExecutionTier.TIER_0_LOCAL,
                            totalMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                            actionCount = pills.size
                        )
                        latencyTelemetry.record(t0Sample)
                        app.opensky.android.agent.SoraLog.info("LATENCY", latencyTelemetry.formatTurnLog(t0Sample))
                        lastCompletedTaskContext = "上次任务目标: $input\n执行结果: ${route.summary.take(260)}"
                        finishSuccess("本地直达完成", route.summary, "极速本地直达", t0, pills)
                    } else if (tryLaunchTier0SafeIntent(input, t0)) {
                        return
                    } else if (prefs.apiKey.isNotBlank() || prefs.apiBaseUrl.contains("127.0.0.1")) {
                        runVisionAgentLoop(input, token, t0)
                    } else {
                        finishError("本地直达未完成", lastFailReason.ifBlank { route.summary })
                    }
                }
                is ProtocolRouteDecision.SilentDrop -> {
                    app.opensky.android.agent.SoraLog.info(
                        "INTENT_GATE_DROP",
                        "reason=${route.reason} voice=$fromVoice len=${input.length}"
                    )
                    callbacks.setExecutionCompactMode(false)
                    callbacks.updateStatus("", isWorking = false)
                }
                is ProtocolRouteDecision.ConfirmImplicit -> {
                    app.opensky.android.agent.SoraLog.info(
                        "INTENT_GATE_CONFIRM",
                        "reason=${route.reason} voice=$fromVoice"
                    )
                    callbacks.showResponseCard(
                        ResponseCardState(
                            title = "需要确认意图",
                            body = route.suggestedPrompt,
                            routeBadge = "轻量确认",
                            latencyMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                            isCompletion = false
                        )
                    )
                    callbacks.updateStatus("确认后再执行", isWorking = false)
                }
                is ProtocolRouteDecision.PureChat -> {
                    app.opensky.android.agent.SoraLog.info(
                        "INTENT_GATE_CHAT",
                        "voice=$fromVoice noScreenshot=true hasRecentTask=${lastCompletedTaskContext.isNotBlank()}"
                    )
                    if (prefs.apiKey.isBlank() && !prefs.apiBaseUrl.contains("127.0.0.1") && !prefs.apiBaseUrl.contains("localhost")) {
                        finishError("尚未配置 API Key", "请前往「设置」页填写模型 API Key（或配置本地 Ollama 地址）后再使用 AI 对话与规划。")
                        return
                    }
                    callbacks.updateStatus("思考中…", isWorking = true)
                    val reply = aiClient.answerConversationOnly(
                        userRequest = input,
                        history = conversationMemory.history(),
                        recentTaskContext = lastCompletedTaskContext
                    )
                    conversationMemory.recordUser(input)
                    conversationMemory.recordAssistant(reply)
                    finishSuccess("Sora 回复", reply, "纯文本对话", t0)
                }
                is ProtocolRouteDecision.EscalateToVision -> {
                    if (!tryLaunchTier0SafeIntent(input, t0)) {
                        runVisionAgentLoop(input, token, t0)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (sessionState.goal.isNotBlank() && !isResumeIntent(sessionState.goal)) {
                saveResumableContext(sessionState.goal, app.opensky.core.TaskTerminationReason.FAILED, t.message.orEmpty())
            }
            finishError("执行中断", t.message ?: "未知错误")
        } finally {
            if (sessionGuard.isCurrent(token)) {
                speculativePreActionHint = null
                running = false
                val st = humanPriorityArbiter.state
                if (st != ArbiterState.HUMAN_YIELDED &&
                    st != ArbiterState.PAUSED_BY_USER &&
                    st != ArbiterState.STALL_PAUSED
                ) {
                    callbacks.setExecutionCompactMode(false)
                }
            }
        }
    }

    private fun tryLaunchTier0SafeIntent(goal: String, t0: Long): Boolean {
        val safeSpec = protocolRouter.resolveSafeIntentDecision(goal) ?: return false
        val appCtx = OpenskyAccessibilityService.instance?.applicationContext ?: return false
        val launched = protocolRouter.launchSafeIntent(
            context = appCtx,
            spec = safeSpec,
            foregroundPackageProvider = { OpenskyAccessibilityService.instance?.currentPackageName() }
        )
        if (!launched) {
            app.opensky.android.agent.SoraLog.info(
                "TIER0",
                "safe_intent_fallback kind=${safeSpec.actionKind.name} reason=launch_failed"
            )
            return false
        }
        val t0Sample = TurnLatencySample(
            turn = 0,
            tier = ExecutionTier.TIER_0_LOCAL,
            captureMs = 0L,
            captureRawMs = 0L,
            totalMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            actionCount = 1
        )
        latencyTelemetry.record(t0Sample)
        app.opensky.android.agent.SoraLog.info(
            "TIER0",
            "safe_intent_ok kind=${safeSpec.actionKind.name} pkg=${safeSpec.preferredPackage.orEmpty()} total=${t0Sample.totalMs}ms"
        )
        app.opensky.android.agent.SoraLog.info("LATENCY", latencyTelemetry.formatTurnLog(t0Sample))
        val summary = when (safeSpec.actionKind) {
            app.opensky.core.IntentActionKind.SETTINGS -> "已直接打开系统设置（${safeSpec.settingsAction.orEmpty()}）"
            app.opensky.core.IntentActionKind.DIAL -> "已直接打开拨号界面"
            app.opensky.core.IntentActionKind.SENDTO -> "已直接打开通讯应用"
            app.opensky.core.IntentActionKind.VIEW -> "已直接打开目标链接/地图"
        }
        lastCompletedTaskContext = "上次任务目标: $goal\n执行结果: $summary"
        finishSuccess("本地直达完成", summary, "Tier-0 安全意图直达", t0)
        return true
    }

    private suspend fun handleWorkflowAction(action: ProtocolRouteDecision.WorkflowAction, t0: Long) {
        val cmd = action.command
        when (cmd.kind) {
            WorkflowCommandKind.SAVE -> {
                prefs.upsertWorkflow(SavedWorkflow(name = cmd.name, commands = cmd.steps))
                finishSuccess("保存成功", "已保存「${cmd.name}」（${cmd.steps.size} 步）", "工作流", t0)
            }
            WorkflowCommandKind.DELETE -> {
                prefs.deleteWorkflow(cmd.name)
                finishSuccess("已删除工作流", "已删除工作流「${cmd.name}」", "工作流", t0)
            }
            WorkflowCommandKind.LIST -> {
                val names = prefs.getWorkflows().joinToString("、") { it.name }.ifBlank { "暂无已保存工作流" }
                finishSuccess("已保存工作流", names, "工作流", t0)
            }
            WorkflowCommandKind.RUN -> {
                val wf = action.matchedWorkflow ?: run {
                    finishError("未找到工作流", "未找到名为「${cmd.name}」的工作流。")
                    return
                }
                val svc = OpenskyAccessibilityService.instance ?: run {
                    finishError("无障碍未开启", "请先开启 Sora 无障碍服务。")
                    return
                }
                sessionState = TaskSessionState(goal = wf.name, maxTurns = wf.commands.size)
                pipeline.resetTaskState()
                humanPriorityArbiter.beginAgentTurn(svc.currentPackageName())
                val controls = svc.captureControls(maxNodesOverride = 120).take(32)
                val pills = mutableListOf<StepPillItem>()
                try {
                    for (stepText in wf.commands) {
                        val routed = router.route(stepText) ?: continue
                        val res = pipeline.executeStep(routed, svc, controls, sessionState)
                        pills.add(StepPillItem(res.summary, if (res.ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                        if (!res.ok) break
                        delay(250L)
                    }
                } finally {
                    if (humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE) {
                        humanPriorityArbiter.forceIdle()
                    }
                }
                finishSuccess("工作流完成：${wf.name}", "已执行 ${pills.size} 步", "工作流 · 0 Token", t0, pills)
            }
        }
    }

    private suspend fun runVisionAgentLoop(goal: String, token: Long, t0: Long, isResume: Boolean = false) {
        val svc = OpenskyAccessibilityService.instance ?: run {
            finishError("无障碍未开启", "请先在系统设置中开启 Sora 无障碍服务。")
            return
        }
        if (prefs.apiKey.isBlank() && !prefs.apiBaseUrl.contains("127.0.0.1") && !prefs.apiBaseUrl.contains("localhost")) {
            finishError("尚未配置 API Key", "请先在「设置」页选择服务商并填入 API Key（如阿里百炼 / Gemini / OpenAI），或仅使用「打开设置 / 返回桌面 / 调大音量」等本地零模型指令。")
            return
        }
        syncRuntimeBindings(svc)
        latencyTelemetry.clear()
        ensureReplayCacheLoaded(svc.applicationContext)
        val candidateReplayEdges = mutableListOf<TransitionEdge>()
        val taskSessionId = java.util.UUID.randomUUID().toString()
        val maxTurns = prefs.maxAgentTurns.coerceIn(5, 100)
        val pills = mutableListOf<StepPillItem>()
        val canReuseState = isResume && sessionState.goal == goal
        loopCorrectionAdvisor.reset()
        structuredTaskLedger.reset()
        val cleanedAsr = AsrTextPostProcessor.process(goal)
        if (cleanedAsr.homophoneApplied && cleanedAsr.cleanText.isNotBlank()) {
            app.opensky.android.agent.SoraLog.info("ASR_POST", "normalized=${cleanedAsr.cleanText.take(40)}")
        }
        if (EpisodicMemoryIndex.parseRelativeLookbackMs(goal) != null) {
            val recalled = episodicMemoryIndex.recall(goal, System.currentTimeMillis(), limit = 3)
            if (recalled.isNotEmpty()) {
                val summary = recalled.joinToString(" ; ") { "[${it.packageName.substringAfterLast('.')}] ${it.userText.take(30)}->${it.aiReply.take(40)}" }
                app.opensky.android.agent.SoraLog.info("EPISODIC_RECALL", "hits=${recalled.size} $summary")
            }
        }
        if (canReuseState) {
            sessionState.resetRecoverySignals()
            val stableProfileText = refreshStableProfile(svc.applicationContext)
            sessionState.prefixCache.setSemiStaticContext(
                goal = sessionState.effectiveGoal(),
                customInstructions = stableProfileText
            )
            sessionState.prefixCache.appendInterruptedByUser(sessionState.lastTurnIndex + 1, "Human takeover pause; resuming on fresh screen.")
            sessionState.stepHistory.add("[人工接管恢复] 已保留先前任务记忆与上下文，重新观察屏幕继续执行")
        } else {
            sessionState = TaskSessionState(goal = goal, maxTurns = maxTurns)
            actionJournal.clear()
            observationManager.reset()
            pipeline.resetTaskState()
            sessionState.actionGuard.reset()
            sessionState.taskMemory.reset()
            sessionState.taskMemory.initTargetCountFromGoal(goal)
            sessionState.prefixCache.reset()
            ingestUserPreferenceUtterance(goal, svc.applicationContext)
            val stableProfileText = refreshStableProfile(svc.applicationContext)
            sessionState.prefixCache.setSemiStaticContext(goal = goal, customInstructions = stableProfileText)
            app.opensky.android.agent.TaskTraceRecorder.init(svc.applicationContext)
            app.opensky.android.agent.TaskTraceRecorder.startSession(
                goal = goal,
                modelName = prefs.modelName,
                backend = app.opensky.android.agent.AgentTelemetryBus.snapshot.value.activeBackend
            )
        }
        val stepHistory = sessionState.stepHistory

        // Hoist installed app list once per task instead of querying PackageManager on every turn
        val installedApps = svc.listInstalledAppNames(60)

        if (!isResume || humanPriorityArbiter.state != ArbiterState.AGENT_ACTIVE) {
            humanPriorityArbiter.beginAgentTurn(
                foregroundPkg = svc.currentPackageName(),
                launchGraceMs = if (isResume) 300L else 250L
            )
        }
        callbacks.setExecutionCompactMode(true, "正在规划任务…")

        // 0-token deterministic leading app pre-launch for compound goals (e.g. "打开抖音，搜索雷军，...")
        if (!isResume && humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE) {
            val leadApp = router.extractLeadingAppLaunch(goal)
            val leadPkg = leadApp?.let { svc.resolveAppPackage(it) }
            if (leadApp != null && !leadPkg.isNullOrBlank() && svc.currentPackageName() != leadPkg) {
                callbacks.onStepProgress(0, maxTurns, "正在打开 $leadApp…", PerceptionTier.FAST)
                val beforePkg = svc.currentPackageName()
                app.opensky.android.agent.TaskTraceRecorder.beginTurn(
                    turn = 0,
                    tier = "LOCAL_PRELAUNCH",
                    tierReason = "leading_app",
                    pkgBefore = beforePkg,
                    controlCount = 0,
                    treeHealthScore = 1f,
                    captureChannel = "LOCAL_ROUTER",
                    keyboardVisible = false,
                    uiFpBefore = 0L,
                    frameHashBefore = 0L,
                    hasScreenshot = false,
                    screenshotKb = 0
                )
                val leadStep = ActionStep(MobileAction.OPEN_APP, text = leadApp)
                val leadRes = pipeline.executeStep(leadStep, svc, emptyList(), sessionState, isLastInBatch = true)
                app.opensky.android.agent.TaskTraceRecorder.endTurn(
                    pkgAfter = svc.currentPackageName(),
                    uiFpAfter = svc.fastUiFingerprint(),
                    frameHashAfter = 0L,
                    stagnantStreak = 0
                )
                if (leadRes.ok) {
                    sessionState.executedActionsCount++
                    sessionState.lastActionSummary = leadRes.summary
                    sessionState.lastExecutedAction = MobileAction.OPEN_APP
                    sessionState.completionGuard.onActionExecuted()
                    pills.add(StepPillItem(leadRes.summary, StepBadgeState.DONE))
                    stepHistory.add("[本地预启动] ${leadRes.summary}")
                    sessionState.taskMemory.recordTurn(0, "[本地预启动] ${leadRes.summary}", leadPkg)
                }
            }
        }

        var outcome: PlanOutcome<AiPlanResult> = PlanOutcome.Failed(IllegalStateException("已执行 $maxTurns 步仍未完成，可在设置中调高最大步数（最高 100 步）"))
        var forceScreenshotNextTurn = false
        var forceVisionNextTurn = false
        var lastTurnFailed = false
        var lastTurnWasTier1: Boolean
        var currentTurnTier: ExecutionTier
        var turn = if (canReuseState && sessionState.lastTurnIndex in 1..maxTurns) sessionState.lastTurnIndex else 1
        var internalRetries = 0
        val maxInternalRetries = maxOf(14, maxTurns / 2)
        var consecutiveStaleAborts = 0
        var consecutiveBargeRetries = 0
        var anrWaitCount = 0
        var explainRetryCount = 0
        var lastGuardHint: String? = null

        var preCaptureJob: Job? = null
        coroutineScope {
        try {
            while (turn <= maxTurns && internalRetries <= maxInternalRetries && sessionGuard.isActive(token)) {
                val turnStartNs = System.nanoTime()
                activeTurnIndex = turn
                sessionState.lastTurnIndex = turn
                val pendingBarge = sessionState.consumeBargeInHint()
                if (pendingBarge != null) {
                    val injection = pendingBargeInInjection
                    pendingBargeInInjection = null
                    stepHistory.add("[用户插话] $pendingBarge")
                    sessionState.taskMemory.addNote("user_reply=$pendingBarge")
                    sessionState.resetRecoverySignals(keepGuardHint = injection)
                }
                if (humanPriorityArbiter.state != ArbiterState.AGENT_ACTIVE) {
                    val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.MANUAL_PAUSE_BUTTON
                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                    break
                }

                val activeZoomForTurn = sessionState.activeZoom
                val returnedFromZoomForTurn = sessionState.returnedFromZoom
                val hasRealGuardHint = !lastGuardHint.isNullOrBlank() || !sessionState.guardHint.isNullOrBlank()
                val effectiveGuardHint = listOfNotNull(
                    lastGuardHint,
                    sessionState.guardHint,
                    speculativePreActionHint,
                    sessionState.recalledFramesHint.takeIf { it.isNotBlank() }
                ).distinct().joinToString("\n").takeIf { it.isNotBlank() }

                val tierDecision = sessionState.tierController.selectTier(
                    TierSignals(
                        turnIndex = turn,
                        maxTurns = maxTurns,
                        stagnantStreak = sessionState.actionGuard.stagnantStreak,
                        hasGuardHint = hasRealGuardHint,
                        lastStepFailed = sessionState.lastTurnFailed,
                        forceDetailedVerify = sessionState.forceDetailedVerifyNextTurn,
                        returnedFromZoom = returnedFromZoomForTurn,
                        isCloseUp = activeZoomForTurn != null,
                        rawControlCount = svc.lastCaptureRawCount,
                        rawTruncated = svc.lastCaptureTruncated,
                        loopDetected = sessionState.loopDetected,
                        unexpectedAppExit = sessionState.unexpectedAppExit
                    )
                )
                val tier = tierDecision.profile.tier
                val observeLabel = if (sessionState.taskMemory.goalTargetCount > 0) {
                    "看屏 ${sessionState.taskMemory.formatTargetProgressShort()}"
                } else {
                    "感知屏幕中…"
                }
                callbacks.onStepProgress(turn, maxTurns, observeLabel, tier)

                sessionState.forceDetailedVerifyNextTurn = false
                // 0-token deterministic splash-ad dismissal (only on early turns or right after OPEN_APP)
                if (activeZoomForTurn == null &&
                    (turn <= 2 || sessionState.lastExecutedAction == MobileAction.OPEN_APP) &&
                    humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE
                ) {
                    val dismissedSplash = try {
                        svc.dismissSplashAdIfPresent()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (dismissedSplash) {
                        app.opensky.android.agent.AgentTelemetryBus.recordSelfHeal("SPLASH")
                        app.opensky.android.agent.SoraLog.info("SELF_HEAL", "kind=SPLASH dismissed=true")
                        stepHistory.add("[本地跳过] 自动关闭开屏广告/良性弹窗")
                        while (stepHistory.size > 32) stepHistory.removeAt(0)
                        svc.waitForUiQuiet(quietMs = 260L, maxWaitMs = 900L)
                    }
                }
                val pendingPreCapture = preCaptureJob
                if (pendingPreCapture != null) {
                    if (pendingPreCapture.isActive) {
                        val completed = withTimeoutOrNull(120L) {
                            pendingPreCapture.join()
                            true
                        } ?: false
                        if (!completed) {
                            pendingPreCapture.cancel()
                        }
                    }
                    preCaptureJob = null
                }
                val forceShotThisTurn = forceScreenshotNextTurn
                val obs = observationManager.observe(
                    svc = svc,
                    tier = tier,
                    turnIndex = turn,
                    zoomRegion = activeZoomForTurn,
                    forceScreenshot = forceShotThisTurn || forceVisionNextTurn,
                    lastSettledPkg = sessionState.lastSettledPkg,
                    lastSettledFp = sessionState.lastSettledFp,
                    lastSettledAtMs = sessionState.lastSettledAtMs,
                    lastSettledControls = sessionState.lastSettledControls,
                    goalHint = sessionState.effectiveGoal(),
                    isStepFailed = (tierDecision.reason == "step_failed" || sessionState.lastTurnFailed || lastTurnFailed),
                    goal = sessionState.effectiveGoal(),
                    previousTurnFailed = lastTurnFailed || sessionState.lastTurnFailed,
                    stagnantTurnCount = sessionState.actionGuard.stagnantStreak,
                    isFirstTurnInApp = (turn == 1),
                    forceVisionRequested = forceVisionNextTurn || forceShotThisTurn,
                    enableTier1VisionSkip = true
                )
                forceScreenshotNextTurn = false
                val shotB64ForTrace = obs.screenshotBase64
                val shotKbForTrace = if (shotB64ForTrace.isNullOrEmpty()) 0 else ((shotB64ForTrace.length * 3L) / 4L / 1024L).toInt().coerceAtLeast(1)
                app.opensky.android.agent.TaskTraceRecorder.beginTurn(
                    turn = turn,
                    tier = tier.name,
                    tierReason = tierDecision.reason.orEmpty(),
                    pkgBefore = obs.packageName,
                    controlCount = obs.controls.size,
                    treeHealthScore = obs.treeHealth.score,
                    captureChannel = obs.captureChannel.name,
                    keyboardVisible = svc.isSoftKeyboardVisible(),
                    uiFpBefore = obs.uiFingerprint,
                    frameHashBefore = obs.frameHash,
                    hasScreenshot = !shotB64ForTrace.isNullOrEmpty(),
                    screenshotKb = shotKbForTrace
                )
                if (obs.requiresHumanYield) {
                    val reason = obs.takeoverReason
                        ?: humanPriorityArbiter.lastSnapshot?.reason
                        ?: TakeoverReason.MANUAL_PAUSE_BUTTON
                    app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                        app.opensky.android.agent.TraceAnomalyKind.HUMAN_YIELD,
                        "observe() yield: ${reason.name} (${obs.yieldReason.orEmpty()})",
                        severity = "INFO",
                        turnOverride = turn
                    )
                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                    break
                }

                // Deterministic ANR / Crash / Permission Wall self-healing (0-token for ANR/Crash; least-privilege hint for Permission Wall)
                val sysDialog = app.opensky.core.SystemDialogDetector.detect(
                    packageName = obs.packageName,
                    visibleText = obs.visibleText,
                    controls = obs.controls,
                    priorAnrWaitCount = anrWaitCount
                )
                when (sysDialog.kind) {
                    app.opensky.core.SystemDialogKind.ANR,
                    app.opensky.core.SystemDialogKind.CRASH -> {
                        val btn = sysDialog.recommendedControl
                        if (btn != null && internalRetries < maxInternalRetries) {
                            internalRetries++
                            if (sysDialog.kind == app.opensky.core.SystemDialogKind.ANR) anrWaitCount++
                            val clicked = svc.clickNodeDirect(btn.id) || svc.tapNormalized(btn.centerX, btn.centerY)
                            if (clicked) {
                                app.opensky.android.agent.AgentTelemetryBus.recordSelfHeal(sysDialog.kind.name)
                                app.opensky.android.agent.SoraLog.info("SELF_HEAL", "kind=${sysDialog.kind.name} btn=${btn.name}")
                                stepHistory.add("[系统自愈] ${sysDialog.summaryZh}")
                                while (stepHistory.size > 32) stepHistory.removeAt(0)
                                svc.waitForUiQuiet(quietMs = 300L, maxWaitMs = 1_100L)
                                continue
                            }
                        }
                    }
                    app.opensky.core.SystemDialogKind.PERMISSION_WALL -> {
                        lastGuardHint = listOfNotNull(lastGuardHint, sysDialog.summaryZh).joinToString("\n")
                    }
                    app.opensky.core.SystemDialogKind.NONE -> Unit
                }

                // Record visited package and auto-capture cross-app facts (e.g. Calculator -> Notes)
                if (obs.packageName.isNotBlank() && obs.packageName != svc.packageName) {
                    if (sessionState.previousObservedPkg.isNotBlank() &&
                        sessionState.previousObservedPkg != obs.packageName
                    ) {
                        sessionState.taskMemory.autoCapturePackageTransition(
                            fromPkg = sessionState.previousObservedPkg,
                            visibleText = sessionState.previousObservedText,
                            turn = turn
                        )
                    }
                    sessionState.taskMemory.recordVisitedPackage(obs.packageName)
                    sessionState.taskMemory.autoCaptureCalculatorResult(obs.visibleText, obs.packageName, turn)
                    sessionState.previousObservedPkg = obs.packageName
                    sessionState.previousObservedText = obs.visibleText
                }

                // If user barged in during observe(), consume immediately without wasting a VLM call
                val postObserveBarge = sessionState.consumeBargeInHint()
                if (postObserveBarge != null) {
                    val injection = pendingBargeInInjection
                    pendingBargeInInjection = null
                    stepHistory.add("[用户插话] $postObserveBarge")
                    sessionState.taskMemory.addNote("user_reply=$postObserveBarge")
                    sessionState.resetRecoverySignals(keepGuardHint = injection)
                    continue
                }

                // Clear one-shot zoom/hint flags after observation consumes them
                sessionState.activeZoom = null
                sessionState.returnedFromZoom = false
                sessionState.recalledFramesHint = ""
                sessionState.guardHint = null
                lastGuardHint = null
                speculativePreActionHint = null

                val executedInStream = mutableListOf<ActionStep>()
                val speculativeStepsExecuted = java.util.Collections.synchronizedList(mutableListOf<ActionStep>())
                val speculativeResults = java.util.Collections.synchronizedList(mutableListOf<app.opensky.android.agent.StepExecResult>())
                val speculativeAborted = java.util.concurrent.atomic.AtomicBoolean(false)
                var lastSpeculativeStep: ActionStep? = null
                val previewOffsetCounter = java.util.concurrent.atomic.AtomicInteger(0)
                val planningEpoch = sessionState.steerEpoch
                val vlmStartElapsedMs = android.os.SystemClock.elapsedRealtime()
                val promptStartNs = System.nanoTime()
                val currentGoal = sessionState.effectiveGoal()
                if (!forceVisionNextTurn &&
                    !lastTurnFailed &&
                    activeZoomForTurn == null &&
                    sysDialog.kind == app.opensky.core.SystemDialogKind.NONE
                ) {
                    val structuralSig = if (obs.uiFingerprint != 0L) obs.uiFingerprint.toString(16) else ""
                    if (structuralSig.isNotBlank()) {
                        val liveFingerprints = obs.controls.map {
                            ReplayControlFingerprint(text = it.name, role = it.role, packageName = obs.packageName)
                        }
                        val replayHit = transitionReplayCache.lookup(obs.packageName, currentGoal, structuralSig)
                        val resolvedStep = replayHit.resolvedStep
                        val matchedEdge = replayHit.matchedEdge
                        if (replayHit.route != ReplayRoute.ROUTE_C_CLOUD_FALLBACK &&
                            resolvedStep != null &&
                            matchedEdge != null
                        ) {
                            val gateVerdict = ReplaySafetyGate.canCacheOrReplay(
                                step = resolvedStep,
                                targetLabel = matchedEdge.targetControlFingerprint?.text,
                                targetFingerprint = matchedEdge.targetControlFingerprint,
                                liveControls = liveFingerprints,
                                currentPackage = obs.packageName,
                                structuralUiSignature = structuralSig
                            )
                            if (gateVerdict.allowed) {
                                val replayDesc = StepDescriber.describe(resolvedStep, obs.controls)
                                val replayLabel = app.opensky.core.IslandStatusSanitizer.sanitize(
                                    if (replayDesc.startsWith("正在") || replayDesc.startsWith("等待") || replayDesc.startsWith("跳过")) {
                                        replayDesc
                                    } else {
                                        "正在$replayDesc"
                                    },
                                    isWorking = true
                                ).ifBlank { "执行第 ${turn} 步" }
                                callbacks.updateStatus(replayLabel, isWorking = true)
                                callbacks.onStepProgress(turn, maxTurns, replayLabel, tier)
                                val replayRes = pipeline.executeStep(
                                    step = resolvedStep,
                                    svc = svc,
                                    controls = obs.controls,
                                    sessionState = sessionState,
                                    isLastInBatch = true,
                                    isEpochValid = {
                                        sessionState.isEpochCurrent(planningEpoch) &&
                                            sessionState.pendingBargeInHint == null
                                    }
                                )
                                val afterPkg = svc.currentPackageName()
                                val afterFpLong = svc.fastUiFingerprint()
                                val afterSig = if (afterFpLong != 0L) afterFpLong.toString(16) else ""
                                val replaySample = TurnLatencySample(
                                    turn = turn,
                                    tier = ExecutionTier.TIER_0_LOCAL,
                                    observeMs = obs.observeMs,
                                    a11yMs = obs.a11yMs,
                                    captureMs = 0L,
                                    promptMs = 0L,
                                    ttftMs = 0L,
                                    decodeMs = 0L,
                                    execMs = replayRes.execMs,
                                    settleMs = replayRes.settleMs,
                                    totalMs = ((System.nanoTime() - turnStartNs) / 1_000_000L).coerceAtLeast(0L),
                                    actionCount = 1
                                )
                                latencyTelemetry.record(replaySample)
                                app.opensky.android.agent.SoraLog.info("LATENCY", latencyTelemetry.formatTurnLog(replaySample))
                                if (replayRes.yieldedToHuman) {
                                    val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.MANUAL_PAUSE_BUTTON
                                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                                    break
                                }
                                if (replayRes.abortedByUser) {
                                    outcome = PlanOutcome.Cancelled(listOf(resolvedStep))
                                    break
                                }
                                val postReplayOk = replayRes.ok && transitionReplayCache.verifyPostReplayTransition(
                                    edge = matchedEdge,
                                    afterPackage = afterPkg,
                                    afterUiSignature = afterSig,
                                    beforeUiSignature = structuralSig
                                )
                                if (!postReplayOk) {
                                    if (!replayRes.ok) {
                                        transitionReplayCache.invalidateEdge(matchedEdge)
                                    }
                                    runCatching { resolveReplayPersistence(svc.applicationContext)?.save(transitionReplayCache) }
                                    forceVisionNextTurn = true
                                    forceScreenshotNextTurn = true
                                    lastTurnFailed = true
                                    sessionState.lastTurnFailed = true
                                    stepHistory.add("[回放失效回退] ${replayRes.summary}")
                                    while (stepHistory.size > 32) stepHistory.removeAt(0)
                                    val reason = when {
                                        !replayRes.ok -> "exec_failed"
                                        afterSig == structuralSig -> "ui_stalled"
                                        else -> "next_sig_mismatch"
                                    }
                                    app.opensky.android.agent.SoraLog.info(
                                        "REPLAY",
                                        "INVALIDATED route=${replayHit.route.name} reason=$reason afterPkg=$afterPkg"
                                    )
                                    continue
                                }
                                sessionState.executedActionsCount++
                                sessionState.lastActionSummary = replayRes.summary
                                sessionState.lastExecutedAction = resolvedStep.action
                                sessionState.lastTurnFailed = false
                                sessionState.completionGuard.onActionExecuted()
                                pills.add(StepPillItem(replayRes.summary, StepBadgeState.DONE))
                                while (pills.size > 32) pills.removeAt(0)
                                stepHistory.add("[本地回放] ${replayRes.summary}")
                                while (stepHistory.size > 32) stepHistory.removeAt(0)
                                sessionState.taskMemory.recordTurn(turn, "[本地回放] ${replayRes.summary}", obs.packageName)
                                app.opensky.android.agent.TaskTraceRecorder.endTurn(
                                    pkgAfter = svc.currentPackageName(),
                                    uiFpAfter = afterFpLong,
                                    frameHashAfter = replayRes.afterFrameHash,
                                    stagnantStreak = sessionState.actionGuard.stagnantStreak
                                )
                                app.opensky.android.agent.SoraLog.info(
                                    "REPLAY",
                                    "HIT route=${replayHit.route.name} step=${resolvedStep.action.name}"
                                )
                                forceVisionNextTurn = false
                                lastTurnFailed = false
                                turn++
                                continue
                            }
                        }
                    }
                }
                val skipDecision = obs.visionSkipDecision
                val useTier1TextOnly = obs.skippedVisionByPolicy &&
                    (skipDecision?.allowTextOnly ?: true) &&
                    tier != PerceptionTier.RECOVERY &&
                    !forceVisionNextTurn &&
                    !forceShotThisTurn
                currentTurnTier = when {
                    tier == PerceptionTier.RECOVERY || lastTurnFailed || forceVisionNextTurn -> ExecutionTier.TIER_3_RECOVERY
                    useTier1TextOnly -> ExecutionTier.TIER_1_TEXT
                    else -> ExecutionTier.TIER_2_VISION
                }
                lastTurnWasTier1 = useTier1TextOnly
                // Honest telemetry: captureMs/captureRawMs are 0L only when observe() truly skipped capture.
                val effectiveCaptureMs = if (obs.skippedVisionByPolicy) 0L else obs.captureMs
                val effectiveCaptureRawMs = if (obs.skippedVisionByPolicy) 0L else obs.captureRawMs
                val effectiveScreenshotForPlan = if (useTier1TextOnly) null else obs.screenshotBase64
                val cachedRecall = sessionState.getCachedMemoryRecall(sessionState.goal, planningEpoch)
                val recalledMemoryTail = if (cachedRecall != null) {
                    cachedRecall
                } else {
                    val computed = resolveMemoryStore(svc.applicationContext)?.let { store ->
                        runCatching {
                            val active = store.activeFacts()
                            val recalled = memoryRetriever.retrieve(
                                query = currentGoal,
                                facts = active,
                                topK = 5,
                                excludePinnedInSegment2 = false
                            )
                            MemoryFormatter.buildTransientTail(
                                recalled = recalled.map { it.fact },
                                excludeFactIds = currentStableProfileFactIds
                            ).tailText
                        }.getOrDefault("")
                    }.orEmpty()
                    sessionState.putCachedMemoryRecall(sessionState.goal, planningEpoch, computed)
                    computed
                }
                val requestedDecodeMode = PrefsStore.parseDecodeProtocolMode(prefs.decodeProtocolMode)
                val baseDecodeMode = latencyTelemetry.effectiveDecodeMode(requestedDecodeMode)
                val vdroidEligible = (baseDecodeMode == DecodeProtocolMode.VDROID_SHORT || prefs.enableVDroidShortCoder) &&
                    CandidateActionCoder.isEligible(useTier1TextOnly, obs.controls)
                val vdroidCodebook = if (vdroidEligible) CandidateActionCoder.encode(obs.controls) else null
                val effectiveDecodeMode = if (vdroidCodebook != null) DecodeProtocolMode.VDROID_SHORT else baseDecodeMode
                val effectiveRecalledMemoryTail = if (vdroidCodebook != null) {
                    listOf(recalledMemoryTail, vdroidCodebook.promptBlock)
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                } else {
                    recalledMemoryTail
                }
                var loopCorrectionPromptBlock: String? = null
                var loopForceVisionThisTurn = false
                when (val intervention = loopCorrectionAdvisor.evaluate()) {
                    LoopIntervention.None -> Unit
                    is LoopIntervention.LlmSelfCorrect -> {
                        loopCorrectionPromptBlock = intervention.promptBlock
                        if (intervention.forceVisionTier2) {
                            forceScreenshotNextTurn = true
                            loopForceVisionThisTurn = true
                        }
                        app.opensky.android.agent.SoraLog.info(
                            "LOOP_CORRECTION",
                            "LOOP_CORRECTION_INJECTED pattern=${intervention.pattern.name} attempt=${intervention.correctionAttempt} blocked=${intervention.blockedActionSignatures.joinToString(",")}"
                        )
                        stepHistory.add("[循环自纠 #${intervention.correctionAttempt}] ${intervention.pattern.name}")
                        while (stepHistory.size > 32) stepHistory.removeAt(0)
                    }
                    is LoopIntervention.AskUserTakeover -> {
                        app.opensky.android.agent.SoraLog.info(
                            "LOOP_CORRECTION",
                            "LOOP_CORRECTION_TAKEOVER pattern=${intervention.pattern.name}"
                        )
                        stepHistory.add("[循环接管] ${intervention.reason}")
                        while (stepHistory.size > 32) stepHistory.removeAt(0)
                        preCaptureJob?.cancel()
                        preCaptureJob = null
                        callbacks.showResponseCard(
                            ResponseCardState(
                                title = "需要人工协助",
                                body = intervention.reason,
                                routeBadge = "循环保护"
                            )
                        )
                        outcome = PlanOutcome.InterruptedByHumanTakeover(TakeoverReason.NO_OP_STALL)
                        break
                    }
                }
                val liveSteeringPromptBlock = fullDuplexVoiceRouter.drainLiveSteering()
                    .filter { it.isNotBlank() }
                    .joinToString("\n") { "[LIVE_STEERING] $it" }
                    .takeIf { it.isNotBlank() }
                val effectiveGuardHintForPlan = listOfNotNull(
                    effectiveGuardHint,
                    loopCorrectionPromptBlock,
                    liveSteeringPromptBlock
                ).joinToString("\n").takeIf { it.isNotBlank() }
                val effectiveTextOnlyForPlan = useTier1TextOnly && !loopForceVisionThisTurn
                val effectiveTierForPlan = if (loopForceVisionThisTurn && currentTurnTier == ExecutionTier.TIER_1_TEXT) {
                    ExecutionTier.TIER_2_VISION
                } else {
                    currentTurnTier
                }
                val effectiveShotForPlan = if (effectiveTextOnlyForPlan) null else obs.screenshotBase64
                val promptMs = ((System.nanoTime() - promptStartNs) / 1_000_000L).coerceAtLeast(0L)
                val turnUserProbe = "T$turn pkg=${obs.packageName} controls=${obs.controls.size}"
                val conversationHistoryForTurn = sessionState.prefixCache.buildMessagesWithEphemeralUser(turnUserProbe)
                var preMatchedReplayCandidate: TransitionEdge? = null
                val precheckFingerprint = if (obs.uiFingerprint != 0L) obs.uiFingerprint.toString(16) else ""
                val plan: AiPlanResult? = try {
                    coroutineScope {
                        var speculativeJob: kotlinx.coroutines.Deferred<app.opensky.android.agent.StepExecResult>? = null
                        val planDeferred = async {
                            aiClient.planStep(
                                userGoal = currentGoal,
                                controls = obs.controls,
                                screenshotBase64 = effectiveShotForPlan,
                                stepHistory = compactHistoryForPrompt(stepHistory),
                                // Strictly append-only task prefix + ephemeral probe (committed only for substantive turns)
                                conversationHistory = conversationHistoryForTurn,
                                turnIndex = turn,
                                maxTurns = maxTurns,
                                foregroundPackage = obs.packageName,
                                installedApps = if (turn == 1 || obs.controls.size <= 3 || sessionState.appNotFoundLastTurn) installedApps else emptyList(),
                                closeUpMode = activeZoomForTurn != null,
                                returnedFromZoom = returnedFromZoomForTurn,
                                guardHint = effectiveGuardHintForPlan,
                                memoryContext = sessionState.taskMemory.formatForPrompt(),
                                recalledMemoryTail = effectiveRecalledMemoryTail,
                                visiblePageText = obs.visibleText,
                                softKeyboardVisible = svc.isSoftKeyboardVisible(),
                                profile = tierDecision.profile,
                                forceActionRecovery = sessionState.consecutiveEmptyPlans > 0,
                                textOnlyMode = effectiveTextOnlyForPlan,
                                sessionId = taskSessionId,
                                executionTier = effectiveTierForPlan,
                                decodeMode = effectiveDecodeMode,
                                onStreamText = { partial ->
                                    if (sessionGuard.isActive(token) && partial.isNotBlank()) {
                                        val clean = app.opensky.core.IslandStatusSanitizer.sanitize(partial, isWorking = true)
                                        callbacks.updateStatus(clean.ifBlank { "执行第 ${turn} 步" }, isWorking = true)
                                    }
                                },
                                onStepPreview = { previewStep ->
                                    val offset = previewOffsetCounter.getAndIncrement()
                                    if (!speculativeAborted.get() &&
                                        offset < PipelineEligibilityGate.MAX_SPECULATIVE_CHAIN_STEPS &&
                                        sessionGuard.isActive(token) &&
                                        sessionState.isEpochCurrent(planningEpoch) &&
                                        sessionState.pendingBargeInHint == null &&
                                        activeZoomForTurn == null &&
                                        humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE
                                    ) {
                                        val targetLabel = previewStep.number?.let { num -> obs.controls.getOrNull(num - 1)?.name } ?: previewStep.text
                                        val risk = RiskClassifier.assess(previewStep, targetLabel, prefs.approvalMode)
                                        val isTargetVerified = when (previewStep.action) {
                                            MobileAction.OPEN_APP -> !previewStep.text.isNullOrBlank()
                                            else -> previewStep.number?.let { it in 1..obs.controls.size } ?: (previewStep.x != null && previewStep.y != null)
                                        }
                                        val livePkg = svc.currentPackageName()
                                        val liveFp = if (offset == 0) svc.fastUiFingerprint() else 0L
                                        val preCheck = StaleFrameGuard.check(
                                            plannedPkg = obs.packageName,
                                            plannedUiFp = if (offset == 0) obs.uiFingerprint else 0L,
                                            livePkg = livePkg,
                                            liveUiFp = liveFp,
                                            steps = listOf(previewStep),
                                            isBlockingSystemDialog = svc.hasBlockingAppLaunchConfirmDialog()
                                        )
                                        val packageChanged = preCheck.status == StaleFrameStatus.STALE_PACKAGE_CHANGED
                                        val staleFrameDetected = preCheck.isStale
                                        val usesIndexedControls = previewStep.action == MobileAction.CLICK_NUMBER ||
                                            previewStep.action == MobileAction.CLICK_CONTROL
                                        val blockedStaleIndexedReuse = offset > 0 && usesIndexedControls
                                        val previousStepForGate = lastSpeculativeStep
                                        val canSpeculate = !risk.requiresApproval &&
                                            !blockedStaleIndexedReuse &&
                                            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                                                stepIndex = offset,
                                                step = previewStep,
                                                previousStep = previousStepForGate,
                                                isTargetVerified = isTargetVerified,
                                                packageChanged = packageChanged,
                                                staleFrameDetected = staleFrameDetected
                                            )
                                        if (canSpeculate &&
                                            sessionState.isEpochCurrent(planningEpoch) &&
                                            sessionState.pendingBargeInHint == null
                                        ) {
                                            callbacks.updateStatus(
                                                StepDescriber.describe(previewStep).ifBlank { "执行第 ${turn} 步" },
                                                isWorking = true
                                            )
                                            lastSpeculativeStep = previewStep
                                            actionJournal.record(
                                                epoch = planningEpoch,
                                                actionName = previewStep.action.name,
                                                target = previewStep.text.orEmpty().ifBlank { previewStep.reason.orEmpty() }
                                            )
                                            val priorJob = speculativeJob
                                            speculativeJob = async specAsync@{
                                                val prevRes = priorJob?.await()
                                                if (prevRes != null && (!prevRes.ok || prevRes.abortedByUser || prevRes.yieldedToHuman || prevRes.stalled)) {
                                                    speculativeAborted.set(true)
                                                    return@specAsync prevRes
                                                }
                                                if (speculativeAborted.get() ||
                                                    !sessionState.isEpochCurrent(planningEpoch) ||
                                                    sessionState.pendingBargeInHint != null
                                                ) {
                                                    speculativeAborted.set(true)
                                                    return@specAsync app.opensky.android.agent.StepExecResult(
                                                        ok = false,
                                                        summary = "已跳过过期预执行步骤（用户已插话转向或前序步骤已中止）",
                                                        abortedByUser = true
                                                    )
                                                }
                                                if (offset > 0) {
                                                    val postPrevPkg = svc.currentPackageName()
                                                    val chainPkgCheck = StaleFrameGuard.check(
                                                        plannedPkg = obs.packageName,
                                                        plannedUiFp = 0L,
                                                        livePkg = postPrevPkg,
                                                        liveUiFp = 0L,
                                                        steps = listOf(previewStep),
                                                        isBlockingSystemDialog = svc.hasBlockingAppLaunchConfirmDialog()
                                                    )
                                                    if (chainPkgCheck.status == StaleFrameStatus.STALE_PACKAGE_CHANGED) {
                                                        speculativeAborted.set(true)
                                                        return@specAsync app.opensky.android.agent.StepExecResult(
                                                            ok = false,
                                                            summary = "预执行链中止：前序动作触发应用切换 ($postPrevPkg)"
                                                        )
                                                    }
                                                }
                                                // Reuse obs.controls directly between chained same-screen steps (no redundant A11y re-scan)
                                                val res = pipeline.executeStep(
                                                    step = previewStep,
                                                    svc = svc,
                                                    controls = obs.controls,
                                                    sessionState = sessionState,
                                                    isLastInBatch = false,
                                                    isEpochValid = {
                                                        sessionState.isEpochCurrent(planningEpoch) &&
                                                            sessionState.pendingBargeInHint == null
                                                    }
                                                )
                                                speculativeStepsExecuted.add(previewStep)
                                                speculativeResults.add(res)
                                                if (!res.ok || res.abortedByUser || res.yieldedToHuman || res.stalled) {
                                                    speculativeAborted.set(true)
                                                }
                                                res
                                            }.also { activeSpeculativeJob = it }
                                        } else {
                                            speculativeAborted.set(true)
                                        }
                                    } else {
                                        speculativeAborted.set(true)
                                    }
                                }
                            )
                        }
                        val precheckJob = async(Dispatchers.Default) {
                            try {
                                val pkg = obs.packageName
                                val candidate = if (pkg.isNotBlank() && precheckFingerprint.isNotBlank()) {
                                    transitionReplayCache.snapshot().firstOrNull { edge ->
                                        edge.packageName.equals(pkg, ignoreCase = true) &&
                                            edge.structuralUiSignature == precheckFingerprint
                                    }
                                } else {
                                    null
                                }
                                val staticPromptChars = app.opensky.core.SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT.length
                                val staticPromptEstTokens = (staticPromptChars + 3) / 4
                                candidate to staticPromptEstTokens
                            } catch (ce: CancellationException) {
                                throw ce
                            }
                        }
                        activePlanJob = planDeferred
                        try {
                            val resultPlan = planDeferred.await()
                            speculativeJob?.await()
                            if (precheckJob.isCompleted && !precheckJob.isCancelled) {
                                val (matchedCandidate, promptEstTokens) = precheckJob.await()
                                preMatchedReplayCandidate = matchedCandidate
                                if (matchedCandidate != null) {
                                    app.opensky.android.agent.SoraLog.info(
                                        "PRECHECK",
                                        "replay_candidate pkg=${obs.packageName} fp=$precheckFingerprint hits=${matchedCandidate.hitCount} promptEstTokens=$promptEstTokens"
                                    )
                                }
                            }
                            resultPlan
                        } finally {
                            precheckJob.cancel()
                            activePlanJob = null
                            activeSpeculativeJob = null
                        }
                    }
                } catch (ce: CancellationException) {
                    if ((!sessionState.isEpochCurrent(planningEpoch) || sessionState.pendingBargeInHint != null) &&
                        sessionGuard.isActive(token)
                    ) {
                        null
                    } else if (humanPriorityArbiter.state != ArbiterState.AGENT_ACTIVE && sessionGuard.isActive(token)) {
                        val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.OUTSIDE_PHYSICAL_TOUCH
                        outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                        break
                    } else {
                        throw ce
                    }
                } catch (ioe: java.io.IOException) {
                    app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                        app.opensky.android.agent.TraceAnomalyKind.VLM_HTTP_ERROR,
                        ioe.message ?: "IOException",
                        severity = "CRITICAL",
                        turnOverride = turn
                    )
                    stepHistory.add("[网络中断] ${ioe.message ?: "连接异常"}")
                    while (stepHistory.size > 32) stepHistory.removeAt(0)
                    humanPriorityArbiter.pauseByUser()
                    outcome = PlanOutcome.InterruptedByHumanTakeover(TakeoverReason.MANUAL_PAUSE_BUTTON)
                    break
                }
                if (plan == null) {
                    val midBarge = sessionState.consumeBargeInHint()
                    if (midBarge != null || !sessionState.isEpochCurrent(planningEpoch)) {
                        if (midBarge != null) {
                            val injection = pendingBargeInInjection
                            pendingBargeInInjection = null
                            stepHistory.add("[用户插话] $midBarge")
                            sessionState.taskMemory.addNote("user_reply=$midBarge")
                            sessionState.resetRecoverySignals(keepGuardHint = injection)
                        } else {
                            sessionState.resetRecoverySignals()
                        }
                        consecutiveBargeRetries++
                        if (consecutiveBargeRetries > 2) {
                            turn++
                            consecutiveBargeRetries = 0
                        }
                        continue
                    }
                    app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                        app.opensky.android.agent.TraceAnomalyKind.PLAN_NULL,
                        "VLM 未返回有效规划 (plan=null)",
                        severity = "CRITICAL",
                        turnOverride = turn
                    )
                    sessionState.prefixCache.discardPendingEphemeral()
                    outcome = PlanOutcome.Failed(IllegalStateException("模型未返回有效规划（plan=null）"))
                    break
                }
                plan.tokenUsage?.let { usage -> sessionState.prefixCache.recordProviderUsage(usage) }
                val vlmElapsedMs = (android.os.SystemClock.elapsedRealtime() - vlmStartElapsedMs).coerceAtLeast(0L)
                app.opensky.android.agent.TaskTraceRecorder.recordVlmResult(
                    latencyMs = vlmElapsedMs,
                    summary = "steps=${plan.steps.size}, done=${plan.isDone}, trunc=${plan.truncatedToolJson}, reply=${plan.spokenReply.take(80)}",
                    stepsCount = plan.steps.size
                )
                app.opensky.android.agent.SoraLog.turn(
                    t = turn,
                    maxT = maxTurns,
                    tier = tier.name,
                    tierReason = tierDecision.reason,
                    vlmMs = vlmElapsedMs,
                    promptTok = plan.tokenUsage?.promptTokens ?: 0,
                    cachedTok = plan.tokenUsage?.cachedPromptTokens ?: 0,
                    pkg = obs.packageName,
                    think = tierDecision.profile.enableThinking,
                    steps = plan.steps.size,
                    isDone = plan.isDone
                )

                // Persist model note & plan status only when this plan is still from the current steer epoch!
                if (sessionState.isEpochCurrent(planningEpoch) && sessionState.pendingBargeInHint == null) {
                    if (plan.note.isNotBlank()) {
                        sessionState.taskMemory.addNote(plan.note)
                    }
                    if (plan.planStatus.isNotBlank()) {
                        sessionState.taskMemory.updatePlanStatus(plan.planStatus)
                    }
                }

                val midBarge = sessionState.consumeBargeInHint()
                if (midBarge != null || !sessionState.isEpochCurrent(planningEpoch)) {
                    if (midBarge != null) {
                        val injection = pendingBargeInInjection
                        pendingBargeInInjection = null
                        stepHistory.add("[用户插话] $midBarge")
                        sessionState.taskMemory.addNote("user_reply=$midBarge")
                        sessionState.resetRecoverySignals(keepGuardHint = injection)
                    } else {
                        sessionState.resetRecoverySignals()
                    }
                    consecutiveBargeRetries++
                    if (consecutiveBargeRetries > 2) {
                        turn++
                        consecutiveBargeRetries = 0
                    }
                    continue
                }
                consecutiveBargeRetries = 0

                if (humanPriorityArbiter.state != ArbiterState.AGENT_ACTIVE) {
                    val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.MANUAL_PAUSE_BUTTON
                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                    break
                }

                if (plan.steps.isNotEmpty() || plan.isDone) {
                    sessionState.consecutiveEmptyPlans = 0
                }
                if (plan.steps.isNotEmpty()) {
                    app.opensky.android.agent.AgentTelemetryBus.recordTurnBatching(plan.steps.size)
                }
                if (plan.steps.isEmpty()) {
                    if (plan.truncatedToolJson && internalRetries < maxInternalRetries) {
                        sessionState.prefixCache.discardPendingEphemeral()
                        app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                            app.opensky.android.agent.TraceAnomalyKind.VLM_TRUNCATED,
                            "工具 JSON 输出被截断，已触发单步重试",
                            severity = "WARNING",
                            turnOverride = turn
                        )
                        internalRetries++
                        sessionState.lastTurnFailed = true
                        if (lastTurnWasTier1) {
                            forceVisionNextTurn = true
                            forceScreenshotNextTurn = true
                            lastTurnFailed = true
                        }
                        stepHistory.add("上一轮输出因长度超限被截断，请精简 note/plan_status 并只输出 1 步。")
                        lastGuardHint = "上一轮回复过长被截断，请保持 note 和 plan_status 简短，每次只输出 1 个关键步骤。"
                        continue
                    }
                    // Fix #1: NEVER treat a non-done text-only or empty reply as task completion!
                    if (!plan.isDone) {
                        sessionState.prefixCache.discardPendingEphemeral()
                        val willRetryEmpty = sessionState.consecutiveEmptyPlans < 3 && internalRetries < maxInternalRetries
                        app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                            app.opensky.android.agent.TraceAnomalyKind.EMPTY_PLAN,
                            "steps=0, done=false, reply=${plan.spokenReply.take(80)}",
                            severity = if (willRetryEmpty) "WARNING" else "CRITICAL",
                            turnOverride = turn
                        )
                        if (willRetryEmpty) {
                            sessionState.consecutiveEmptyPlans++
                            internalRetries++
                            forceScreenshotNextTurn = true
                            if (lastTurnWasTier1) {
                                forceVisionNextTurn = true
                                lastTurnFailed = true
                            }
                            callbacks.updateStatus("正在重新规划下一步...", isWorking = true)
                            val imeOpenHint = if (svc.isSoftKeyboardVisible()) {
                                " 检测到软键盘已展开：如果文字已输入，请直接点击发送/搜索图标，或先调用 system_action(\"back\") 收起键盘，严禁重复输入或空回复。"
                            } else ""
                            lastGuardHint = (if (plan.spokenReply.isNotBlank()) {
                                "上一轮仅回复了文本（未调用 mobile_action），任务尚未完成！严禁只口播不操作，请立即调用 mobile_action 执行下一步；只有当屏幕明确显示目标全部完成时才能调用 done 并填写 evidence。"
                            } else {
                                "上一轮未返回有效动作，请基于当前屏幕调用 mobile_action 输出下一步，或确认全部完成后调用 done。"
                            }) + imeOpenHint
                            stepHistory.add("[未调用动作] 拦截纯文本/空回复，要求模型继续操作")
                            app.opensky.android.agent.TaskTraceRecorder.endTurn(
                                pkgAfter = obs.packageName,
                                uiFpAfter = obs.uiFingerprint,
                                frameHashAfter = obs.frameHash,
                                guardKind = "EMPTY_PLAN",
                                guardSeverity = "WARNING",
                                guardMessage = "steps=0 text-only reply",
                                stagnantStreak = sessionState.actionGuard.stagnantStreak
                            )
                            continue
                        }
                        app.opensky.android.agent.TaskTraceRecorder.endTurn(
                            pkgAfter = obs.packageName,
                            uiFpAfter = obs.uiFingerprint,
                            frameHashAfter = obs.frameHash,
                            guardKind = "EMPTY_PLAN",
                            guardSeverity = "CRITICAL",
                            guardMessage = "consecutive empty plans exceeded",
                            stagnantStreak = sessionState.actionGuard.stagnantStreak
                        )
                        outcome = PlanOutcome.Failed(IllegalStateException("模型连续未输出有效操作，任务未完成"))
                        break
                    }
                    // Fix #2: Two-stage Completion Verification Gate before accepting `done`
                    val effectivePlanStatus = plan.planStatus.ifBlank { sessionState.taskMemory.currentPlanStatus }
                    val compDecision = sessionState.completionGuard.evaluate(
                        app.opensky.core.CompletionCheckInput(
                            goal = sessionState.effectiveGoal(),
                            executedActionsCount = sessionState.executedActionsCount,
                            lastActionSummary = sessionState.lastActionSummary,
                            lastTurnFailed = sessionState.lastTurnFailed,
                            stagnantStreak = sessionState.actionGuard.stagnantStreak,
                            unexpectedAppExit = sessionState.unexpectedAppExit,
                            loopDetected = sessionState.loopDetected,
                            planStatus = effectivePlanStatus,
                            spokenReply = plan.spokenReply,
                            evidence = plan.doneEvidence,
                            currentPkg = obs.packageName,
                            currentUiFp = obs.uiFingerprint,
                            visiblePageText = obs.visibleText,
                            visitedPackages = sessionState.taskMemory.visitedPackages(),
                            memoryNotes = sessionState.taskMemory.allNotes(),
                            lastExecutedAction = sessionState.lastExecutedAction,
                            screenshotTaken = sessionState.taskMemory.screenshotTaken
                        )
                    )
                    if (compDecision is app.opensky.core.CompletionDecision.RejectAndVerify && internalRetries < maxInternalRetries) {
                        app.opensky.android.agent.SoraLog.guard(turn, "CompletionGuard", "REJECT", compDecision.reason.name)
                        app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                            app.opensky.android.agent.TraceAnomalyKind.COMPLETION_REJECTED,
                            "${compDecision.reason.name}: ${compDecision.reason.labelZh}",
                            severity = "WARNING",
                            turnOverride = turn
                        )
                        internalRetries++
                        sessionState.forceDetailedVerifyNextTurn = true
                        lastGuardHint = compDecision.verificationPrompt
                        stepHistory.add("[完成核验] 拦截疑似提前结束（${compDecision.reason.labelZh}），强制核对屏幕")
                        continue
                    }
                    val doneText = plan.spokenReply.ifBlank { plan.doneEvidence }
                    val explainVerdict = AntiFakeExplainGuard.evaluate(currentGoal, doneText, explainRetryCount)
                    if (explainVerdict.shouldRejectDone) {
                        explainRetryCount++
                        forceScreenshotNextTurn = true
                        sessionState.guardHint = explainVerdict.promptBlock
                        lastGuardHint = explainVerdict.promptBlock
                        app.opensky.android.agent.SoraLog.info(
                            "ANTI_FAKE_EXPLAIN",
                            "ANTI_FAKE_EXPLAIN_RETRY turn=$turn retry=$explainRetryCount reason=${explainVerdict.reason}"
                        )
                        stepHistory.add("[防敷衍讲解] 拦截空洞完成回复，强制基于屏幕真实内容重讲")
                        continue
                    }
                    outcome = PlanOutcome.Completed(plan, executedInStream)
                    val doneSample = TurnLatencySample(
                        turn = turn,
                        tier = currentTurnTier,
                        observeMs = obs.observeMs,
                        a11yMs = obs.a11yMs,
                        captureMs = effectiveCaptureMs,
                        promptMs = promptMs,
                        ttftMs = plan.ttftMs,
                        decodeMs = plan.decodeMs,
                        totalMs = ((System.nanoTime() - turnStartNs) / 1_000_000L).coerceAtLeast(0L),
                        cacheHitTokens = plan.cacheHitTokens.takeIf { it > 0 } ?: (plan.tokenUsage?.cachedPromptTokens ?: 0),
                        promptTokens = plan.promptTokens.takeIf { it > 0 } ?: (plan.tokenUsage?.promptTokens ?: 0),
                        completionTokens = plan.completionTokens.takeIf { it > 0 } ?: (plan.tokenUsage?.completionTokens ?: 0)
                    )
                    latencyTelemetry.record(doneSample)
                    app.opensky.android.agent.SoraLog.info("LATENCY", latencyTelemetry.formatTurnLog(doneSample))
                    break
                }

                // Verify whether speculative prefix steps match the finalized plan prefix BEFORE bypassing StaleFrameGuard
                val executedSpecCount = speculativeResults.size.coerceAtMost(speculativeStepsExecuted.size)
                val matchedPrefixCount = run {
                    var matched = 0
                    while (matched < executedSpecCount && matched < plan.steps.size) {
                        val spec = speculativeStepsExecuted[matched]
                        val finalStep = plan.steps[matched].let { raw ->
                            if (activeZoomForTurn != null) ZoomMapper.mapStepToFullScreen(raw, activeZoomForTurn) else raw
                        }
                        val isEq = spec.action == finalStep.action &&
                            spec.number == finalStep.number &&
                            spec.text == finalStep.text &&
                            spec.submit == finalStep.submit &&
                            spec.x == finalStep.x &&
                            spec.y == finalStep.y &&
                            spec.x2 == finalStep.x2 &&
                            spec.y2 == finalStep.y2 &&
                            spec.dy == finalStep.dy &&
                            spec.scale == finalStep.scale &&
                            spec.durationMs == finalStep.durationMs &&
                            spec.effect == finalStep.effect &&
                            spec.abortPolicy == finalStep.abortPolicy
                        if (!isEq) break
                        matched++
                    }
                    matched
                }
                val specMatchesFinalStep0 = matchedPrefixCount > 0
                if (executedSpecCount > 0 && !specMatchesFinalStep0) {
                    val rollbackPlan = actionJournal.planRollbackOnSteer(
                        staleEpoch = planningEpoch,
                        newEpoch = planningEpoch,
                        patchKind = app.opensky.core.GoalPatchKind.MODIFY_PARAM,
                        replacementTarget = plan.steps.firstOrNull()?.text
                    )
                    val compSummary = rollbackPlan.compensations.joinToString { "${it.op.name}:${it.target}" }
                    app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                        app.opensky.android.agent.TraceAnomalyKind.SPECULATIVE_MISMATCH,
                        "spec=${speculativeStepsExecuted.firstOrNull()?.action} vs final=${plan.steps.firstOrNull()?.action} superseded=${rollbackPlan.supersededEntries.size} blockedIrreversible=${rollbackPlan.blockedIrreversible} compensations=[$compSummary]",
                        severity = "WARNING",
                        turnOverride = turn
                    )
                    app.opensky.android.agent.SoraLog.info(
                        "SPECULATIVE",
                        "SPECULATIVE_MISMATCH dirty=true turn=$turn matched=0/$executedSpecCount superseded=${rollbackPlan.supersededEntries.size} blockedIrreversible=${rollbackPlan.blockedIrreversible} compensations=[$compSummary]"
                    )
                    forceScreenshotNextTurn = true
                    speculativeStepsExecuted.clear()
                    speculativeResults.clear()
                    if (internalRetries < maxInternalRetries) {
                        internalRetries++
                        stepHistory.add("[预执行偏差] 流式首步与最终规划不一致，已记录回滚建议并强制重拍屏幕")
                        continue
                    }
                } else if (executedSpecCount > 0 && matchedPrefixCount < executedSpecCount) {
                    val rollbackPlan = actionJournal.planRollbackOnSteer(
                        staleEpoch = planningEpoch,
                        newEpoch = planningEpoch,
                        patchKind = app.opensky.core.GoalPatchKind.MODIFY_PARAM,
                        replacementTarget = plan.steps.getOrNull(matchedPrefixCount)?.text
                    )
                    val compSummary = rollbackPlan.compensations.joinToString { "${it.op.name}:${it.target}" }
                    forceScreenshotNextTurn = true
                    app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                        app.opensky.android.agent.TraceAnomalyKind.SPECULATIVE_MISMATCH,
                        "prefix_matched=$matchedPrefixCount/$executedSpecCount superseded=${rollbackPlan.supersededEntries.size} blockedIrreversible=${rollbackPlan.blockedIrreversible} compensations=[$compSummary]",
                        severity = "WARNING",
                        turnOverride = turn
                    )
                    app.opensky.android.agent.SoraLog.info(
                        "SPECULATIVE",
                        "SPECULATIVE_MISMATCH dirty=true turn=$turn matched=$matchedPrefixCount/$executedSpecCount superseded=${rollbackPlan.supersededEntries.size} blockedIrreversible=${rollbackPlan.blockedIrreversible} compensations=[$compSummary]"
                    )
                }

                // Zero-token StaleFrameGuard check before running UI-dependent clicks/taps (skip ONLY if matching prefix already ran speculatively)
                val staleVerdict = if (specMatchesFinalStep0) {
                    app.opensky.core.StaleFrameVerdict(app.opensky.core.StaleFrameStatus.FRESH)
                } else {
                    StaleFrameGuard.check(
                        plannedPkg = obs.packageName,
                        plannedUiFp = obs.uiFingerprint,
                        livePkg = svc.currentPackageName(),
                        liveUiFp = svc.fastUiFingerprint(),
                        steps = plan.steps,
                        isBlockingSystemDialog = svc.hasBlockingAppLaunchConfirmDialog()
                    )
                }
                if (staleVerdict.isStale) {
                    val isUiMutatedOnly = staleVerdict.status == app.opensky.core.StaleFrameStatus.STALE_UI_MUTATED
                    val firstStep = plan.steps.firstOrNull()
                    val isVisualApp = TurnObservationManager.isVisualMediaPackage(obs.packageName)
                    var targetStableProceed = false
                    if (isUiMutatedOnly && firstStep != null) {
                        when (firstStep.action) {
                            MobileAction.SWIPE, MobileAction.SCROLL, MobileAction.PINCH -> {
                                if (isVisualApp) targetStableProceed = true
                            }
                            MobileAction.CLICK_CONTROL -> {
                                val fresh = svc.captureControls(namedSearch = true, updateTierSignals = false)
                                if (app.opensky.core.ControlNormalizer.findUniqueByName(fresh, firstStep.text.orEmpty()) != null) {
                                    targetStableProceed = true
                                }
                            }
                            MobileAction.CLICK_NUMBER -> {
                                val orig = firstStep.number?.let { obs.controls.getOrNull(it - 1) }
                                if (orig != null) {
                                    val fresh = svc.captureControls(maxNodesOverride = 120, updateTierSignals = false)
                                    targetStableProceed = fresh.any { c ->
                                        c.name == orig.name &&
                                            kotlin.math.abs(c.centerX - orig.centerX) <= 24 &&
                                            kotlin.math.abs(c.centerY - orig.centerY) <= 24
                                    }
                                }
                            }
                            MobileAction.TAP -> {
                                val tx = firstStep.x
                                val ty = firstStep.y
                                if (tx != null && ty != null) {
                                    val fresh = svc.captureControls(maxNodesOverride = 120, updateTierSignals = false)
                                    val origAtTap = obs.controls.firstOrNull { c ->
                                        kotlin.math.abs(c.centerX - tx) <= 32 && kotlin.math.abs(c.centerY - ty) <= 32
                                    }
                                    targetStableProceed = if (origAtTap != null) {
                                        fresh.any { c ->
                                            c.name == origAtTap.name &&
                                                kotlin.math.abs(c.centerX - origAtTap.centerX) <= 24 &&
                                                kotlin.math.abs(c.centerY - origAtTap.centerY) <= 24
                                        }
                                    } else {
                                        isVisualApp && fresh.size >= (obs.controls.size * 0.7f).toInt()
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }
                    if (targetStableProceed) {
                        consecutiveStaleAborts = 0
                        stepHistory.add("[目标稳态确认] 界面微动但目标未漂移，直接执行")
                    } else if (isUiMutatedOnly && consecutiveStaleAborts >= 1) {
                        // Never deadlock on dynamic UI (e.g., animated WebView, live ticker, or modal):
                        // same package confirmed -> proceed with execution instead of infinite retry.
                        consecutiveStaleAborts = 0
                        stepHistory.add("[动态界面直行] 同一应用内界面微动，直接执行当前动作")
                    } else {
                        if (isUiMutatedOnly) consecutiveStaleAborts++ else consecutiveStaleAborts = 0
                        app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                            app.opensky.android.agent.TraceAnomalyKind.STALE_FRAME,
                            "${staleVerdict.status.name}: ${staleVerdict.reason.orEmpty()}",
                            severity = "INFO",
                            turnOverride = turn
                        )
                        internalRetries++
                        lastGuardHint = staleVerdict.reason
                        stepHistory.add("[界面已变化] 跳过旧坐标点击，重新观察当前屏幕")
                        continue
                    }
                } else {
                    consecutiveStaleAborts = 0
                }

                val executedSummaries = mutableListOf<String>()
                var pendingSpecialFlow = false
                var turnFailed = false
                var batchAbortedMidway = false
                var batchAnchorPkg = obs.packageName
                var batchAnchorFp = obs.uiFingerprint
                var lastBatchStep: ActionStep? = null
                var liveControls: List<NormalizedControl> = obs.controls
                var turnExecMs = 0L
                var turnSettleMs = 0L
                var turnActionCount = 0
                var turnSpeculativeUsed = false

                for ((stepIdx, rawStep) in plan.steps.withIndex()) {
                    if (!sessionGuard.isActive(token)) break
                    if (!sessionState.isEpochCurrent(planningEpoch) || sessionState.pendingBargeInHint != null) {
                        batchAbortedMidway = true
                        break
                    }
                    val step = if (activeZoomForTurn != null) {
                        ZoomMapper.mapStepToFullScreen(rawStep, activeZoomForTurn)
                    } else {
                        rawStep
                    }
                    var effectiveStep = step

                    // Mid-batch safety guard: abort stale tail coordinates if an earlier step mutated screen/app
                    // Skip for steps already executed as part of the verified speculative prefix.
                    val prevStep = lastBatchStep
                    if (stepIdx >= matchedPrefixCount && stepIdx > 0 && prevStep != null) {
                        val livePkg = svc.currentPackageName()
                        val liveFp = svc.fastUiFingerprint()
                        val midVerdict = StaleFrameGuard.checkMidBatch(
                            prevPkg = batchAnchorPkg,
                            prevUiFp = batchAnchorFp,
                            livePkg = livePkg,
                            liveUiFp = liveFp,
                            lastExecuted = prevStep,
                            nextStep = step,
                            isBlockingSystemDialog = svc.hasBlockingAppLaunchConfirmDialog()
                        )
                        if (midVerdict.isStale) {
                            var regrounded = false
                            if (midVerdict.status == app.opensky.core.StaleFrameStatus.STALE_UI_MUTATED) {
                                when (step.action) {
                                    MobileAction.CLICK_CONTROL -> {
                                        var freshControls = svc.captureControls(namedSearch = true, updateTierSignals = false)
                                        var found = app.opensky.core.ControlNormalizer.findUniqueByName(
                                            freshControls,
                                            step.text.orEmpty()
                                        )
                                        var attempt = 0
                                        while (found == null && attempt < 2 && sessionGuard.isActive(token) &&
                                            sessionState.isEpochCurrent(planningEpoch) &&
                                            sessionState.pendingBargeInHint == null
                                        ) {
                                            attempt++
                                            delay(160L)
                                            freshControls = svc.captureControls(namedSearch = true, updateTierSignals = false)
                                            found = app.opensky.core.ControlNormalizer.findUniqueByName(
                                                freshControls,
                                                step.text.orEmpty()
                                            )
                                        }
                                        if (found != null) {
                                            liveControls = freshControls
                                            regrounded = true
                                            val suffix = if (attempt > 0) "(重试${attempt}次)" else ""
                                            stepHistory.add("[批内语义重定位$suffix] ${found.name}")
                                        }
                                    }
                                    MobileAction.CLICK_NUMBER -> {
                                        val origCtrl = step.number?.let { obs.controls.getOrNull(it - 1) }
                                        if (origCtrl != null) {
                                            val freshControls = svc.captureControls(maxNodesOverride = 120, updateTierSignals = false)
                                            val samePosMatch = freshControls.firstOrNull { c ->
                                                c.name == origCtrl.name &&
                                                    kotlin.math.abs(c.centerX - origCtrl.centerX) <= 24 &&
                                                    kotlin.math.abs(c.centerY - origCtrl.centerY) <= 24
                                            }
                                            val isUniqueName = origCtrl.name.isNotBlank() &&
                                                freshControls.count { it.name == origCtrl.name } == 1
                                            val imeShiftedMatch = if (samePosMatch == null && isUniqueName) {
                                                freshControls.firstOrNull { c ->
                                                    c.name == origCtrl.name &&
                                                        kotlin.math.abs(c.centerX - origCtrl.centerX) <= 40 &&
                                                        kotlin.math.abs(c.centerY - origCtrl.centerY) <= 260
                                                }
                                            } else {
                                                null
                                            }
                                            val stillThere = samePosMatch ?: imeShiftedMatch
                                            if (stillThere != null) {
                                                liveControls = freshControls
                                                effectiveStep = step.copy(
                                                    action = MobileAction.CLICK_CONTROL,
                                                    text = stillThere.name
                                                )
                                                regrounded = true
                                                val tag = if (imeShiftedMatch != null) "批内偏移重定位" else "批内坐标稳态确认"
                                                stepHistory.add("[$tag] ${stillThere.name}")
                                            }
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                            if (!regrounded) {
                                batchAbortedMidway = true
                                val remainingCount = plan.steps.size - stepIdx
                                val skipMsg = "[批处理安全中止] 第${stepIdx}步后界面变化，跳过剩余${remainingCount}步并重新观察"
                                executedSummaries.add(skipMsg)
                                stepHistory.add(skipMsg)
                                lastGuardHint = midVerdict.reason
                                app.opensky.android.agent.SoraLog.guard(
                                    t = turn,
                                    kind = "StaleFrameMidBatch",
                                    decision = "abort_remaining=$remainingCount",
                                    detail = midVerdict.reason.orEmpty()
                                )
                                break
                            }
                        } else if (step.action == MobileAction.CLICK_CONTROL &&
                            (prevStep.action == MobileAction.TAP ||
                                prevStep.action == MobileAction.CLICK_NUMBER ||
                                prevStep.action == MobileAction.TYPE)
                        ) {
                            val freshControls = svc.captureControls(namedSearch = true, updateTierSignals = false)
                            if (freshControls.isNotEmpty()) {
                                liveControls = freshControls
                            }
                        }
                        batchAnchorPkg = livePkg
                        batchAnchorFp = liveFp
                    }

                    if (step.action == MobileAction.ASK_USER) {
                        preCaptureJob?.cancel()
                        preCaptureJob = null
                        val answer = callbacks.askUserClarification(step.text ?: "请补充说明", step.options)
                        stepHistory.add("[用户补充] ${answer ?: "超时未回复"}")
                        if (answer != null) {
                            sessionState.taskMemory.addNote("user_reply=$answer")
                        }
                        sessionState.resetRecoverySignals()
                        if (answer == null) {
                            outcome = PlanOutcome.Cancelled(executedInStream)
                            break
                        }
                        pendingSpecialFlow = true
                        break
                    }
                    if (step.action == MobileAction.ZOOM) {
                        val region = ZoomMapper.fromStep(step)
                        if (region == null) {
                            lastGuardHint = "ZOOM 区域无效(需 0..1000 且宽高合理)，请直接基于当前画面操作。"
                        } else if (sessionState.zoomCount < ZoomMapper.MAX_ZOOM_PER_REQUEST) {
                            sessionState.activeZoom = region
                            sessionState.zoomCount++
                            executedSummaries.add("放大查看区域")
                        } else {
                            lastGuardHint = "已达到本任务最大放大次数，请直接基于当前画面操作。"
                        }
                        pendingSpecialFlow = true
                        break
                    }
                    if (step.action == MobileAction.RECALL_SCREEN) {
                        if (observationManager.visualMemory.size == 0 || sessionState.recallCount >= 2) {
                            lastGuardHint = "当前没有可回看的历史画面（或已达回看上限），严禁再次调用 recall_screen！请直接基于当前屏幕执行下一步，或若信息不足请调用 ask_user。"
                            executedSummaries.add("跳过无效回看")
                        } else {
                            sessionState.recallCount++
                            val recalled = if (step.number != null) {
                                listOfNotNull(observationManager.visualMemory.recallByTurn(step.number!!))
                            } else {
                                observationManager.visualMemory.recallByQuery(step.text.orEmpty())
                            }
                            if (recalled.isEmpty()) {
                                lastGuardHint = "历史画面中未找到匹配记录，请勿重复调用 recall_screen，直接基于当前屏幕继续执行。"
                            } else {
                                sessionState.recalledFramesHint = observationManager.visualMemory.formatRecallContext(recalled)
                            }
                            executedSummaries.add("回看历史画面(${recalled.size}条)")
                        }
                        pendingSpecialFlow = true
                        break
                    }
                    if (step.action == MobileAction.DONE) {
                        // Never bypass CompletionGuard on explicit DONE steps; evaluate after loop
                        break
                    }

                    // v5.5.0: Skip redundant WAIT immediately after SWIPE/SCROLL (StepExecutionPipeline already settled it)
                    if (ActionValidator.shouldSkipRedundantWait(prevStep?.action, effectiveStep)) {
                        val skipMsg = "[跳过冗余等待] ${prevStep?.action?.name} 后无需额外 WAIT"
                        executedSummaries.add(skipMsg)
                        stepHistory.add(skipMsg)
                        continue
                    }

                    // v5.5.0: Guard blank CLICK_NUMBER / SYSTEM_ACTION without poisoning lastTurnFailed
                    if (effectiveStep.action == MobileAction.CLICK_NUMBER || effectiveStep.action == MobileAction.SYSTEM_ACTION) {
                        val validationError = ActionValidator.validate(effectiveStep)
                        if (validationError != null) {
                            val hint = "INVALID_STEP: 动作参数缺失，请重新指定有效控件编号或动作名。"
                            lastGuardHint = hint
                            val skipMsg = "[跳过无效动作] ${effectiveStep.action.name}: $validationError"
                            executedSummaries.add(skipMsg)
                            stepHistory.add(skipMsg)
                            continue
                        }
                    }

                    val isLastInBatch = (stepIdx == plan.steps.lastIndex)
                    val batchBadge = if (plan.steps.size > 1) stepIdx + 1 else null
                    val activeControlsForStep = if (effectiveStep.action == MobileAction.CLICK_NUMBER) obs.controls else liveControls
                    val stepDesc = if (effectiveStep.action == MobileAction.PINCH) {
                        val s = effectiveStep.scale ?: 1.0f
                        when {
                            s > 1.05f -> "双指放大"
                            s < 0.95f -> "双指缩小"
                            else -> "双指缩放"
                        }
                    } else {
                        app.opensky.android.agent.StepDescriber.describe(effectiveStep, activeControlsForStep)
                    }
                    val progressText = if (stepDesc.startsWith("正在") || stepDesc.startsWith("等待") || stepDesc.startsWith("跳过")) {
                        stepDesc
                    } else {
                        "正在$stepDesc"
                    }
                    val cleanStep = app.opensky.core.IslandStatusSanitizer.sanitize(
                        progressText,
                        isWorking = true
                    )
                    val stepLabel = cleanStep.ifBlank { "执行第 ${turn} 步" }
                    callbacks.updateStatus(stepLabel, isWorking = true)
                    callbacks.onStepProgress(turn, maxTurns, stepLabel, tier)
                    val specMatch = stepIdx < matchedPrefixCount
                    val res = if (specMatch) {
                        val sr = speculativeResults[stepIdx]
                        if (isLastInBatch && sr.ok && sr.afterControls == null) {
                            pipeline.finalizeSpeculativeLastStep(effectiveStep, svc, sessionState, sr)
                        } else {
                            sr
                        }
                    } else {
                        pipeline.executeStep(
                            effectiveStep,
                            svc,
                            activeControlsForStep,
                            sessionState,
                            isLastInBatch = isLastInBatch,
                            batchIndex = batchBadge,
                            isEpochValid = {
                                sessionState.isEpochCurrent(planningEpoch) &&
                                    sessionState.pendingBargeInHint == null
                            }
                        )
                    }
                    turnExecMs += res.execMs
                    turnSettleMs += res.settleMs
                    turnActionCount++
                    if (specMatch) turnSpeculativeUsed = true
                    if (isLastInBatch) {
                        res.afterControls?.let { liveControls = it }
                    }
                    if (plan.steps.size > 1) {
                        app.opensky.android.agent.SoraLog.batch(
                            t = turn,
                            index = stepIdx,
                            total = plan.steps.size,
                            action = effectiveStep.action.name,
                            ok = res.ok,
                            noOpStreak = sessionState.consecutiveNoOpTaps,
                            fpSame = res.stalled,
                            abort = if (!res.ok) res.summary else null
                        )
                    }
                    lastBatchStep = effectiveStep
                    executedInStream.add(effectiveStep)
                    executedSummaries.add(res.summary)
                    sessionState.executedActionsCount++
                    sessionState.lastActionSummary = res.summary
                    sessionState.lastExecutedAction = effectiveStep.action
                    if (!specMatch) {
                        actionJournal.record(
                            epoch = planningEpoch,
                            actionName = effectiveStep.action.name,
                            target = effectiveStep.text.orEmpty().ifBlank { effectiveStep.reason.orEmpty() }
                        )
                    }
                    sessionState.completionGuard.onActionExecuted()
                    if (res.ok && sessionState.taskMemory.goalTargetCount > 0) {
                        val verb = sessionState.taskMemory.targetActionVerb
                        if (verb.isNotBlank()) {
                            val resolvedControlName = effectiveStep.number
                                ?.let { num -> activeControlsForStep.getOrNull(num - 1)?.name }
                                .orEmpty()
                            val haystack = buildString {
                                append(stepDesc).append(' ')
                                append(res.summary).append(' ')
                                append(effectiveStep.text.orEmpty()).append(' ')
                                append(resolvedControlName)
                            }
                            val matched = when (verb) {
                                "点赞" -> (haystack.contains("点赞") || haystack.contains("喜欢") || haystack.contains("未点赞")) &&
                                    !haystack.contains("评论") &&
                                    !haystack.contains("转发") &&
                                    !haystack.contains("收藏") &&
                                    !haystack.contains("分享") &&
                                    !haystack.contains("已点赞") &&
                                    !haystack.contains("取消点赞") &&
                                    !haystack.contains("取消赞")
                                "收藏" -> haystack.contains("收藏") &&
                                    !haystack.contains("已收藏") &&
                                    !haystack.contains("取消收藏")
                                "关注" -> haystack.contains("关注") &&
                                    !haystack.contains("已关注") &&
                                    !haystack.contains("取消关注")
                                "评论" -> haystack.contains("评论")
                                else -> haystack.contains(verb)
                            }
                            if (matched && sessionState.taskMemory.recordTargetHit(res.summary.take(24))) {
                                callbacks.onStepProgress(
                                    turn,
                                    maxTurns,
                                    "${sessionState.taskMemory.targetActionVerb} ${sessionState.taskMemory.formatTargetProgressShort()}",
                                    tier
                                )
                            }
                        }
                    }
                    if (res.ok && stepIdx == 0 && turn <= 3 && step.action == MobileAction.OPEN_APP) {
                        voiceOutput?.speakMilestone(res.summary.substringBefore(" · "))
                    }
                    pills.add(StepPillItem(res.summary, if (res.ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                    while (pills.size > 32) pills.removeAt(0)
                    stepHistory.add(res.summary)
                    while (stepHistory.size > 32) stepHistory.removeAt(0)
                    sessionState.lastTurnFailed = !res.ok
                    if (!res.ok) {
                        turnFailed = true
                    }
                    if (step.action == MobileAction.OPEN_APP) {
                        sessionState.appNotFoundLastTurn = !res.ok
                    }
                    if (res.yieldedToHuman) {
                        val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.MANUAL_PAUSE_BUTTON
                        outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                        break
                    }
                    if (res.abortedByUser) {
                        outcome = PlanOutcome.Cancelled(executedInStream)
                        break
                    }
                    if (!res.ok) {
                        val remainingCount = plan.steps.size - stepIdx - 1
                        if (remainingCount > 0) {
                            val skipMsg = "[批处理中止] 前序步骤失败，已跳过剩余${remainingCount}步"
                            executedSummaries.add(skipMsg)
                            stepHistory.add(skipMsg)
                        }
                        break
                    }
                }

                // Set returnedFromZoom only after a zoomed turn actually executed a step
                if (activeZoomForTurn != null && executedInStream.isNotEmpty() && !pendingSpecialFlow) {
                    sessionState.returnedFromZoom = true
                }

                // Record turn summary into TaskMemory & PrefixCacheSession so cross-app tasks keep complete context
                if (executedSummaries.isNotEmpty()) {
                    val turnSummary = executedSummaries.joinToString("; ")
                    sessionState.taskMemory.recordTurn(turn, turnSummary, obs.packageName)
                    val isPureTransientWait = executedInStream.isEmpty() || (
                        executedInStream.all { it.action == MobileAction.WAIT } &&
                            !pendingSpecialFlow &&
                            !turnFailed
                        )
                    val afterFpForEvict = if (isPureTransientWait) svc.fastUiFingerprint() else 0L
                    val waitHadNoScreenChange = isPureTransientWait && (afterFpForEvict == 0L || afterFpForEvict == obs.uiFingerprint)
                    if (waitHadNoScreenChange) {
                        sessionState.prefixCache.discardPendingEphemeral()
                    } else if (sessionState.pendingBargeInHint == null) {
                        val imageTag = if (!useTier1TextOnly && obs.screenshotBase64 != null) "[IMG:T$turn]" else null
                        sessionState.prefixCache.recordTurnAndMaybeBatchEvict(
                            turnIndex = turn,
                            textInstruction = "$turnUserProbe -> $turnSummary",
                            imageTokenTag = imageTag,
                            keepRecentImages = app.opensky.core.PrefixCacheSession.DEFAULT_KEEP_RECENT_IMAGES
                        )
                    }
                } else {
                    sessionState.prefixCache.discardPendingEphemeral()
                }

                // Evaluate ActionGuard for loop, repeat, oscillation, and unexpected app exit protection!
                if (executedInStream.isNotEmpty() &&
                    outcome !is PlanOutcome.InterruptedByHumanTakeover &&
                    outcome !is PlanOutcome.Cancelled &&
                    outcome !is PlanOutcome.Completed
                ) {
                    val actionSignature = executedInStream.joinToString("|") { step ->
                        buildString {
                            append(step.action.name)
                            step.number?.let { append('#').append(it) }
                            step.text?.takeIf { it.isNotBlank() }?.let { append(':').append(it.take(40)) }
                            if (step.x != null && step.y != null) {
                                append('@').append(step.x).append(',').append(step.y)
                            }
                        }
                    }
                    observationManager.markActionCompleted()
                    loopCorrectionAdvisor.recordTurn(actionSignature, obs.packageName, obs.uiFingerprint)
                    val afterPkg = svc.currentPackageName()
                    val afterFp = svc.fastUiFingerprint()
                    if (plan.steps.size == 1 &&
                        !turnFailed &&
                        !sessionState.lastTurnFailed &&
                        executedInStream.size == 1 &&
                        obs.packageName.isNotBlank() &&
                        obs.uiFingerprint != 0L &&
                        afterFp != 0L &&
                        afterFp != obs.uiFingerprint
                    ) {
                        val singleStep = executedInStream.first()
                        val targetCtrl = singleStep.number?.let { obs.controls.getOrNull(it - 1) }
                            ?: singleStep.text?.takeIf { it.isNotBlank() }?.let { txt ->
                                obs.controls.firstOrNull { it.name.equals(txt, ignoreCase = true) }
                            }
                        val targetLabel = targetCtrl?.name ?: singleStep.text
                        if (ReplaySafetyGate.isStepSafeToCache(singleStep, targetLabel)) {
                            val norm = GoalTemplateNormalizer.normalize(currentGoal)
                            val param = norm.parameter
                            val stepText = singleStep.text
                            val parameterized = singleStep.action == MobileAction.TYPE &&
                                !singleStep.submit &&
                                !param.isNullOrBlank() &&
                                stepText != null &&
                                stepText.contains(param)
                            val actionTemplate = if (parameterized) {
                                singleStep.copy(text = stepText!!.replace(param!!, GoalTemplateNormalizer.PARAM_TOKEN))
                            } else {
                                singleStep
                            }
                            val controlFp = targetCtrl?.let {
                                ReplayControlFingerprint(text = it.name, role = it.role, packageName = obs.packageName)
                            }
                            candidateReplayEdges.add(
                                TransitionEdge(
                                    packageName = obs.packageName,
                                    normalizedGoalTemplate = norm.template,
                                    structuralUiSignature = obs.uiFingerprint.toString(16),
                                    actionTemplate = actionTemplate,
                                    targetControlFingerprint = controlFp,
                                    expectedNextSignature = afterFp.toString(16),
                                    parameterPlaceholder = if (parameterized) GoalTemplateNormalizer.PARAM_TOKEN else null,
                                    hitCount = 1,
                                    lastUsedEpochMs = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                    // Only capture a post-turn pixel hash when the A11y fingerprint did not already prove UI change
                    val needVisualHash = obs.controls.size <= 4 || afterFp == 0L || afterFp == obs.uiFingerprint
                    val afterHash = if (needVisualHash) svc.captureFrameHash() else 0L
                    val isLauncherAfter = svc.isLauncherPackage(afterPkg)
                    val verdict = sessionState.actionGuard.evaluate(
                        steps = executedInStream,
                        beforeHash = obs.frameHash,
                        afterHash = afterHash,
                        beforeUiFp = obs.uiFingerprint,
                        afterUiFp = afterFp,
                        beforePkg = obs.packageName,
                        afterPkg = afterPkg,
                        isLauncherAfter = isLauncherAfter,
                        stepFailed = (turnFailed || sessionState.lastTurnFailed)
                    )
                    if (verdict.severity != GuardSeverity.NONE) {
                        lastGuardHint = listOfNotNull(lastGuardHint, verdict.message).joinToString("\n")
                        sessionState.loopDetected = verdict.kind in setOf(
                            app.opensky.core.GuardKind.OSCILLATION_LOOP,
                            app.opensky.core.GuardKind.STAGNANT_LOOP
                        )
                        sessionState.unexpectedAppExit = (verdict.kind == app.opensky.core.GuardKind.UNEXPECTED_APP_EXIT)
                        val traceAnomalyKind = when (verdict.kind) {
                            app.opensky.core.GuardKind.OSCILLATION_LOOP -> app.opensky.android.agent.TraceAnomalyKind.OSCILLATION_LOOP
                            app.opensky.core.GuardKind.STAGNANT_LOOP -> if (verdict.message.orEmpty().contains("INPUT-SUBMIT CHURN")) {
                                app.opensky.android.agent.TraceAnomalyKind.INPUT_SUBMIT_CHURN
                            } else {
                                app.opensky.android.agent.TraceAnomalyKind.STAGNANT_LOOP
                            }
                            app.opensky.core.GuardKind.UNEXPECTED_APP_EXIT -> app.opensky.android.agent.TraceAnomalyKind.UNEXPECTED_APP_EXIT
                            app.opensky.core.GuardKind.CLICK_NO_EFFECT -> app.opensky.android.agent.TraceAnomalyKind.CLICK_NO_EFFECT
                            app.opensky.core.GuardKind.SCROLL_BOUNDARY -> app.opensky.android.agent.TraceAnomalyKind.SCROLL_BOUNDARY
                            app.opensky.core.GuardKind.REPEAT_ACTION -> app.opensky.android.agent.TraceAnomalyKind.REPEAT_ACTION
                            else -> null
                        }
                        if (traceAnomalyKind != null) {
                            app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                                traceAnomalyKind,
                                verdict.message.orEmpty(),
                                severity = verdict.severity.name,
                                turnOverride = turn
                            )
                        }
                        if (verdict.severity == GuardSeverity.CRITICAL) {
                            stepHistory.add("[防循环提醒] ${verdict.message}")
                            // Deterministic rescue: when stuck in stagnant/input-churn loop with IME covering Send/Search button, dismiss keyboard once!
                            if (verdict.kind == app.opensky.core.GuardKind.STAGNANT_LOOP && svc.isSoftKeyboardVisible()) {
                                runCatching { svc.runSystemAction("back") }
                                stepHistory.add("[防卡死自救] 检测到软键盘遮挡且界面停滞，已自动收起键盘以暴露发送/确认按钮")
                            }
                        }
                    } else {
                        sessionState.loopDetected = false
                        sessionState.unexpectedAppExit = false
                    }
                    app.opensky.android.agent.TaskTraceRecorder.endTurn(
                        pkgAfter = afterPkg,
                        uiFpAfter = afterFp,
                        frameHashAfter = afterHash,
                        guardKind = verdict.kind.name,
                        guardSeverity = verdict.severity.name,
                        guardMessage = verdict.message.orEmpty(),
                        stagnantStreak = sessionState.actionGuard.stagnantStreak
                    )
                    if (verdict.shouldAskUser) {
                        val targetHint = executedInStream.lastOrNull()?.text?.takeIf { it.isNotBlank() }
                            ?: executedInStream.lastOrNull()?.reason?.takeIf { it.isNotBlank() }
                        val promptMsg = verdict.askUserPrompt
                            ?: buildStagnantTakeoverMessage(sessionState.actionGuard.stagnantStreak, targetHint)
                        stepHistory.add("[自动请求协助] $promptMsg")
                        preCaptureJob?.cancel()
                        preCaptureJob = null
                        val answer = callbacks.askUserClarification(
                            promptMsg,
                            listOf("我已手动点好，继续", "换种方式", "结束任务")
                        )
                        stepHistory.add("[用户补充] ${answer ?: "超时未回复"}")
                        if (answer != null) {
                            sessionState.taskMemory.addNote("user_reply=$answer")
                        }
                        sessionState.resetRecoverySignals()
                        if (answer == null || answer.contains("结束任务")) {
                            outcome = PlanOutcome.Cancelled(executedInStream)
                            break
                        }
                        pendingSpecialFlow = true
                    }
                }

                val requestedDone = plan.isDone || plan.steps.any { it.action == MobileAction.DONE }
                if (outcome !is PlanOutcome.InterruptedByHumanTakeover &&
                    outcome !is PlanOutcome.Cancelled &&
                    !turnFailed &&
                    !batchAbortedMidway &&
                    !pendingSpecialFlow &&
                    !sessionState.unexpectedAppExit &&
                    !sessionState.loopDetected &&
                    requestedDone
                ) {
                    val liveDonePkg = svc.currentPackageName().ifBlank { obs.packageName }
                    val liveDoneFp = svc.fastUiFingerprint().takeIf { it != 0L } ?: obs.uiFingerprint
                    val liveVisibleText = runCatching { svc.captureVisiblePageText(maxChars = 1600) }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: obs.visibleText
                    if (liveDonePkg.isNotBlank() && liveDonePkg != svc.packageName) {
                        sessionState.taskMemory.recordVisitedPackage(liveDonePkg)
                    }
                    val effectivePlanStatus = plan.planStatus.ifBlank { sessionState.taskMemory.currentPlanStatus }
                    val compDecision = sessionState.completionGuard.evaluate(
                        app.opensky.core.CompletionCheckInput(
                            goal = sessionState.effectiveGoal(),
                            executedActionsCount = sessionState.executedActionsCount,
                            lastActionSummary = sessionState.lastActionSummary,
                            lastTurnFailed = sessionState.lastTurnFailed,
                            stagnantStreak = sessionState.actionGuard.stagnantStreak,
                            unexpectedAppExit = sessionState.unexpectedAppExit,
                            loopDetected = sessionState.loopDetected,
                            planStatus = effectivePlanStatus,
                            spokenReply = plan.spokenReply,
                            evidence = plan.doneEvidence,
                            currentPkg = liveDonePkg,
                            currentUiFp = liveDoneFp,
                            visiblePageText = liveVisibleText,
                            visitedPackages = sessionState.taskMemory.visitedPackages(),
                            memoryNotes = sessionState.taskMemory.allNotes(),
                            lastExecutedAction = sessionState.lastExecutedAction,
                            screenshotTaken = sessionState.taskMemory.screenshotTaken
                        )
                    )
                    if (compDecision is app.opensky.core.CompletionDecision.RejectAndVerify && internalRetries < maxInternalRetries) {
                        app.opensky.android.agent.SoraLog.guard(turn, "CompletionGuard", "REJECT_POST_STEP", compDecision.reason.name)
                        app.opensky.android.agent.TaskTraceRecorder.recordAnomaly(
                            app.opensky.android.agent.TraceAnomalyKind.COMPLETION_REJECTED,
                            "POST_STEP ${compDecision.reason.name}: ${compDecision.reason.labelZh}",
                            severity = "WARNING",
                            turnOverride = turn
                        )
                        internalRetries++
                        sessionState.forceDetailedVerifyNextTurn = true
                        lastGuardHint = compDecision.verificationPrompt
                        stepHistory.add("[完成核验] 拦截提前结束（${compDecision.reason.labelZh}），强制核对屏幕")
                        continue
                    }
                    val doneText = plan.spokenReply.ifBlank { plan.doneEvidence }
                    val explainVerdict = AntiFakeExplainGuard.evaluate(currentGoal, doneText, explainRetryCount)
                    if (explainVerdict.shouldRejectDone) {
                        explainRetryCount++
                        forceScreenshotNextTurn = true
                        sessionState.guardHint = explainVerdict.promptBlock
                        lastGuardHint = explainVerdict.promptBlock
                        app.opensky.android.agent.SoraLog.info(
                            "ANTI_FAKE_EXPLAIN",
                            "ANTI_FAKE_EXPLAIN_RETRY turn=$turn retry=$explainRetryCount reason=${explainVerdict.reason}"
                        )
                        stepHistory.add("[防敷衍讲解] 拦截空洞完成回复，强制基于屏幕真实内容重讲")
                        continue
                    }
                    outcome = PlanOutcome.Completed(plan, executedInStream)
                }
                val screenUnchanged = sessionState.actionGuard.stagnantStreak > 0
                val stepFailedThisTurn = turnFailed || sessionState.lastTurnFailed
                if (lastTurnWasTier1 && (stepFailedThisTurn || screenUnchanged || plan.steps.isEmpty())) {
                    forceVisionNextTurn = true
                    forceScreenshotNextTurn = true
                    lastTurnFailed = true
                } else {
                    forceVisionNextTurn = false
                    lastTurnFailed = stepFailedThisTurn
                }
                val sample = TurnLatencySample(
                    turn = turn,
                    tier = currentTurnTier,
                    observeMs = obs.observeMs,
                    a11yMs = obs.a11yMs,
                    captureMs = effectiveCaptureMs,
                    captureRawMs = effectiveCaptureRawMs,
                    promptMs = promptMs,
                    ttftMs = plan.ttftMs,
                    decodeMs = plan.decodeMs,
                    execMs = turnExecMs,
                    settleMs = turnSettleMs,
                    totalMs = ((System.nanoTime() - turnStartNs) / 1_000_000L).coerceAtLeast(0L),
                    cacheHitTokens = plan.cacheHitTokens.takeIf { it > 0 } ?: (plan.tokenUsage?.cachedPromptTokens ?: 0),
                    promptTokens = plan.promptTokens.takeIf { it > 0 } ?: (plan.tokenUsage?.promptTokens ?: 0),
                    completionTokens = plan.completionTokens.takeIf { it > 0 } ?: (plan.tokenUsage?.completionTokens ?: 0),
                    speculativeStep0Used = turnSpeculativeUsed,
                    actionCount = turnActionCount,
                    decodeMode = plan.decodeModeUsed,
                    parseFallback = plan.parseFallback
                )
                latencyTelemetry.record(sample)
                app.opensky.android.agent.SoraLog.info("LATENCY", latencyTelemetry.formatTurnLog(sample))
                if (outcome is PlanOutcome.Completed ||
                    outcome is PlanOutcome.InterruptedByHumanTakeover ||
                    outcome is PlanOutcome.Cancelled
                ) {
                    preCaptureJob?.cancel()
                    preCaptureJob = null
                    break
                }
                if (sessionGuard.isActive(token) &&
                    humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE &&
                    !pendingSpecialFlow
                ) {
                    preCaptureJob?.cancel()
                    preCaptureJob = launch(Dispatchers.IO) {
                        observationManager.preCaptureBackgroundFrame(
                            svc = OpenskyAccessibilityService.instance,
                            profile = tierDecision.profile
                        )
                    }
                }
                turn++
            }
        } finally {
            preCaptureJob?.cancel()
            preCaptureJob = null
            if (latencyTelemetry.samples().isNotEmpty()) {
                app.opensky.android.agent.SoraLog.info("LATENCY", latencyTelemetry.summarize().formatCompactLog())
            }
            observationManager.reset()
            if (humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE) {
                humanPriorityArbiter.forceIdle()
            }
        }
        }

        when (val out = outcome) {
            is PlanOutcome.Completed -> {
                if (candidateReplayEdges.isNotEmpty()) {
                    var committed = 0
                    for (edge in candidateReplayEdges) {
                        if (transitionReplayCache.recordTransition(edge)) committed++
                    }
                    if (committed > 0) {
                        runCatching { resolveReplayPersistence(svc.applicationContext)?.save(transitionReplayCache) }
                    }
                }
                lastTaskContext = null
                lastTaskSessionState = null
                lastPausedGoal = null
                val reply = out.plan.spokenReply.ifBlank { out.plan.doneEvidence.ifBlank { "已完成" } }
                lastCompletedTaskContext = "上次任务目标: $goal\n执行结果: ${reply.take(260)}"
                app.opensky.android.agent.TaskTraceRecorder.finishSession("COMPLETED", reply)
                app.opensky.android.agent.AgentTelemetryBus.recordPlanOutcome("done")
                conversationMemory.recordUser(goal)
                conversationMemory.recordAssistant(reply)
                finishSuccess("任务完成", reply, "混合管线 · ${turn} 步", t0, pills)
            }
            is PlanOutcome.InterruptedByHumanTakeover -> {
                app.opensky.android.agent.TaskTraceRecorder.finishSession("YIELDED", out.reason.name)
                app.opensky.android.agent.AgentTelemetryBus.recordPlanOutcome("yield:${out.reason.name}")
                saveResumableContext(goal, app.opensky.core.TaskTerminationReason.HUMAN_TAKEOVER, out.reason.name)
                val msg = friendlyTakeoverLabel(out.reason)
                callbacks.updateStatus(msg, isWorking = false)
            }
            is PlanOutcome.InterruptedByBargeIn -> {
                app.opensky.android.agent.TaskTraceRecorder.finishSession("BARGE_IN", "")
                app.opensky.android.agent.AgentTelemetryBus.recordPlanOutcome("barge_in")
                callbacks.updateStatus("已切换指令", isWorking = false)
            }
            is PlanOutcome.Cancelled -> {
                app.opensky.android.agent.TaskTraceRecorder.finishSession("CANCELLED", "")
                app.opensky.android.agent.AgentTelemetryBus.recordPlanOutcome("cancelled")
                saveResumableContext(goal, app.opensky.core.TaskTerminationReason.CANCELLED)
                callbacks.updateStatus("已取消任务", isWorking = false)
            }
            is PlanOutcome.Failed -> {
                val failDetail = out.error.message ?: "达到最大步数"
                lastCompletedTaskContext = "上次任务目标: $goal\n执行结果: 任务未完成（${failDetail.take(220)}）"
                app.opensky.android.agent.TaskTraceRecorder.finishSession("FAILED", failDetail)
                app.opensky.android.agent.AgentTelemetryBus.recordPlanOutcome("failed")
                saveResumableContext(goal, app.opensky.core.TaskTerminationReason.FAILED, failDetail)
                finishError("任务未完成", failDetail)
            }
        }
    }

    private fun friendlyTakeoverLabel(reason: TakeoverReason): String = when (reason) {
        TakeoverReason.OUTSIDE_PHYSICAL_TOUCH -> "已暂停 · 检测到手动触控"
        TakeoverReason.GESTURE_CANCELLED_BY_HUMAN -> "已暂停 · 人工接管手势"
        TakeoverReason.UNEXPECTED_A11Y_INTERACTION -> "已暂停 · 检测到手动操作"
        TakeoverReason.FOREGROUND_APP_ESCAPE -> "已暂停 · 已切换至其他应用"
        TakeoverReason.HARDWARE_KEY_STOP -> "已按音量下键暂停"
        TakeoverReason.SECURITY_OR_PRIVACY_BARRIER -> "安全/隐私页 · 已隐藏浮窗交由人工"
        TakeoverReason.MANUAL_PAUSE_BUTTON -> "已暂停 · 点此继续"
        TakeoverReason.NO_OP_STALL -> "已暂停 · 页面多次点击无响应"
    }

    private fun finishSuccess(
        title: String,
        body: String,
        badge: String,
        t0: Long,
        traces: List<StepPillItem> = emptyList()
    ) {
        val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        callbacks.showResponseCard(
            ResponseCardState(title, body, badge, traces, elapsed, isCompletion = true)
        )
        callbacks.updateStatus(title, isWorking = false)
        val shouldSpeak = when (prefs.voiceReplyMode) {
            VoiceReplyMode.ALWAYS -> true
            VoiceReplyMode.VOICE_INPUT_ONLY -> lastInputFromVoice
            VoiceReplyMode.OFF -> false
        }
        if (shouldSpeak && body.isNotBlank()) voiceOutput?.speak(body.take(180))
    }

    private fun finishError(title: String, detail: String) {
        callbacks.showResponseCard(ResponseCardState(title, detail, "异常", isError = true))
        callbacks.updateStatus(title, isWorking = false)
    }

    /**
     * Triggered when voice input detects trailing silence before final ASR commit.
     * Warms the LLM HTTP/TLS connection pool and launches a lightweight non-blocking
     * background frame pre-capture when the accessibility service is active.
     */
    fun onVoiceTrailingSilencePrewarm(endpointUrl: String?) {
        val epoch = sessionEpochCounter.get()
        if (!endpointUrl.isNullOrBlank()) {
            aiClient.warmupConnection(endpointUrl)
        }
        val svc = OpenskyAccessibilityService.instance ?: return
        voicePrewarmJob?.cancel()
        voicePrewarmJob = prewarmScope.launch {
            if (sessionEpochCounter.get() != epoch) return@launch
            observationManager.preCaptureBackgroundFrame(svc)
            if (sessionEpochCounter.get() != epoch) {
                observationManager.preCaptureBuffer.invalidate()
            }
        }
    }

    /**
     * Triggered when the user resumes speaking after trailing silence.
     * Immediately discards any speculatively pre-captured frames with zero side effects.
     */
    fun onVoiceSpeechResumedDiscardPrewarm() {
        sessionEpochCounter.incrementAndGet()
        voicePrewarmJob?.cancel()
        voicePrewarmJob = null
        observationManager.preCaptureBuffer.invalidate()
    }

    companion object {
        /**
         * Compacts step history for VLM prompts so late turns do not inflate input tokens
         * with redundant early execution entries already summarized in TaskMemory.
         */
        internal fun compactHistoryForPrompt(
            history: List<String>,
            maxRecent: Int = 10
        ): List<String> {
            if (history.size <= maxRecent) return history
            return listOf("[已省略更早的 ${history.size - maxRecent} 步执行记录，详见任务记忆]") +
                history.takeLast(maxRecent)
        }

        /**
         * Builds a user-facing takeover prompt when ActionGuard detects prolonged UI
         * stagnation and auto-escalates to human assistance.
         */
        internal fun buildStagnantTakeoverMessage(
            stagnantTurns: Int,
            targetHint: String?
        ): String {
            val cleanTarget = targetHint?.trim().takeIf { !it.isNullOrBlank() }
            val targetClause = if (cleanTarget != null) "（目标：${cleanTarget.take(40)}）" else ""
            return "连续 $stagnantTurns 次操作$targetClause 页面仍无变化，请帮我手动点击目标位置或告诉我下一步操作。"
        }
    }
}
