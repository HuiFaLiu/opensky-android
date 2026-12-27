package app.opensky.android

import android.Manifest
import android.app.Service
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.view.Display
import android.os.Build
import android.os.IBinder
import android.view.WindowManager
import app.opensky.android.agent.AgentTelemetryBus
import app.opensky.android.overlay.AmbientCanvasLayer
import app.opensky.android.overlay.CompletionResultPresentationPolicy
import app.opensky.android.overlay.ControlAnchorLayer
import app.opensky.android.overlay.GlowMood
import app.opensky.android.overlay.InteractiveSheetLayer
import app.opensky.android.overlay.OverlayMode
import app.opensky.android.overlay.OverlayUiSnapshot
import app.opensky.android.overlay.OverlayForegroundHelper
import app.opensky.android.overlay.OverlayWindowHost
import app.opensky.android.overlay.SheetContent
import app.opensky.android.voice.RoutedVoiceOutcome
import app.opensky.android.voice.VoiceFocusRouter
import app.opensky.core.BargeInController
import app.opensky.core.HumanYieldListener
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionTier
import app.opensky.core.PreYieldSnapshot
import app.opensky.core.RiskEffect
import app.opensky.core.StreamingIntentGate
import app.opensky.core.StreamingPartialStabilizer
import app.opensky.core.TakeoverReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Slim OverlayService (v3.0 M4: decomposed from 2,663 lines -> <= 355 lines).
 * Owns ForegroundService lifecycle (API 34+ 2-phase SPECIAL_USE -> MICROPHONE),
 * delegates rendering to OverlayWindowHost + AmbientCanvasLayer + ControlAnchorLayer + InteractiveSheetLayer,
 * and routes all voice transcripts through VoiceFocusRouter.
 */
class OverlayService : Service(), OverlayCallbacks {

    companion object {
        const val ACTION_START = "app.opensky.android.ACTION_START_OVERLAY"
        const val ACTION_STOP = "app.opensky.android.ACTION_STOP_OVERLAY"
        const val ACTION_TRIGGER_VOICE = "app.opensky.android.ACTION_TRIGGER_VOICE"
        const val ACTION_OPEN_KEYBOARD = "app.opensky.android.ACTION_OPEN_KEYBOARD"
        const val ACTION_RUN_COMMAND = "app.opensky.android.ACTION_RUN_COMMAND"
        const val ACTION_REFRESH_CONFIG = "app.opensky.android.ACTION_REFRESH_CONFIG"
        const val ACTION_REFRESH_VOICE = "app.opensky.android.ACTION_REFRESH_VOICE"
        const val EXTRA_COMMAND = "extra_command"

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile private var activeInstance: OverlayService? = null

        fun notifyAccessibilityStateChanged() {
            activeInstance?.let { svc ->
                svc.mainHandler.post {
                    val acc = OpenskyAccessibilityService.instance
                    if (acc != null) {
                        acc.humanPriorityArbiter.listener = svc.orchestrator.yieldListener
                        acc.humanFirstEnabled = svc.prefs.humanFirstEnabled
                        acc.humanPriorityArbiter.touchYieldEnabled = svc.prefs.humanFirstEnabled
                        acc.privacyDenylistPackages = svc.prefs.privacyDenylistPackages
                    } else if (svc.uiState.value.mode == OverlayMode.THINKING ||
                        svc.uiState.value.mode == OverlayMode.ACTING
                    ) {
                        svc.orchestrator.cancelActiveTask()
                        svc.showResponseCard(
                            ResponseCardState(
                                title = "无障碍服务已断开",
                                body = "Sora 无障碍服务意外断开，已暂停当前任务。请在系统设置中重新开启后重试。",
                                routeBadge = "Sora",
                                isError = true
                            )
                        )
                    }
                    svc.renderSnapshot(svc.uiState.value)
                }
            }
        }

        /** Auto-restores compact resume anchor when user leaves a privacy/security screen. */
        fun onSecurityScreenExited(pkg: String) {
            val svc = activeInstance ?: return
            if (pkg.isBlank() || pkg == svc.packageName) return
            if (!svc.uiState.value.isSecurityBarrier) return
            if (svc.prefs.privacyDenylistPackages.contains(pkg)) return
            svc.mainHandler.post {
                if (svc.uiState.value.isSecurityBarrier) {
                    svc.uiState.update {
                        it.copy(
                            isSecurityBarrier = false,
                            mode = OverlayMode.HUMAN_YIELDED,
                            statusText = "点击恢复"
                        )
                    }
                }
            }
        }
        @Volatile private var lastKnownOwnAppForeground: Boolean = false

        fun onOwnAppForegroundChanged(inForeground: Boolean) {
            lastKnownOwnAppForeground = inForeground
            activeInstance?.setOwnAppForeground(inForeground)
        }

        private fun startCompat(ctx: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent) else ctx.startService(intent)
        }
        fun start(context: Context, triggerVoice: Boolean = false) =
            startCompat(context, Intent(context, OverlayService::class.java).setAction(if (triggerVoice) ACTION_TRIGGER_VOICE else ACTION_START))
        fun stop(context: Context) { context.stopService(Intent(context, OverlayService::class.java)) }
        fun runCommand(context: Context, command: String) =
            startCompat(context, Intent(context, OverlayService::class.java).setAction(ACTION_RUN_COMMAND).putExtra(EXTRA_COMMAND, command))
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val uiState = MutableStateFlow(OverlayUiSnapshot(ownAppForeground = lastKnownOwnAppForeground))

