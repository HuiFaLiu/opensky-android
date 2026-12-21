package app.opensky.android

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.text.TextUtils
import android.media.AudioManager
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import app.opensky.android.ui.OpenskyTokens
import app.opensky.core.ActionValidator
import app.opensky.core.NormalizedControl
import app.opensky.core.IslandDisplayMode
import app.opensky.core.PerceptionTier
import app.opensky.core.RiskEffect
import app.opensky.core.VoiceReplyMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.sin

class OverlayService : Service(), OverlayCallbacks {

    companion object {
        private const val CHANNEL_ID = "opensky_overlay"
        private const val NOTIF_ID = 1001
        const val ACTION_REFRESH_ISLAND = "app.opensky.android.ACTION_REFRESH_ISLAND"
        const val ACTION_REFRESH_VOICE = "app.opensky.android.ACTION_REFRESH_VOICE"
        private val _runningState = MutableStateFlow(false)
        val runningState: StateFlow<Boolean> = _runningState.asStateFlow()
        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: PrefsStore
    private lateinit var orchestrator: AgentOrchestrator
    private lateinit var voiceManager: VoiceInputManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeTaskJob: Job? = null
    private val partialStabilizer = app.opensky.core.StreamingPartialStabilizer()
    @Volatile
    private var isExecutingCompact = false
    @Volatile
    private var captureHideDepth = 0
    private var hiddenBarForCapture = false
    private var hiddenOrbForCapture = false
    private var hiddenGlowForCapture = false
    private var hiddenResForCapture = false
    private var hiddenTimelineForCapture = false
    private var approvalAnimator: ValueAnimator? = null
    private var clarifyAnimator: ValueAnimator? = null
    private var pendingShowImeRunnable: Runnable? = null
    private var liveTier: PerceptionTier? = null
    private var numbersVisible = false
    private lateinit var sheetMuteBtn: TextView
    private var numbersExpiryJob: Job? = null

    private var barContainer: LinearLayout? = null
    private lateinit var barParams: WindowManager.LayoutParams
    private var orbView: LinearLayout? = null
    private var cachedOverlayContext: Context? = null
    private var islandDotView: TextView? = null
    private var islandCutoutSpacer: View? = null
    private var islandTextView: TextView? = null
    private var islandStopBadge: TextView? = null
    private var islandUsingTopBar = true
    private var islandState: IslandVisualState = IslandVisualState.IDLE
    private var islandMorphAnimator: ValueAnimator? = null
    private var islandToastJob: Job? = null
    private var glowFlashJob: Job? = null
    private var labelExpiryJob: Job? = null
    private lateinit var orbParams: WindowManager.LayoutParams
    private var isCollapsed = false

    private lateinit var hyperIsland: HyperIslandNotifier
    private var ambientGlow: AmbientGlowOverlay? = null
    private var floatingResultView: LinearLayout? = null
    private var floatingResultJob: Job? = null
    private var stepTimelineView: LinearLayout? = null
    private var stepTimelineBadge: TextView? = null
    private var stepTimelineListCol: LinearLayout? = null
    private val liveStepHistory = mutableListOf<StepPillItem>()
    private var liveCurrentStep = 0
    private var liveTotalSteps = 0
    private var lastProgressCard: ResponseCardState? = null
    private lateinit var inputField: EditText
    private lateinit var waveView: VoiceWaveView
    private lateinit var micPill: TextView
    private var liveChipView: TextView? = null
    private var standbyChipView: TextView? = null
    private var numChipView: TextView? = null
    private lateinit var quickMenuScroll: HorizontalScrollView
    private lateinit var voiceOutput: VoiceOutputManager
    private lateinit var stopCircle: TextView
    private var barFocusable = false
    private var lastCompletedCard: ResponseCardState? = null
    private lateinit var responseSheet: LinearLayout
    private lateinit var sheetTitle: TextView
    private lateinit var sheetBadge: TextView
    private lateinit var sheetBody: TextView
    private lateinit var sheetTracesRow: LinearLayout
    private lateinit var historyScroll: HorizontalScrollView
    private lateinit var historyRow: LinearLayout

    private var canvasView: OverlayCanvasView? = null
    private var approvalView: View? = null
    private var clarifyView: View? = null

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        _runningState.value = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = PrefsStore(this)
        val sharedAiClient = VisionAiClient(prefs)
        voiceOutput = VoiceOutputManager(this)
        orchestrator = AgentOrchestrator(prefs, sharedAiClient, this, voiceOutput)
        voiceManager = VoiceInputManager(
            context = this,
            router = orchestrator.router,
            prefs = prefs,
            aiClient = sharedAiClient,
            onPartial = { text ->
                inputField.setText(text)
                inputField.setSelection(text.length)
                if (text.isNotEmpty() && voiceManager.isListening()) {
                    updateStatus(text, isWorking = true)
                }
            },
            onFinalCommand = { text ->
                setListeningVisual(false)
                inputField.setText(text)
                if (activeTaskJob?.isActive == true) {
                    val bi = orchestrator.steerRunningTask(text)
                    when (bi.action) {
                        app.opensky.core.BargeInController.Action.STEER_IN_PLACE -> {
                            updateStatus("🎙 语音转向：${bi.cleanedDirective.take(28)}", isWorking = true)
                        }
                        app.opensky.core.BargeInController.Action.HARD_STOP -> {
                            activeTaskJob?.cancel()
                            updateStatus("已按语音指令停止", isWorking = false)
                        }
                        app.opensky.core.BargeInController.Action.IGNORE -> Unit
                    }
                } else {
                    val hint = partialStabilizer.formatHint()
                    if (hint.isNotBlank()) orchestrator.setSpeculativePreActionHint(hint)
                    partialStabilizer.reset()
                    runAgentCommand(text, fromVoice = true)
                }
            },
            onStatus = { msg ->
                val listening = voiceManager.isListening()
                setListeningVisual(listening)
                if (msg.startsWith("错误：") || msg.contains("失败") || msg.contains("权限")) {
                    showResponseCard(
                        ResponseCardState(
                            title = "语音提示",
                            body = msg.removePrefix("错误："),
                            routeBadge = "语音",
                            isError = true,
                            isProgress = isExecutingCompact
                        )
                    )
                } else {
                    updateStatus(msg, isWorking = listening || msg.contains("识别"))
                }
            },
            onAmplitude = { amp -> waveView.setLiveAmplitude(amp) },
            isTtsSpeaking = { voiceOutput.isSpeakingOrCoolingDown() },
            onSpeculativePartial = { partial, elapsedMs ->
                if (activeTaskJob?.isActive != true) {
                    val dec = partialStabilizer.onPartial(partial, elapsedMs)
                    if (dec is app.opensky.core.StreamingIntentGate.Decision.Dispatch) {
                        updateStatus("⚡ ${dec.displayLabel}", isWorking = true)
                        agentScope.launch {
                            orchestrator.executeSpeculativeStep(dec.step)
                        }
                    }
                }
            }
        )

        hyperIsland = HyperIslandNotifier(this)
        ambientGlow = AmbientGlowOverlay(this, wm)
        startForegroundWithTypes()
        cachedOverlayContext = CutoutDetector.createOverlayContext(this)
        attachOverlayCanvas()
        attachCommandBar()
        // v2.3.0 Native Dynamic Island UX: start cleanly docked in the top camera island pill!
        collapseToOrb()
        if (prefs.alwaysReadyVoice) {
            voiceManager.startAlwaysReadyStandby()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH_ISLAND -> refreshIslandGeometry(animate = intent.getBooleanExtra("animate", true))
            ACTION_REFRESH_VOICE -> {
                if (prefs.alwaysReadyVoice) voiceManager.startAlwaysReadyStandby()
                else voiceManager.stopAlwaysReadyStandby()
                if (::inputField.isInitialized) {
                    inputField.hint = "说「${prefs.wakeWord}…」或输入指令"
                }
                updateQuickMenuVisuals()
            }
            HyperIslandNotifier.ACTION_STOP_TASK -> {
                voiceManager.stop(cancel = true)
                setListeningVisual(false)
                glowFlashJob?.cancel()
                activeTaskJob?.cancel()
                orchestrator.stopAll()
                hyperIsland.cancel()
                ambientGlow?.hide()
                setExecutionCompactMode(false)
            }
        }
        intent?.getStringExtra("quick_command")?.takeIf { it.isNotBlank() }?.let { cmd ->
            runAgentCommand(cmd)
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cachedOverlayContext = null
        val spec = buildIslandSpec(islandState)
        barContainer?.let { bar ->
            barParams.width = (resources.displayMetrics.widthPixels * 0.90f).toInt()
            barParams.y = spec.drawerAnchorY.coerceAtLeast(dp(44f))
            runCatching { wm.updateViewLayout(bar, barParams) }
        }
        refreshIslandGeometry(animate = true)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        _runningState.value = false
        voiceManager.destroy()
        runCatching { hyperIsland.cancel() }
        runCatching { ambientGlow?.destroy() }
        dismissFloatingResultCard()
        dismissStepTimelineDrawer()
        runCatching { orchestrator.stopAll() }
        runCatching { orchestrator.destroy() }
        runCatching { voiceOutput.stop() }
        runCatching { waveView.stopWave() }
        islandMorphAnimator?.cancel()
        approvalAnimator?.cancel()
        approvalAnimator = null
        clarifyAnimator?.cancel()
        clarifyAnimator = null
        pendingShowImeRunnable?.let { r -> barContainer?.removeCallbacks(r) }
        pendingShowImeRunnable = null
        islandToastJob?.cancel()
        glowFlashJob?.cancel()
        labelExpiryJob?.cancel()
        numbersExpiryJob?.cancel()
        activeTaskJob?.cancel()
        agentScope.cancel()
        scope.cancel()
        barContainer?.let { runCatching { wm.removeView(it) } }
        orbView?.let { runCatching { wm.removeView(it) } }
        canvasView?.let { runCatching { wm.removeView(it) } }
        approvalView?.let { runCatching { wm.removeView(it) } }
        clarifyView?.let { runCatching { wm.removeView(it) } }
        super.onDestroy()
    }

    private fun startForegroundWithTypes() {
        val notif = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (voiceManager.hasMicPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching { startForeground(NOTIF_ID, notif, fgsType) }
                .onFailure {
                    runCatching { startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
                }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Opensky 浮光随行服务", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Opensky 浮光待命中")
            .setContentText("浮光胶囊已就绪，可语音唤醒或轻点操控")
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setOngoing(true)
            .build()
    }

    private fun attachOverlayCanvas() {
        val view = OverlayCanvasView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(view, params)
        canvasView = view
    }

    private fun glassSurface(radiusDp: Float = 22f, strokeColor: Int = OpenskyTokens.INT_LINE): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(OpenskyTokens.INT_SURFACE_TOP, OpenskyTokens.INT_SURFACE_BOTTOM)
        ).apply {
            cornerRadius = dpf(radiusDp)
            setStroke(dp(1f).coerceAtLeast(1), strokeColor)
        }

    private fun pillBg(color: Int, radiusDp: Float = 999f, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dpf(radiusDp)
            if (strokeColor != 0) setStroke(dp(1f), strokeColor)
        }

    private fun setBarFocusable(focusable: Boolean) {
        val bar = barContainer ?: return
        if (barFocusable == focusable) return
        barFocusable = focusable
        barParams.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        runCatching { wm.updateViewLayout(bar, barParams) }
        if (!focusable) {
            inputField.clearFocus()
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(inputField.windowToken, 0)
            }
        }
    }

