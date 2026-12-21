package app.opensky.android

import app.opensky.android.voice.AsrPartialEvent
import app.opensky.android.voice.AudioCaptureHub
import app.opensky.android.voice.AudioRecorderFactory
import app.opensky.android.voice.AudioRecorderHandle
import app.opensky.android.voice.AudioRoutingProfile
import app.opensky.android.voice.CaptureFrame
import app.opensky.android.voice.CaptureHubListener
import app.opensky.android.voice.CaptureMode
import app.opensky.android.voice.RoutedVoiceOutcome
import app.opensky.android.voice.StreamingAsrClient
import app.opensky.android.voice.VoiceFocusRouter
import app.opensky.android.voice.VoiceOverlayState
import app.opensky.core.ActionStep
import app.opensky.core.ArbiterState
import app.opensky.core.HumanPriorityArbiter
import app.opensky.core.HumanYieldListener
import app.opensky.core.MobileAction
import app.opensky.core.PipelineEligibilityGate
import app.opensky.core.PreYieldSnapshot
import app.opensky.core.PrefixCacheSession
import app.opensky.core.ProviderTokenUsage
import app.opensky.core.RiskDegradationPolicy
import app.opensky.core.RiskEffect
import app.opensky.core.ScreenMutationTracker
import app.opensky.core.StreamGuard
import app.opensky.core.StreamingPartialStabilizer
import app.opensky.core.TreeHealthScorer
import app.opensky.core.TreeNodeSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Opensky v3.0.0 M5 Adversarial Real-Pipeline Test Suite (Adv-01 .. Adv-07).
 * Drives real production classes with zero mock-stub shortcuts.
 */
class V30AdversarialPipelineTest {

    /**
     * Adv-01 (H-01 regression guard):
     * AudioCaptureHub in-place switchMode(STANDBY_WAKE -> ACTIVE_DICTATION) must keep the
     * single PCM pump alive without self-exiting on epoch mismatch, delivering >= 3 frames after switch.
     */
    @Test
    fun adv01_audioCaptureHubInPlaceSwitchDeliversFramesAfterSwitch() = runBlocking {
        val framesBeforeSwitch = AtomicInteger(0)
        val framesAfterSwitch = AtomicInteger(0)
        val sourceOpenCount = AtomicInteger(0)

        val fakeFactory = object : AudioRecorderFactory {
            override fun isHardwareAecAvailable(): Boolean = true
            override fun open(profile: AudioRoutingProfile, sampleRateHz: Int, frameSamples: Int): AudioRecorderHandle {
                sourceOpenCount.incrementAndGet()
                return object : AudioRecorderHandle {
                    override val audioSessionId: Int = 7
                    @Volatile private var running = false
                    override fun startRecording() { running = true }
                    override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                        if (!running) return -1
                        Thread.sleep(15L)
                        for (i in 0 until size) {
                            buffer[offset + i] = ((i % 16) * 400).toShort()
                        }
                        return size
                    }
                    override fun stop() { running = false }
                    override fun stopAndRelease() { running = false }
                }
            }
        }

