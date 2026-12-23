package app.opensky.android

import android.Manifest
import android.app.Service
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.view.WindowManager
import app.opensky.android.agent.AgentTelemetryBus
import app.opensky.android.overlay.AmbientCanvasLayer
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
    private val uiState = MutableStateFlow(OverlayUiSnapshot())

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
    @Volatile private var activeClarifySubmit: ((String?) -> Unit)? = null
    @Volatile private var activeClarifyOptions: List<String> = emptyList()
    @Volatile private var activeApprovalDecide: ((Boolean) -> Unit)? = null
    @Volatile private var activeApprovalRisk: RiskEffect = RiskEffect.NONE
    @Volatile private var activeApprovalRequireManualTap: Boolean = false

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val yieldListener = object : HumanYieldListener {
        override fun onYielded(snapshot: PreYieldSnapshot, removeAllOverlays: Boolean) {
            voiceOutput.stop()
            val isBarrier = removeAllOverlays || snapshot.reason == TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
            uiState.update {
                it.copy(
                    mode = OverlayMode.HUMAN_YIELDED,
                    statusText = if (isBarrier) "隐私/安全保护中" else "已交由人工操作",
                    yieldReason = snapshot.reason,
                    isSecurityBarrier = isBarrier,
                    sheet = SheetContent.None
                )
            }
            val teardown = {
                if (isBarrier) {
                    windowHost.teardownAllForSecurityBarrier()
                    ambientLayer.hide()
                    hyperIsland.clear()
                } else {
                    windowHost.collapseForHumanYield()
                    ambientLayer.hide()
                }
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
            touchYieldEnabledProvider = { prefs.humanFirstEnabled }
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
            onFollowUpVoice = { startVoiceDictation() }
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
        serviceScope.launch {
            voiceManager.routingProfileFlow.collectLatest { profile ->
                voiceOutput.routingProfile = profile
            }
        }

        orchestrator.yieldListener = yieldListener
        orchestrator.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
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
            ACTION_TRIGGER_VOICE -> startVoiceDictation()
            ACTION_OPEN_KEYBOARD -> openKeyboardCommandSheet()
            ACTION_RUN_COMMAND -> intent.getStringExtra(EXTRA_COMMAND)?.takeIf { it.isNotBlank() }?.let {
                launchCommand(it, fromVoice = false)
            }
            ACTION_REFRESH_VOICE -> if (prefs.alwaysReadyVoice) promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
                else voiceManager.stopAlwaysReadyStandby()
            ACTION_REFRESH_CONFIG -> {
                orchestrator.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
                OpenskyAccessibilityService.instance?.let { svc ->
                    svc.humanFirstEnabled = prefs.humanFirstEnabled
                    svc.humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
                    svc.privacyDenylistPackages = prefs.privacyDenylistPackages
                }
                uiState.update { it.copy(statusText = "Sora 待命中") }
            }
            else -> if (prefs.alwaysReadyVoice) promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        orchestrator.yieldListener = null
        orchestrator.cancelActiveTask()
        voiceManager.destroy()
        voiceOutput.shutdown()
        activeClarifySubmit = null
        activeApprovalDecide = null
        anchorLayer.removeAll()
        sheetLayer.render(SheetContent.None)
        hyperIsland.clear()
        ambientLayer.hide()
        windowHost.destroyAll()
        agentScope.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun promoteToMicrophoneFgsAndRun(block: () -> Unit) {
        if (!hasMicPermission()) return
        OverlayForegroundHelper.promoteToMicrophone(this)
        block()
        AgentTelemetryBus.recordAudioProfile(voiceManager.captureHub.routingProfile.value.name, voiceManager.captureHub.vadEngineName)
    }

    private fun renderSnapshot(snap: OverlayUiSnapshot) {
        if (snap.isSecurityBarrier) return
        val topInset = CutoutDetector.safeTopBelowCutoutPx(this, anchorLayer.islandView, gapDp = 4f)
        anchorLayer.attachOrUpdate(snap, topInset, prefs.islandOffsetX, prefs.islandOffsetY, prefs.thumbHandleSide, prefs.thumbHandleYRatio)
        sheetLayer.render(snap.sheet)
        if (prefs.ambientGlowEnabled && (snap.mode == OverlayMode.THINKING || snap.mode == OverlayMode.ACTING)) {
            ambientLayer.show(snap.glowMood, glowEnabled = true)
        } else if (snap.somControls.isEmpty()) {
            ambientLayer.hide()
        }
    }

    private fun handleIslandTap() {
        when (uiState.value.mode) {
            OverlayMode.HUMAN_YIELDED -> resumeFromHumanYield()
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
            OverlayMode.HUMAN_YIELDED -> resumeFromHumanYield()
            OverlayMode.THINKING, OverlayMode.ACTING -> orchestrator.humanPriorityArbiter.pauseByUser()
            OverlayMode.LISTENING -> voiceManager.stop(cancel = false)
            else -> startVoiceDictation()
        }
    }

    private fun handleThumbSecondaryTap() {
        when (uiState.value.mode) {
            OverlayMode.THINKING, OverlayMode.ACTING, OverlayMode.CLARIFY, OverlayMode.APPROVAL -> orchestrator.cancelActiveTask()
            OverlayMode.HUMAN_YIELDED -> {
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
        activeCommandJob = agentScope.launch {
            runCatching { prevJob?.join() }
            runCatching { voiceManager.stopAndAwaitRelease(cancel = true) }
            val acc = OpenskyAccessibilityService.instance
            val hint = orchestrator.humanPriorityArbiter.resumeFromYield(
                acc?.currentPackageName().orEmpty(),
                afterTreeHash = acc?.fastUiFingerprint()?.toString().orEmpty()
            )
            try {
                orchestrator.resumePausedTask(pausedGoal, hint)
            } finally {
                voiceManager.stopActiveTaskBargeInMonitor()
                if (prefs.alwaysReadyVoice) voiceManager.startAlwaysReadyStandby()
            }
        }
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

    private fun handleSpeculativePartial(partial: String, speechMs: Long) {
        serviceScope.launch {
            val dec = partialStabilizer.onPartial(partial, speechMs)
            if (dec is StreamingIntentGate.Decision.Dispatch) {
                val appName = dec.step.text.orEmpty()
                if (appName.isNotEmpty()) {
                    val acc = OpenskyAccessibilityService.instance
                    acc?.humanPriorityArbiter?.acquireActionLease(app.opensky.core.ActionLeaseKind.OPEN_APP, 600L)
                    acc?.openAppByName(appName)
                    orchestrator.setSpeculativePreActionHint(partialStabilizer.formatHint())
                    uiState.update { cur ->
                        val s = cur.sheet as? SheetContent.VoiceInput ?: return@update cur
                        cur.copy(sheet = s.copy(speculativeLabel = appName))
                    }
                }
            }
        }
    }

    private fun handleVoiceTranscript(text: String) {
        val routed = VoiceFocusRouter.route(
            state = uiState.value.toVoiceOverlayState(),
            utterance = text,
            isFinal = true,
            clarifyOptions = activeClarifyOptions,
            approvalRisk = activeApprovalRisk,
            requireManualTap = activeApprovalRequireManualTap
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
            is RoutedVoiceOutcome.Ignored -> Unit
        }
    }

    private fun launchCommand(cmd: String, fromVoice: Boolean) {
        val prevJob = activeCommandJob
        prevJob?.cancel()
        uiState.update { it.copy(isSecurityBarrier = false, sheet = SheetContent.None) }
        activeCommandJob = agentScope.launch {
            runCatching { prevJob?.join() }
            runCatching { voiceManager.stopAndAwaitRelease(cancel = true) }
            val token = orchestrator.currentSessionToken() + 1L
            val enableBargeIn = fromVoice || prefs.alwaysReadyVoice
            if (enableBargeIn) {
                serviceScope.launch {
                    promoteToMicrophoneFgsAndRun {
                        voiceManager.startActiveTaskBargeInMonitor(token) { handleVoiceTranscript(it) }
                    }
                }
            }
            try {
                orchestrator.handleInput(cmd, fromVoice = fromVoice)
            } finally {
                if (enableBargeIn) {
                    voiceManager.stopActiveTaskBargeInMonitor(token)
                }
                if (prefs.alwaysReadyVoice) {
                    serviceScope.launch {
                        promoteToMicrophoneFgsAndRun { voiceManager.startAlwaysReadyStandby() }
                    }
                }
            }
        }
    }

    override fun updateStatus(message: String, isWorking: Boolean) {
        uiState.update { cur ->
            val nextMode = when {
                cur.mode == OverlayMode.HUMAN_YIELDED -> OverlayMode.HUMAN_YIELDED
                isWorking -> OverlayMode.ACTING
                else -> OverlayMode.IDLE
            }
            cur.copy(statusText = message, mode = nextMode)
        }
    }

    override fun showResponseCard(card: ResponseCardState) {
        uiState.update { it.copy(mode = OverlayMode.IDLE, statusText = card.title, sheet = SheetContent.CompletionToast(card, 5_000L)) }
    }

    override fun clearResponseCard() {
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

    override fun setExecutionCompactMode(active: Boolean, statusText: String) {
        uiState.update { cur ->
            val preserveYield = !active && cur.mode == OverlayMode.HUMAN_YIELDED
            val nextMode = when {
                active -> OverlayMode.ACTING
                preserveYield -> OverlayMode.HUMAN_YIELDED
                else -> OverlayMode.IDLE
            }
            cur.copy(
                mode = nextMode,
                statusText = statusText.ifBlank { cur.statusText },
                glowMood = when {
                    active -> GlowMood.WORKING
                    preserveYield -> cur.glowMood
                    else -> GlowMood.SUCCESS
                },
                sheet = if (active) SheetContent.None else cur.sheet
            )
        }
        if (!active) hyperIsland.clear()
    }

    override fun onStepProgress(currentStep: Int, totalSteps: Int, stepText: String, tier: PerceptionTier?) {
        uiState.update { it.copy(mode = OverlayMode.ACTING, statusText = stepText, stepIndex = currentStep, totalSteps = totalSteps, tier = tier, glowMood = GlowMood.WORKING) }
        if (prefs.hyperIslandEnabled) hyperIsland.showProgress(currentStep, totalSteps, stepText)
    }

    override suspend fun <T> withBarHiddenIfOverlapping(nx: Int, ny: Int, block: suspend () -> T): T {
        val dm = resources.displayMetrics
        return windowHost.withTouchPassThroughIfOverlapping((nx / 1000f * dm.widthPixels).toInt(), (ny / 1000f * dm.heightPixels).toInt(), block)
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
                activeClarifySubmit = null; activeClarifyOptions = emptyList()
                uiState.update { it.copy(mode = OverlayMode.IDLE, sheet = SheetContent.None) }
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
