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
import app.opensky.core.ActionGuard
import app.opensky.core.ActionStep
import app.opensky.core.AdaptiveTierController
import app.opensky.core.ArbiterState
import app.opensky.core.BargeInController
import app.opensky.core.ConversationMemory
import app.opensky.core.HumanPriorityArbiter
import app.opensky.core.HumanYieldListener
import app.opensky.core.LocalCommandRouter
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionTier
import app.opensky.core.PlanOutcome
import app.opensky.core.PrefixCacheSession
import app.opensky.core.RiskEffect
import app.opensky.core.SavedWorkflow
import app.opensky.core.SessionGuard
import app.opensky.core.TakeoverReason
import app.opensky.core.TaskMemory
import app.opensky.core.TaskSessionState
import app.opensky.core.TierSignals
import app.opensky.core.VoiceReplyMode
import app.opensky.core.WorkflowCommandKind
import app.opensky.core.ZoomMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/**
 * Slim AgentOrchestrator (v3.0 M3: decomposed from 1,386 lines -> <= 370 lines).
 * Delegates cleanly to ProtocolFirstRouter, TurnObservationManager, StepExecutionPipeline,
 * shared OpenskyAccessibilityService.humanPriorityArbiter, and PrefixCacheSession v3.
 */
class AgentOrchestrator(
    private val prefs: PrefsStore,
    private val aiClient: VisionAiClient,
    private val callbacks: OverlayCallbacks,
    private val voiceOutput: VoiceOutputManager? = null,
    private val backendOverride: ActionBackend? = null
) {
    val router = LocalCommandRouter()
    private val protocolRouter = ProtocolFirstRouter(router, prefs, McpJsonRpcClient())
    private val conversationMemory = ConversationMemory(maxTurns = 12)
    private val sessionGuard = SessionGuard()
    private val actionGuard = ActionGuard()
    private val fallbackArbiter = HumanPriorityArbiter()
    private val observationManager = TurnObservationManager(prefs, callbacks)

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
    private val prefixCache = PrefixCacheSession()
    @Volatile var yieldListener: HumanYieldListener? = null
        set(value) {
            field = value
            fallbackArbiter.listener = value
            OpenskyAccessibilityService.instance?.humanPriorityArbiter?.listener = value
        }
    @Volatile private var running: Boolean = false
    @Volatile private var lastInputFromVoice: Boolean = false
    @Volatile private var speculativePreActionHint: String? = null
    @Volatile private var lastPausedGoal: String? = null
    @Volatile private var activePlanJob: Job? = null

    private fun syncRuntimeBindings(svc: OpenskyAccessibilityService?) {
        val listener = yieldListener
        fallbackArbiter.listener = listener
        if (svc != null) {
            svc.humanPriorityArbiter.listener = listener
            svc.humanFirstEnabled = prefs.humanFirstEnabled
            svc.privacyDenylistPackages = prefs.privacyDenylistPackages
        }
    }

    fun consumePausedGoal(): String? {
        val g = lastPausedGoal
        lastPausedGoal = null
        return g
    }

    fun setSpeculativePreActionHint(hint: String) {
        speculativePreActionHint = hint.takeIf { it.isNotBlank() }
    }

    fun isTaskRunning(): Boolean = running
    fun currentSessionToken(): Long = sessionGuard.currentToken()

    fun cancelActiveTask() {
        running = false
        activePlanJob?.cancel()
        sessionGuard.cancel()
        humanPriorityArbiter.forceIdle()
        callbacks.hideNumberBadges()
        callbacks.setExecutionCompactMode(false)
        callbacks.updateStatus("已停止任务", isWorking = false)
    }

    fun handleBargeInInterrupt(utterance: String): BargeInController.Decision {
        val decision = BargeInController.classifyInterrupt(
            utterance = utterance,
            activeGoal = sessionState.goal,
            wakePrefix = prefs.wakeWord
        )
        when (decision.action) {
            BargeInController.Action.HARD_STOP -> cancelActiveTask()
            BargeInController.Action.STEER_IN_PLACE -> {
                sessionState.pendingBargeInHint = decision.cleanedDirective
                prefixCache.appendInterruptedByUser(turnIndex = 0, reason = decision.cleanedDirective)
                activePlanJob?.cancel()
            }
            BargeInController.Action.IGNORE -> Unit
        }
        return decision
    }

    suspend fun handleInput(rawInput: String, fromVoice: Boolean = false) {
        val input = rawInput.trim()
        if (input.isEmpty()) return
        lastInputFromVoice = fromVoice
        prefs.recordCommandHistory(input)

        val token = sessionGuard.beginSession()
        running = true
        lastPausedGoal = null
        syncRuntimeBindings(OpenskyAccessibilityService.instance)
        val t0 = System.currentTimeMillis()
        try {
            when (val route = protocolRouter.route(input)) {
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
                        finishError("无障碍未开启", "请先在系统设置中开启 Opensky 无障碍服务。")
                        return
                    }
                    sessionState = TaskSessionState(goal = input, maxTurns = 1)
                    val pills = mutableListOf<StepPillItem>()
                    var allLocalOk = true
                    var lastFailReason = ""
                    if (svc != null) {
                        humanPriorityArbiter.beginAgentTurn(
                            foregroundPkg = svc.currentPackageName(),
                            launchGraceMs = 500L
                        )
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
                        if (humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE) {
                            humanPriorityArbiter.forceIdle()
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
                        finishSuccess("本地直达完成", route.summary, "极速本地直达", t0, pills)
                    } else if (prefs.apiKey.isNotBlank() || prefs.apiBaseUrl.contains("127.0.0.1")) {
                        // Escalate failed fuzzy local command (e.g. clicking an off-screen control or unknown app) to VLM!
                        runVisionAgentLoop(input, token, t0)
                    } else {
                        finishError("本地直达未完成", lastFailReason.ifBlank { route.summary })
                    }
                }
                is ProtocolRouteDecision.PureChat -> {
                    if (prefs.apiKey.isBlank() && !prefs.apiBaseUrl.contains("127.0.0.1") && !prefs.apiBaseUrl.contains("localhost")) {
                        finishError("尚未配置 API Key", "请前往「设置」页填写模型 API Key（或配置本地 Ollama 地址）后再使用 AI 对话与规划。")
                        return
                    }
                    callbacks.updateStatus("思考中…", isWorking = true)
                    val reply = aiClient.answerConversationOnly(input, conversationMemory.history())
                    conversationMemory.recordUser(input)
                    conversationMemory.recordAssistant(reply)
                    finishSuccess("浮光回复", reply, "纯文本对话", t0)
                }
                is ProtocolRouteDecision.EscalateToVision -> runVisionAgentLoop(input, token, t0)
            }
        } catch (ce: CancellationException) {
            throw ce // R-04: NEVER swallow CancellationException
        } catch (t: Throwable) {
            finishError("执行中断", t.message ?: "未知错误")
        } finally {
            running = false
            val st = humanPriorityArbiter.state
            if (st != ArbiterState.HUMAN_YIELDED && st != ArbiterState.PAUSED_BY_USER) {
                callbacks.setExecutionCompactMode(false)
            }
        }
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
                    finishError("无障碍未开启", "请先开启 Opensky 无障碍服务。")
                    return
                }
                sessionState = TaskSessionState(goal = wf.name, maxTurns = wf.commands.size)
                humanPriorityArbiter.beginAgentTurn(svc.currentPackageName())
                val controls = svc.captureControls(maxNodesOverride = 120).take(32)
                val pills = mutableListOf<StepPillItem>()
                for (stepText in wf.commands) {
                    val routed = router.route(stepText) ?: continue
                    val res = pipeline.executeStep(routed, svc, controls, sessionState)
                    pills.add(StepPillItem(res.summary, if (res.ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                    if (!res.ok) break
                    delay(250L)
                }
                humanPriorityArbiter.forceIdle()
                finishSuccess("工作流完成：${wf.name}", "已执行 ${pills.size} 步", "工作流 · 0 Token", t0, pills)
            }
        }
    }

    private suspend fun runVisionAgentLoop(goal: String, token: Long, t0: Long) {
        val svc = OpenskyAccessibilityService.instance ?: run {
            finishError("无障碍未开启", "请先在系统设置中开启 Opensky 无障碍服务。")
            return
        }
        if (prefs.apiKey.isBlank() && !prefs.apiBaseUrl.contains("127.0.0.1") && !prefs.apiBaseUrl.contains("localhost")) {
            finishError("尚未配置 API Key", "请先在「设置」页选择服务商并填入 API Key（如阿里百炼 / Gemini / OpenAI），或仅使用「打开设置 / 返回桌面 / 调大音量」等本地零模型指令。")
            return
        }
        syncRuntimeBindings(svc)
        val maxTurns = prefs.maxAgentTurns.coerceIn(4, 24)
        val taskMemory = TaskMemory()
        val tierController = AdaptiveTierController()
        val stepHistory = mutableListOf<String>()
        val pills = mutableListOf<StepPillItem>()
        sessionState = TaskSessionState(goal = goal, maxTurns = maxTurns)
        observationManager.reset()
        actionGuard.reset()
        prefixCache.reset()
        prefixCache.setSemiStaticContext(goal = goal, customInstructions = prefs.userPreferences)

        humanPriorityArbiter.beginAgentTurn(
            foregroundPkg = svc.currentPackageName(),
            launchGraceMs = 500L
        )
        callbacks.setExecutionCompactMode(true, "执行中：$goal")

        var outcome: PlanOutcome<AiPlanResult> = PlanOutcome.Failed(IllegalStateException("达到最大步数"))
        var zoomRegion = null as app.opensky.core.ZoomRegion?
        var turn = 1

        try {
            while (turn <= maxTurns && sessionGuard.isActive(token)) {
                val pendingBarge = sessionState.consumeBargeInHint()
                if (pendingBarge != null) {
                    stepHistory.add("[用户插话] $pendingBarge")
                    sessionState.resetRecoverySignals()
                }
                if (humanPriorityArbiter.state != ArbiterState.AGENT_ACTIVE) {
                    val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.OUTSIDE_PHYSICAL_TOUCH
                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                    break
                }

                val tierDecision = tierController.selectTier(
                    TierSignals(
                        turnIndex = turn,
                        maxTurns = maxTurns,
                        stagnantStreak = actionGuard.stagnantStreak,
                        hasGuardHint = !speculativePreActionHint.isNullOrBlank(),
                        lastStepFailed = sessionState.lastTurnFailed,
                        isCloseUp = zoomRegion != null
                    )
                )
                val tier = tierDecision.profile.tier
                callbacks.onStepProgress(turn, maxTurns, "第 $turn/$maxTurns 步感知中…", tier)

                val obs = observationManager.observe(svc, tier, turn, zoomRegion)
                if (obs.requiresHumanYield) {
                    val reason = obs.takeoverReason
                        ?: humanPriorityArbiter.lastSnapshot?.reason
                        ?: TakeoverReason.OUTSIDE_PHYSICAL_TOUCH
                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                    break
                }
                zoomRegion = null

                val executedInStream = mutableListOf<ActionStep>()
                val plan: AiPlanResult = coroutineScope {
                    val planDeferred = async {
                        aiClient.planStep(
                            userGoal = goal,
                            controls = obs.controls,
                            screenshotBase64 = obs.screenshotBase64,
                            stepHistory = stepHistory,
                            conversationHistory = conversationMemory.history(),
                            turnIndex = turn,
                            maxTurns = maxTurns,
                            foregroundPackage = obs.packageName,
                            installedApps = svc.listInstalledAppNames(60),
                            guardHint = speculativePreActionHint,
                            memoryContext = taskMemory.formatForPrompt(),
                            visiblePageText = obs.visibleText,
                            profile = tierDecision.profile,
                            onStreamText = { partial ->
                                if (sessionGuard.isActive(token) && partial.isNotBlank()) {
                                    callbacks.updateStatus(partial.take(28), isWorking = true)
                                }
                            },
                            onStepPreview = { previewStep ->
                                if (sessionGuard.isActive(token)) {
                                    callbacks.updateStatus("⚡ 准备：${StepDescriber.describe(previewStep)}", isWorking = true)
                                }
                            }
                        )
                    }
                    activePlanJob = planDeferred
                    try {
                        planDeferred.await()
                    } finally {
                        activePlanJob = null
                    }
                }
                speculativePreActionHint = null
                plan.tokenUsage?.let { usage -> prefixCache.recordProviderUsage(usage) }

                val midBarge = sessionState.consumeBargeInHint()
                if (midBarge != null) {
                    stepHistory.add("[用户插话] $midBarge")
                    sessionState.resetRecoverySignals()
                    continue
                }
                if (humanPriorityArbiter.state != ArbiterState.AGENT_ACTIVE) {
                    val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.OUTSIDE_PHYSICAL_TOUCH
                    outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                    break
                }

                if (plan.steps.isEmpty()) {
                    if (plan.truncatedToolJson && turn < maxTurns) {
                        sessionState.lastTurnFailed = true
                        turn++
                        continue
                    }
                    outcome = PlanOutcome.Completed(plan, executedInStream)
                    break
                }

                for (step in plan.steps) {
                    if (!sessionGuard.isActive(token)) break
                    if (step.action == MobileAction.ASK_USER) {
                        val answer = callbacks.askUserClarification(step.text ?: "请补充说明", step.options)
                        stepHistory.add("[用户补充] ${answer ?: "超时未回复"}")
                        sessionState.resetRecoverySignals()
                        if (answer == null) {
                            outcome = PlanOutcome.Cancelled(executedInStream)
                            break
                        }
                        continue
                    }
                    if (step.action == MobileAction.ZOOM) {
                        zoomRegion = ZoomMapper.fromStep(step)
                        continue
                    }
                    if (step.action == MobileAction.DONE) {
                        outcome = PlanOutcome.Completed(plan, executedInStream)
                        break
                    }
                    val res = pipeline.executeStep(step, svc, obs.controls, sessionState)
                    pills.add(StepPillItem(res.summary, if (res.ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                    stepHistory.add(res.summary)
                    sessionState.lastTurnFailed = !res.ok
                    if (res.yieldedToHuman) {
                        val reason = humanPriorityArbiter.lastSnapshot?.reason ?: TakeoverReason.OUTSIDE_PHYSICAL_TOUCH
                        outcome = PlanOutcome.InterruptedByHumanTakeover(reason)
                        break
                    }
                    if (res.abortedByUser) {
                        outcome = PlanOutcome.Cancelled(executedInStream)
                        break
                    }
                }
                if (outcome !is PlanOutcome.InterruptedByHumanTakeover && outcome !is PlanOutcome.Cancelled && plan.isDone) {
                    outcome = PlanOutcome.Completed(plan, executedInStream)
                }
                if (outcome is PlanOutcome.Completed || outcome is PlanOutcome.InterruptedByHumanTakeover || outcome is PlanOutcome.Cancelled) break
                turn++
            }
        } finally {
            if (humanPriorityArbiter.state == ArbiterState.AGENT_ACTIVE) {
                humanPriorityArbiter.forceIdle()
            }
        }

        when (val out = outcome) {
            is PlanOutcome.Completed -> {
                val reply = out.plan.spokenReply.ifBlank { "已完成" }
                finishSuccess("任务完成", reply, "混合管线 · ${turn} 步", t0, pills)
            }
            is PlanOutcome.InterruptedByHumanTakeover -> {
                lastPausedGoal = goal
                val msg = friendlyTakeoverLabel(out.reason)
                callbacks.updateStatus(msg, isWorking = false)
            }
            is PlanOutcome.InterruptedByBargeIn -> callbacks.updateStatus("已切换指令：${out.hint}", isWorking = false)
            is PlanOutcome.Cancelled -> callbacks.updateStatus("已取消任务", isWorking = false)
            is PlanOutcome.Failed -> finishError("任务未完成", out.error.message ?: "达到最大步数")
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
}
