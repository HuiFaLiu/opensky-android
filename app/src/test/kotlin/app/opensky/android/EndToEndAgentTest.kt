package app.opensky.android

import android.content.Context
import org.robolectric.RuntimeEnvironment
import app.opensky.core.ApprovalMode
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import app.opensky.core.ProviderPreset
import app.opensky.core.RiskEffect
import app.opensky.core.SavedWorkflow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EndToEndAgentTest {

    private class FakeOverlayCallbacks : OverlayCallbacks {
        var lastStatus: String = ""
        var lastCard: ResponseCardState? = null
        var lastLabel: Triple<String, Int, Int>? = null
        var lastRing: Pair<Int, Int>? = null
        override fun updateStatus(message: String, isWorking: Boolean) { lastStatus = message }
        override fun showResponseCard(card: ResponseCardState) { lastCard = card }
        override fun clearResponseCard() { lastCard = null }
        override fun showNumberBadges(controls: List<NormalizedControl>) {}
        override fun hideNumberBadges() {}
        override fun showVisualLabel(text: String, nx: Int, ny: Int) { lastLabel = Triple(text, nx, ny) }
        override fun showPointerRing(nx: Int, ny: Int) { lastRing = nx to ny }
        override suspend fun <T> withBarHiddenIfOverlapping(nx: Int, ny: Int, block: suspend () -> T): T = block()
        override suspend fun requestApproval(title: String, detail: String, risk: RiskEffect, requireManualTap: Boolean): Boolean = true
    }

    @Test
    fun mainActivityLaunchesCleanlyWithComposeUI() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun prefsStoreDefaultsToFullAutoAndPersistsWorkflowsAndPresets() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PrefsStore(ctx)
        assertEquals(ApprovalMode.FULL_AUTO, prefs.approvalMode)
        assertEquals(app.opensky.core.VoiceReplyMode.OFF, prefs.voiceReplyMode)
        assertFalse(prefs.ttsEnabled)
        assertTrue(prefs.getWorkflows().isNotEmpty())

        prefs.applyPreset(ProviderPreset.DEEPSEEK)
        assertEquals("https://api.deepseek.com/v1", prefs.apiBaseUrl)
        assertEquals("deepseek4.1-flash-1214", prefs.modelName)

        prefs.upsertWorkflow(SavedWorkflow("测试流", listOf("回桌面", "等待")))
        assertTrue(prefs.getWorkflows().any { it.name == "测试流" })
        assertTrue(prefs.deleteWorkflow("测试流"))
        assertFalse(prefs.getWorkflows().any { it.name == "测试流" })
    }

    @Test
    fun orchestratorHandlesLocalLabelAndWorkflowManagementCommands() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PrefsStore(ctx)
        val callbacks = FakeOverlayCallbacks()
        val orchestrator = AgentOrchestrator(prefs, VisionAiClient(prefs), callbacks)

        orchestrator.handleInput("标注 顶部搜索栏")
        assertEquals("顶部搜索栏", callbacks.lastLabel?.first)
        assertEquals("极速本地直达", callbacks.lastCard?.routeBadge)

        orchestrator.handleInput("保存工作流 测试宏：显示编号；等待；隐藏编号")
        assertEquals("保存成功", callbacks.lastCard?.title)
        assertTrue(prefs.getWorkflows().any { it.name == "测试宏" })

        orchestrator.handleInput("查看工作流")
        assertTrue(callbacks.lastCard?.body?.contains("测试宏") == true)

        orchestrator.handleInput("删除工作流 测试宏")
        assertFalse(prefs.getWorkflows().any { it.name == "测试宏" })
    }

    @Test
    fun geminiLiveWireProtocolMatchesOpenskySpec() {
        val setup = GeminiLiveClient.buildSetupJson("gemini-2.5-flash-native-audio-preview-09-2025", "偏好中文", "handle_123")
        val inner = setup.getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-09-2025", inner.getString("model"))
        assertEquals(GeminiLiveClient.DEFAULT_SILENCE_DURATION_MS, inner.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection").getInt("silenceDurationMs"))
        assertEquals("handle_123", inner.getJSONObject("sessionResumption").getString("handle"))
        val decl = inner.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0)
        assertEquals("mobile_action", decl.getString("name"))
        assertEquals("NON_BLOCKING", decl.getString("behavior"))

        val audio = GeminiLiveClient.buildAudioChunkJson("AAAA")
        assertEquals("audio/pcm;rate=16000", audio.getJSONObject("realtimeInput").getJSONObject("audio").getString("mimeType"))

        val toolResp = GeminiLiveClient.buildToolResponseJson("c1", "mobile_action", "ok", "JPEGDATA", finished = false)
        val fr = toolResp.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("c1", fr.getString("id"))
        assertEquals("JPEGDATA", fr.getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData").getString("data"))
    }

    @Test
    fun visionClientParsesZoomAndMultiStepPlansAndDetectsGeminiKey() {
        val ctx = RuntimeEnvironment.getApplication()
        val client = VisionAiClient(PrefsStore(ctx))

        assertTrue(client.isGeminiNative("AIzaSyDummyKey12345", "https://api.openai.com/v1"))
        assertFalse(client.isGeminiNative("sk-proj-12345", "https://api.openai.com/v1"))

        val zoomJson = """
        {
          "choices": [{
            "message": {
              "content": "放大查看右上角小图标",
              "tool_calls": [{
                "function": {
                  "name": "mobile_action",
                  "arguments": "{\"steps\":[{\"action\":\"zoom\",\"x\":700,\"y\":50,\"w\":250,\"h\":200,\"effect\":\"none\"}]}"
                }
              }]
            }
          }]
        }
        """.trimIndent()
        val parsed = client.parseOpenAiResponse(zoomJson)
        assertFalse(parsed.isDone)
        assertEquals(1, parsed.steps.size)
        assertEquals(MobileAction.ZOOM, parsed.steps[0].action)
        assertEquals(250, parsed.steps[0].w)
        assertEquals(200, parsed.steps[0].h)
    }

    @Test
    fun bailianPayloadDisablesThinkingAndStreamsSseAndEncodesWav() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PrefsStore(ctx)
        prefs.applyPreset(ProviderPreset.BAILIAN)
        prefs.fastNoThinking = true
        val client = VisionAiClient(prefs)

        val payload = client.buildOpenAiPayload(
            baseUrl = prefs.apiBaseUrl,
            model = "qwen3.8-flash",
            systemPrompt = "sys",
            userPrompt = "打开淘宝搜耳机",
            screenshotBase64 = "AAAA",
            conversationHistory = emptyList(),
            stream = true
        )
        assertEquals(true, payload.getBoolean("stream"))
        assertEquals(false, payload.getBoolean("enable_thinking"))
        assertEquals(false, payload.getBoolean("vl_high_resolution_images"))
        assertEquals(false, payload.getBoolean("parallel_tool_calls"))

        // Verify SSE streaming assembler merges chunked tool_calls & exits early on finish_reason
        val sse = VisionAiClient.SseStreamAssembler()
        assertFalse(sse.feedLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"mobile_action","arguments":"{\"steps\":[{\"action\":\"open_app\","}}]}}]}"""))
        assertFalse(sse.feedLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"text\":\"淘宝\"}]}"}}]}}]}"""))
        assertTrue(sse.feedLine("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""))
        val plan = sse.finish()
        assertEquals(1, plan.steps.size)
        assertEquals(MobileAction.OPEN_APP, plan.steps[0].action)
        assertEquals("淘宝", plan.steps[0].text)

        // Verify 44-byte RIFF/WAVE header & DashScope qwen3-asr-flash payload
        val wav = VoiceInputManager.encodePcm16ToWav(ByteArray(3200), sampleRate = 16000)
        assertEquals(3244, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))

        val asr = VisionAiClient.buildDashScopeAsrPayload("UklGRg==")
        assertEquals("qwen3-asr-flash", asr.getString("model"))
        assertTrue(asr.getJSONObject("asr_options").getBoolean("enable_itn"))
    }

    @Test
    fun dashScopeOmniAsrFallbackPayloadIsValid() {
        val omni = VisionAiClient.buildDashScopeOmniAsrPayload("UklGRg==")
        assertEquals("qwen3.8-omni-flash", omni.getString("model"))
        assertEquals("none", omni.getString("reasoning_effort"))
    }

    @Test
    fun visionClientInjectsInstalledAppsIntoPrompt() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PrefsStore(ctx)
        prefs.applyPreset(ProviderPreset.BAILIAN)
        val client = VisionAiClient(prefs)
        val payload = client.buildOpenAiPayload(
            baseUrl = prefs.apiBaseUrl,
            model = "qwen3.8-flash",
            systemPrompt = "sys",
            userPrompt = "Installed apps on this phone: 网易云音乐, 哔哩哔哩, 微信",
            screenshotBase64 = null,
            conversationHistory = emptyList(),
            stream = true
        )
        val userMsg = payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(userMsg.contains("网易云音乐"))
        assertFalse(userMsg.contains("QQ音乐"))
    }

    @Test
    fun somRendererAnnotatesCopyWithoutMutatingSource() {
        val src = android.graphics.Bitmap.createBitmap(720, 1280, android.graphics.Bitmap.Config.ARGB_8888)
        src.eraseColor(android.graphics.Color.BLACK)
        assertNull(SoMRenderer.annotateCopy(src, emptyList()))

        val controls = listOf(
            NormalizedControl(id = "c1", role = "edittext", name = "搜索", left = 100.0, top = 80.0, width = 800.0, height = 80.0, centerX = 500, centerY = 120),
            NormalizedControl(id = "c2", role = "button", name = "确认", left = 300.0, top = 760.0, width = 400.0, height = 80.0, centerX = 500, centerY = 800)
        )
        val annotated = SoMRenderer.annotateCopy(src, controls)
        assertNotNull(annotated)
        assertNotSame(src, annotated)
        assertEquals(720, annotated!!.width)
        assertEquals(1280, annotated.height)
        assertEquals(android.graphics.Color.BLACK, src.getPixel(80, 110))
        annotated.recycle()
        src.recycle()
    }

    @Test
    fun adaptiveThinkEnablesHighResAndLightThinkingOnStuckGuard() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PrefsStore(ctx)
        prefs.applyPreset(ProviderPreset.BAILIAN)
        prefs.fastNoThinking = true
        val client = VisionAiClient(prefs)

        val normal = client.buildOpenAiPayload(
            baseUrl = prefs.apiBaseUrl,
            model = "qwen3.8-flash",
            systemPrompt = "sys",
            userPrompt = "点击搜索",
            screenshotBase64 = "AAAA",
            conversationHistory = emptyList(),
            stream = true,
            adaptiveThink = false
        )
        assertEquals(false, normal.getBoolean("enable_thinking"))
        assertEquals(false, normal.getBoolean("vl_high_resolution_images"))
        val normalImg = normal.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1)
        assertEquals(320000, normalImg.getInt("max_pixels"))
        assertEquals("auto", normalImg.getJSONObject("image_url").getString("detail"))

        val stuck = client.buildOpenAiPayload(
            baseUrl = prefs.apiBaseUrl,
            model = "qwen3.8-flash",
            systemPrompt = "sys",
            userPrompt = "点击搜索",
            screenshotBase64 = "AAAA",
            conversationHistory = emptyList(),
            stream = true,
            adaptiveThink = true,
            executionTier = app.opensky.core.ExecutionTier.TIER_3_RECOVERY
        )
        assertEquals(true, stuck.optBoolean("enable_thinking", true))
        assertEquals(true, stuck.getBoolean("vl_high_resolution_images"))
        val stuckImg = stuck.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1)
        assertEquals("high", stuckImg.getJSONObject("image_url").getString("detail"))
    }

    @Test
    fun cutoutDetectorComputesIslandMorphLandscapeFallbackAndOffsets() {
        val portraitCutout = CutoutInfo(
            rect = android.graphics.Rect(500, 12, 580, 92),
            position = CutoutPosition.CENTER,
            safeInsetTop = 104,
            screenWidth = 1080,
            screenHeight = 2400,
            isEstimated = false
        )
        val idle = CutoutDetector.computeIslandRect(
            portraitCutout, app.opensky.core.IslandDisplayMode.AUTO, IslandVisualState.IDLE, density = 3f
        )
        val active = CutoutDetector.computeIslandRect(
            portraitCutout, app.opensky.core.IslandDisplayMode.AUTO, IslandVisualState.ACTIVE_STEP, density = 3f
        )
        val toast = CutoutDetector.computeIslandRect(
            portraitCutout, app.opensky.core.IslandDisplayMode.AUTO, IslandVisualState.RESULT_TOAST, density = 3f
        )
        assertTrue(idle.useIsland)
        assertTrue(idle.cutoutGapPx > 0)
        assertTrue(idle.drawerAnchorY >= idle.y + idle.height)
        assertTrue(active.width > idle.width)
        assertTrue(toast.width >= active.width)

        val shifted = CutoutDetector.computeIslandRect(
            portraitCutout, app.opensky.core.IslandDisplayMode.AUTO, IslandVisualState.IDLE, density = 3f, offsetX = 40, offsetY = 20
        )
        assertEquals(idle.x + 40, shifted.x)
        assertEquals(idle.y + 20, shifted.y)

        // Landscape in AUTO mode should gracefully switch to edge orb
        val landscapeCutout = CutoutInfo(
            rect = android.graphics.Rect(),
            position = CutoutPosition.NONE,
            safeInsetTop = 72,
            screenWidth = 2400,
            screenHeight = 1080,
            isEstimated = false
        )
        val landscape = CutoutDetector.computeIslandRect(
            landscapeCutout, app.opensky.core.IslandDisplayMode.AUTO, IslandVisualState.IDLE, density = 3f
        )
        assertFalse(landscape.useIsland)

        // Verify PrefsStore persists & clamps X/Y offsets
        val prefs = PrefsStore(RuntimeEnvironment.getApplication())
        prefs.islandOffsetX = 999
        prefs.islandOffsetY = -999
        assertEquals(120, prefs.islandOffsetX)
        assertEquals(-60, prefs.islandOffsetY)
    }

    @Test
    fun oemPermissionHelperDetectsMajorChineseRoms() {
        assertTrue(OemPermissionHelper.detectOemProfile("Xiaomi", "Redmi").romName.contains("澎湃"))
        assertTrue(OemPermissionHelper.detectOemProfile("OPPO", "OnePlus").romName.contains("ColorOS"))
        assertTrue(OemPermissionHelper.detectOemProfile("vivo", "iQOO").romName.contains("OriginOS"))
        assertTrue(OemPermissionHelper.detectOemProfile("HONOR", "HONOR").romName.contains("MagicOS"))
        assertEquals("标准 Android", OemPermissionHelper.detectOemProfile("Google", "Pixel").romName)
    }

    @Test
    fun accessibilityAppScoringAvoidsShortQueryFalsePositives() {
        assertEquals(100, OpenskyAccessibilityService.scoreAppMatch("网易云音乐", "com.netease.cloudmusic", listOf("网易云音乐")))
        assertTrue(OpenskyAccessibilityService.scoreAppMatch("网易云音乐", "com.netease.cloudmusic", listOf("网易云")) >= 75)
        assertEquals(-1, OpenskyAccessibilityService.scoreAppMatch("计算器", "com.android.calculator2", listOf("a")))
        assertEquals(-1, OpenskyAccessibilityService.scoreAppMatch("系统设置", "com.android.settings", listOf("an")))
    }

    @Test
    fun voiceWaveViewTracksLiveAmplitudeAndOverlayRunningStateFlowDefaultsFalse() {
        val ctx = RuntimeEnvironment.getApplication()
        val wave = app.opensky.android.overlay.CompactVoiceWaveView(ctx)
        val initial = wave.currentAmplitude
        wave.setLiveAmplitude(1.0f)
        assertTrue(wave.currentAmplitude > initial)
        assertTrue(wave.currentAmplitude <= 1.0f)
        wave.setLiveAmplitude(-5.0f)
        assertTrue(wave.currentAmplitude >= 0.12f)
        assertFalse(OverlayService.isRunning)
    }

    @Test
    fun geminiLiveReconnectBackoffAndResumeHandleSetup() {
        assertEquals(1200L, GeminiLiveClient.computeReconnectDelayMs(1))
        assertEquals(2400L, GeminiLiveClient.computeReconnectDelayMs(2))
        assertEquals(4800L, GeminiLiveClient.computeReconnectDelayMs(3))
        assertEquals(8000L, GeminiLiveClient.computeReconnectDelayMs(5))

        val setup = GeminiLiveClient.buildSetupJson(
            model = "gemini-2.5-flash-native-audio-preview-09-2025",
            preferences = "简洁回复",
            resumeHandle = "resume_tok_99"
        )
        assertEquals(
            "resume_tok_99",
            setup.getJSONObject("setup").getJSONObject("sessionResumption").getString("handle")
        )
    }

    @Test
    fun prefsStorePersistsDeduplicatedCommandHistoryWithCap() {
        val prefs = PrefsStore(RuntimeEnvironment.getApplication())
        prefs.clearCommandHistory()
        prefs.recordCommandHistory("调大音量", maxSize = 3)
        prefs.recordCommandHistory("打开设置", maxSize = 3)
        prefs.recordCommandHistory("调大音量", maxSize = 3)
        prefs.recordCommandHistory("显示编号", maxSize = 3)
        prefs.recordCommandHistory("向下滚动", maxSize = 3)
        val hist = prefs.getCommandHistory()
        assertEquals(listOf("向下滚动", "显示编号", "调大音量"), hist)
    }

    @Test
    fun visionClientClassifiesTransientRetryableHttpCodes() {
        assertTrue(VisionAiClient.isRetryableHttpCode(429))
        assertTrue(VisionAiClient.isRetryableHttpCode(502))
        assertTrue(VisionAiClient.isRetryableHttpCode(503))
        assertTrue(VisionAiClient.isRetryableHttpCode(504))
        assertFalse(VisionAiClient.isRetryableHttpCode(400))
        assertFalse(VisionAiClient.isRetryableHttpCode(401))
        assertFalse(VisionAiClient.isRetryableHttpCode(200))
    }

    @Test
    fun hyperIslandFocusParamJsonFollowsHyperOsSchemaAndByteLimit() {
        val jsonStr = HyperIslandNotifier.buildFocusParamJson(
            title = "Sora · 3/25",
            content = "正在点击搜索框并输入关键词",
            step = 3,
            totalSteps = 25,
            isCompleted = false
        )
        assertTrue(jsonStr.toByteArray(Charsets.UTF_8).size < HyperIslandNotifier.MAX_FOCUS_PARAM_BYTES)
        val root = org.json.JSONObject(jsonStr)
        val v2 = root.getJSONObject("param_v2")
        assertEquals("opensky_agent", v2.getString("business"))
        assertEquals(false, v2.getBoolean("cancel"))
        assertTrue(v2.has("param_island"))
        assertEquals(12, v2.getJSONObject("progressInfo").getInt("progress"))

        val doneStr = HyperIslandNotifier.buildFocusParamJson(
            title = "任务已完成",
            content = "已调大媒体音量",
            isCompleted = true
        )
        val doneV2 = org.json.JSONObject(doneStr).getJSONObject("param_v2")
        assertEquals(5, doneV2.getJSONObject("param_island").getInt("islandTimeout"))
    }

    @Test
    fun prefsStoreSupportsExpandedMaxStepsUpTo50AndAlwaysReadyVoice() {
        val prefs = PrefsStore(RuntimeEnvironment.getApplication())
        assertEquals(40, prefs.maxAgentTurns)
        prefs.maxAgentTurns = 50
        assertEquals(50, prefs.maxAgentTurns)
        prefs.maxAgentTurns = 999
        assertEquals(100, prefs.maxAgentTurns)
        prefs.maxAgentTurns = 1
        assertEquals(5, prefs.maxAgentTurns)

        prefs.alwaysReadyVoice = true
        prefs.wakeWord = "Sora"
        assertTrue(prefs.alwaysReadyVoice)
        assertEquals("Sora", prefs.wakeWord)
    }

    @Test
    fun visionClientExtractsWorkingMemoryNoteAndPlanStatusAndDefaultsThinkingOn() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PrefsStore(ctx)
        assertTrue(prefs.fastNoThinking) // v2.3.0 default enables low-latency no-thinking with adaptive fallback on stuck turns

        val client = VisionAiClient(prefs)
        val json = """
        {
          "choices": [{
            "message": {
              "content": "已读取本机参数，准备打开笔记保存",
              "tool_calls": [{
                "function": {
                  "name": "mobile_action",
                  "arguments": "{\"note\":\"设备：Xiaomi 15 / HyperOS 4.0\",\"plan_status\":\"2/4 正在打开小米笔记\",\"steps\":[{\"action\":\"open_app\",\"text\":\"笔记\"}]}"
                }
              }]
            }
          }]
        }
        """.trimIndent()
        val parsed = client.parseOpenAiResponse(json)
        assertEquals("设备：Xiaomi 15 / HyperOS 4.0", parsed.note)
        assertEquals("2/4 正在打开小米笔记", parsed.planStatus)
        assertEquals(1, parsed.steps.size)
        assertEquals(MobileAction.OPEN_APP, parsed.steps[0].action)

        val sse = VisionAiClient.SseStreamAssembler()
        sse.feedLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"mobile_action","arguments":"{\"note\":\"价格 ¥199\",\"plan_status\":\"1/3\",\"steps\":[{\"action\":\"system_action\",\"text\":\"web_search:耳机\"}]}"}}]}}]}""")
        sse.feedLine("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")
        val streamed = sse.finish()
        assertEquals("价格 ¥199", streamed.note)
        assertEquals("1/3", streamed.planStatus)
        assertEquals("web_search:耳机", streamed.steps[0].text)
    }

    @Test
    fun parseStepsArrayHandlesQwenTapWithNumberAndMiniCpmArrayCoords() {
        val arr = org.json.JSONArray(
            """[
              {"action":"tap","number":1},
              {"action":"tap","x":[500,105]},
              {"action":"click","coordinate":[320,640]},
              {"action":"type","number":2,"text":"Xiaomi 15 Ultra"}
            ]"""
        )
        val steps = GeminiLiveClient.parseStepsArray(arr)
        assertEquals(4, steps.size)
        // Qwen4 quirk: tap(number=1) coerced to CLICK_NUMBER
        assertEquals(MobileAction.CLICK_NUMBER, steps[0].action)
        assertEquals(1, steps[0].number)
        // MiniCPM-V quirk: x=[500, 105] parsed cleanly
        assertEquals(MobileAction.TAP, steps[1].action)
        assertEquals(500, steps[1].x)
        assertEquals(105, steps[1].y)
        // Generic alias click + coordinate array
        assertEquals(MobileAction.TAP, steps[2].action)
        assertEquals(320, steps[2].x)
        assertEquals(640, steps[2].y)
        // Gemma-4 quirk: type preserves number=2 for target EditText focusing
        assertEquals(MobileAction.TYPE, steps[3].action)
        assertEquals(2, steps[3].number)
        assertEquals("Xiaomi 15 Ultra", steps[3].text)
    }

    @Test
    fun visionClientParsesRateLimitRetryAfterAndHyperIslandBuildsPromotedExtras() {
        assertEquals(12, VisionAiClient.parseRetryAfterSeconds("12", null))
        assertEquals(52, VisionAiClient.parseRetryAfterSeconds(null, "Rate limit exceeded. Please retry in 51 seconds."))
        assertEquals(31, VisionAiClient.parseRetryAfterSeconds(null, "请求过多，请 30 秒后重试"))
        assertNull(VisionAiClient.parseRetryAfterSeconds(null, "unknown error"))

        val extras = HyperIslandNotifier.buildPromotedExtras(
            shortCriticalText = HyperIslandNotifier.buildShortCriticalText(3, 25, isCompleted = false)
        )
        assertTrue(extras.getBoolean(HyperIslandNotifier.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertEquals("3/25", extras.getCharSequence(HyperIslandNotifier.EXTRA_SHORT_CRITICAL_TEXT).toString())

        val prefs = PrefsStore(RuntimeEnvironment.getApplication())
        assertTrue(prefs.ambientGlowEnabled)
        prefs.ambientGlowEnabled = false
        assertFalse(prefs.ambientGlowEnabled)
    }

    @Test
    fun v230DefaultsEnableFastNoThinkingAndSuppressFloatWhenIslandVisible() {
        val prefs = PrefsStore(RuntimeEnvironment.getApplication())
        assertTrue(prefs.fastNoThinking)
        val json = HyperIslandNotifier.buildFocusParamJson(
            title = "Sora · 2/10",
            content = "点击 搜索",
            step = 2,
            totalSteps = 10,
            enableFloat = false
        )
        assertTrue(json.contains("\"enableFloat\":false"))
    }

    @Test
    fun voiceOutputManagerTrimsSentencesAndHandlesNullSafeCooldown() {
        val vo = VoiceOutputManager(RuntimeEnvironment.getApplication())
        assertFalse(vo.isSpeakingOrCoolingDown())
        val longText = "已完成您的第一步操作。接下来将继续打开设置页面确认开关状态，请稍候片刻。" + "补充说明内容".repeat(35)
        val trimmed = vo.trimToSentence(longText, maxLen = 40)
        assertTrue(trimmed.length <= 40)
        assertTrue(trimmed.endsWith("。"))
        vo.stop()
        assertTrue(vo.isSpeakingOrCoolingDown(cooldownMs = 5000L))
        vo.shutdown()
    }

    @Test
    fun visionClientSetsAdaptiveMaxTokensAndHandlesEmptyChoicesSafely() {
        val prefs = PrefsStore(RuntimeEnvironment.getApplication())
        val client = VisionAiClient(prefs)
        val fastPayload = client.buildOpenAiPayload(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen3.5-flash",
            systemPrompt = "sys",
            userPrompt = "usr",
            screenshotBase64 = null,
            conversationHistory = emptyList(),
            stream = true,
            adaptiveThink = false,
            profile = app.opensky.core.PerceptionProfile.FAST
        )
        assertEquals(1024, fastPayload.getInt("max_tokens"))

        val recPayload = client.buildOpenAiPayload(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen3.5-flash",
            systemPrompt = "sys",
            userPrompt = "usr",
            screenshotBase64 = null,
            conversationHistory = emptyList(),
            stream = true,
            adaptiveThink = true,
            profile = app.opensky.core.PerceptionProfile.RECOVERY
        )
        assertEquals(4096, recPayload.getInt("max_tokens"))

        val emptyRes = client.parseOpenAiResponse("""{"choices":[]}""")
        assertTrue(emptyRes.steps.isEmpty())
        assertFalse(emptyRes.isDone)
    }

    @Test
    fun sseStreamAssemblerFlagsLengthAndTruncatedToolJson() {
        val truncated = VisionAiClient.SseStreamAssembler()
        assertFalse(truncated.feedLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"mobile_action","arguments":"{\"steps\":[{\"action\":\"click_number\""}}]}}]}"""))
        assertTrue(truncated.feedLine("""data: {"choices":[{"delta":{},"finish_reason":"length"}]}"""))
        val res = truncated.finish()
        assertTrue(res.truncatedToolJson)
        assertTrue(res.steps.isEmpty())

        val valid = VisionAiClient.SseStreamAssembler()
        assertFalse(valid.feedLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"mobile_action","arguments":"{\"steps\":[{\"action\":\"system_action\",\"text\":\"back\"}]}"}}]}}]}"""))
        assertTrue(valid.feedLine("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""))
        val okRes = valid.finish()
        assertFalse(okRes.truncatedToolJson)
        assertEquals(1, okRes.steps.size)
        assertEquals(MobileAction.SYSTEM_ACTION, okRes.steps[0].action)
        assertEquals("back", okRes.steps[0].text)

        val previews = mutableListOf<app.opensky.core.ActionStep>()
        val live = VisionAiClient.SseStreamAssembler(onStepPreview = { previews.add(it) })
        assertFalse(live.feedLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"mobile_action","arguments":"{\"steps\":[{\"action\":\"click_number\",\"number\":3},"}}]}}]}"""))
        assertEquals(1, previews.size)
        assertEquals(MobileAction.CLICK_NUMBER, previews[0].action)
        assertEquals(3, previews[0].number)
    }
}