    private fun updateActionButtonVisual() {
        val hasText = !inputField.text.isNullOrBlank()
        val listening = voiceManager.isListening()
        when {
            listening -> {
                micPill.text = "●"
                micPill.background = pillBg(OpenskyTokens.INT_ICE, 999f)
                micPill.setTextColor(OpenskyTokens.INT_ON_LIGHT)
            }
            hasText -> {
                micPill.text = "↑"
                micPill.background = pillBg(Color.WHITE, 999f)
                micPill.setTextColor(OpenskyTokens.INT_ON_LIGHT)
            }
            else -> {
                micPill.text = "🎙"
                micPill.background = pillBg(OpenskyTokens.INT_ACCENT, 999f)
                micPill.setTextColor(Color.WHITE)
            }
        }
    }

    private fun updateQuickMenuVisuals() {
        val liveActive = orchestrator.isLiveActive()
        liveChipView?.apply {
            text = if (liveActive) "⚡ Live 运行中" else "⚡ Live 实时"
            setTextColor(if (liveActive) OpenskyTokens.INT_ON_LIGHT else OpenskyTokens.INT_OK)
            background = pillBg(if (liveActive) OpenskyTokens.INT_OK else 0xD8151D2E.toInt(), 999f, OpenskyTokens.INT_LINE)
        }
        val standbyOn = prefs.alwaysReadyVoice
        standbyChipView?.apply {
            text = if (standbyOn) "🎙 待命唤醒：开" else "🎙 待命唤醒：关"
            setTextColor(if (standbyOn) OpenskyTokens.INT_ON_LIGHT else OpenskyTokens.INT_ICE)
            background = pillBg(if (standbyOn) OpenskyTokens.INT_ICE else 0xD8151D2E.toInt(), 999f, OpenskyTokens.INT_LINE)
        }
        numChipView?.text = if (numbersVisible) "# 隐藏编号" else "# 屏幕编号"
    }