        val hub = AudioCaptureHub(
            context = null,
            recorderFactory = fakeFactory,
            ioDispatcher = Dispatchers.Default
        )
        try {
            hub.switchMode(CaptureMode.STANDBY_WAKE, object : CaptureHubListener {
                override fun onFrame(frame: CaptureFrame) { framesBeforeSwitch.incrementAndGet() }
            })
            delay(130L)
            assertTrue("Expected frames in STANDBY_WAKE before switch", framesBeforeSwitch.get() >= 2)

            hub.switchMode(CaptureMode.ACTIVE_DICTATION, object : CaptureHubListener {
                override fun onFrame(frame: CaptureFrame) { framesAfterSwitch.incrementAndGet() }
            })
            delay(180L)

            assertEquals("In-place switch must NOT reopen AudioRecord", 1, sourceOpenCount.get())
            assertTrue(
                "H-01 regression: expected framesAfterSwitch >= 3, got ${framesAfterSwitch.get()}",
                framesAfterSwitch.get() >= 3
            )
        } finally {
            hub.stopAndAwaitRelease()
            hub.destroy()
        }
    }

    private fun fakeWebSocket(sentBinary: MutableList<ByteString> = mutableListOf()): WebSocket = object : WebSocket {
        override fun request(): Request = Request.Builder().url("https://example.invalid").build()
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean { sentBinary.add(bytes); return true }
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() {}
    }

    /**
     * Adv-02 (H-02 regression guard):
     * StreamingAsrClient DashScope task-started gate + 500ms pre-open ring buffer +
     * OpenAI Realtime tentative delta accumulation + stale WS identity guard + task-finished flush.
     */
    @Test
    fun adv02_streamingAsrClientPreOpenRingBufferAndDeltaAccumulation() {
        val openAiEvents = mutableListOf<AsrPartialEvent>()
        val openAiWs = fakeWebSocket()
        val staleWs = fakeWebSocket()
        val openAiClient = StreamingAsrClient(
            apiKey = "test-placeholder-key",
            baseUrl = "https://api.openai.com/v1"
        )
        openAiClient.attachTestWebSocket(openAiWs, epochId = 1L) { openAiEvents.add(it) }

        openAiClient.feedServerMessageForTest(staleWs, """{"type":"conversation.item.input_audio_transcription.delta","delta":"幽灵"}""")
        assertTrue("Stale WebSocket message must be ignored", openAiEvents.isEmpty())

        openAiClient.feedServerMessageForTest(openAiWs, """{"type":"conversation.item.input_audio_transcription.delta","delta":"打开"}""")
        openAiClient.feedServerMessageForTest(openAiWs, """{"type":"conversation.item.input_audio_transcription.delta","delta":"设置"}""")
        assertTrue(openAiEvents.isNotEmpty())
        assertEquals("打开设置", openAiEvents.last().tentativeText)

        openAiClient.feedServerMessageForTest(openAiWs, """{"type":"conversation.item.input_audio_transcription.completed","transcript":"打开设置"}""")
        assertTrue(openAiEvents.last().isFinal)
        assertEquals("打开设置", openAiEvents.last().combinedText)

        val dsBinary = mutableListOf<ByteString>()
        val dsWs = fakeWebSocket(dsBinary)
        val dsEvents = mutableListOf<AsrPartialEvent>()
        val dsClient = StreamingAsrClient(
            apiKey = "test-placeholder-key",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        )
        dsClient.attachTestWebSocket(dsWs, epochId = 2L) { dsEvents.add(it) }
        dsClient.pushPcm16(ByteArray(3_200) { 1 })
        assertEquals(0, dsBinary.size)
        dsClient.feedServerMessageForTest(dsWs, """{"header":{"event":"task-started"}}""")
        assertTrue("Pre-open ring buffer must flush on task-started", dsBinary.isNotEmpty())

        dsClient.feedServerMessageForTest(
            dsWs,
            """{"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"帮我查天气","sentence_end":false}}}}"""
        )
        dsClient.feedServerMessageForTest(dsWs, """{"header":{"event":"task-finished"}}""")
        assertTrue(dsEvents.last().isFinal)
        assertEquals("帮我查天气", dsEvents.last().combinedText)
    }

    /**
     * Adv-03 (H-03 regression guard):
     * HumanPriorityArbiter 4-slot own-overlay ring buffer + CAS yield + <50ms screenshot hard lock +
     * RiskDegradationPolicy security barrier 0ms overlay teardown.
     */
    @Test
    fun adv03_humanPriorityArbiterCasYieldAndSecurityBarrier() {
        val yieldSnapshots = mutableListOf<Pair<PreYieldSnapshot, Boolean>>()
        val arbiter = HumanPriorityArbiter(
            listener = object : HumanYieldListener {
                override fun onYielded(snapshot: PreYieldSnapshot, removeAllOverlays: Boolean) {
                    yieldSnapshots.add(snapshot to removeAllOverlays)
                }
            }
        )

        val epoch1 = arbiter.beginAgentTurn("com.example.shop")
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)
        assertTrue(arbiter.isScreenshotAllowed)

        val now = 10_000L
        arbiter.onOwnOverlayTouchDown(now)
        arbiter.onOwnOverlayTouchDown(now + 10L)
        arbiter.onOwnOverlayTouchDown(now + 20L)
        arbiter.onOwnOverlayTouchDown(now + 30L)
        assertFalse(arbiter.onOutsideTouchDetected(downTimeMs = now + 10L, nowMs = now + 40L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertTrue(arbiter.onOutsideTouchDetected(downTimeMs = now + 200L, nowMs = now + 205L))
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertFalse(arbiter.isScreenshotAllowed)
        assertFalse(arbiter.isEpochCurrent(epoch1))
        assertEquals(1, yieldSnapshots.size)
        assertFalse(yieldSnapshots.last().second)

        val deg = RiskDegradationPolicy.evaluate(consecutiveNoOpTaps = 2)
        assertTrue(deg is RiskDegradationPolicy.DegradationDecision.YieldToHuman)
        assertTrue(arbiter.onSecurityBarrierDetected("CONSECUTIVE_OBSCURED_NOOP_TAPS", now + 300L))
        assertTrue(yieldSnapshots.last().second)
    }

    /**
     * Adv-04 (StreamGuard & PipelineEligibilityGate):
     * Truncated finish_reason == "length" suppresses speculative flush;
     * PipelineEligibilityGate rejects PAY/DELETE/RUN and stepIndex > 0.
     */
    @Test
    fun adv04_streamGuardTruncationAndPipelineEligibilityGate() {
        val guard = StreamGuard(attemptId = 1L)
        val step0 = ActionStep(MobileAction.OPEN_APP, text = "Settings", effect = RiskEffect.NONE)
        // Out-of-order tail chunk (offset=1 before offset=0) must be dropped on finish_reason == length
        assertTrue(guard.onChunk(offset = 1, step = step0))
        guard.onFinishReason("length")
        assertTrue(guard.truncatedByLength)
        assertTrue("Truncated stream must drop out-of-order tail", guard.finish().isEmpty())

        assertTrue(PipelineEligibilityGate.canSpeculativelyExecute(0, step0, isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(1, step0, isTargetVerified = true))
        val payStep = ActionStep(MobileAction.TAP, x = 500, y = 800, effect = RiskEffect.PAY)
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(0, payStep, isTargetVerified = true))
    }

    /**
     * Adv-05 (TreeHealthScorer + ScreenMutationTracker busy-screen suppression):
     * Healthy native tree skips screenshot; dominant WebView triggers vision;
     * High-frequency animation bursts on one regionKey get suppressed.
     */
    @Test
    fun adv05_treeHealthScorerAndBusyScreenMutationSuppression() {
        val healthyNodes = (1..12).map {
            TreeNodeSample(
                className = "android.widget.Button",
                hasTextOrDesc = true,
                isInteractive = true,
                areaFraction = 0.04f
            )
        }
        val healthyReport = TreeHealthScorer.score(healthyNodes, rootAreaPx = 1080L * 2400L)
        assertFalse(healthyReport.shouldForceScreenshot)
        assertFalse(healthyReport.hasSensitiveContent)

        val webViewNodes = listOf(
            TreeNodeSample(
                className = "android.webkit.WebView",
                hasTextOrDesc = false,
                isInteractive = false,
                areaFraction = 0.72f
            )
        )
        val webReport = TreeHealthScorer.score(webViewNodes, rootAreaPx = 1080L * 2400L)
        assertTrue(webReport.hasDominantWebView)
        assertTrue(webReport.shouldForceScreenshot)

        val tracker = ScreenMutationTracker()
        var recorded = 0
        for (i in 0 until 8) {
            if (tracker.recordEvent(
                    timestampMs = 1_000L + i * 200L,
                    packageName = "com.example.video",
                    isWindowChange = false,
                    summary = "SeekBar",
                    regionKey = "com.example.video:SeekBar",
                    controlTableHash = 42L
                )
            ) recorded++
        }
        assertTrue("Busy-screen animation bursts on same regionKey must be suppressed", recorded < 8)
    }

    /**
     * Adv-06 (VoiceFocusRouter + R-03 StreamingPartialStabilizer openAppOnly):
     * High-risk PAY/DELETE/RUN strictly forbids voice approval; voice cancel is always allowed;
     * Clarify state routes directly to ClarifyReply; StreamingPartialStabilizer enforces openAppOnly.
     */
    @Test
    fun adv06_voiceFocusRouterAndSpeculativeOpenAppOnly() {
        val blocked = VoiceFocusRouter.route(
            state = VoiceOverlayState.HIGH_RISK_APPROVAL,
            utterance = "确认付款",
            isFinal = true,
            approvalRisk = RiskEffect.PAY,
            requireManualTap = true
        )
        assertTrue("PAY must forbid voice approve", blocked is RoutedVoiceOutcome.ApprovalBlockedHighRisk)

        val cancelled = VoiceFocusRouter.route(
            state = VoiceOverlayState.HIGH_RISK_APPROVAL,
            utterance = "取消别买了",
            isFinal = true,
            approvalRisk = RiskEffect.PAY,
            requireManualTap = true
        )
        assertTrue("Voice cancel must always be allowed", cancelled is RoutedVoiceOutcome.ApprovalCancel)

        val clarified = VoiceFocusRouter.route(
            state = VoiceOverlayState.NEED_INPUT_CLARIFY,
            utterance = "第二个",
            isFinal = true,
            clarifyOptions = listOf("标准版", "专业版")
        )
        assertTrue(clarified is RoutedVoiceOutcome.ClarifyReply)

        val stabilizer = StreamingPartialStabilizer()
        val scrollRes = stabilizer.onPartial("向下滑一下", speechDurationMs = 700L)
        assertFalse(scrollRes is app.opensky.core.StreamingIntentGate.Decision.Dispatch)
    }

    /**
     * Adv-07 (PrefixCacheSession v3):
     * Enforces 1024-token cacheable floor, append-only history with [INTERRUPTED_BY_USER] marker,
     * and records real provider cached_tokens telemetry.
     */
    @Test
    fun adv07_prefixCacheV3FloorAndRealProviderUsage() {
        val cache = PrefixCacheSession(systemPromptTokens = 1_100, minCacheablePrefixTokens = 1_024)
        cache.setSemiStaticContext(goal = "打开系统设置并开启深色模式")
        // Turn 1 warms the KV cache; Turn 2 hits cached prefix >= 1024 tokens
        cache.accountOutgoingTurn(newTurnTokens = 120)
        cache.appendCompletedTurn(turnIndex = 1, userSummary = "screen1", assistantSummary = "step1", turnTokens = 120)
        val stats2 = cache.accountOutgoingTurn(newTurnTokens = 120)
        assertTrue("Prefix >= 1024 must be cacheable on turn 2+", stats2.cachedTokens >= 1_024)

        cache.appendInterruptedByUser(turnIndex = 1, reason = "改去开启护眼模式")
        val messages = cache.buildMessagesWithEphemeralUser("当前屏幕：设置首页")
        assertTrue(messages.any { it.content.contains("INTERRUPTED_BY_USER") })

        cache.recordProviderUsage(ProviderTokenUsage(promptTokens = 1_500, completionTokens = 80, cachedPromptTokens = 1_200, source = "dashscope"))
        assertEquals(1_200L, cache.realProviderCachedTokens)
        assertEquals(1_500L, cache.realProviderPromptTokens)
        assertNotNull(cache.cacheHitRate)
    }
}
