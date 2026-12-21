package app.opensky.android

import app.opensky.core.ActionGuard
import app.opensky.core.AdaptiveTierController
import app.opensky.core.PerceptionProfile
import app.opensky.core.PerceptionTier
import app.opensky.core.SettleConfig
import app.opensky.core.TierSignals
import app.opensky.core.UiSettlePolicy
import app.opensky.core.ActionStep
import app.opensky.core.ApprovalMode
import app.opensky.core.VoiceReplyMode
import app.opensky.core.ControlNormalizer
import app.opensky.core.ConversationMemory
import app.opensky.core.LocalCommandRouter
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import app.opensky.core.RiskAssessment
import app.opensky.core.RiskEffect
import app.opensky.core.RiskClassifier
import app.opensky.core.SavedWorkflow
import app.opensky.core.SessionGuard
import app.opensky.core.TaskMemory
import app.opensky.core.UiDiff
import app.opensky.core.WorkflowCommandKind
import app.opensky.core.WorkflowEngine
import app.opensky.core.ZoomMapper
import app.opensky.core.ZoomRegion
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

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

class AgentOrchestrator(
    private val prefs: PrefsStore,
    private val aiClient: VisionAiClient,
    private val callbacks: OverlayCallbacks,
    private val voiceOutput: VoiceOutputManager? = null
) {
    val router = LocalCommandRouter()
    private val workflowEngine = WorkflowEngine(router)
    private val conversationMemory = ConversationMemory(maxTurns = 12)
    private val actionGuard = ActionGuard()
    private val sessionGuard = SessionGuard()
    private var lastNumberedControls: List<NormalizedControl> = emptyList()
    @Volatile private var lastStepFailureReason: String = ""
    @Volatile private var lastStepRejectedByUser: Boolean = false
    @Volatile private var lastInputFromVoice: Boolean = false
    @Volatile private var activeGoalText: String = ""
    @Volatile private var pendingBargeInHint: String? = null
    @Volatile private var speculativePreActionHint: String? = null
    @Volatile private var activePlanJob: kotlinx.coroutines.Job? = null

    fun setSpeculativePreActionHint(hint: String) {
        speculativePreActionHint = hint.takeIf { it.isNotBlank() }
    }

    /** Executes a strictly safe speculative pre-action while the user is still speaking. */
    suspend fun executeSpeculativeStep(step: ActionStep): Boolean {
        val acc = OpenskyAccessibilityService.instance ?: return false
        return when (step.action) {
            MobileAction.OPEN_APP -> acc.openAppByName(step.text.orEmpty())
            MobileAction.SCROLL -> {
                val dy = step.dy ?: 600
                val y1 = if (dy >= 0) 720 else 280
                val y2 = if (dy >= 0) 280 else 720
                acc.swipeNormalized(500, y1, 500, y2, 260L)
            }
            MobileAction.SYSTEM_ACTION -> if (step.text == "back") acc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) else false
            else -> false
        }
    }

    /** Classifies and applies a mid-execution voice barge-in without discarding active KV-Cache context. */
    fun steerRunningTask(utterance: String): app.opensky.core.BargeInController.Decision {
        val dec = app.opensky.core.BargeInController.classifyInterrupt(utterance, activeGoalText)
        when (dec.action) {
            app.opensky.core.BargeInController.Action.HARD_STOP -> stopAll()
            app.opensky.core.BargeInController.Action.STEER_IN_PLACE -> {
                pendingBargeInHint = dec.promptInjection
                // Immediately abort in-flight VLM SSE call (<50ms) so steering takes effect without waiting!
                activePlanJob?.cancel()
            }
            app.opensky.core.BargeInController.Action.IGNORE -> Unit
        }
        return dec
    }

    private val liveClient = GeminiLiveClient(
        prefs = prefs,
        onStateChange = { active, status ->
            callbacks.updateLiveVisual(active)
            callbacks.updateStatus(status, isWorking = active)
        },
        onTranscript = { role, text ->
            if (role == "user") {
                conversationMemory.recordUser(text)
                callbacks.updateStatus("听到：$text", isWorking = true)
            } else {
                conversationMemory.recordAssistant(text)
                callbacks.showResponseCard(
                    ResponseCardState(
                        title = "Gemini Live",
                        body = text,
                        routeBadge = "LIVE 实时语音"
                    )
                )
            }
        },
        onToolCall = { _, _, steps ->
            executeLiveToolSteps(steps)
        }
    )

    fun isLiveActive(): Boolean = liveClient.isActive()

    fun toggleLiveSession() {
        if (liveClient.isActive()) {
            liveClient.stop()
        } else {
            voiceOutput?.stop()
            liveClient.start(captureFrame = {
                callbacks.withOverlayHiddenForCapture {
                    OpenskyAccessibilityService.instance?.takeScreenJpeg()
                }
            })
        }
    }

    fun onUserBargeIn() {
        voiceOutput?.stop()
    }

    fun stopAll() {
        sessionGuard.nextSession()
        voiceOutput?.stop()
        if (liveClient.isActive()) liveClient.stop()
        callbacks.setExecutionCompactMode(false)
        callbacks.hideNumberBadges()
        callbacks.updateStatus("已停止当前任务", isWorking = false)
        callbacks.showResponseCard(
            ResponseCardState(
                title = "已中断",
                body = "所有正在进行的操作已停止，你可以重新发出指令。",
                routeBadge = "已取消"
            )
        )
    }

    fun destroy() {
        liveClient.destroy()
        voiceOutput?.shutdown()
    }

    private fun tierBadge(tier: PerceptionTier): String = when (tier) {
        PerceptionTier.FAST -> ""
        PerceptionTier.DETAILED -> " · 精析"
        PerceptionTier.RECOVERY -> " · 深思"
    }

    private fun speakIfEnabled(text: String) {
        if (liveClient.isActive() || text.isBlank()) return
        val shouldSpeak = when (prefs.voiceReplyMode) {
            VoiceReplyMode.OFF -> false
            VoiceReplyMode.VOICE_INPUT_ONLY -> lastInputFromVoice
            VoiceReplyMode.ALWAYS -> true
        }
        if (shouldSpeak) {
            voiceOutput?.speak(text)
        }
    }

    suspend fun runWorkflowByName(name: String, params: Map<String, String> = emptyMap()) {
        val wf = prefs.getWorkflows().firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (wf == null) {
            callbacks.showResponseCard(
                ResponseCardState("未找到工作流", "找不到名为「$name」的工作流。", "工作流", isError = true)
            )
            return
        }
        val sessionId = sessionGuard.nextSession()
        executeWorkflow(sessionId, wf, params)
    }

    suspend fun handleInput(rawInput: String, fromVoice: Boolean = false) {
        lastInputFromVoice = fromVoice
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        voiceOutput?.stop()

        // If Gemini Live WebSocket is active, deliver typed command directly into live session with exact frame!
        if (liveClient.isActive()) {
            val shot = callbacks.withOverlayHiddenForCapture { OpenskyAccessibilityService.instance?.takeScreenJpeg() }
            conversationMemory.recordUser(trimmed)
            liveClient.sendTypedTurn(trimmed, shot?.base64Jpeg)
            callbacks.updateStatus("已发送至 Gemini Live：$trimmed", isWorking = true)
            return
        }

        val sessionId = sessionGuard.nextSession()
        callbacks.updateStatus("正在理解：$trimmed", isWorking = true)

        // 0. Check Workflow commands (save / run / list / delete)
        workflowEngine.parseCommand(trimmed)?.let { wfCmd ->
            handleWorkflowCommand(sessionId, wfCmd)
            return
        }

        // 1. Check Pure Conversational Follow-up / Correction (ported from opensky/app/conversation.js)
        if (conversationMemory.isPureConversationFollowUp(trimmed)) {
            callbacks.updateStatus("正在结合上下文回答...", isWorking = true)
            try {
                val reply = aiClient.answerConversationOnly(trimmed, conversationMemory.history())
                if (!sessionGuard.isCurrent(sessionId)) return
                conversationMemory.recordUser(trimmed)
                conversationMemory.recordAssistant(reply)
                callbacks.updateStatus(reply.take(40), isWorking = false)
                callbacks.showResponseCard(
                    ResponseCardState(
                        title = "上下文回复",
                        body = reply,
                        routeBadge = "对话记忆"
                    )
                )
                speakIfEnabled(reply)
            } catch (t: Throwable) {
                callbacks.showResponseCard(
                    ResponseCardState("回复失败", t.message ?: "请求异常", "异常", isError = true)
                )
            }
            return
        }

        // 2. Fast-path local deterministic router (atomic commands ONLY; compound goals return null)
        val localStep = router.route(trimmed)
        if (localStep != null) {
            val ok = executeStep(sessionId, localStep, isLocal = true, allowFallbackToAi = true)
            if (ok) {
                router.recordCompleted(localStep)
                conversationMemory.recordUser(trimmed)
                conversationMemory.recordAssistant("已完成：${describeStep(localStep)}")
                return
            }
            val canUseAi = prefs.apiKey.isNotBlank() ||
                prefs.apiBaseUrl.contains("127.0.0.1") ||
                prefs.apiBaseUrl.contains("localhost")
            if (!canUseAi || (localStep.action != MobileAction.OPEN_APP && localStep.action != MobileAction.CLICK_CONTROL)) {
                return
            }
            callbacks.updateStatus("本地直达未命中，转交 AI 自主规划...", isWorking = true)
        }

        // 3. Autonomous Multi-Turn ReAct Vision Agent Loop (Observe -> Think -> Zoom/Act -> Verify -> Repeat)
        runAutonomousAgentLoop(sessionId, trimmed)
    }

    private suspend fun handleWorkflowCommand(sessionId: Long, cmd: app.opensky.core.WorkflowCommand) {
        when (cmd.kind) {
            WorkflowCommandKind.LIST -> {
                val list = prefs.getWorkflows()
                val body = if (list.isEmpty()) "暂无已保存工作流。" else list.joinToString("\n") {
                    "• ${it.name}（${it.commands.size} 步）：${it.commands.joinToString(" → ")}"
                }
                callbacks.updateStatus("共 ${list.size} 个工作流", isWorking = false)
                callbacks.showResponseCard(ResponseCardState("我的工作流", body, "工作流"))
            }
            WorkflowCommandKind.DELETE -> {
                val deleted = prefs.deleteWorkflow(cmd.name)
                val msg = if (deleted) "已删除工作流「${cmd.name}」" else "未找到工作流「${cmd.name}」"
                callbacks.updateStatus(msg, isWorking = false)
                callbacks.showResponseCard(ResponseCardState("工作流管理", msg, "工作流", isError = !deleted))
            }
            WorkflowCommandKind.SAVE -> {
                try {
                    workflowEngine.compile(cmd.steps)
                    prefs.upsertWorkflow(SavedWorkflow(cmd.name, cmd.steps))
                    val msg = "已保存工作流「${cmd.name}」（共 ${cmd.steps.size} 步）"
                    callbacks.updateStatus(msg, isWorking = false)
                    callbacks.showResponseCard(ResponseCardState("保存成功", msg, "工作流"))
                    speakIfEnabled(msg)
                } catch (t: Throwable) {
                    callbacks.showResponseCard(
                        ResponseCardState("工作流语法错误", t.message ?: "步骤无效", "工作流", isError = true)
                    )
                }
            }
            WorkflowCommandKind.RUN -> {
                val wf = prefs.getWorkflows().firstOrNull { it.name.equals(cmd.name, ignoreCase = true) }
                if (wf == null) {
                    callbacks.showResponseCard(
                        ResponseCardState("未找到工作流", "找不到「${cmd.name}」，可说「查看工作流」检查名称。", "工作流", isError = true)
                    )
                } else {
                    executeWorkflow(sessionId, wf, cmd.params)
                }
            }
        }
    }

    private suspend fun executeWorkflow(sessionId: Long, wf: SavedWorkflow, params: Map<String, String>) {
        val pills = mutableListOf<StepPillItem>()
        try {
            val bound = workflowEngine.bind(workflowEngine.compile(wf.commands), params)
            for ((idx, step) in bound.withIndex()) {
                if (!sessionGuard.isCurrent(sessionId)) return
                val label = step.targetText ?: step.localStep?.let { describeStep(it) } ?: step.kind
                callbacks.updateStatus("工作流 ${wf.name} (${idx + 1}/${bound.size})：$label", isWorking = true)
                when (step.kind) {
                    "wait" -> {
                        delay(800L)
                        pills.add(StepPillItem("等待", StepBadgeState.DONE))
                    }
                    "wait_for" -> {
                        val target = step.targetText ?: ""
                        var found = false
                        repeat(10) {
                            if (!sessionGuard.isCurrent(sessionId)) return
                            val controls = OpenskyAccessibilityService.instance?.captureControls(namedSearch = true).orEmpty()
                            if (ControlNormalizer.findUniqueByName(controls, target) != null) {
                                found = true
                                return@repeat
                            }
                            delay(500L)
                        }
                        pills.add(StepPillItem("等待 $target", if (found) StepBadgeState.DONE else StepBadgeState.ERROR))
                        if (!found) {
                            callbacks.showResponseCard(
                                ResponseCardState("工作流中断", "等待控件「$target」超时。", "工作流", pills, isError = true)
                            )
                            return
                        }
                    }
                    "expect" -> {
                        val target = step.targetText ?: ""
                        val controls = OpenskyAccessibilityService.instance?.captureControls(namedSearch = true).orEmpty()
                        val match = ControlNormalizer.findUniqueByName(controls, target)
                        val stateOk = when (step.expectedState) {
                            "checked" -> match?.checked == true
                            "unchecked" -> match?.checked == false
                            else -> match != null
                        }
                        pills.add(StepPillItem("检查 $target", if (stateOk) StepBadgeState.DONE else StepBadgeState.ERROR))
                        if (!stateOk) {
                            callbacks.showResponseCard(
                                ResponseCardState("检查未通过", "未满足条件：${step.expectedState ?: "存在"} $target", "工作流", pills, isError = true)
                            )
                            return
                        }
                    }
                    "click_control" -> {
                        val ok = executeStep(
                            sessionId,
                            ActionStep(MobileAction.CLICK_CONTROL, text = step.targetText),
                            isLocal = false
                        )
                        pills.add(StepPillItem("点击 ${step.targetText}", if (ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                        if (!ok) return
                        delay(450L)
                    }
                    "local" -> {
                        val s = step.localStep ?: continue
                        val ok = executeStep(sessionId, s, isLocal = false)
                        pills.add(StepPillItem(describeStep(s), if (ok) StepBadgeState.DONE else StepBadgeState.ERROR))
                        if (!ok) return
                        delay(450L)
                    }
                }
            }
            val msg = "工作流「${wf.name}」全部 ${bound.size} 步执行完成。"
            callbacks.updateStatus(msg, isWorking = false)
            callbacks.showResponseCard(ResponseCardState("工作流完成", msg, "工作流", pills))
            speakIfEnabled(msg)
        } catch (t: Throwable) {
            callbacks.updateStatus("工作流失败", isWorking = false)
            callbacks.showResponseCard(
                ResponseCardState("工作流执行失败", t.message ?: "未知错误", "工作流", pills, isError = true)
            )
        }
    }

    private suspend fun runAutonomousAgentLoop(sessionId: Long, goal: String) {
        val acc = OpenskyAccessibilityService.instance
        if (acc == null) {
            callbacks.updateStatus("请先开启无障碍服务", isWorking = false)
            callbacks.showResponseCard(
                ResponseCardState("未开启无障碍服务", "请回到 Opensky 首页开启「无障碍服务」后重试。", "需要权限", isError = true)
            )
            return
        }

        actionGuard.reset()
        val taskMemory = TaskMemory()
        val prefixCache = app.opensky.core.PrefixCacheSession()
        val visualMemory = app.opensky.core.VisualMemoryBuffer(maxFrames = 8)
        var recalledFramesHint = ""
        val maxTurns = prefs.maxAgentTurns
        val historyLogs = mutableListOf<String>()
        val pills = mutableListOf<StepPillItem>()
        var lastSpoken = ""
        var activeZoom: ZoomRegion? = null
        var returnedFromZoom = false
        var zoomCount = 0
        var guardHint: String? = null
        var consecutiveEmptyPlans = 0
        val installedApps = acc.listInstalledAppNames().take(35)
        var appNotFoundLastTurn = false
        val taskDeadlineMs = System.currentTimeMillis() + maxOf(180_000L, maxTurns * 11_000L)

        activeGoalText = goal
        pendingBargeInHint = null
        speculativePreActionHint?.let { hint ->
            taskMemory.addNote(hint)
            speculativePreActionHint = null
        }
        conversationMemory.recordUser(goal)
        val tierController = AdaptiveTierController()
        var peakTier = PerceptionTier.FAST
        var lastTurnFailed = false
        var loopDetected = false
        var unexpectedAppExit = false
        var cachedShot: ScreenshotResult? = null
        var cachedNumbered: List<NormalizedControl>? = null
        var cachedTier: PerceptionTier? = null

        // Auto-collapse big floating bar into compact execution HUD + outer edge ambient glow!
        var completedNormally = false
        callbacks.setExecutionCompactMode(true, "执行中：$goal")
        try {
        for (turn in 1..maxTurns) {
            if (!sessionGuard.isCurrent(sessionId)) return
            if (System.currentTimeMillis() > taskDeadlineMs) {
                callbacks.setExecutionCompactMode(false)
                callbacks.showResponseCard(
                    ResponseCardState("执行超时", "任务已超过最长执行时限，已自动停止。", "超时保护", pills, isError = true)
                )
                return
            }
            val turnStartMs = System.currentTimeMillis()

            val stepStatusText = if (activeZoom != null) "局部放大细节分析..." else "正在观察并规划..."
            callbacks.onStepProgress(turn, maxTurns, stepStatusText)
            callbacks.updateStatus(
                "第 $turn/$maxTurns 步：$stepStatusText",
                isWorking = true
            )

            // GKD-style 0-token local splash-ad dismissal before capturing screen
            if (activeZoom == null) {
                val splashBeforePkg = acc.currentPackageName()
                val splashBeforeFp = acc.fastUiFingerprint()
                if (acc.dismissSplashAdIfPresent()) {
                    waitForUiSettle(acc, splashBeforePkg, splashBeforeFp, UiSettlePolicy.SPLASH_DISMISS)
                    cachedShot = null
                    cachedNumbered = null
                    cachedTier = null
                    pills.add(StepPillItem("自动跳过开屏广告", StepBadgeState.DONE))
                }
            }

            // Adaptive Perception & Reasoning Tier selection (FAST on routine turns, DETAILED/RECOVERY on dense/stuck turns)
            val tierDecision = tierController.selectTier(
                TierSignals(
                    turnIndex = turn,
                    maxTurns = maxTurns,
                    stagnantStreak = actionGuard.stagnantStreak,
                    hasGuardHint = !guardHint.isNullOrBlank(),
                    lastStepFailed = lastTurnFailed,
                    rawControlCount = acc.lastCaptureRawCount,
                    rawTruncated = acc.lastCaptureTruncated,
                    visibleTextTruncated = acc.lastVisibleTextTruncated,
                    returnedFromZoom = returnedFromZoom,
                    isCloseUp = activeZoom != null,
                    isSparseUi = (turn > 1 && acc.lastCaptureRawCount == 0),
                    loopDetected = loopDetected,
                    unexpectedAppExit = unexpectedAppExit
                )
            )
            val turnProfile = tierDecision.profile
            if (turnProfile.tier.ordinal > peakTier.ordinal) peakTier = turnProfile.tier
            callbacks.onStepProgress(turn, maxTurns, stepStatusText, turnProfile.tier)
            val cacheUsable = activeZoom == null && cachedShot != null && cachedNumbered != null &&
                cachedTier != null && cachedTier.ordinal >= turnProfile.tier.ordinal

            // Paired capture: bind controls + offscreen SoM screenshot together so #1..#N never desync!
            val (numberedSnapshot, shot) = if (cacheUsable) {
                val pair = cachedNumbered!! to cachedShot
                cachedShot = null
                cachedNumbered = null
                cachedTier = null
                pair
            } else {
                cachedShot = null
                cachedNumbered = null
                cachedTier = null
                val freshControls = acc.captureControls(maxNodesOverride = turnProfile.rawMaxNodes)
                val freshNumbered = ControlNormalizer.selectNumbered(freshControls, maxCount = turnProfile.maxControls, goalHint = goal)
                val somList = if (prefs.somVisualEnabled && activeZoom == null) freshNumbered else emptyList()
                val freshShot = callbacks.withOverlayHiddenForCapture {
                    acc.takeScreenJpeg(cropRegion = activeZoom, somControls = somList, profile = turnProfile)
                }
                freshNumbered to freshShot
            }
            lastNumberedControls = numberedSnapshot
            val beforeHash = shot?.frameHash ?: 0L
            val beforePkg = acc.currentPackageName()
            val plannedUiFp = acc.fastUiFingerprint()
            val ctrlLabels = lastNumberedControls.map { it.name.lowercase() }.toSet()
            val visiblePageText = acc.captureVisiblePageText(
                maxChars = turnProfile.maxVisibleTextChars,
                excludeLabels = ctrlLabels
            )
            visualMemory.record(
                app.opensky.core.VisualFrameRecord(
                    turn = turn,
                    packageName = beforePkg,
                    timestampMs = System.currentTimeMillis(),
                    frameHash = beforeHash,
                    uiFingerprint = plannedUiFp,
                    actionSummary = "",
                    visualCue = visiblePageText.take(100)
                )
            )

            if (shot?.isLikelySecureBlack == true) {
                callbacks.updateStatus("当前页面受安全保护，改用控件树分析...", isWorking = true)
            }

            // Consume any pending mid-execution voice barge-in directive before calling VLM
            pendingBargeInHint?.let { bi ->
                guardHint = listOfNotNull(guardHint, bi).joinToString("\n")
                taskMemory.addNote("barge_in_steer")
                pendingBargeInHint = null
            }
            val thinkStartMs = System.currentTimeMillis()
            val plan = try {
                val includeApps = (turn == 1 || appNotFoundLastTurn)
                appNotFoundLastTurn = false
                val memPrompt = taskMemory.formatForPrompt()
                var attempt = 0
                var lastErr: Throwable? = null
                var result: AiPlanResult? = null
                while (attempt < 2 && result == null) {
                    attempt++
                    if (!sessionGuard.isCurrent(sessionId)) return
                    if (attempt > 1) {
                        callbacks.updateStatus("第 $turn 步网络波动，正在第 $attempt 次重试...", isWorking = true)
                        delay(1_000L)
                    }
                    try {
                        result = coroutineScope {
                            val planDeferred = async {
                                withTimeoutOrNull(48_000L) {
                                    aiClient.planStep(
                                        userGoal = goal,
                                        controls = lastNumberedControls,
                                        screenshotBase64 = if (shot?.isLikelySecureBlack == true) null else shot?.base64Jpeg,
                                        stepHistory = historyLogs,
                                        conversationHistory = prefixCache.toConversationTurns(),
                                        turnIndex = turn,
                                        maxTurns = maxTurns,
                                        foregroundPackage = beforePkg,
                                        installedApps = if (includeApps) installedApps else emptyList(),
                                        closeUpMode = activeZoom != null,
                                        returnedFromZoom = returnedFromZoom,
                                        guardHint = listOfNotNull(guardHint, recalledFramesHint.takeIf { it.isNotBlank() }).joinToString("\n").ifBlank { null },
                                        memoryContext = memPrompt,
                                        visiblePageText = visiblePageText,
                                        profile = turnProfile,
                                        onStreamText = { partial ->
                                            if (partial.isNotBlank()) callbacks.updateStatus(partial.take(44), isWorking = true)
                                        },
                                        onStepPreview = { stepPreview ->
                                            callbacks.updateStatus("⚡ 即将：${describeStep(stepPreview)}", isWorking = true)
                                        }
                                    )
                                } ?: throw java.net.SocketTimeoutException("模型单轮响应超过 48 秒超时")
                            }
                            activePlanJob = planDeferred
                            try {
                                planDeferred.await()
                            } finally {
                                activePlanJob = null
                            }
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        // If canceled by mid-execution voice barge-in (not session stop), exit retry cleanly to re-plan!
                        if (!pendingBargeInHint.isNullOrBlank() && sessionGuard.isCurrent(sessionId)) {
                            result = AiPlanResult(spokenReply = "", steps = emptyList())
                            break
                        }
                        throw ce
                    } catch (e: Throwable) {
                        lastErr = e
                        val msg = e.message.orEmpty()
                        val nonRetryable = msg.contains("HTTP 400") || msg.contains("HTTP 401") ||
                            msg.contains("HTTP 403") || msg.contains("未配置 API Key")
                        if (nonRetryable || attempt >= 2) throw e
                    }
                }
                result ?: throw (lastErr ?: IllegalStateException("AI 规划失败"))
            } catch (t: Throwable) {
                callbacks.updateStatus("AI 请求失败", isWorking = false)
                callbacks.showResponseCard(
                    ResponseCardState(
                        title = "AI 请求失败",
                        body = t.message ?: "请检查 API Key、接口地址和网络状态。",
                        routeBadge = "AI 异常",
                        traces = pills,
                        isError = true
                    )
                )
                return
            }

            if (!sessionGuard.isCurrent(sessionId)) return
            if (plan.spokenReply.isNotBlank()) lastSpoken = plan.spokenReply
            if (plan.note.isNotBlank()) taskMemory.addNote(plan.note)
            if (plan.planStatus.isNotBlank()) taskMemory.updatePlanStatus(plan.planStatus)

            recalledFramesHint = ""
            // Handle on-demand historical screen recall (VisualMemoryBuffer rewind)
            val recallStep = plan.steps.firstOrNull { it.action == MobileAction.RECALL_SCREEN }
            if (recallStep != null) {
                val recallTurn = recallStep.number
                val recallQuery = recallStep.text
                val frames = when {
                    recallTurn != null -> listOfNotNull(visualMemory.recallByTurn(recallTurn))
                    !recallQuery.isNullOrBlank() -> visualMemory.recallByQuery(recallQuery)
                    else -> visualMemory.recallRecentTimeline()
                }
                recalledFramesHint = visualMemory.formatRecallContext(frames)
                pills.add(StepPillItem("回溯历史帧(${frames.size})", StepBadgeState.DONE))
                taskMemory.recordTurn(turn, "recall_screen -> ${frames.size} frames", beforePkg)
                prefixCache.appendCompletedTurn(turn, "T$turn pkg=$beforePkg", "recall_screen(${frames.size})", 90, hadImage = false)
                continue
            }

            // Handle pure zoom inspection step (ported from opensky/app/zoom.js)
            val zoomStep = plan.steps.firstOrNull { it.action == MobileAction.ZOOM }
            if (zoomStep != null && plan.steps.size == 1 && zoomCount < ZoomMapper.MAX_ZOOM_PER_REQUEST) {
                val region = ZoomMapper.fromStep(zoomStep)
                if (region != null) {
                    activeZoom = region
                    returnedFromZoom = false
                    zoomCount += 1
                    pills.add(StepPillItem("放大细节 #$zoomCount", StepBadgeState.DONE))
                    historyLogs.add("zoom(${region.x},${region.y},${region.w},${region.h}) -> inspecting close-up")
                    callbacks.showResponseCard(
                        ResponseCardState("放大检查中", "正在放大局部细节以精准定位目标...", "放大镜 #$zoomCount", pills, isProgress = true)
                    )
                    continue
                }
            }

            // Handle interactive Agent-User clarification step (MobileWorld / A3 ask_user paradigm)
            val askStep = plan.steps.firstOrNull { it.action == MobileAction.ASK_USER }
            if (askStep != null) {
                val question = askStep.text?.trim().orEmpty().ifBlank { plan.spokenReply.ifBlank { "请补充说明您的偏好或确认信息" } }
                callbacks.setExecutionCompactMode(false)
                callbacks.updateStatus("等待你的确认：$question", isWorking = false)
                speakIfEnabled(question)
                val userReply = callbacks.askUserClarification(question, askStep.options)
                if (!sessionGuard.isCurrent(sessionId)) return
                if (userReply.isNullOrBlank()) {
                    val cancelMsg = "未收到补充回复，已暂停当前任务。你可以随时重新发起指令。"
                    conversationMemory.recordAssistant(cancelMsg)
                    callbacks.updateStatus("已暂停等待确认", isWorking = false)
                    callbacks.showResponseCard(
                        ResponseCardState("已暂停任务", cancelMsg, "等待确认", pills, isError = true)
                    )
                    return
                }
                conversationMemory.recordAssistant("追问：$question")
                conversationMemory.recordUser(userReply)
                taskMemory.addNote("user_reply=$userReply (for: ${question.take(32)})")
                taskMemory.recordTurn(turn, "ask_user(${question.take(24)}) -> user_reply=$userReply", beforePkg)
                historyLogs.add("ask_user($question) -> user replied: $userReply")
                pills.add(StepPillItem("已回复：${userReply.take(14)}", StepBadgeState.DONE))
                cachedShot = null
                cachedNumbered = null
                cachedTier = null
                actionGuard.reset()
                loopDetected = false
                unexpectedAppExit = false
                guardHint = null
                callbacks.setExecutionCompactMode(true, "收到回复，继续执行...")
                continue
            }

            if (plan.steps.isEmpty()) {
                if (plan.truncatedToolJson && turn < maxTurns) {
                    lastTurnFailed = true
                    guardHint = "上一轮模型输出达到长度上限导致工具参数 JSON 截断，请精简回复并立即调用 mobile_action 执行下一步。"
                    cachedShot = null
                    cachedNumbered = null
                    cachedTier = null
                    continue
                }
                if (!plan.isDone && consecutiveEmptyPlans == 0 && turn < maxTurns) {
                    consecutiveEmptyPlans++
                    guardHint = "上一轮未返回任何操作步骤且未标记 done。如果任务尚未完成，请立即调用 mobile_action 执行下一步；如果已全部完成，请明确设置 done 动作并总结结果。"
                    cachedShot = null
                    cachedNumbered = null
                    continue
                }
                val finalBody = lastSpoken.ifBlank { "任务已完成。" }
                conversationMemory.recordAssistant(finalBody)
                callbacks.updateStatus(finalBody.take(40), isWorking = false)
                callbacks.showResponseCard(
                    ResponseCardState(
                        title = "任务完成",
                        body = finalBody,
                        routeBadge = "浮光完成${tierBadge(peakTier)}",
                        traces = pills,
                        isCompletion = true
                    )
                )
                completedNormally = true
                speakIfEnabled(finalBody)
                return
            }
            consecutiveEmptyPlans = 0

            // Map close-up coordinates back to full screen if we were in zoom mode
            val mappedSteps = if (activeZoom != null) {
                val crop = activeZoom
                activeZoom = null
                returnedFromZoom = true
                plan.steps.map { ZoomMapper.mapStepToFullScreen(it, crop) }
            } else {
                returnedFromZoom = false
                plan.steps
            }

            callbacks.showResponseCard(
                ResponseCardState(
                    title = "正在执行（第 $turn 轮）",
                    body = plan.spokenReply.ifBlank { mappedSteps.joinToString(" → ") { describeStep(it) } },
                    routeBadge = "AI 自主 · ${prefs.approvalMode.labelZh}${tierBadge(turnProfile.tier)}",
                    traces = pills + mappedSteps.map { StepPillItem(describeStep(it), StepBadgeState.RUNNING) },
                    isProgress = true
                )
            )

            // Check if user barged in with a new voice directive while VLM was thinking!
            val postThinkBargeIn = pendingBargeInHint
            if (!postThinkBargeIn.isNullOrBlank()) {
                pendingBargeInHint = null
                pills.add(StepPillItem("语音打断转向", StepBadgeState.DONE))
                historyLogs.add("barge_in_steer_turn_$turn")
                taskMemory.recordTurn(turn, "barge_in_steer -> re-plan", beforePkg)
                guardHint = postThinkBargeIn
                cachedShot = null
                cachedNumbered = null
                cachedTier = null
                prefixCache.appendCompletedTurn(turn, "T$turn pkg=$beforePkg", "barge_in_steer", 80, hadImage = false)
                continue
            }

            // Zero-token pre-execution Stale-Frame Guard with Zero-IPC ScreenMutationTracker fast path!
            val watcherSawMutation = acc.screenWatcher.mutationCountSince(thinkStartMs) > 0 ||
                acc.screenWatcher.hasWindowOrPackageChangeSince(thinkStartMs, beforePkg)
            val livePkgNow = if (watcherSawMutation) acc.currentPackageName() else beforePkg
            val liveUiFpNow = if (watcherSawMutation) acc.fastUiFingerprint() else plannedUiFp
            val staleVerdict = app.opensky.core.StaleFrameGuard.check(
                plannedPkg = beforePkg,
                plannedUiFp = plannedUiFp,
                livePkg = livePkgNow,
                liveUiFp = liveUiFpNow,
                steps = mappedSteps
            )
            if (staleVerdict.isStale) {
                pills.add(StepPillItem("拦截过期点击", StepBadgeState.DONE))
                historyLogs.add("stale_frame_intercept($beforePkg->$livePkgNow)")
                taskMemory.recordTurn(turn, "stale_frame_intercept -> re-observe", livePkgNow)
                guardHint = staleVerdict.reason
                cachedShot = null
                cachedNumbered = null
                cachedTier = null
                prefixCache.appendCompletedTurn(turn, "T$turn pkg=$beforePkg", "stale_frame_intercept", 80, hadImage = false)
                continue
            }

            var halted = false
            var batchFailureHint: String? = null
            var hadHeavyTransition = false
            val turnBeforeUiFp = liveUiFpNow
            for ((sIdx, step) in mappedSteps.withIndex()) {
                if (!sessionGuard.isCurrent(sessionId)) return
                val stepLabel = describeStep(step)
                callbacks.onStepProgress(turn, maxTurns, stepLabel, turnProfile.tier)
                val stepBeforePkg = acc.currentPackageName()
                val stepBeforeFp = acc.fastUiFingerprint()
                val ok = executeStep(sessionId, step, isLocal = false)
                if (ok) {
                    pills.add(StepPillItem(stepLabel, StepBadgeState.DONE))
                    val isLastInBatch = (sIdx == mappedSteps.lastIndex)
                    val isDeepLinkOrAppNav = step.action == MobileAction.OPEN_APP ||
                        (step.action == MobileAction.SYSTEM_ACTION && (step.text.orEmpty().contains("_search:") || step.text.orEmpty().startsWith("open_")))
                    if (isDeepLinkOrAppNav) hadHeavyTransition = true
                    val settleCfg = UiSettlePolicy.forAction(step.action, isDeepLinkOrAppNav, isLastInBatch)
                    val changed = if (settleCfg.maxSettleMs > 0L) {
                        waitForUiSettle(acc, stepBeforePkg, stepBeforeFp, settleCfg)
                    } else true
                    val outcome = if (changed) "ok (screen changed)" else "ok (no visible change)"
                    historyLogs.add("$stepLabel -> $outcome")
                    taskMemory.recordTurn(turn, "$stepLabel -> $outcome", acc.currentPackageName())
                    val afterPkgNow = acc.currentPackageName()
                    if (afterPkgNow != stepBeforePkg) {
                        hadHeavyTransition = true
                        if (!isLastInBatch) {
                            // Foreground app switched mid-batch: abort remaining stale coordinates and re-observe!
                            break
                        }
                    }
                } else {
                    val reason = lastStepFailureReason.ifBlank { "执行失败" }
                    pills.add(StepPillItem("$stepLabel(改道)", StepBadgeState.BLOCKED))
                    historyLogs.add("$stepLabel -> FAILED($reason)")
                    taskMemory.recordTurn(turn, "$stepLabel -> FAILED: $reason", stepBeforePkg)
                    if (lastStepRejectedByUser) {
                        halted = true
                        break
                    }
                    if (reason.contains("未安装")) appNotFoundLastTurn = true
                    // Recoverable failure (e.g., app not installed, control not found): preserve hint for next turn!
                    batchFailureHint = "上一步「$stepLabel」失败：$reason。请立刻换用已安装应用或其他控件继续完成目标！"
                    break
                }
            }

            if (halted) return
            val turnLatency = System.currentTimeMillis() - turnStartMs

            val instantSystemPrefixes = listOf("volume_", "brightness_", "media_", "flashlight_", "clipboard_", "lock_screen", "take_screenshot")
            val hasUnverifiedUiAction = mappedSteps.any { step ->
                when (step.action) {
                    MobileAction.OPEN_APP,
                    MobileAction.CLICK_CONTROL,
                    MobileAction.CLICK_NUMBER,
                    MobileAction.TAP,
                    MobileAction.LONG_PRESS,
                    MobileAction.TYPE,
                    MobileAction.SCROLL,
                    MobileAction.SWIPE -> true
                    MobileAction.SYSTEM_ACTION -> {
                        val key = step.text.orEmpty().lowercase().trim()
                        instantSystemPrefixes.none { key.startsWith(it) }
                    }
                    else -> false
                }
            }
            if (plan.isDone && batchFailureHint == null && !hasUnverifiedUiAction) {
                val finalBody = lastSpoken.ifBlank { "已完成全部操作。" }
                conversationMemory.recordAssistant(finalBody)
                callbacks.updateStatus(finalBody.take(40), isWorking = false)
                callbacks.showResponseCard(
                    ResponseCardState(
                        title = "任务完成",
                        body = finalBody,
                        routeBadge = "浮光完成${tierBadge(peakTier)}",
                        traces = pills,
                        latencyMs = turnLatency,
                        isCompletion = true
                    )
                )
                completedNormally = true
                speakIfEnabled(finalBody)
                return
            }

            // Skip wasted post-transition / final-turn / failure-turn capture (saves 250-700ms!)
            val turnAfterUiFp = acc.fastUiFingerprint()
            lastTurnFailed = (batchFailureHint != null)
            val afterFrameHash: Long
            if (hadHeavyTransition || lastTurnFailed || turn + 1 >= maxTurns) {
                cachedShot = null
                cachedNumbered = null
                cachedTier = null
                afterFrameHash = if (turnAfterUiFp != turnBeforeUiFp) beforeHash xor 1L else beforeHash
            } else {
                val afterControls = acc.captureControls(
                    maxNodesOverride = turnProfile.rawMaxNodes,
                    updateTierSignals = false
                )
                val afterNumbered = ControlNormalizer.selectNumbered(
                    afterControls,
                    maxCount = turnProfile.maxControls,
                    goalHint = goal
                )
                val afterPkgNow = acc.currentPackageName()
                val diffSummary = UiDiff.summarize(beforePkg, lastNumberedControls, afterPkgNow, afterNumbered)
                if (diffSummary.isNotBlank()) {
                    historyLogs.add("diff: $diffSummary")
                    taskMemory.recordTurn(turn, "diff $diffSummary", afterPkgNow)
                }
                val afterSom = if (prefs.somVisualEnabled) afterNumbered else emptyList()
                val afterShot = callbacks.withOverlayHiddenForCapture {
                    acc.takeScreenJpeg(somControls = afterSom, profile = turnProfile)
                }
                cachedShot = afterShot
                cachedNumbered = afterNumbered
                cachedTier = turnProfile.tier
                afterFrameHash = afterShot?.frameHash ?: 0L
            }
            val afterPkgFinal = acc.currentPackageName()
            val isLauncherAfter = afterPkgFinal.isNotBlank() && afterPkgFinal in acc.getHomeLauncherPackages()
            val verdict = actionGuard.evaluate(
                steps = mappedSteps,
                beforeHash = beforeHash,
                afterHash = afterFrameHash,
                beforeUiFp = turnBeforeUiFp,
                afterUiFp = turnAfterUiFp,
                beforePkg = beforePkg,
                afterPkg = afterPkgFinal,
                isLauncherAfter = isLauncherAfter
            )
            loopDetected = verdict.kind == app.opensky.core.GuardKind.OSCILLATION_LOOP
            unexpectedAppExit = verdict.kind == app.opensky.core.GuardKind.UNEXPECTED_APP_EXIT
            guardHint = listOfNotNull(batchFailureHint, verdict.message).joinToString(" ").ifBlank { null }
            val stepSummaryForCache = mappedSteps.joinToString(",") { describeStep(it) }
            prefixCache.appendCompletedTurn(
                turnIndex = turn,
                userSummary = "T$turn pkg=$beforePkg ui=${lastNumberedControls.size}",
                assistantSummary = stepSummaryForCache.take(120),
                turnTokens = 120,
                hadImage = false
            )
        }

        val finalBody = lastSpoken.ifBlank { "已执行 $maxTurns 轮自主操作，请检查当前界面状态。" }
        conversationMemory.recordAssistant(finalBody)
        callbacks.setExecutionCompactMode(false)
        callbacks.updateStatus("已达到单次最大步数", isWorking = false)
        callbacks.showResponseCard(
            ResponseCardState(
                title = "已达最大轮次 ($maxTurns)",
                body = finalBody,
                routeBadge = "AI 自主模式",
                traces = pills
            )
        )
        speakIfEnabled(finalBody)
        } finally {
            if (!completedNormally) {
                callbacks.setExecutionCompactMode(false)
            }
        }
    }

    private suspend fun waitForUiSettle(
        acc: OpenskyAccessibilityService,
        beforePkg: String,
        beforeFp: Long,
        cfg: SettleConfig
    ): Boolean {
        if (cfg.maxSettleMs <= 0L) return true
        val startMs = System.currentTimeMillis()
        val hardDeadline = startMs + cfg.maxSettleMs
        var sawChange = false
        var lastPkg = beforePkg
        var lastFp = beforeFp
        var stableCount = 0
        delay(cfg.initialDelayMs)
        while (System.currentTimeMillis() < hardDeadline) {
            val pkg = acc.currentPackageName()
            val fp = acc.fastUiFingerprint()
            if (pkg != beforePkg || fp != beforeFp) {
                sawChange = true
                if (pkg == lastPkg && fp == lastFp) {
                    stableCount++
                    if (stableCount >= cfg.requiredStablePolls) return true // Truly quiescent!
                } else {
                    stableCount = 0
                }
            } else if (!sawChange && (System.currentTimeMillis() - startMs) >= cfg.noChangeTimeoutMs) {
                return false // Fast-fail genuine no-op instead of burning maxSettleMs
            }
            lastPkg = pkg
            lastFp = fp
            delay(cfg.pollIntervalMs)
        }
        return sawChange
    }

    private suspend fun executeLiveToolSteps(steps: List<ActionStep>): GeminiLiveClient.LiveToolResult {
        val sessionId = sessionGuard.currentId()
        val summaries = mutableListOf<String>()
        var finished = false
        for (step in steps) {
            if (step.action == MobileAction.DONE) {
                finished = true
                summaries.add("done: ${step.text ?: "ok"}")
                continue
            }
            if (step.action == MobileAction.ASK_USER) {
                val q = step.text?.trim().orEmpty().ifBlank { "请确认您的选择" }
                val reply = callbacks.askUserClarification(q, step.options)
                summaries.add(if (reply.isNullOrBlank()) "ask_user=cancelled" else "ask_user_reply=$reply")
                if (reply.isNullOrBlank()) break
                continue
            }
            val ok = executeStep(sessionId, step, isLocal = false)
            summaries.add("${describeStep(step)}=${if (ok) "ok" else "failed"}")
            if (!ok) break
            delay(if (step.action == MobileAction.OPEN_APP) 900L else 420L)
        }
        val shot = callbacks.withOverlayHiddenForCapture { OpenskyAccessibilityService.instance?.takeScreenJpeg() }
        return GeminiLiveClient.LiveToolResult(
            summary = summaries.joinToString("; ").ifBlank { "ok" },
            updatedJpegBase64 = if (shot?.isLikelySecureBlack == true) null else shot?.base64Jpeg,
            finished = finished
        )
    }

    private fun describeStep(step: ActionStep): String = when (step.action) {
        MobileAction.OPEN_APP -> "打开 ${step.text ?: "应用"}"
        MobileAction.RECALL_SCREEN -> "回溯历史画面"
        MobileAction.CLICK_CONTROL -> "点击 ${step.text ?: "控件"}"
        MobileAction.CLICK_NUMBER -> "点击 #${step.number}"
        MobileAction.TAP -> "点击 (${step.x},${step.y})"
        MobileAction.LONG_PRESS -> "长按 (${step.x},${step.y})"
        MobileAction.TYPE -> "输入「${step.text?.take(12) ?: ""}」" + if (step.submit) "+回车" else ""
        MobileAction.SCROLL -> if ((step.dy ?: 0) >= 0) "向下滚动" else "向上滚动"
        MobileAction.SWIPE -> "滑动屏幕"
        MobileAction.SYSTEM_ACTION -> when (step.text?.lowercase()?.trim()) {
            "volume_up" -> "调大音量"
            "volume_down" -> "调小音量"
            "volume_mute" -> "静音"
            "volume_unmute" -> "取消静音"
            "volume_max" -> "最大音量"
            "volume_set" -> "音量设为 ${step.number ?: 50}%"
            "media_play_pause" -> "播放/暂停"
            "media_next" -> "下一首"
            "media_prev" -> "上一首"
            "back" -> "返回"
            "home" -> "回桌面"
            "recents" -> "最近任务"
            "notifications" -> "通知栏"
            "enter" -> "回车"
            "open_wifi_settings" -> "WiFi 设置"
            "open_bluetooth_settings" -> "蓝牙设置"
            "open_display_settings" -> "显示设置"
            "open_sound_settings" -> "声音设置"
            "open_battery_settings" -> "电池设置"
            "open_about_phone" -> "关于本机"
            else -> {
                val raw = step.text ?: ""
                when {
                    raw.startsWith("web_search:") -> "搜索 ${raw.substringAfter(":")}"
                    raw.startsWith("taobao_search:") -> "淘宝直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("tmall_search:") -> "天猫直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("xhs_search:") -> "小红书直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("meituan_search:") -> "美团直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("bilibili_search:") -> "B站直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("zhihu_search:") -> "知乎直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("dianping_search:") -> "点评直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("pdd_search:") -> "拼多多直达搜 ${raw.substringAfter(":")}"
                    raw.startsWith("open_url:") -> "直达网页"
                    raw.startsWith("share_text:") -> "系统分享文本"
                    raw.startsWith("dial_number:") -> "拨号 ${raw.substringAfter(":")}"
                    raw.startsWith("media_search_play:") -> "搜歌 ${raw.substringAfter(":")}"
                    raw.startsWith("set_timer:") -> "设倒计时"
                    raw.startsWith("set_alarm:") -> "设闹钟 ${raw.substringAfter(":")}"
                    else -> "系统:$raw"
                }
            }
        }
        MobileAction.SHOW_NUMBERS -> "显示编号"
        MobileAction.HIDE_NUMBERS -> "隐藏编号"
        MobileAction.POINT_CONTROL -> "指出 ${step.text ?: ""}"
        MobileAction.LABEL -> "标注 ${step.text ?: ""}"
        MobileAction.ZOOM -> "放大细节"
        MobileAction.ASK_USER -> "询问：${step.text?.take(14) ?: "请确认"}"
        MobileAction.WAIT -> "等待"
        MobileAction.DONE -> "完成"
    }

    private suspend fun executeStep(
        sessionId: Long,
        step: ActionStep,
        isLocal: Boolean,
        allowFallbackToAi: Boolean = false
    ): Boolean {
        if (!sessionGuard.isCurrent(sessionId)) return false
        lastStepFailureReason = ""
        lastStepRejectedByUser = false
        val acc = OpenskyAccessibilityService.instance

        fun reportLocal(title: String, body: String, ok: Boolean = true, stepLabel: String = describeStep(step)) {
            if (!isLocal) return
            callbacks.updateStatus(title, isWorking = false)
            callbacks.showResponseCard(
                ResponseCardState(
                    title = title,
                    body = body,
                    routeBadge = "极速本地直达",
                    traces = listOf(StepPillItem(stepLabel, if (ok) StepBadgeState.DONE else StepBadgeState.ERROR)),
                    isError = !ok
                )
            )
            if (ok) speakIfEnabled(title)
        }

        if (step.action == MobileAction.LABEL) {
            val txt = step.text ?: return false
            callbacks.showVisualLabel(txt, step.x ?: 500, step.y ?: 220)
            reportLocal("已标注画面", "已在屏幕上方展示标注：「$txt」。")
            return true
        }
        if (step.action == MobileAction.HIDE_NUMBERS) {
            callbacks.hideNumberBadges()
            reportLocal("已隐藏编号", "屏幕上的控件编号覆盖层已清除。")
            return true
        }
        if (step.action == MobileAction.WAIT) {
            delay((step.durationMs ?: 700).coerceIn(100, 3000).toLong())
            return true
        }

        if (acc == null) {
            callbacks.updateStatus("请先开启无障碍服务", isWorking = false)
            callbacks.showResponseCard(
                ResponseCardState("未开启无障碍服务", "请回到 Opensky 主界面点击「去开启无障碍」。", "需要权限", isError = true)
            )
            return false
        }

        if (step.action == MobileAction.SHOW_NUMBERS) {
            val numbered = ControlNormalizer.selectNumbered(acc.captureControls())
            lastNumberedControls = numbered
            callbacks.showNumberBadges(numbered)
            reportLocal(
                "已标出 ${numbered.size} 个控件",
                if (numbered.isEmpty()) "当前页面没有可识别的交互控件。" else "直接说「点击 3」或「点击 按钮名称」即可操作。"
            )
            return true
        }

        if (step.action == MobileAction.POINT_CONTROL) {
            val q = step.text ?: return false
            val match = ControlNormalizer.findUniqueByName(acc.captureControls(namedSearch = true), q)
            return if (match != null) {
                callbacks.showPointerRing(match.centerX, match.centerY)
                callbacks.showVisualLabel("在此：${match.name}", match.centerX, match.centerY)
                reportLocal("已定位「${match.name}」", "已在屏幕上高亮标出目标位置。")
                true
            } else {
                reportLocal("未找到「$q」", "当前界面未找到唯一匹配的控件。", ok = false)
                false
            }
        }

        var targetLabel: String? = step.text
        var resolvedTapX = step.x
        var resolvedTapY = step.y
        var directControlId: String? = null

        when (step.action) {
            MobileAction.CLICK_NUMBER -> {
                val idx = (step.number ?: return false) - 1
                val ctrl = lastNumberedControls.getOrNull(idx)
                if (ctrl == null) {
                    lastStepFailureReason = "编号 #${step.number} 超出范围（当前有效编号 1..${lastNumberedControls.size}）"
                    reportLocal("编号无效", "请先说「显示编号」再点击对应数字。", ok = false)
                    return false
                }
                targetLabel = ctrl.name
                resolvedTapX = ctrl.centerX
                resolvedTapY = ctrl.centerY
                directControlId = ctrl.id
            }
            MobileAction.CLICK_CONTROL -> {
                val q = step.text ?: return false
                val match = ControlNormalizer.findUniqueByName(acc.captureControls(namedSearch = true), q)
                if (match == null) {
                    lastStepFailureReason = "当前页面未找到控件「$q」"
                    if (!allowFallbackToAi) {
                        reportLocal("未找到「$q」", "当前界面未找到「$q」，请换个说法或让 AI 截屏定位。", ok = false)
                    }
                    return false
                }
                targetLabel = match.name
                resolvedTapX = match.centerX
                resolvedTapY = match.centerY
                directControlId = match.id
            }
            MobileAction.TAP, MobileAction.LONG_PRESS -> {
                if (resolvedTapX != null && resolvedTapY != null) {
                    val hit = ControlNormalizer.hit(lastNumberedControls, resolvedTapX, resolvedTapY)
                    if (hit != null) {
                        targetLabel = hit.name
                        directControlId = hit.id
                    }
                }
            }
            else -> Unit
        }

        val assessment = RiskClassifier.assess(step, targetLabel, prefs.approvalMode)
        if (assessment.requiresApproval) {
            val summary = "${describeStep(step)}（目标：${targetLabel ?: "屏幕坐标"}）"
            callbacks.setExecutionCompactMode(false)
            val approved = callbacks.requestApproval(title = assessment.reason, detail = summary, risk = assessment.effect, requireManualTap = assessment.effect in setOf(RiskEffect.PAY, RiskEffect.DELETE))
            if (!approved || !sessionGuard.isCurrent(sessionId)) {
                lastStepRejectedByUser = true
                lastStepFailureReason = "用户取消了高危操作"
                callbacks.updateStatus("已取消高危操作", isWorking = false)
                callbacks.showResponseCard(
                    ResponseCardState("已拦截操作", "操作「$summary」已按你的选择取消。", "高危保护", isError = true)
                )
                return false
            }
            if (!isLocal) callbacks.setExecutionCompactMode(true, "已授权，继续执行...")
        }

        return when (step.action) {
            MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL, MobileAction.TAP -> {
                val nx = resolvedTapX ?: return false
                val ny = resolvedTapY ?: return false
                callbacks.showPointerRing(nx, ny)
                val clicked = if (directControlId != null && acc.clickNodeDirect(directControlId)) {
                    true
                } else {
                    callbacks.withBarHiddenIfOverlapping(nx, ny) { acc.tapNormalized(nx, ny) }
                }
                if (step.action == MobileAction.CLICK_NUMBER) callbacks.hideNumberBadges()
                if (clicked) reportLocal("已点击「${targetLabel ?: "目标"}」", "操作已完成。")
                clicked
            }
            MobileAction.LONG_PRESS -> {
                val nx = resolvedTapX ?: return false
                val ny = resolvedTapY ?: return false
                callbacks.showPointerRing(nx, ny)
                callbacks.withBarHiddenIfOverlapping(nx, ny) {
                    acc.tapNormalized(nx, ny, durationMs = (step.durationMs ?: 600).toLong())
                }
            }
            MobileAction.SWIPE -> {
                val x1 = step.x ?: return false
                val y1 = step.y ?: return false
                val x2 = step.x2 ?: return false
                val y2 = step.y2 ?: return false
                acc.swipeNormalized(x1, y1, x2, y2, (step.durationMs ?: 280).toLong())
            }
            MobileAction.SCROLL -> {
                val dy = step.dy ?: 600
                val ok = acc.scrollByDy(dy)
                if (ok) reportLocal(if (dy >= 0) "已向下滚动" else "已向上滚动", "说「再滚动一点」可继续同方向微调。")
                ok
            }
            MobileAction.TYPE -> {
                val txt = step.text ?: return false
                // If model specified a target control number on TYPE (e.g. Gemma-4), focus that exact input first!
                val targetNum = step.number
                if (targetNum != null) {
                    val targetCtrl = lastNumberedControls.getOrNull(targetNum - 1)
                    if (targetCtrl != null) {
                        callbacks.showPointerRing(targetCtrl.centerX, targetCtrl.centerY)
                        if (!acc.clickNodeDirect(targetCtrl.id)) {
                            callbacks.withBarHiddenIfOverlapping(targetCtrl.centerX, targetCtrl.centerY) {
                                acc.tapNormalized(targetCtrl.centerX, targetCtrl.centerY)
                            }
                        }
                        delay(150L)
                    }
                }
                var ok = acc.typeText(txt, submit = step.submit)
                if (!ok && targetNum == null) {
                    val editCandidates = lastNumberedControls.filter { it.role == "edittext" }
                        .ifEmpty { acc.captureControls().filter { it.role == "edittext" } }
                    val editCtrl = if (editCandidates.size == 1) editCandidates.first() else null
                    if (editCtrl != null) {
                        callbacks.showPointerRing(editCtrl.centerX, editCtrl.centerY)
                        if (!acc.clickNodeDirect(editCtrl.id)) {
                            callbacks.withBarHiddenIfOverlapping(editCtrl.centerX, editCtrl.centerY) {
                                acc.tapNormalized(editCtrl.centerX, editCtrl.centerY)
                            }
                        }
                        delay(220L)
                        ok = acc.typeText(txt, submit = step.submit)
                    }
                }
                if (ok) {
                    if (step.reason == "clear" || txt.isEmpty()) reportLocal("已清空输入框", "输入框内容已清除。") else reportLocal("已输入文字", "已填入：「$txt」" + if (step.submit) " 并触发搜索/回车" else "")
                } else {
                    lastStepFailureReason = "当前未聚焦可编辑输入框，请先点击搜索框/输入框"
                    if (isLocal) reportLocal("未找到输入框", "请先点击聚焦输入框，或直接下达完整任务交给 AI 处理。", ok = false)
                }
                ok
            }
            MobileAction.SYSTEM_ACTION -> {
                val act = step.text ?: return false
                val label = describeStep(step)
                val ok = acc.runSystemAction(act, step.number)
                if (ok && isLocal) reportLocal("已执行：$label", "系统操作已生效。")
                else if (!ok) {
                    lastStepFailureReason = "系统操作「$label」失败"
                    if (isLocal) reportLocal("操作失败：$label", "当前系统不支持或未响应此指令。", ok = false)
                }
                ok
            }
            MobileAction.OPEN_APP -> {
                val app = step.text ?: return false
                val ok = acc.openAppByName(app)
                if (ok) {
                    reportLocal("已打开「$app」", "应用已启动。")
                } else {
                    lastStepFailureReason = "手机未安装「$app」，请从已安装应用列表中选择替代应用"
                    if (!allowFallbackToAi) reportLocal("未找到「$app」", "设备上未匹配到名为「$app」的已安装应用。", ok = false)
                }
                ok
            }
            else -> true
        }
    }
}