    private fun attachCommandBar() {
        val outer = object : LinearLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                // CRITICAL FIX: Never swallow hardware volume keys even when typing in the overlay!
                if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        val dir = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                            AudioManager.ADJUST_RAISE
                        } else {
                            AudioManager.ADJUST_LOWER
                        }
                        am?.adjustSuggestedStreamVolume(dir, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
                    }
                    return true
                }
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && barFocusable) {
                    setBarFocusable(false)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_OUTSIDE) {
                    if (barFocusable) setBarFocusable(false)
                    if (!isCollapsed && !isExecutingCompact && !voiceManager.isListening() && responseSheet.visibility != View.VISIBLE) {
                        collapseToOrb()
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            elevation = dpf(14f)
        }

        // Ultra-clean 3-element frosted-glass "浮光胶囊": [✦ Brand Orb] + [Minimal Input/Wave] + [Dynamic Mic/Send]
        val pillBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            background = glassSurface(26f, 0x38FFFFFF)
            minimumHeight = dp(50f)
        }

        // Element 1: Redesigned Brand Orb (drag to move, tap to open quick menu)
        val brandDot = TextView(this).apply {
            text = "✦"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(OpenskyTokens.INT_SKY, OpenskyTokens.INT_INDIGO)
            ).apply {
                cornerRadius = dpf(999f)
                setStroke(dp(1f).coerceAtLeast(1), 0x66FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply {
                marginEnd = dp(8f)
            }
        }

        // Element 2: Recessed input / waveform well
        val inputWrap = FrameLayout(this).apply {
            background = pillBg(OpenskyTokens.INT_WELL, 18f, 0x1EFFFFFF)
            minimumHeight = dp(38f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }
        inputField = EditText(this).apply {
            hint = "说「${prefs.wakeWord}…」或输入指令"
            setHintTextColor(OpenskyTokens.INT_TEXT_HINT)
            setTextColor(OpenskyTokens.INT_TEXT_PRIMARY)
            textSize = 14f
            background = null
            setPadding(dp(12f), dp(8f), dp(10f), dp(8f))
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            isSingleLine = false
            setHorizontallyScrolling(false)
            minLines = 1
            maxLines = 3
            isVerticalScrollBarEnabled = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnTouchListener { v, ev ->
                if (ev.action == MotionEvent.ACTION_DOWN) {
                    setBarFocusable(true)
                    v.requestFocus()
                }
                false
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) setBarFocusable(false)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    updateActionButtonVisual()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitInput()
                    true
                } else false
            }
        }
        waveView = VoiceWaveView(this).apply {
            visibility = View.GONE
        }
        inputWrap.addView(inputField, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        inputWrap.addView(waveView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(38f)))

        // Element 3: Single Dynamic Action Pill (Mic when empty -> Send ↑ when typing)
        micPill = iconCircle("🎙", OpenskyTokens.INT_ACCENT, Color.WHITE) {
            if (!inputField.text.isNullOrBlank() && !voiceManager.isListening()) {
                submitInput()
                return@iconCircle
            }
            setBarFocusable(false)
            if (voiceManager.isListening()) {
                voiceManager.stop(cancel = false)
                setListeningVisual(false)
            } else if (!voiceManager.hasMicPermission()) {
                showResponseCard(
                    ResponseCardState(
                        title = "需要麦克风权限",
                        body = "请回到 Opensky 浮光首页授予「语音聆听」权限后再点击麦克风。",
                        routeBadge = "权限",
                        isError = true
                    )
                )
            } else {
                scope.launch {
                    startForegroundWithTypes()
                    if (orchestrator.isLiveActive()) {
                        orchestrator.toggleLiveSession()
                    }
                    orchestrator.onUserBargeIn()
                    voiceManager.stopAndAwaitRelease(cancel = true)
                    setListeningVisual(true)
                    voiceManager.start()
                }
            }
        }

        // Hidden when idle; appears only while actively executing or listening
        stopCircle = iconCircle("■", Color.WHITE, OpenskyTokens.INT_ON_LIGHT) {
            voiceManager.stop(cancel = true)
            setListeningVisual(false)
            activeTaskJob?.cancel()
            orchestrator.stopAll()
            hyperIsland.cancel()
        }.apply {
            visibility = View.GONE
        }

        pillBar.addView(brandDot)
        pillBar.addView(inputWrap)
        pillBar.addView(micPill)
        pillBar.addView(stopCircle)

        // Compact Popup Quick Menu (revealed only when tapping ✦ Brand Orb)
        val quickMenuRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(2f), dp(4f), dp(2f))
        }
        fun menuChip(label: String, fg: Int, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(fg)
            setPadding(dp(11f), dp(6f), dp(11f), dp(6f))
            background = pillBg(0xD8151D2E.toInt(), 999f, OpenskyTokens.INT_LINE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
            setOnClickListener { onClick() }
        }
        numChipView = menuChip("# 屏幕编号", Color.WHITE) {
            quickMenuScroll.visibility = View.GONE
            runAgentCommand(if (numbersVisible) "隐藏编号" else "显示编号")
        }
        liveChipView = menuChip("⚡ Live 实时", OpenskyTokens.INT_OK) {
            quickMenuScroll.visibility = View.GONE
            scope.launch {
                setListeningVisual(false)
                voiceManager.stopAndAwaitRelease(cancel = true)
                orchestrator.toggleLiveSession()
            }
        }
        standbyChipView = menuChip("🎙 待命唤醒", OpenskyTokens.INT_ICE) {
            prefs.alwaysReadyVoice = !prefs.alwaysReadyVoice
            if (prefs.alwaysReadyVoice) {
                startForegroundWithTypes()
                voiceManager.startAlwaysReadyStandby()
                Toast.makeText(this, "已开启零 Token 待命唤醒：直接说「${prefs.wakeWord}…」", Toast.LENGTH_SHORT).show()
            } else {
                voiceManager.stopAlwaysReadyStandby()
                Toast.makeText(this, "已关闭待命唤醒", Toast.LENGTH_SHORT).show()
            }
            updateQuickMenuVisuals()
        }
        val historyMenuChip = menuChip("🕘 最近指令", OpenskyTokens.INT_TEXT_PRIMARY) {
            quickMenuScroll.visibility = View.GONE
            toggleHistoryStrip()
        }
        val collapseMenuChip = menuChip("— 收起", OpenskyTokens.INT_TEXT_SECONDARY) {
            quickMenuScroll.visibility = View.GONE
            collapseToOrb()
        }
        quickMenuRow.addView(numChipView)
        quickMenuRow.addView(liveChipView)
        quickMenuRow.addView(standbyChipView)
        quickMenuRow.addView(historyMenuChip)
        quickMenuRow.addView(collapseMenuChip)
        updateQuickMenuVisuals()

        quickMenuScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
            addView(quickMenuRow)
        }

        // Attached Response Sheet (Expands only for errors, Q&A, or when user taps completion toast)
        responseSheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            background = glassSurface(20f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }

        val sheetHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sheetTitle = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(OpenskyTokens.INT_TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        sheetBadge = TextView(this).apply {
            textSize = 11f
            setTextColor(OpenskyTokens.INT_ICE)
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = pillBg(0x2866D7FF, 999f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8f)
            }
        }
        val closeSheetBtn = TextView(this).apply {
            text = "✕"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(OpenskyTokens.INT_TEXT_HINT)
            setPadding(dp(8f), dp(2f), dp(2f), dp(2f))
            setOnClickListener { clearResponseCard() }
        }
        sheetMuteBtn = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(2f), dp(6f), dp(2f))
            setOnClickListener {
                prefs.voiceReplyMode = when (prefs.voiceReplyMode) {
                    VoiceReplyMode.OFF -> VoiceReplyMode.VOICE_INPUT_ONLY
                    VoiceReplyMode.VOICE_INPUT_ONLY -> VoiceReplyMode.ALWAYS
                    VoiceReplyMode.ALWAYS -> VoiceReplyMode.OFF
                }
                if (prefs.voiceReplyMode == VoiceReplyMode.OFF) {
                    voiceOutput.stop()
                }
                updateMuteBtnVisual()
            }
        }
        updateMuteBtnVisual()
        sheetHeader.addView(sheetTitle)
        sheetHeader.addView(sheetBadge)
        sheetHeader.addView(sheetMuteBtn)
        sheetHeader.addView(closeSheetBtn)

        val tracesScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        sheetTracesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tracesScroll.addView(sheetTracesRow)

        sheetBody = TextView(this).apply {
            textSize = 14f
            setLineSpacing(dpf(3f), 1.0f)
            setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
            setPadding(0, dp(8f), 0, dp(10f))
        }

        val sheetFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val copyBtn = TextView(this).apply {
            text = "复制回复"
            textSize = 12f
            setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = pillBg(OpenskyTokens.INT_FILL, 999f)
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("opensky_reply", sheetBody.text))
                Toast.makeText(this@OverlayService, "已复制", Toast.LENGTH_SHORT).show()
            }
        }
        sheetFooter.addView(copyBtn)

        responseSheet.addView(sheetHeader)
        responseSheet.addView(tracesScroll)
        responseSheet.addView(sheetBody)
        responseSheet.addView(sheetFooter)

        historyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(2f), dp(4f), dp(2f))
        }
        historyScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
            addView(historyRow)
        }

        outer.addView(pillBar)
        outer.addView(quickMenuScroll)
        outer.addView(historyScroll)
        outer.addView(responseSheet)

        // CRITICAL: Default to FLAG_NOT_FOCUSABLE so physical Volume & Back keys ALWAYS work!
        barParams = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(52f)
        }

        // Drag brand icon to move the capsule; tap to toggle compact quick menu
        var initY = 0
        var touchY = 0f
        var draggedBar = false
        brandDot.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initY = barParams.y
                    touchY = ev.rawY
                    draggedBar = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (ev.rawY - touchY).toInt()
                    if (kotlin.math.abs(dy) > 8) draggedBar = true
                    barParams.y = (initY + dy).coerceAtLeast(dp(24f))
                    runCatching { wm.updateViewLayout(outer, barParams) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!draggedBar) {
                        setBarFocusable(false)
                        historyScroll.visibility = View.GONE
                        updateQuickMenuVisuals()
                        quickMenuScroll.visibility = if (quickMenuScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(outer, barParams)
        barContainer = outer
    }

    private fun iconCircle(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(textColor)
            background = pillBg(bgColor, 999f)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginStart = dp(4f)
            }
            setOnClickListener { onClick() }
        }

    private fun buildIslandSpec(state: IslandVisualState): IslandLayoutSpec {
        val overlayCtx = cachedOverlayContext ?: CutoutDetector.createOverlayContext(this).also { cachedOverlayContext = it }
        val cutout = CutoutDetector.detect(overlayCtx, orbView)
        return CutoutDetector.computeIslandRect(
            cutout = cutout,
            mode = prefs.islandDisplayMode,
            state = state,
            density = resources.displayMetrics.density,
            offsetX = prefs.islandOffsetX,
            offsetY = prefs.islandOffsetY
        )
    }

    private fun styleIslandContainer(state: IslandVisualState, useIsland: Boolean, statusText: String = "", cutoutGapPx: Int = 0) {
        val container = orbView ?: return
        val dot = islandDotView ?: return
        val label = islandTextView ?: return
        val stop = islandStopBadge ?: return

        if (!useIsland) {
            islandCutoutSpacer?.visibility = View.GONE
            container.setPadding(0, 0, 0, 0)
            container.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                if (state == IslandVisualState.ACTIVE_STEP) intArrayOf(OpenskyTokens.INT_OK, OpenskyTokens.INT_SKY)
                else intArrayOf(OpenskyTokens.INT_SKY, OpenskyTokens.INT_INDIGO)
            ).apply {
                cornerRadius = dpf(999f)
                setStroke(dp(1.5f), 0xA0FFFFFF.toInt())
            }
            dot.text = if (state == IslandVisualState.ACTIVE_STEP) "■" else "✦"
            dot.textSize = 18f
            label.visibility = View.GONE
            stop.visibility = View.GONE
            return
        }

        val strokeColor = when (state) {
            IslandVisualState.ACTIVE_STEP -> 0xCC38BDF8.toInt()
            IslandVisualState.RESULT_TOAST -> 0xCC4FE0B0.toInt()
            IslandVisualState.IDLE -> 0x26FFFFFF
        }
        container.setPadding(dp(11f), dp(2f), dp(11f), dp(2f))
        container.background = GradientDrawable().apply {
            setColor(0xFF000000.toInt()) // Pure OLED black to blend seamlessly with physical camera punch-hole
            cornerRadius = dpf(999f)
            setStroke(dp(1.1f).coerceAtLeast(1), strokeColor)
        }
        islandCutoutSpacer?.let { sp ->
            val showGap = state == IslandVisualState.IDLE && cutoutGapPx > 0
            sp.visibility = if (showGap) View.VISIBLE else View.GONE
            if (showGap) {
                sp.layoutParams = LinearLayout.LayoutParams(cutoutGapPx, 1)
            }
        }
        dot.text = when (state) {
            IslandVisualState.ACTIVE_STEP -> "◌"
            IslandVisualState.RESULT_TOAST -> "✓"
            IslandVisualState.IDLE -> "✦"
        }
        dot.setTextColor(
            when (state) {
                IslandVisualState.ACTIVE_STEP -> OpenskyTokens.INT_OK
                IslandVisualState.RESULT_TOAST -> OpenskyTokens.INT_ICE
                IslandVisualState.IDLE -> Color.WHITE
            }
        )
        dot.textSize = 14f
        if (state == IslandVisualState.IDLE) {
            label.visibility = View.GONE
            stop.visibility = View.GONE
        } else {
            label.visibility = View.VISIBLE
            if (statusText.isNotBlank()) label.text = statusText
            stop.visibility = if (state == IslandVisualState.ACTIVE_STEP) View.VISIBLE else View.GONE
        }
    }

    private fun animateIslandLayout(spec: IslandLayoutSpec, animate: Boolean) {
        val view = orbView ?: return
        islandMorphAnimator?.cancel()
        val targetGravity = if (spec.useIsland) (Gravity.TOP or Gravity.START) else (Gravity.TOP or Gravity.END)
        val gravityChanged = orbParams.gravity != targetGravity
        orbParams.gravity = targetGravity
        islandUsingTopBar = spec.useIsland
        if (spec.useIsland) {
            orbParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                orbParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                orbParams.fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                orbParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        } else {
            orbParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }

        if (!animate || gravityChanged || view.visibility != View.VISIBLE) {
            orbParams.width = spec.width
            orbParams.height = spec.height
            orbParams.x = spec.x
            orbParams.y = spec.y
            runCatching { wm.updateViewLayout(view, orbParams) }
            return
        }

        val startW = orbParams.width
        val startH = orbParams.height
        val startX = orbParams.x
        val startY = orbParams.y
        if (startW == spec.width && startH == spec.height && startX == spec.x && startY == spec.y) {
            return
        }
        islandMorphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                orbParams.width = (startW + (spec.width - startW) * f).toInt()
                orbParams.height = (startH + (spec.height - startH) * f).toInt()
                orbParams.x = (startX + (spec.x - startX) * f).toInt()
                orbParams.y = (startY + (spec.y - startY) * f).toInt()
                runCatching { wm.updateViewLayout(view, orbParams) }
            }
            start()
        }
    }

    private fun refreshIslandGeometry(animate: Boolean) {
        if (orbView == null) return
        val spec = buildIslandSpec(islandState)
        styleIslandContainer(islandState, spec.useIsland, cutoutGapPx = spec.cutoutGapPx)
        animateIslandLayout(spec, animate)
    }

    private fun morphIsland(state: IslandVisualState, statusText: String = "", animate: Boolean = true) {
        islandState = state
        if (orbView == null) return
        val spec = buildIslandSpec(state)
        styleIslandContainer(state, spec.useIsland, statusText, cutoutGapPx = spec.cutoutGapPx)
        animateIslandLayout(spec, animate)
    }

    private fun collapseToOrb() {
        setBarFocusable(false)
        quickMenuScroll.visibility = View.GONE
        historyScroll.visibility = View.GONE
        if (voiceManager.isListening()) { voiceManager.stop(cancel = true); setListeningVisual(false) }
        if (isCollapsed) return
        isCollapsed = true
        barContainer?.visibility = View.GONE

        if (orbView == null) {
            val spec = buildIslandSpec(islandState)
            val dot = TextView(this).apply {
                text = "✦"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
            val label = TextView(this).apply {
                text = "Opensky"
                textSize = 12f
                setTextColor(OpenskyTokens.INT_TEXT_PRIMARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6f)
                    marginEnd = dp(6f)
                }
            }
            val stopBadge = TextView(this).apply {
                text = "■"
                textSize = 10f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = android.graphics.drawable.InsetDrawable(pillBg(OpenskyTokens.INT_STOP, 999f), dp(4f))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f))
                setOnClickListener {
                    voiceManager.stop(cancel = true)
                    setListeningVisual(false)
                    glowFlashJob?.cancel()
                    activeTaskJob?.cancel()
                    orchestrator.stopAll()
                    hyperIsland.cancel()
                    ambientGlow?.hide()
                    setExecutionCompactMode(false)
                }
            }
            val spacer = View(this).apply {
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(spec.cutoutGapPx.coerceAtLeast(dp(28f)), 1)
            }
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                elevation = dpf(12f)
                addView(dot)
                addView(spacer)
                addView(label)
                addView(stopBadge)
            }
            islandDotView = dot
            islandCutoutSpacer = spacer
            islandTextView = label
            islandStopBadge = stopBadge
            islandUsingTopBar = spec.useIsland

            orbParams = WindowManager.LayoutParams(
                spec.width,
                spec.height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                if (spec.useIsland) {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                } else {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                },
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = if (spec.useIsland) (Gravity.TOP or Gravity.START) else (Gravity.TOP or Gravity.END)
                x = spec.x
                y = spec.y
                if (spec.useIsland) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        fitInsetsTypes = 0
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }

            var initX = 0
            var initY = 0
            var downX = 0f
            var downY = 0f
            var moved = false
            container.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = orbParams.x
                        initY = orbParams.y
                        downX = ev.rawX
                        downY = ev.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = if (islandUsingTopBar) (ev.rawX - downX).toInt() else (downX - ev.rawX).toInt()
                        val dy = (ev.rawY - downY).toInt()
                        if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                        val maxX = (resources.displayMetrics.widthPixels - dp(48f)).coerceAtLeast(0)
                        val maxY = (resources.displayMetrics.heightPixels - dp(56f)).coerceAtLeast(dp(24f))
                        orbParams.x = (initX + dx).coerceIn(0, maxX)
                        orbParams.y = (initY + dy).coerceIn(dp(2f), maxY)
                        runCatching { wm.updateViewLayout(container, orbParams) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (isExecutingCompact) {
                                // Native Dynamic Island UX: tap island during execution to expand/collapse live step timeline drawer
                                toggleStepTimelineDrawer()
                            } else if (islandState == IslandVisualState.RESULT_TOAST && lastCompletedCard != null) {
                                showFloatingResultCard(lastCompletedCard!!, autoDismissMs = 18000L)
                            } else {
                                dismissFloatingResultCard()
                                dismissStepTimelineDrawer()
                                expandBar(autoFocusInput = true)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        moved = false
                        true
                    }
                    else -> false
                }
            }
            orbView = container
            styleIslandContainer(islandState, spec.useIsland, cutoutGapPx = spec.cutoutGapPx)
            wm.addView(container, orbParams)
        } else {
            orbView?.visibility = View.VISIBLE
            refreshIslandGeometry(animate = true)
        }
    }

    private fun expandBar(autoFocusInput: Boolean = false) {
        islandToastJob?.cancel()
        dismissStepTimelineDrawer()
        isCollapsed = false
        islandState = IslandVisualState.IDLE
        orbView?.visibility = View.GONE
        val spec = buildIslandSpec(IslandVisualState.IDLE)
        barContainer?.let { bar ->
            barParams.y = spec.drawerAnchorY.coerceAtLeast(dp(44f))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                barParams.fitInsetsTypes = 0
            }
            runCatching { wm.updateViewLayout(bar, barParams) }
            bar.visibility = View.VISIBLE
            bar.alpha = 0.85f
            bar.scaleX = 0.96f
            bar.scaleY = 0.96f
            bar.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180L).start()
            pendingShowImeRunnable?.let { bar.removeCallbacks(it) }
            pendingShowImeRunnable = null
            if (autoFocusInput) {
                setBarFocusable(true)
                inputField.requestFocus()
                val showIme = Runnable {
                    if (!isCollapsed && barFocusable) {
                        runCatching {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
                pendingShowImeRunnable = showIme
                bar.postDelayed(showIme, 90L)
            }
        }
    }

    private fun setListeningVisual(listening: Boolean) {
        waveView.visibility = if (listening) View.VISIBLE else View.GONE
        if (listening) waveView.startWave() else waveView.stopWave()
        inputField.visibility = if (listening) View.INVISIBLE else View.VISIBLE
        updateActionButtonVisual()
        stopCircle.visibility = if (listening) View.VISIBLE else View.GONE
    }

    private fun updateMuteBtnVisual() {
        val (icon, color) = when (prefs.voiceReplyMode) {
            VoiceReplyMode.OFF -> "🔇" to OpenskyTokens.INT_TEXT_HINT
            VoiceReplyMode.VOICE_INPUT_ONLY -> "🔉" to OpenskyTokens.INT_ICE
            VoiceReplyMode.ALWAYS -> "🔊" to OpenskyTokens.INT_OK
        }
        sheetMuteBtn.text = icon
        sheetMuteBtn.setTextColor(color)
    }

    private fun toggleHistoryStrip() {
        if (historyScroll.visibility == View.VISIBLE) {
            historyScroll.visibility = View.GONE
            return
        }
        val items = prefs.getCommandHistory().take(6)
        if (items.isEmpty()) {
            Toast.makeText(this, "暂无历史指令，先执行一条指令吧", Toast.LENGTH_SHORT).show()
            return
        }
        historyRow.removeAllViews()
        for (cmd in items) {
            val chip = TextView(this).apply {
                text = "🕘 ${cmd.take(18)}"
                textSize = 12f
                setTextColor(OpenskyTokens.INT_TEXT_PRIMARY)
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                background = pillBg(0xD8151D2E.toInt(), 999f, OpenskyTokens.INT_LINE)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
                setOnClickListener {
                    historyScroll.visibility = View.GONE
                    runAgentCommand(cmd)
                }
            }
            historyRow.addView(chip)
        }
        historyScroll.visibility = View.VISIBLE
    }

    private fun runAgentCommand(command: String, fromVoice: Boolean = false) {
        prefs.recordCommandHistory(command)
        historyScroll.visibility = View.GONE
        activeTaskJob?.cancel()
        activeTaskJob = agentScope.launch {
            if (fromVoice || prefs.alwaysReadyVoice) {
                voiceManager.startActiveTaskBargeInMonitor { interruptText ->
                    val bi = orchestrator.steerRunningTask(interruptText)
                    when (bi.action) {
                        app.opensky.core.BargeInController.Action.STEER_IN_PLACE -> {
                            updateStatus("🎙 语音打断转向：${bi.cleanedDirective.take(26)}", isWorking = true)
                        }
                        app.opensky.core.BargeInController.Action.HARD_STOP -> {
                            activeTaskJob?.cancel()
                            updateStatus("已按语音指令停止", isWorking = false)
                        }
                        app.opensky.core.BargeInController.Action.IGNORE -> Unit
                    }
                }
            }
            try {
                orchestrator.handleInput(command, fromVoice = fromVoice)
            } finally {
                voiceManager.stopActiveTaskBargeInMonitor()
            }
        }
    }

    private fun submitInput() {
        val text = inputField.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        setBarFocusable(false)
        inputField.setText("")
        runAgentCommand(text)
    }

    private fun tierTagFor(tier: PerceptionTier?): String = when (tier) {
        PerceptionTier.DETAILED -> "精析"
        PerceptionTier.RECOVERY -> "深思"
        else -> ""
    }

    override fun updateStatus(message: String, isWorking: Boolean) {
        scope.launch {
            stopCircle.visibility = if (isWorking || voiceManager.isListening()) View.VISIBLE else View.GONE
            if (isCollapsed && isExecutingCompact && message.isNotBlank()) {
                val shouldAnimate = islandState != IslandVisualState.ACTIVE_STEP
                morphIsland(IslandVisualState.ACTIVE_STEP, statusText = message, animate = shouldAnimate)
            }
            if (!isWorking && message.isNotBlank() && responseSheet.visibility != View.VISIBLE) {
                inputField.hint = message
            }
        }
    }

    override fun onStepProgress(currentStep: Int, totalSteps: Int, stepText: String, tier: PerceptionTier?) {
        val tTag = tierTagFor(tier)
        scope.launch {
            liveCurrentStep = currentStep
            liveTotalSteps = totalSteps
            if (tier != null) liveTier = tier
            val cleanStep = stepText.trim().ifBlank { "执行中..." }
            // Mark previous active step as DONE and append current active step
            for (i in liveStepHistory.indices) {
                if (liveStepHistory[i].state == StepBadgeState.RUNNING) {
                    liveStepHistory[i] = liveStepHistory[i].copy(state = StepBadgeState.DONE)
                }
            }
            if (liveStepHistory.lastOrNull()?.label != cleanStep) {
                liveStepHistory.add(StepPillItem(cleanStep, StepBadgeState.RUNNING))
                while (liveStepHistory.size > 14) liveStepHistory.removeAt(0)
            }
            if (isCollapsed && isExecutingCompact) {
                val tierSuffix = if (tTag.isNotEmpty()) "·$tTag" else ""
                val pillLabel = if (totalSteps > 0) "第${currentStep}步$tierSuffix · $cleanStep" else cleanStep
                morphIsland(IslandVisualState.ACTIVE_STEP, statusText = pillLabel, animate = false)
            }
            if (stepTimelineView != null) {
                renderStepTimelineDrawer()
            }
        }
        if (prefs.hyperIslandEnabled) {
            hyperIsland.showExecuting(currentStep, totalSteps, stepText, suppressFloat = islandUsingTopBar, tierTag = tTag)
        }
    }

    override fun showResponseCard(card: ResponseCardState) {
        scope.launch {
            updateMuteBtnVisual()
            if (card.isProgress && isExecutingCompact) {
                lastProgressCard = card
                if (card.traces.isNotEmpty()) {
                    liveStepHistory.clear()
                    liveStepHistory.addAll(card.traces.takeLast(14))
                    if (stepTimelineView != null) renderStepTimelineDrawer()
                }
                return@launch
            }
            // Non-intrusive completion: never reopen input bar; flash SUCCESS glow briefly, show FloatingResultCard
            if (card.isCompletion && !card.isError) {
                lastCompletedCard = card
                dismissStepTimelineDrawer()
                isExecutingCompact = false
                if (prefs.ambientGlowEnabled) {
                    flashAmbientGlow(AmbientGlowOverlay.GlowMood.SUCCESS, 1800L)
                } else {
                    ambientGlow?.hide()
                }
                if (prefs.hyperIslandEnabled) {
                    hyperIsland.showCompleted(card.body, suppressFloat = islandUsingTopBar)
                }
                collapseToOrb()
                val shortMsg = card.body.removePrefix("已执行：").take(22)
                morphIsland(IslandVisualState.RESULT_TOAST, statusText = "已完成：$shortMsg", animate = true)
                val dismissMs = if (card.body.length <= 16) 5000L else 18000L
                showFloatingResultCard(card, autoDismissMs = dismissMs)
                islandToastJob?.cancel()
                islandToastJob = scope.launch {
                    delay(5000L)
                    if (isCollapsed && !isExecutingCompact) {
                        morphIsland(IslandVisualState.IDLE, animate = true)
                    }
                }
                if (prefs.alwaysReadyVoice && !orchestrator.isLiveActive()) {
                    voiceManager.openPostTaskFollowUpWindow(10_000L)
                    voiceManager.startAlwaysReadyStandby()
                }
                return@launch
            }
            if (card.isError && !card.isProgress && prefs.ambientGlowEnabled) {
                flashAmbientGlow(AmbientGlowOverlay.GlowMood.ERROR, 1800L)
            }
            if (isCollapsed) expandBar()
            renderResponseCardNow(card)
        }
    }

    private fun flashAmbientGlow(mood: AmbientGlowOverlay.GlowMood, durationMs: Long) {
        glowFlashJob?.cancel()
        ambientGlow?.show(mood)
        glowFlashJob = scope.launch {
            delay(durationMs)
            if (isExecutingCompact && prefs.ambientGlowEnabled) {
                ambientGlow?.show(AmbientGlowOverlay.GlowMood.WORKING)
            } else {
                ambientGlow?.hide()
            }
        }
    }

    private fun renderResponseCardNow(card: ResponseCardState) {
            responseSheet.visibility = View.VISIBLE
            responseSheet.background = glassSurface(
                20f,
                if (card.isError) OpenskyTokens.INT_STOP else OpenskyTokens.INT_LINE
            )
            sheetTitle.text = card.title
            sheetBody.text = card.body
            val latencyText = card.latencyMs?.let { " · ${it}ms" } ?: ""
            sheetBadge.text = "${card.routeBadge}$latencyText"
            sheetBadge.setTextColor(if (card.isError) OpenskyTokens.INT_STOP else OpenskyTokens.INT_ICE)

            sheetTracesRow.removeAllViews()
            for (trace in card.traces) {
                val (prefix, fg, bg) = when (trace.state) {
                    StepBadgeState.DONE -> Triple("✓ ", OpenskyTokens.INT_OK, 0x264FE0B0)
                    StepBadgeState.RUNNING -> Triple("◌ ", OpenskyTokens.INT_ICE, 0x2666D7FF)
                    StepBadgeState.BLOCKED -> Triple("— ", OpenskyTokens.INT_WARN, 0x26FFC861)
                    StepBadgeState.ERROR -> Triple("✕ ", OpenskyTokens.INT_STOP, 0x26FF8D85)
                }
                val chip = TextView(this@OverlayService).apply {
                    text = "$prefix${trace.label}"
                    textSize = 12f
                    setTextColor(fg)
                    setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                    background = pillBg(bg, 999f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6f) }
                }
                sheetTracesRow.addView(chip)
            }
    }

    override fun clearResponseCard() {
        scope.launch {
            responseSheet.visibility = View.GONE
            if (!isExecutingCompact) {
                glowFlashJob?.cancel()
                ambientGlow?.hide()
            }
        }
    }

    override fun showNumberBadges(controls: List<NormalizedControl>) {
        scope.launch {
            numbersVisible = controls.isNotEmpty()
            canvasView?.setNumbers(controls)
            numbersExpiryJob?.cancel()
            if (controls.isNotEmpty()) {
                // Official opensky/app/controls/numbers.js: 20s badge auto-expiry
                numbersExpiryJob = scope.launch {
                    delay(20_000L)
                    numbersVisible = false
                    canvasView?.setNumbers(emptyList())
                }
            }
        }
    }

    override fun hideNumberBadges() {
        scope.launch {
            numbersExpiryJob?.cancel()
            numbersVisible = false
            canvasView?.setNumbers(emptyList())
        }
    }

    override fun showVisualLabel(text: String, nx: Int, ny: Int) {
        labelExpiryJob?.cancel()
        labelExpiryJob = scope.launch {
            canvasView?.setLabel(text, nx, ny)
            delay(3500L)
            canvasView?.clearLabel()
        }
    }

    override fun showPointerRing(nx: Int, ny: Int) {
        scope.launch {
            canvasView?.showPointerRing(nx, ny)
        }
    }

    override fun setExecutionCompactMode(active: Boolean, statusText: String) {
        scope.launch {
            isExecutingCompact = active
            if (active) {
                dismissFloatingResultCard()
                dismissStepTimelineDrawer()
                liveStepHistory.clear()
                liveCurrentStep = 0
                liveTotalSteps = 0
                liveTier = null
                islandToastJob?.cancel()
                glowFlashJob?.cancel()
                if (prefs.ambientGlowEnabled) {
                    ambientGlow?.show(AmbientGlowOverlay.GlowMood.WORKING)
                }
                if (prefs.hyperIslandEnabled) {
                    hyperIsland.showExecuting(statusText.ifBlank { "正在执行任务..." }, suppressFloat = islandUsingTopBar)
                }
                islandState = IslandVisualState.ACTIVE_STEP
                collapseToOrb()
                morphIsland(
                    IslandVisualState.ACTIVE_STEP,
                    statusText = statusText.ifBlank { "正在执行..." },
                    animate = true
                )
            } else {
                dismissStepTimelineDrawer()
                ambientGlow?.hide()
                if (statusText.isBlank()) {
                    hyperIsland.cancel()
                }
                if (isCollapsed && statusText.isNotBlank()) {
                    islandToastJob?.cancel()
                    morphIsland(IslandVisualState.RESULT_TOAST, statusText = statusText, animate = true)
                    islandToastJob = scope.launch {
                        delay(5000L)
                        if (isCollapsed && !isExecutingCompact) {
                            morphIsland(IslandVisualState.IDLE, animate = true)
                        }
                    }
                } else if (islandState != IslandVisualState.RESULT_TOAST) {
                    islandToastJob?.cancel()
                    morphIsland(IslandVisualState.IDLE, animate = true)
                }
            }
        }
    }

    private fun toggleStepTimelineDrawer() {
        if (stepTimelineView != null) {
            dismissStepTimelineDrawer()
        } else {
            renderStepTimelineDrawer()
        }
    }

    private fun dismissStepTimelineDrawer() {
        stepTimelineView?.let { v -> runCatching { wm.removeView(v) } }
        stepTimelineView = null
        stepTimelineBadge = null
        stepTimelineListCol = null
    }

    private fun updateStepTimelineContent() {
        val badge = stepTimelineBadge ?: return
        val listCol = stepTimelineListCol ?: return
        val tTag = tierTagFor(liveTier)
        val suffix = if (tTag.isNotEmpty()) " · $tTag" else ""
        badge.text = (if (liveTotalSteps > 0) "第 $liveCurrentStep/$liveTotalSteps 步" else "执行中") + suffix
        badge.setTextColor(if (liveTier == PerceptionTier.RECOVERY) OpenskyTokens.INT_WARN else OpenskyTokens.INT_ICE)
        listCol.removeAllViews()
        val items = if (liveStepHistory.isNotEmpty()) liveStepHistory.toList()
        else listOf(StepPillItem(islandTextView?.text?.toString()?.ifBlank { "正在观察并规划..." } ?: "正在观察并规划...", StepBadgeState.RUNNING))
        for (item in items.takeLast(8)) {
            val (icon, color) = when (item.state) {
                StepBadgeState.DONE -> "✓" to OpenskyTokens.INT_OK
                StepBadgeState.RUNNING -> "◌" to OpenskyTokens.INT_ICE
                StepBadgeState.BLOCKED -> "—" to OpenskyTokens.INT_WARN
                StepBadgeState.ERROR -> "✕" to OpenskyTokens.INT_STOP
            }
            val row = TextView(this).apply {
                text = "$icon  ${item.label}"
                textSize = 12.5f
                setTextColor(if (item.state == StepBadgeState.RUNNING) Color.WHITE else color)
                setPadding(dp(4f), dp(3f), dp(4f), dp(3f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            listCol.addView(row)
        }
    }

    private fun renderStepTimelineDrawer() {
        if (stepTimelineView != null && stepTimelineBadge != null && stepTimelineListCol != null) {
            updateStepTimelineContent()
            return
        }
        val spec = buildIslandSpec(islandState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassSurface(20f, 0xAA38BDF8.toInt())
            setPadding(dp(14f), dp(12f), dp(14f), dp(10f))
            elevation = dpf(16f)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "✦ 浮光任务进度"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val stepBadge = TextView(this).apply {
            textSize = 11.5f
        }
        stepTimelineBadge = stepBadge
        header.addView(titleTv)
        header.addView(stepBadge)
        root.addView(header)

        val scroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        stepTimelineListCol = listCol
        updateStepTimelineContent()
        scroll.addView(listCol)
        root.addView(scroll)

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }
        val collapseBtn = TextView(this).apply {
            text = "收起"
            textSize = 12f
            setTextColor(0xFFCBD5E1.toInt())
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
            background = pillBg(0x26FFFFFF, 999f)
            setOnClickListener { dismissStepTimelineDrawer() }
        }
        val stopBtn = TextView(this).apply {
            text = "■ 停止任务"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
            background = pillBg(Color.parseColor("#EF4444"), 999f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8f) }
            setOnClickListener {
                dismissStepTimelineDrawer()
                activeTaskJob?.cancel()
                orchestrator.stopAll()
                hyperIsland.cancel()
                ambientGlow?.hide()
                setExecutionCompactMode(false)
            }
        }
        footer.addView(collapseBtn)
        footer.addView(stopBtn)
        root.addView(footer)

        val drawerW = (resources.displayMetrics.widthPixels * 0.88f).toInt()
        val lp = WindowManager.LayoutParams(
            drawerW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = spec.drawerAnchorY.coerceAtLeast(dp(48f))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        runCatching {
            wm.addView(root, lp)
            stepTimelineView = root
        }
    }

    private fun dismissFloatingResultCard() {
        floatingResultJob?.cancel()
        floatingResultJob = null
        floatingResultView?.let { v ->
            runCatching { wm.removeView(v) }
        }
        floatingResultView = null
    }

    private fun scheduleFloatingResultAutoDismiss(delayMs: Long) {
        floatingResultJob?.cancel()
        floatingResultJob = scope.launch {
            delay(delayMs)
            dismissFloatingResultCard()
        }
    }

    private fun showFloatingResultCard(card: ResponseCardState, autoDismissMs: Long = 16000L) {
        dismissFloatingResultCard()
        val rootCard = object : LinearLayout(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> floatingResultJob?.cancel()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> scheduleFloatingResultAutoDismiss(8000L)
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    dismissFloatingResultCard()
                    return true
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = glassSurface(20f, if (card.isError) OpenskyTokens.INT_STOP else 0xAA38BDF8.toInt())
            setPadding(dp(16f), dp(14f), dp(16f), dp(12f))
            elevation = dpf(16f)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "✦ ${card.title}"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badgeTv = TextView(this).apply {
            text = card.routeBadge
            textSize = 11f
            setTextColor(OpenskyTokens.INT_ICE)
        }
        header.addView(titleTv)
        header.addView(badgeTv)
        rootCard.addView(header)

        val scroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        val bodyTv = TextView(this).apply {
            text = card.body
            textSize = 14f
            setLineSpacing(dpf(3f), 1f)
            setTextColor(0xFFE8F0FF.toInt())
            maxLines = 8
        }
        scroll.addView(bodyTv)
        rootCard.addView(scroll)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        }

        fun makeActionPill(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(textColor)
                setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
                background = pillBg(bgColor, 999f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8f) }
                setOnClickListener { onClick() }
            }

        actionsRow.addView(
            makeActionPill("复制", 0x26FFFFFF, Color.WHITE) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Opensky Result", card.body))
                Toast.makeText(this, "已复制结果", Toast.LENGTH_SHORT).show()
            }
        )
        actionsRow.addView(
            makeActionPill("继续", 0x3338BDF8, OpenskyTokens.INT_ICE) {
                dismissFloatingResultCard()
                expandBar()
            }
        )
        actionsRow.addView(
            makeActionPill("关闭", 0x26FFFFFF, 0xFFCBD5E1.toInt()) {
                dismissFloatingResultCard()
            }
        )
        rootCard.addView(actionsRow)

        val spec = buildIslandSpec(islandState)
        val cardW = (resources.displayMetrics.widthPixels * 0.90f).toInt()
        val lp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = spec.drawerAnchorY.coerceAtLeast(dp(48f))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
        }

        runCatching {
            wm.addView(rootCard, lp)
            floatingResultView = rootCard
        }

        scheduleFloatingResultAutoDismiss(autoDismissMs)
    }

    override fun updateLiveVisual(active: Boolean) {
        scope.launch {
            updateQuickMenuVisuals()
            stopCircle.visibility = if (active) View.VISIBLE else View.GONE
        }
    }

    override suspend fun <T> withBarHiddenIfOverlapping(nx: Int, ny: Int, block: suspend () -> T): T {
        val view = barContainer ?: return block()
        if (view.visibility != View.VISIBLE) return block()
        val loc = IntArray(2)
        withContext(Dispatchers.Main) { view.getLocationOnScreen(loc) }
        val service = OpenskyAccessibilityService.instance
        val (sw, sh) = service?.screenSize() ?: (resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels)
        val px = ActionValidator.toPixel(nx, sw)
        val py = ActionValidator.toPixel(ny, sh)
        val overlaps = px in loc[0]..(loc[0] + view.width) && py in loc[1]..(loc[1] + view.height)
        if (!overlaps) return block()

        withContext(Dispatchers.Main) { view.visibility = View.INVISIBLE }
        delay(35L)
        return try {
            block()
        } finally {
            withContext(Dispatchers.Main) { if (!isCollapsed) view.visibility = View.VISIBLE }
        }
    }

    override suspend fun <T> withOverlayHiddenForCapture(block: suspend () -> T): T {
        val didHideAny = withContext(Dispatchers.Main) {
            val view = barContainer
            val orb = orbView
            val resCard = floatingResultView
            val timeline = stepTimelineView
            if (captureHideDepth == 0) {
                hiddenBarForCapture = view != null && !isCollapsed && view.visibility == View.VISIBLE
                hiddenOrbForCapture = orb != null && isCollapsed && orb.visibility == View.VISIBLE
                hiddenGlowForCapture = ambientGlow?.isVisibleForCapture() == true
                hiddenResForCapture = resCard != null && resCard.visibility == View.VISIBLE
                hiddenTimelineForCapture = timeline != null && timeline.visibility == View.VISIBLE
                if (!hiddenBarForCapture && !hiddenOrbForCapture && !hiddenGlowForCapture && !hiddenResForCapture && !hiddenTimelineForCapture) {
                    return@withContext false
                }
                if (hiddenBarForCapture) view?.visibility = View.INVISIBLE
                if (hiddenOrbForCapture) orb?.visibility = View.INVISIBLE
                if (hiddenGlowForCapture) ambientGlow?.setTemporarilyHiddenForCapture(true)
                if (hiddenResForCapture) resCard?.visibility = View.INVISIBLE
                if (hiddenTimelineForCapture) timeline?.visibility = View.INVISIBLE
            }
            captureHideDepth++
            true
        }
        if (!didHideAny) return block()
        delay(40L)
        return try {
            block()
        } finally {
            withContext(Dispatchers.Main) {
                captureHideDepth = (captureHideDepth - 1).coerceAtLeast(0)
                if (captureHideDepth == 0) {
                    if (hiddenBarForCapture && !isCollapsed) barContainer?.visibility = View.VISIBLE
                    if (hiddenOrbForCapture && isCollapsed) orbView?.visibility = View.VISIBLE
                    if (hiddenGlowForCapture) ambientGlow?.setTemporarilyHiddenForCapture(false)
                    if (hiddenResForCapture) floatingResultView?.visibility = View.VISIBLE
                    if (hiddenTimelineForCapture) stepTimelineView?.visibility = View.VISIBLE
                    hiddenBarForCapture = false
                    hiddenOrbForCapture = false
                    hiddenGlowForCapture = false
                    hiddenResForCapture = false
                    hiddenTimelineForCapture = false
                }
            }
        }
    }

    override suspend fun requestApproval(
        title: String,
        detail: String,
        risk: RiskEffect,
        requireManualTap: Boolean
    ): Boolean {
        return withTimeoutOrNull(24_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val accent = when (risk) {
                        RiskEffect.PAY, RiskEffect.DELETE, RiskEffect.RUN -> OpenskyTokens.INT_STOP
                        RiskEffect.SEND, RiskEffect.AGREE -> OpenskyTokens.INT_WARN
                        else -> OpenskyTokens.INT_ICE
                    }
                    val riskText = when (risk) {
                        RiskEffect.PAY -> "支付 / 交易确认"
                        RiskEffect.DELETE -> "删除 / 破坏性操作"
                        RiskEffect.SEND -> "发送 / 发布确认"
                        RiskEffect.AGREE -> "授权确认"
                        else -> "操作预览确认"
                    }

                    val card = LinearLayout(this@OverlayService).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
                        background = glassSurface(22f, accent)
                        elevation = dpf(18f)
                    }

                    // Risk pill badge
                    card.addView(TextView(this@OverlayService).apply {
                        text = riskText
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(accent)
                        setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                        background = pillBg((accent and 0x00FFFFFF) or 0x26000000, 999f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    })

                    // Action title
                    card.addView(TextView(this@OverlayService).apply {
                        text = title
                        textSize = 19f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        setPadding(0, dp(10f), 0, dp(8f))
                    })

                    // Recessed target preview well
                    card.addView(TextView(this@OverlayService).apply {
                        text = detail + if (requireManualTap) "\n高风险操作需要手动点击“允许”确认" else ""
                        textSize = 14f
                        setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
                        setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                        background = pillBg(OpenskyTokens.INT_WELL, 14f, OpenskyTokens.INT_LINE)
                    })

                    // 24s countdown bar
                    val countdown = ProgressBar(this@OverlayService, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 240
                        progress = 240
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(4f)
                        ).apply {
                            topMargin = dp(14f)
                            bottomMargin = dp(14f)
                        }
                    }
                    card.addView(countdown)

                    val timerAnim = ValueAnimator.ofInt(240, 0).apply {
                        duration = 24_000L
                        interpolator = LinearInterpolator()
                        addUpdateListener { countdown.progress = it.animatedValue as Int }
                        start()
                    }
                    approvalAnimator?.cancel()
                    approvalAnimator = timerAnim

                    if (prefs.ambientGlowEnabled) {
                        glowFlashJob?.cancel()
                        ambientGlow?.show(AmbientGlowOverlay.GlowMood.WAITING_CONFIRM)
                    }
                    fun restoreGlowAfterApproval() {
                        if (isExecutingCompact && prefs.ambientGlowEnabled) {
                            ambientGlow?.show(AmbientGlowOverlay.GlowMood.WORKING)
                        } else {
                            ambientGlow?.hide()
                        }
                    }
                    fun dismissWith(result: Boolean) {
                        timerAnim.cancel()
                        if (approvalAnimator === timerAnim) approvalAnimator = null
                        approvalView?.let { runCatching { wm.removeView(it) } }
                        approvalView = null
                        restoreGlowAfterApproval()
                        if (cont.isActive) cont.resume(result)
                    }

                    // Bottom action buttons (Opensky Rule 1: White primary CTA on bottom right)
                    val buttons = LinearLayout(this@OverlayService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                    }
                    buttons.addView(TextView(this@OverlayService).apply {
                        text = "取消"
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
                        setPadding(dp(18f), dp(10f), dp(18f), dp(10f))
                        background = pillBg(OpenskyTokens.INT_FILL, 999f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(10f) }
                        setOnClickListener { dismissWith(false) }
                    })
                    buttons.addView(TextView(this@OverlayService).apply {
                        text = "允许"
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(OpenskyTokens.INT_ON_LIGHT)
                        setPadding(dp(22f), dp(10f), dp(22f), dp(10f))
                        background = pillBg(Color.WHITE, 999f)
                        setOnClickListener { dismissWith(true) }
                    })
                    card.addView(buttons)

                    val params = WindowManager.LayoutParams(
                        (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT
                    ).apply { gravity = Gravity.CENTER }

                    approvalView?.let { runCatching { wm.removeView(it) } }
                    approvalView = card
                    wm.addView(card, params)

                    cont.invokeOnCancellation {
                        val cleanup = {
                            timerAnim.cancel()
                            if (approvalAnimator === timerAnim) approvalAnimator = null
                            if (approvalView === card) {
                                runCatching { wm.removeView(card) }
                                approvalView = null
                                restoreGlowAfterApproval()
                            }
                        }
                        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) cleanup()
                        else android.os.Handler(android.os.Looper.getMainLooper()).post(cleanup)
                    }
                }
            }
        } ?: false
    }

    override suspend fun askUserClarification(
        question: String,
        options: List<String>,
        timeoutMs: Long
    ): String? {
        val clampedTimeout = timeoutMs.coerceIn(10_000L, 120_000L)
        return withTimeoutOrNull(clampedTimeout) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { cont ->
                    dismissStepTimelineDrawer()
                    var cancelAction: (() -> Unit)? = null
                    val card = object : LinearLayout(this@OverlayService) {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                                cancelAction?.invoke()
                                return true
                            }
                            return super.dispatchKeyEvent(event)
                        }
                    }.apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(20f), dp(18f), dp(20f), dp(16f))
                        background = glassSurface(24f, OpenskyTokens.INT_ICE)
                        elevation = dpf(18f)
                    }

                    val header = LinearLayout(this@OverlayService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    header.addView(TextView(this@OverlayService).apply {
                        text = "💬 需要你补充确认"
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(OpenskyTokens.INT_ICE)
                        setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                        background = pillBg(0x2866D7FF, 999f)
                    })
                    card.addView(header)

                    card.addView(TextView(this@OverlayService).apply {
                        text = question
                        textSize = 15.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        setPadding(0, dp(10f), 0, dp(8f))
                    })

                    val timerBar = ProgressBar(this@OverlayService, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 1000
                        progress = 1000
                        progressDrawable.setTint(OpenskyTokens.INT_ICE)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(3f)
                        ).apply { bottomMargin = dp(10f) }
                    }
                    card.addView(timerBar)

                    val timerAnim = ValueAnimator.ofInt(1000, 0).apply {
                        duration = clampedTimeout
                        interpolator = LinearInterpolator()
                        addUpdateListener { timerBar.progress = it.animatedValue as Int }
                        start()
                    }
                    clarifyAnimator?.cancel()
                    clarifyAnimator = timerAnim

                    val replyField = EditText(this@OverlayService).apply {
                        hint = "输入补充内容或点上方快捷选项..."
                        setHintTextColor(OpenskyTokens.INT_TEXT_HINT)
                        setTextColor(Color.WHITE)
                        textSize = 14f
                        background = pillBg(OpenskyTokens.INT_WELL, 14f, 0x26FFFFFF)
                        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                        isSingleLine = true
                        imeOptions = EditorInfo.IME_ACTION_SEND
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(12f) }
                    }

                    if (prefs.ambientGlowEnabled) {
                        glowFlashJob?.cancel()
                        ambientGlow?.show(AmbientGlowOverlay.GlowMood.WAITING_CONFIRM)
                    }
                    fun restoreGlowAfterClarify() {
                        if (isExecutingCompact && prefs.ambientGlowEnabled) {
                            ambientGlow?.show(AmbientGlowOverlay.GlowMood.WORKING)
                        } else {
                            ambientGlow?.hide()
                        }
                    }
                    fun dismissWith(answer: String?) {
                        timerAnim.cancel()
                        if (clarifyAnimator === timerAnim) clarifyAnimator = null
                        runCatching {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.hideSoftInputFromWindow(replyField.windowToken, 0)
                        }
                        if (clarifyView === card) {
                            runCatching { wm.removeView(card) }
                            clarifyView = null
                        }
                        restoreGlowAfterClarify()
                        if (cont.isActive) cont.resume(answer)
                    }

                    if (options.isNotEmpty()) {
                        val chipScroll = HorizontalScrollView(this@OverlayService).apply {
                            isHorizontalScrollBarEnabled = false
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(10f) }
                        }
                        val chipRow = LinearLayout(this@OverlayService).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        for (opt in options.take(5)) {
                            val chip = TextView(this@OverlayService).apply {
                                text = opt
                                textSize = 13f
                                typeface = Typeface.DEFAULT_BOLD
                                setTextColor(Color.WHITE)
                                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                                background = pillBg(0x3338BDF8, 999f, 0x8838BDF8.toInt())
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                ).apply { marginEnd = dp(8f) }
                                setOnClickListener { dismissWith(opt) }
                            }
                            chipRow.addView(chip)
                        }
                        chipScroll.addView(chipRow)
                        card.addView(chipScroll)
                    }

                    replyField.setOnEditorActionListener { _, actionId, _ ->
                        if (actionId == EditorInfo.IME_ACTION_SEND) {
                            val txt = replyField.text?.toString()?.trim().orEmpty()
                            if (txt.isNotEmpty()) dismissWith(txt)
                            true
                        } else false
                    }
                    card.addView(replyField)

                    val buttons = LinearLayout(this@OverlayService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                    }
                    buttons.addView(TextView(this@OverlayService).apply {
                        text = "取消"
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
                        setPadding(dp(18f), dp(10f), dp(18f), dp(10f))
                        background = pillBg(OpenskyTokens.INT_FILL, 999f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(10f) }
                        setOnClickListener { dismissWith(null) }
                    })
                    cancelAction = { dismissWith(null) }
                    val sendBtn = TextView(this@OverlayService).apply {
                        text = "继续"
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(OpenskyTokens.INT_TEXT_HINT)
                        setPadding(dp(22f), dp(10f), dp(22f), dp(10f))
                        background = pillBg(OpenskyTokens.INT_FILL, 999f)
                        isEnabled = false
                        setOnClickListener {
                            val txt = replyField.text?.toString()?.trim().orEmpty()
                            if (txt.isNotEmpty()) dismissWith(txt)
                        }
                    }
                    replyField.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            val ready = !s.isNullOrBlank()
                            sendBtn.isEnabled = ready
                            sendBtn.background = pillBg(if (ready) Color.WHITE else OpenskyTokens.INT_FILL, 999f)
                            sendBtn.setTextColor(if (ready) OpenskyTokens.INT_ON_LIGHT else OpenskyTokens.INT_TEXT_HINT)
                        }
                        override fun afterTextChanged(s: Editable?) {}
                    })
                    buttons.addView(sendBtn)
                    card.addView(buttons)

                    val params = WindowManager.LayoutParams(
                        (resources.displayMetrics.widthPixels * 0.90f).toInt(),
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.CENTER
                        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                    }

                    clarifyView?.let { runCatching { wm.removeView(it) } }
                    clarifyView = card
                    wm.addView(card, params)

                    cont.invokeOnCancellation {
                        val cleanup = {
                            timerAnim.cancel()
                            if (clarifyAnimator === timerAnim) clarifyAnimator = null
                            if (clarifyView === card) {
                                runCatching { wm.removeView(card) }
                                clarifyView = null
                            }
                        }
                        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) cleanup()
                        else android.os.Handler(android.os.Looper.getMainLooper()).post(cleanup)
                    }
                }
            }
        }
    }
}