    private lateinit var prefs: PrefsStore
    private lateinit var aiClient: VisionAiClient
    private lateinit var voiceOutput: VoiceOutputManager
    private lateinit var orchestrator: AgentOrchestrator
    private lateinit var voiceManager: VoiceInputManager
    private lateinit var hyperIsland: HyperIslandNotifier
    private lateinit var windowHost: OverlayWindowHost
    private lateinit var ambientLayer: AmbientCanvasLayer
    private lateinit var anchorLayer: ControlAnchorLayer
    private lateinit var sheetLayer: InteractiveSheetLayer

    private val partialStabilizer = StreamingPartialStabilizer()
    private var activeCommandJob: Job? = null
    private val yieldEventSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var displayManager: DisplayManager? = null
    private var lastDisplayRotation: Int = -1
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val rot = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
            if (lastDisplayRotation != -1 && rot != lastDisplayRotation) {
                lastDisplayRotation = rot
                ambientLayer.onConfigurationChanged(resources.configuration)
                renderSnapshot(uiState.value, resources.configuration)
            } else {
                lastDisplayRotation = rot
            }
        }
    }
    @Volatile private var activeClarifySubmit: ((String?) -> Unit)? = null
    @Volatile private var activeClarifyOptions: List<String> = emptyList()
    @Volatile private var activeApprovalDecide: ((Boolean) -> Unit)? = null
    @Volatile private var activeApprovalRisk: RiskEffect = RiskEffect.NONE
    @Volatile private var activeApprovalRequireManualTap: Boolean = false

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val yieldListener = object : HumanYieldListener {
        override fun onYielded(snapshot: PreYieldSnapshot, removeAllOverlays: Boolean) {
            val tStartNs = System.nanoTime()
            val seq = yieldEventSeq.incrementAndGet()
            voiceOutput.stop()
            orchestrator.abortInFlightForHumanYield()
            val isBarrier = removeAllOverlays || snapshot.reason == TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
            val isStall = snapshot.reason == TakeoverReason.NO_OP_STALL
            val nextMode = when {
                isBarrier -> OverlayMode.HUMAN_YIELDED
                isStall -> OverlayMode.STALL_PAUSED
                else -> OverlayMode.HUMAN_YIELDED
            }
            val nextStatus = when {
                isBarrier -> "隐私/安全保护中"
                isStall -> "页面无响应 · 点此重试"
                else -> "已交由人工操作"
            }
            uiState.update {
                it.copy(
                    mode = nextMode,
                    statusText = nextStatus,
                    yieldReason = snapshot.reason,
                    isSecurityBarrier = isBarrier,
                    somControls = emptyList(),
                    sheet = SheetContent.None
                )
            }
            val teardown = {
                if (!isBarrier && yieldEventSeq.get() != seq) {
                    // Superseded by a rapid resumeFromHumanYield() or launchCommand()
                } else if (isBarrier) {
                    voiceManager.stop(cancel = true)
                    activeClarifySubmit?.invoke(null)
                    activeClarifySubmit = null
                    activeApprovalDecide?.invoke(false)
                    activeApprovalDecide = null
                    anchorLayer.removeAll()
                    windowHost.teardownAllForSecurityBarrier()
                    ambientLayer.hide()
                    hyperIsland.clear()
                } else {
                    windowHost.collapseForHumanYield()
                    ambientLayer.hide()
                    if (prefs.hyperIslandEnabled) {
                        hyperIsland.showPaused(nextStatus)
                    }
                }
                val yieldMs = ((System.nanoTime() - tStartNs) / 1_000_000L).coerceAtLeast(0L)
                app.opensky.android.agent.AgentTelemetryBus.recordHumanYield(yieldMs, snapshot.reason.name)
                app.opensky.android.agent.SoraLog.yield(snapshot.reason.name, yieldMs, isBarrier)
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                teardown()
            } else {
                mainHandler.postAtFrontOfQueue { teardown() }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        activeInstance = this
        prefs = PrefsStore(this)
        aiClient = VisionAiClient(prefs)
        voiceOutput = VoiceOutputManager(this).also { it.warmUp() }
        hyperIsland = HyperIslandNotifier(this)
        orchestrator = AgentOrchestrator(prefs, aiClient, this, voiceOutput)

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowHost = OverlayWindowHost(this, wm) {
            OpenskyAccessibilityService.instance?.getSystemService(WINDOW_SERVICE) as? WindowManager
        }
        ambientLayer = AmbientCanvasLayer(this, windowHost) { OpenskyAccessibilityService.instance != null }
        anchorLayer = ControlAnchorLayer(
            context = this,
            host = windowHost,
            arbiterProvider = { orchestrator.humanPriorityArbiter },
            onIslandTap = { handleIslandTap() },
            onThumbPrimaryTap = { handleThumbPrimaryTap() },
            onThumbSecondaryTap = { handleThumbSecondaryTap() },
            onThumbDragEnd = { yRatio -> prefs.thumbHandleYRatio = yRatio },
            touchYieldEnabledProvider = { prefs.humanFirstEnabled },
            onOpenChatTap = { openKeyboardCommandSheet() }
        )
        sheetLayer = InteractiveSheetLayer(
            context = this,
            host = windowHost,
            arbiterProvider = { orchestrator.humanPriorityArbiter },
            onSubmitText = { launchCommand(it, fromVoice = false) },
            onToggleKeyboard = { kb -> toggleSheetInputMode(kb) },
            onDismissSheet = { voiceManager.stop(); clearResponseCard() },
            onClarifySubmit = { activeClarifySubmit?.invoke(it) },
            onApprovalDecide = { activeApprovalDecide?.invoke(it) },
            onFollowUpVoice = { startVoiceDictation() },
            onToggleCompletionExpand = { toggleCompletionToastExpanded() }
        )
        voiceManager = VoiceInputManager(
            context = this,
            router = orchestrator.router,
            prefs = prefs,
            aiClient = aiClient,
            onPartial = {},
            onFinalCommand = { text -> handleVoiceTranscript(text) },
            onStatus = { msg -> uiState.update { it.copy(statusText = msg) } },
            onAmplitude = { amp -> sheetLayer.updateAmplitude(amp) },
            isTtsSpeaking = { voiceOutput.isSpeakingOrCoolingDown() },
            onSpeculativePartial = { partial, durMs -> handleSpeculativePartial(partial, durMs) },
            onDualColorPartial = { stable, tentative, ttft ->
                if (ttft != null) app.opensky.android.agent.AgentTelemetryBus.recordAsrTtft(ttft)
                val badge = ttft?.let { "${it}ms" } ?: "WSS"
                uiState.update { cur ->
                    val prev = cur.sheet as? SheetContent.VoiceInput
                    cur.copy(
                        mode = OverlayMode.LISTENING,
                        sheet = SheetContent.VoiceInput(stable, tentative, prev?.speculativeLabel, badge)
                    )
                }
            },
            onSpeechOnsetBargeIn = { voiceOutput.stop(clearCooldownForBargeIn = true) }
        )
        voiceManager.onTrailingSilencePrewarm = {
            orchestrator.onVoiceTrailingSilencePrewarm(prefs.apiBaseUrl)
        }
        voiceManager.onSpeechResumedDiscardPrewarm = {
            orchestrator.onVoiceSpeechResumedDiscardPrewarm()
        }
        serviceScope.launch {
            voiceManager.routingProfileFlow.collectLatest { profile ->
                voiceOutput.routingProfile = profile
            }
        }

        orchestrator.yieldListener = yieldListener
        orchestrator.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
        OpenskyAccessibilityService.instance?.let { svc ->
            svc.humanFirstEnabled = prefs.humanFirstEnabled
            svc.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
            svc.privacyDenylistPackages = prefs.privacyDenylistPackages
        }
        displayManager = getSystemService(DISPLAY_SERVICE) as? DisplayManager
        lastDisplayRotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: -1
        runCatching { displayManager?.registerDisplayListener(displayListener, mainHandler) }
        uiState.update { it.copy(preferNativeIsland = computePreferNativeIsland()) }
        OverlayForegroundHelper.startPhase1SpecialUse(this)
        serviceScope.launch { uiState.collectLatest { renderSnapshot(it) } }
        serviceScope.launch {
            hyperIsland.isPromotedActive.collectLatest { promoted ->
                uiState.update { it.copy(systemIslandPromoted = promoted) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            HyperIslandNotifier.ACTION_STOP_TASK -> {
                activeCommandJob?.cancel()
                activeClarifySubmit?.invoke(null)
                activeClarifySubmit = null
                activeApprovalDecide?.invoke(false)
                activeApprovalDecide = null
                orchestrator.cancelActiveTask()
                hyperIsland.clear()
                uiState.update { it.copy(mode = OverlayMode.IDLE, isSecurityBarrier = false, statusText = "已停止", sheet = SheetContent.None) }
                return START_STICKY
            }
            ACTION_TRIGGER_VOICE -> startVoiceDictation()
            ACTION_OPEN_KEYBOARD -> openKeyboardCommandSheet()
            ACTION_RUN_COMMAND -> intent.getStringExtra(EXTRA_COMMAND)?.takeIf { it.isNotBlank() }?.let {
                launchCommand(it, fromVoice = false)
            }
            ACTION_REFRESH_VOICE -> {
                voiceManager.reloadEdgeVoiceProfile()
                if (prefs.alwaysReadyVoice) promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
                else voiceManager.stopAlwaysReadyStandby()
            }
            ACTION_REFRESH_CONFIG -> {
                orchestrator.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
                OpenskyAccessibilityService.instance?.let { svc ->
                    svc.humanFirstEnabled = prefs.humanFirstEnabled
                    svc.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
                    svc.privacyDenylistPackages = prefs.privacyDenylistPackages
                }
                uiState.update { it.copy(statusText = "Sora 待命中", preferNativeIsland = computePreferNativeIsland()) }
            }
            else -> if (prefs.alwaysReadyVoice) promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        lastDisplayRotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: lastDisplayRotation
        ambientLayer.onConfigurationChanged(newConfig)
        renderSnapshot(uiState.value, newConfig)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        orchestrator.yieldListener = null
        orchestrator.cancelActiveTask()
        speculativePartialJob?.cancel()
        voiceManager.destroy()
        voiceOutput.shutdown()
        aiClient.shutdown()
        activeClarifySubmit = null
        activeApprovalDecide = null
        anchorLayer.removeAll()
        sheetLayer.render(SheetContent.None)
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        hyperIsland.clear()
        hyperIsland.destroy()
        ambientLayer.hide()
        windowHost.destroyAll()
        agentScope.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun computePreferNativeIsland(): Boolean =
        HyperIslandNotifier.isNativeIslandPreferred(this, prefs.hyperIslandEnabled, prefs.islandDisplayMode)

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun promoteToMicrophoneFgsAndRun(block: () -> Unit) {
        if (!hasMicPermission()) return
        OverlayForegroundHelper.promoteToMicrophone(this)
        block()
        AgentTelemetryBus.recordAudioProfile(voiceManager.captureHub.routingProfile.value.name, voiceManager.captureHub.vadEngineName)
    }

    private fun renderSnapshot(
        snap: OverlayUiSnapshot,
        config: android.content.res.Configuration = resources.configuration
    ) {
        if (snap.isSecurityBarrier) return
        anchorLayer.attachOrUpdate(snap, 0, prefs.islandOffsetX, prefs.islandOffsetY, prefs.thumbHandleSide, prefs.thumbHandleYRatio, config)
        sheetLayer.render(snap.sheet, config)
        if (prefs.ambientGlowEnabled && (snap.mode == OverlayMode.THINKING || snap.mode == OverlayMode.ACTING)) {
            ambientLayer.show(snap.glowMood, glowEnabled = true)
        } else if (snap.somControls.isEmpty()) {
            ambientLayer.hide()
        }
    }

    private fun handleIslandTap() {
        when (uiState.value.mode) {
            OverlayMode.HUMAN_YIELDED, OverlayMode.STALL_PAUSED -> resumeFromHumanYield()
            OverlayMode.THINKING, OverlayMode.ACTING -> orchestrator.humanPriorityArbiter.pauseByUser()
            OverlayMode.LISTENING -> {
                voiceManager.stop(cancel = false)
                clearResponseCard()
            }
            else -> openKeyboardCommandSheet()
        }
    }

    private fun handleThumbPrimaryTap() {
        when (uiState.value.mode) {
            OverlayMode.HUMAN_YIELDED, OverlayMode.STALL_PAUSED -> resumeFromHumanYield()
            OverlayMode.THINKING, OverlayMode.ACTING -> orchestrator.humanPriorityArbiter.pauseByUser()
            OverlayMode.LISTENING -> voiceManager.stop(cancel = false)
            else -> startVoiceDictation()
        }
    }

    private fun handleThumbSecondaryTap() {
        when (uiState.value.mode) {
            OverlayMode.THINKING, OverlayMode.ACTING, OverlayMode.CLARIFY, OverlayMode.APPROVAL -> orchestrator.cancelActiveTask()
            OverlayMode.HUMAN_YIELDED, OverlayMode.STALL_PAUSED -> {
                orchestrator.consumePausedGoal()
                orchestrator.humanPriorityArbiter.forceIdle()
                uiState.update { it.copy(mode = OverlayMode.IDLE, isSecurityBarrier = false, statusText = "Sora", sheet = SheetContent.None) }
            }
            OverlayMode.LISTENING -> {
                voiceManager.stop(cancel = true)
                clearResponseCard()
            }
            else -> openKeyboardCommandSheet()
        }
    }

    private fun resumeFromHumanYield() {
        yieldEventSeq.incrementAndGet()
        hasPendingCompletionNotif = false
        anchorLayer.cancelPendingOutsideTouch()
        orchestrator.humanPriorityArbiter.onOwnOverlayTouchDown(-1L)
        val pausedGoal = orchestrator.consumePausedGoal()
        if (pausedGoal.isNullOrBlank()) {
            orchestrator.humanPriorityArbiter.forceIdle()
            uiState.update { it.copy(mode = OverlayMode.IDLE, isSecurityBarrier = false, statusText = "Sora") }
            return
        }
        val prevJob = activeCommandJob
        prevJob?.cancel()
        uiState.update { it.copy(mode = OverlayMode.IDLE, isSecurityBarrier = false, statusText = "已恢复", sheet = SheetContent.None) }
        lateinit var launchedJob: Job
        launchedJob = agentScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            runCatching { prevJob?.join() }
            val token = orchestrator.currentSessionToken() + 1L
            val canHotHandoff = voiceManager.isCaptureActive()
            if (!canHotHandoff) {
                runCatching { voiceManager.stopAndAwaitRelease(cancel = true) }
            }
            val bargeInJob = serviceScope.launch {
                promoteToMicrophoneFgsAndRun {
                    voiceManager.transitionToTaskBargeIn(
                        token = token,
                        onInterruptTranscript = { text -> handleVoiceTranscript(text, isFinal = true) },
                        onPartialInterrupt = { text -> handleVoiceTranscript(text, isFinal = false) }
                    )
                }
            }
            val acc = OpenskyAccessibilityService.instance
            val hint = orchestrator.humanPriorityArbiter.resumeFromYield(
                acc?.currentPackageName().orEmpty(),
                afterTreeHash = acc?.fastUiFingerprint()?.toString().orEmpty()
            )
            try {
                orchestrator.resumePausedTask(pausedGoal, hint)
            } finally {
                bargeInJob.cancel()
                voiceManager.stopActiveTaskBargeInMonitor(token)
                if (activeCommandJob === launchedJob) {
                    activeCommandJob = null
                    if (prefs.alwaysReadyVoice) {
                        serviceScope.launch {
                            promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
                        }
                    }
                }
            }
        }
        activeCommandJob = launchedJob
        launchedJob.start()
    }

    private fun openKeyboardCommandSheet() {
        voiceManager.stop(cancel = true)
        uiState.update {
            it.copy(
                mode = OverlayMode.IDLE,
                isSecurityBarrier = false,
                sheet = SheetContent.VoiceInput("", "", transportBadge = "文本指令", keyboardMode = true)
            )
        }
    }

    private fun toggleSheetInputMode(keyboardMode: Boolean) {
        if (keyboardMode) {
            voiceManager.stop(cancel = true)
            uiState.update { cur ->
                val prev = cur.sheet as? SheetContent.VoiceInput
                cur.copy(
                    mode = OverlayMode.IDLE,
                    sheet = SheetContent.VoiceInput(
                        stableText = prev?.stableText.orEmpty(),
                        tentativeText = prev?.tentativeText.orEmpty(),
                        speculativeLabel = prev?.speculativeLabel,
                        transportBadge = "文本指令",
                        keyboardMode = true
                    )
                )
            }
        } else {
            startVoiceDictation()
        }
    }

    private fun startVoiceDictation() {
        partialStabilizer.reset()
        promoteToMicrophoneFgsAndRun {
            uiState.update {
                it.copy(mode = OverlayMode.LISTENING, isSecurityBarrier = false, sheet = SheetContent.VoiceInput("", "", transportBadge = "WSS", keyboardMode = false))
            }
            voiceManager.start()
        }
    }

    @Volatile private var speculativePartialJob: Job? = null

    private fun handleSpeculativePartial(partial: String, speechMs: Long) {
        speculativePartialJob?.cancel()
        speculativePartialJob = serviceScope.launch {
            val dec = partialStabilizer.onPartial(partial, speechMs)
            if (dec is StreamingIntentGate.Decision.Dispatch) {
                val appName = dec.step.text.orEmpty()
                if (appName.isNotEmpty()) {
                    val acc = OpenskyAccessibilityService.instance
                    val specLease = acc?.humanPriorityArbiter?.acquireActionLease(app.opensky.core.ActionLeaseKind.OPEN_APP, 600L)
                    val launched = acc?.openAppByName(appName) == true
                    if (!launched && specLease != null) {
                        acc.humanPriorityArbiter.clearLeaseIfMatches(specLease.leaseId)
                    }
                    orchestrator.setSpeculativePreActionHint(partialStabilizer.formatHint())
                    uiState.update { cur ->
                        val s = cur.sheet as? SheetContent.VoiceInput ?: return@update cur
                        cur.copy(sheet = s.copy(speculativeLabel = appName))
                    }
                }
            }
        }
    }

    private fun handleVoiceTranscript(text: String, isFinal: Boolean = true) {
        val routed = VoiceFocusRouter.route(
            state = uiState.value.toVoiceOverlayState(),
            utterance = text,
            isFinal = isFinal,
            activeGoal = orchestrator.currentGoal(),
            snrDb = voiceManager.getLastSpeechSnrDb(),
            wakePrefix = prefs.wakeWord,
            clarifyOptions = activeClarifyOptions,
            approvalRisk = activeApprovalRisk,
            requireManualTap = activeApprovalRequireManualTap,
            musicActive = voiceManager.isExternalMediaPlaying(),
            isAgentRunning = uiState.value.toVoiceOverlayState() == app.opensky.android.voice.VoiceOverlayState.EXECUTING_COMPACT,
            foregroundPackage = OpenskyAccessibilityService.instance?.currentPackageName()
        )
        when (routed) {
            is RoutedVoiceOutcome.NewCommand -> launchCommand(routed.text, fromVoice = true)
            is RoutedVoiceOutcome.SpeculativeEarlyAction -> handleSpeculativePartial(text, 600L)
            is RoutedVoiceOutcome.BargeIn -> when (routed.decision.action) {
                BargeInController.Action.HARD_STOP -> orchestrator.cancelActiveTask()
                BargeInController.Action.STEER_IN_PLACE -> {
                    uiState.update { it.copy(statusText = "已收到补充指令，正在调整…") }
                    orchestrator.applyBargeInDecision(routed.decision)
                }
                BargeInController.Action.IGNORE -> Unit
            }
            is RoutedVoiceOutcome.ClarifyReply -> activeClarifySubmit?.invoke(routed.text)
            is RoutedVoiceOutcome.ApprovalCancel -> activeApprovalDecide?.invoke(false)
            is RoutedVoiceOutcome.ApprovalConfirmLowRisk -> activeApprovalDecide?.invoke(true)
            is RoutedVoiceOutcome.ApprovalBlockedHighRisk -> uiState.update { it.copy(statusText = "高危操作禁止语音放行，请手动点击") }
            is RoutedVoiceOutcome.ResumeTask -> handleIslandTap()
            is RoutedVoiceOutcome.CancelTask -> orchestrator.cancelActiveTask()
            is RoutedVoiceOutcome.SilentDrop -> {
                if (isFinal && voiceManager.captureHub.currentMode == app.opensky.android.voice.CaptureMode.ACTIVE_DICTATION) {
                    voiceManager.stop(cancel = true)
                }
                app.opensky.android.agent.SoraLog.info("VOICE_SILENT_DROP", "reason=${routed.reason}")
            }
            is RoutedVoiceOutcome.Ignored -> Unit
        }
    }

    private fun launchCommand(cmd: String, fromVoice: Boolean) {
        yieldEventSeq.incrementAndGet()
        hasPendingCompletionNotif = false
        activeClarifySubmit?.invoke(null)
        activeClarifySubmit = null
        activeApprovalDecide?.invoke(false)
        activeApprovalDecide = null
        val prevJob = activeCommandJob
        prevJob?.cancel()
        uiState.update { it.copy(mode = OverlayMode.THINKING, isSecurityBarrier = false, sheet = SheetContent.None) }
        lateinit var launchedJob: Job
        launchedJob = agentScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            runCatching { prevJob?.join() }
            val token = orchestrator.currentSessionToken() + 1L
            val enableBargeIn = fromVoice || prefs.alwaysReadyVoice
            val canHotHandoff = enableBargeIn && voiceManager.isCaptureActive()
            if (!canHotHandoff) {
                runCatching { voiceManager.stopAndAwaitRelease(cancel = true) }
            }
            val bargeInJob = if (enableBargeIn) {
                serviceScope.launch {
                    promoteToMicrophoneFgsAndRun {
                        voiceManager.transitionToTaskBargeIn(
                            token = token,
                            onInterruptTranscript = { text -> handleVoiceTranscript(text, isFinal = true) },
                            onPartialInterrupt = { text -> handleVoiceTranscript(text, isFinal = false) }
                        )
                    }
                }
            } else null
            try {
                orchestrator.handleInput(cmd, fromVoice = fromVoice)
            } finally {
                bargeInJob?.cancel()
                if (enableBargeIn) {
                    voiceManager.stopActiveTaskBargeInMonitor(token)
                }
                if (activeCommandJob === launchedJob) {
                    activeCommandJob = null
                    if (prefs.alwaysReadyVoice) {
                        serviceScope.launch {
                            promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
                        }
                    }
                }
            }
        }
        activeCommandJob = launchedJob
        launchedJob.start()
    }

    @Volatile private var lastIslandStep: Int = 0
    @Volatile private var lastIslandTotal: Int = 0

    override fun updateStatus(message: String, isWorking: Boolean) {
        val clean = app.opensky.core.IslandStatusSanitizer.sanitize(message, isWorking = isWorking)
        uiState.update { cur ->
            val nextMode = when {
                cur.mode == OverlayMode.HUMAN_YIELDED || cur.mode == OverlayMode.STALL_PAUSED -> cur.mode
                isWorking -> OverlayMode.ACTING
                else -> OverlayMode.IDLE
            }
            cur.copy(statusText = clean, mode = nextMode)
        }
        if (isWorking && prefs.hyperIslandEnabled && clean.isNotBlank() && !uiState.value.isSecurityBarrier) {
            hyperIsland.showProgress(lastIslandStep, lastIslandTotal, clean)
        }
    }

    @Volatile private var hasPendingCompletionNotif: Boolean = false

    override fun showResponseCard(card: ResponseCardState) {
        lastIslandStep = 0
        lastIslandTotal = 0
        val autoDismissMs = CompletionResultPresentationPolicy.resolveAutoDismissMs(card.body, expanded = false)
        uiState.update { cur ->
            val showToast = !cur.ownAppForeground
            cur.copy(
                mode = OverlayMode.IDLE,
                statusText = card.title,
                sheet = if (showToast) {
                    SheetContent.CompletionToast(card = card, autoDismissMs = autoDismissMs, expanded = false)
                } else {
                    SheetContent.None
                }
            )
        }
        if (prefs.hyperIslandEnabled && !uiState.value.ownAppForeground) {
            hasPendingCompletionNotif = true
            val summary = card.body.ifBlank { card.title }.take(64)
            // CompletionToast is already shown on-screen; suppress floating heads-up to prevent double banners
            hyperIsland.showCompleted(summary, suppressFloat = true)
        }
    }

    private fun toggleCompletionToastExpanded() {
        uiState.update { cur ->
            val toast = cur.sheet as? SheetContent.CompletionToast ?: return@update cur
            val nextExpanded = !toast.expanded
            val nextAutoDismissMs = CompletionResultPresentationPolicy.resolveAutoDismissMs(
                toast.card.body,
                expanded = nextExpanded
            )
            cur.copy(
                sheet = toast.copy(
                    expanded = nextExpanded,
                    autoDismissMs = nextAutoDismissMs
                )
            )
        }
    }

    fun setOwnAppForeground(inForeground: Boolean) {
        if (inForeground) {
            hasPendingCompletionNotif = false
        }
        uiState.update { cur ->
            val nextSheet = if (inForeground && cur.sheet is SheetContent.CompletionToast) {
                SheetContent.None
            } else {
                cur.sheet
            }
            cur.copy(ownAppForeground = inForeground, sheet = nextSheet)
        }
    }

    override fun clearResponseCard() {
        lastIslandStep = 0
        lastIslandTotal = 0
        hasPendingCompletionNotif = false
        hyperIsland.cancel()
        uiState.update { it.copy(mode = OverlayMode.IDLE, sheet = SheetContent.None) }
    }

    override fun showNumberBadges(controls: List<NormalizedControl>) {
        uiState.update { it.copy(somControls = controls) }
        ambientLayer.setNumberBadges(controls)
    }

    override fun hideNumberBadges() {
        uiState.update { it.copy(somControls = emptyList()) }
        ambientLayer.clearAnnotations()
    }

    override fun showVisualLabel(text: String, nx: Int, ny: Int) = ambientLayer.showVisualLabel(text, nx, ny)
    override fun showPointerRing(nx: Int, ny: Int) = ambientLayer.showPointerRing(nx, ny)
    override fun showActionFeedback(nx: Int, ny: Int, label: String?, batchIndex: Int?) =
        ambientLayer.showActionFeedback(nx, ny, label, batchIndex)
    override fun showSwipeFeedback(x1: Int, y1: Int, x2: Int, y2: Int) =
        ambientLayer.showSwipeFeedback(x1, y1, x2, y2)

    override fun setExecutionCompactMode(active: Boolean, statusText: String) {
        uiState.update { cur ->
            val preserveYield = !active && (cur.mode == OverlayMode.HUMAN_YIELDED || cur.mode == OverlayMode.STALL_PAUSED)
            val nextMode = when {
                active -> OverlayMode.ACTING
                preserveYield -> cur.mode
                else -> OverlayMode.IDLE
            }
            val cleanStatus = if (statusText.isNotBlank()) {
                app.opensky.core.IslandStatusSanitizer.sanitize(statusText, isWorking = active)
            } else {
                cur.statusText
            }
            cur.copy(
                mode = nextMode,
                statusText = cleanStatus,
                glowMood = when {
                    active -> GlowMood.WORKING
                    preserveYield -> cur.glowMood
                    else -> GlowMood.SUCCESS
                },
                sheet = if (active) SheetContent.None else cur.sheet
            )
        }
        if (active) {
            hasPendingCompletionNotif = false
        } else if (!hasPendingCompletionNotif) {
            hyperIsland.clear()
        }
    }

    override fun onStepProgress(currentStep: Int, totalSteps: Int, stepText: String, tier: PerceptionTier?) {
        if (uiState.value.isSecurityBarrier) return
        lastIslandStep = currentStep
        lastIslandTotal = totalSteps
        val clean = app.opensky.core.IslandStatusSanitizer.sanitize(stepText, isWorking = true)
        uiState.update { cur ->
            if (cur.isSecurityBarrier) cur
            else cur.copy(mode = OverlayMode.ACTING, statusText = clean, stepIndex = currentStep, totalSteps = totalSteps, tier = tier, glowMood = GlowMood.WORKING)
        }
        if (prefs.hyperIslandEnabled && !uiState.value.isSecurityBarrier) {
            hyperIsland.showProgress(currentStep, totalSteps, clean)
        }
    }

    override suspend fun <T> withBarHiddenIfOverlapping(nx: Int, ny: Int, block: suspend () -> T): T {
        val (sw, sh) = OpenskyAccessibilityService.instance?.screenSize()
            ?: (resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels)
        return windowHost.withTouchPassThroughIfOverlapping(app.opensky.core.ActionValidator.toPixel(nx, sw), app.opensky.core.ActionValidator.toPixel(ny, sh), block)
    }

    override suspend fun <T> withOverlayHiddenForCapture(block: suspend () -> T): T =
        windowHost.withAlphaFadeForCapture(block = block)

    override suspend fun requestApproval(title: String, detail: String, risk: RiskEffect, requireManualTap: Boolean): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val decide: (Boolean) -> Unit = { ok ->
            if (deferred.complete(ok)) {
                activeApprovalDecide = null; activeApprovalRisk = RiskEffect.NONE; activeApprovalRequireManualTap = false
                uiState.update { it.copy(mode = OverlayMode.ACTING, sheet = SheetContent.None) }
            }
        }
        activeApprovalDecide = decide; activeApprovalRisk = risk; activeApprovalRequireManualTap = requireManualTap
        uiState.update { it.copy(mode = OverlayMode.APPROVAL, sheet = SheetContent.Approval(title, detail, risk, requireManualTap)) }
        return try {
            withTimeoutOrNull(45_000L) { deferred.await() } ?: run {
                if (deferred.complete(false)) {
                    activeApprovalDecide = null; activeApprovalRisk = RiskEffect.NONE; activeApprovalRequireManualTap = false
                    uiState.update { it.copy(mode = OverlayMode.IDLE, sheet = SheetContent.None) }
                }
                false
            }
        } finally {
            if (!deferred.isCompleted) {
                deferred.cancel()
                activeApprovalDecide = null; activeApprovalRisk = RiskEffect.NONE; activeApprovalRequireManualTap = false
                uiState.update { cur ->
                    if (cur.sheet is SheetContent.Approval) cur.copy(mode = OverlayMode.IDLE, sheet = SheetContent.None) else cur
                }
            }
        }
    }

    override suspend fun askUserClarification(question: String, options: List<String>, timeoutMs: Long): String? {
        val deferred = CompletableDeferred<String?>()
        val submit: (String?) -> Unit = { ans ->
            if (deferred.complete(ans)) {
                activeClarifySubmit = null; activeClarifyOptions = emptyList()
                uiState.update { it.copy(mode = OverlayMode.ACTING, sheet = SheetContent.None) }
            }
        }
        activeClarifySubmit = submit; activeClarifyOptions = options
        uiState.update { it.copy(mode = OverlayMode.CLARIFY, sheet = SheetContent.Clarify(question, options, timeoutMs)) }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: run {
                if (deferred.complete(null)) {
                    activeClarifySubmit = null; activeClarifyOptions = emptyList()
                    uiState.update { it.copy(mode = OverlayMode.IDLE, sheet = SheetContent.None) }
                }
                null
            }
        } finally {
            if (!deferred.isCompleted) {
                deferred.cancel()
                activeClarifySubmit = null; activeClarifyOptions = emptyList()
                uiState.update { cur ->
                    if (cur.sheet is SheetContent.Clarify) cur.copy(mode = OverlayMode.IDLE, sheet = SheetContent.None) else cur
                }
            }
        }
    }
}