/**
 * Animated mountain-ridge voice waveform inspired by Opensky's app/wave.js & DESIGN.md.
 */
class VoiceWaveView(context: Context) : View(context) {
    private var phase = 0f
    private var liveAmp = 0.28f
    private var animator: ValueAnimator? = null
    private val wavePath = Path()

    val currentAmplitude: Float get() = liveAmp

    fun setLiveAmplitude(amp: Float) {
        liveAmp = (liveAmp * 0.42f) + (amp.coerceIn(0.12f, 1f) * 0.58f)
        invalidate()
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = OpenskyTokens.INT_ICE
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x5566D7FF
        style = Paint.Style.STROKE
        strokeWidth = 10f
    }

    fun startWave() {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                // Gentle decay toward ambient floor when silent
                liveAmp = (liveAmp * 0.94f).coerceAtLeast(0.18f)
                invalidate()
            }
            start()
        }
    }

    fun stopWave() {
        animator?.cancel()
        animator = null
        liveAmp = 0.28f
    }

    override fun onDetachedFromWindow() {
        stopWave()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val midY = h / 2f
        val ampScale = h * 0.42f * liveAmp.coerceIn(0.16f, 1f)
        wavePath.reset()
        val steps = 36
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = 16f + t * (w - 32f)
            val env = sin(t * Math.PI).toFloat()
            val y = midY + sin(t * 10f + phase) * ampScale * env
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        canvas.drawPath(wavePath, glowPaint)
        canvas.drawPath(wavePath, linePaint)
    }
}

class OverlayCanvasView(context: Context) : View(context) {
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private var numbered: List<NormalizedControl> = emptyList()
    private var labelText: String? = null
    private var labelNx: Int = 500
    private var labelNy: Int = 240
    private var ringNx: Int = -1
    private var ringNy: Int = -1
    private var ringProgress: Float = 0f
    private var ringAnimator: ValueAnimator? = null
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = OpenskyTokens.INT_ICE
        style = Paint.Style.STROKE
        strokeWidth = dpf(2.2f)
    }
    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x3366D7FF
        style = Paint.Style.FILL
    }

    private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22268BFF }
    private val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC66D7FF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dpf(1.2f)
    }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OpenskyTokens.INT_ACCENT }
    private val badgeBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dpf(1.2f)
    }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dpf(11.5f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OpenskyTokens.INT_SURFACE_BOTTOM }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dpf(13f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setNumbers(items: List<NormalizedControl>) {
        numbered = items
        invalidate()
    }

    fun setLabel(text: String, nx: Int, ny: Int) {
        labelText = text
        labelNx = nx
        labelNy = ny
        invalidate()
    }

    fun clearLabel() {
        labelText = null
        invalidate()
    }

    fun showPointerRing(nx: Int, ny: Int) {
        ringNx = nx
        ringNy = ny
        ringAnimator?.cancel()
        ringAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 850L
            addUpdateListener { anim ->
                ringProgress = anim.animatedValue as Float
                if (ringProgress >= 0.99f) {
                    ringNx = -1
                    ringNy = -1
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        ringAnimator?.cancel()
        ringAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val placedBadges = mutableListOf<RectF>()
        val pillH = dpf(19f)
        val badgeRadius = dpf(6f)
        val gap = dpf(2f)
        val fm = badgeText.fontMetrics
        val textBaselineOffset = -(fm.ascent + fm.descent) / 2f

        fun overlapArea(a: RectF, b: RectF): Float {
            val ox = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val oy = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            return if (ox > 0f && oy > 0f) ox * oy else 0f
        }

        numbered.forEachIndexed { idx, ctrl ->
            val l = (ctrl.left * w / 1000.0).toFloat()
            val t = (ctrl.top * h / 1000.0).toFloat()
            val r = ((ctrl.left + ctrl.width) * w / 1000.0).toFloat()
            val b = ((ctrl.top + ctrl.height) * h / 1000.0).toFloat()
            canvas.drawRoundRect(RectF(l, t, r, b), badgeRadius, badgeRadius, boxFill)
            canvas.drawRoundRect(RectF(l, t, r, b), badgeRadius, badgeRadius, boxStroke)

            val num = "${idx + 1}"
            val pillW = maxOf(dpf(20f), badgeText.measureText(num) + dpf(10f))
            val cx = ActionValidator.toPixel(ctrl.centerX, w).toFloat()
            val cy = ActionValidator.toPixel(ctrl.centerY, h).toFloat()
            val candidates = listOf(
                Pair(l, t),
                Pair(r - pillW, t),
                Pair(l, b - pillH),
                Pair(r - pillW, b - pillH),
                Pair(cx - pillW / 2f, cy - pillH / 2f),
                Pair(l, t - pillH - gap),
                Pair(r - pillW, t - pillH - gap),
                Pair(l, b + gap),
                Pair(r + gap, t),
                Pair(l - pillW - gap, t)
            )
            var bestRect: RectF? = null
            var bestPenalty = Float.MAX_VALUE
            for ((candX, candY) in candidates) {
                val bx = candX.coerceIn(2f, (w - pillW - 2f).coerceAtLeast(2f))
                val by = candY.coerceIn(2f, (h - pillH - 2f).coerceAtLeast(2f))
                val rect = RectF(bx, by, bx + pillW, by + pillH)
                var penalty = 0f
                for (prev in placedBadges) penalty += overlapArea(rect, prev)
                if (penalty == 0f) {
                    bestRect = rect
                    break
                }
                if (penalty < bestPenalty) {
                    bestPenalty = penalty
                    bestRect = rect
                }
            }
            val pillRect = bestRect ?: RectF(cx - pillW / 2f, cy - pillH / 2f, cx + pillW / 2f, cy + pillH / 2f)
            placedBadges.add(pillRect)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, badgeBg)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, badgeBorder)
            canvas.drawText(num, pillRect.centerX(), pillRect.centerY() + textBaselineOffset, badgeText)
        }

        if (ringNx in 0..1000 && ringNy in 0..1000) {
            val rx = ActionValidator.toPixel(ringNx, w).toFloat()
            val ry = ActionValidator.toPixel(ringNy, h).toFloat()
            val radius = 24f + ringProgress * 54f
            val alpha = ((1f - ringProgress) * 235).toInt().coerceIn(0, 255)
            ringPaint.alpha = alpha
            ringFill.alpha = (alpha / 3).coerceIn(0, 90)
            canvas.drawCircle(rx, ry, radius, ringFill)
            canvas.drawCircle(rx, ry, radius, ringPaint)
            // Official Opensky Peak Pointer chevron anchored at the tap point
            val peakPath = android.graphics.Path().apply {
                moveTo(rx, ry)
                lineTo(rx - 18f, ry + 34f)
                lineTo(rx, ry + 24f)
                lineTo(rx + 18f, ry + 34f)
                close()
            }
            badgeBg.alpha = alpha
            badgeBorder.alpha = alpha
            canvas.drawPath(peakPath, badgeBg)
            canvas.drawPath(peakPath, badgeBorder)
            badgeBg.alpha = 255
            badgeBorder.alpha = 255
        }

        val lbl = labelText
        if (!lbl.isNullOrBlank()) {
            val cx = ActionValidator.toPixel(labelNx, w).toFloat()
            val cy = ActionValidator.toPixel(labelNy, h).toFloat()
            val tw = labelPaint.measureText(lbl) + 54f
            val rect = RectF(cx - tw / 2f, cy - 46f, cx + tw / 2f, cy + 22f)
            canvas.drawRoundRect(rect, 24f, 24f, labelBg)
            canvas.drawRoundRect(rect, 24f, 24f, boxStroke)
            canvas.drawText(lbl, cx, cy + 2f, labelPaint)
        }
    }
}
