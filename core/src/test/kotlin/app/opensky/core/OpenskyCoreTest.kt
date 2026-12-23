package app.opensky.core

import org.junit.Assert.*
import org.junit.Test

class OpenskyCoreTest {

    @Test
    fun localRouterHandlesAtomicCommandsWithoutSwallowingMultiStepGoals() {
        var now = 1000L
        val router = LocalCommandRouter(clockMs = { now })

        // Atomic commands succeed locally
        val s1 = router.route("向下滚动")
        assertEquals(MobileAction.SCROLL, s1?.action)
        assertEquals(600, s1?.dy)
        router.recordCompleted(s1!!)

        now += 4000L
        val s2 = router.route("再滚动一点")
        assertEquals(MobileAction.SCROLL, s2?.action)
        assertEquals(220, s2?.dy)

        assertEquals(MobileAction.OPEN_APP, router.route("打开微信")?.action)
        assertEquals("微信", router.route("打开微信")?.text)
        assertEquals(MobileAction.CLICK_CONTROL, router.route("点击 蓝牙")?.action)
        assertEquals("蓝牙", router.route("点击 蓝牙")?.text)

        // Multi-step goals MUST return null so they go to the AI Agent
        assertNull(router.route("打开淘宝搜一下蓝牙耳机"))
        assertNull(router.route("打开设置然后关闭蓝牙"))
        assertNull(router.route("帮我打开微信给张三发消息"))
        assertNull(router.route("点击蓝牙然后开启设备"))
    }

    @Test
    fun fullAutoModeAllowsNormalActionsButStillBlocksPayAndDelete() {
        val sendStep = ActionStep(MobileAction.TAP, x = 500, y = 500, effect = RiskEffect.SEND)
        assertFalse(RiskClassifier.assess(sendStep, "发送", ApprovalMode.FULL_AUTO).requiresApproval)
        assertTrue(RiskClassifier.assess(sendStep, "发送", ApprovalMode.BALANCED).requiresApproval)

        val payStep = ActionStep(MobileAction.TAP, x = 500, y = 500)
        val payAssessment = RiskClassifier.assess(payStep, "立即支付 ¥99", ApprovalMode.FULL_AUTO)
        assertEquals(RiskEffect.PAY, payAssessment.effect)
        assertTrue(payAssessment.requiresApproval)

        val delStep = ActionStep(MobileAction.TAP, x = 500, y = 500)
        assertTrue(RiskClassifier.assess(delStep, "彻底删除", ApprovalMode.FULL_AUTO).requiresApproval)

        val tapNormal = ActionStep(MobileAction.TAP, x = 500, y = 500)
        assertFalse(RiskClassifier.assess(tapNormal, "搜索", ApprovalMode.FULL_AUTO).requiresApproval)
        assertTrue(RiskClassifier.assess(tapNormal, "搜索", ApprovalMode.STRICT).requiresApproval)
    }

    @Test
    fun zoomMapperValidatesRegionsAndMapsCropPointsBackToFullScreen() {
        assertTrue(ZoomMapper.isValidRegion(ZoomRegion(400, 300, 200, 150)))
        assertFalse(ZoomMapper.isValidRegion(ZoomRegion(900, 300, 200, 150))) // x+w > 1000
        assertFalse(ZoomMapper.isValidRegion(ZoomRegion(100, 100, 5, 100)))   // w < 10
        assertFalse(ZoomMapper.isValidRegion(ZoomRegion(100, 100, 600, 100))) // w > 500

        val crop = ZoomRegion(400, 200, 200, 200)
        val (fx, fy) = ZoomMapper.mapPointToFullScreen(500, 500, crop)
        assertEquals(500, fx)
        assertEquals(300, fy)

        val mapped = ZoomMapper.mapStepToFullScreen(ActionStep(MobileAction.TAP, x = 0, y = 1000), crop)
        assertEquals(400, mapped.x)
        assertEquals(399, mapped.y)
    }

    @Test
    fun conversationMemoryTracksHistoryAndDetectsPureFollowUps() {
        val mem = ConversationMemory(maxTurns = 4)
        assertFalse(mem.isPureConversationFollowUp("刚才你说了什么"))
        mem.recordUser("今天天气怎么样")
        mem.recordAssistant("今天晴转多云，22度。")

        assertTrue(mem.isPureConversationFollowUp("刚才你说了什么"))
        assertTrue(mem.isPureConversationFollowUp("What was your last answer?"))
        assertFalse(mem.isPureConversationFollowUp("点击屏幕上的搜索按钮"))
        assertFalse(mem.isPureConversationFollowUp("打开微信"))
    }

    @Test
    fun actionGuardDetectsRepeatedNoOpLoops() {
        val guard = ActionGuard()
        val tap = listOf(ActionStep(MobileAction.TAP, x = 500, y = 500))
        val hint1 = guard.recordAndCheck(tap, beforeHash = 12345L, afterHash = 12345L)
        assertNotNull(hint1)
        val hint2 = guard.recordAndCheck(tap, beforeHash = 12345L, afterHash = 12345L)
        assertTrue(hint2!!.contains("WARNING"))
    }

    @Test
    fun workflowEngineParsesChineseAndEnglishCommandsAndBindsVariables() {
        val engine = WorkflowEngine()
        val saveCmd = engine.parseCommand("保存工作流 搜商品：打开 淘宝；等待；输入 {{query}}")
        assertEquals(WorkflowCommandKind.SAVE, saveCmd?.kind)
        assertEquals("搜商品", saveCmd?.name)
        assertEquals(3, saveCmd?.steps?.size)

        val runCmd = engine.parseCommand("运行工作流 搜商品 query=蓝牙耳机")
        assertEquals(WorkflowCommandKind.RUN, runCmd?.kind)
        assertEquals("搜商品", runCmd?.name)
        assertEquals("蓝牙耳机", runCmd?.params?.get("query"))

        val compiled = engine.compile(saveCmd!!.steps)
        val bound = engine.bind(compiled, runCmd!!.params)
        assertEquals("蓝牙耳机", bound[2].localStep?.text)

        assertEquals(WorkflowCommandKind.LIST, engine.parseCommand("查看工作流")?.kind)
        assertEquals(WorkflowCommandKind.DELETE, engine.parseCommand("删除工作流 搜商品")?.kind)
    }

    @Test
    fun controlNormalizerSanitizesSecretsAndNormalizesBounds() {
        val raw = listOf(
            RawControl("1", "edittext", "sk-secret1234567890", 100, 200, 900, 320, clickable = true),
            RawControl("2", "button", "搜索蓝牙耳机", 100, 400, 500, 500, clickable = true)
        )
        val normalized = ControlNormalizer.normalize(raw, screenWidth = 1000, screenHeight = 2000)
        assertEquals(1, normalized.size)
        assertEquals("搜索蓝牙耳机", normalized[0].name)
        assertEquals(300, normalized[0].centerX)
        assertEquals(225, normalized[0].centerY)
    }

    @Test
    fun chineseAppLabelsPricesAndClippedBoundsSurviveNormalization() {
        val raw = listOf(
            RawControl("1", "container", "蓝牙耳机 ¥199 已售123456\u200B", -10, 100, 950, 260, clickable = true),
            RawControl("2", "edittext", "搜索商品", 50, 40, 900, 110, clickable = true),
            RawControl("3", "button", "sk-live-secret999999", 50, 300, 300, 380, clickable = true),
            RawControl("4", "textview", "验证码：482910", 50, 400, 400, 460, clickable = false)
        )
        val normalized = ControlNormalizer.normalize(raw, screenWidth = 1000, screenHeight = 2000)
        assertEquals(2, normalized.size)
        assertEquals("蓝牙耳机 ¥199 已售123456", normalized[0].name)
        assertEquals("搜索商品", normalized[1].name)
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", ProviderPreset.BAILIAN.baseUrl)
        assertEquals("qwen3.8-flash", ProviderPreset.BAILIAN.defaultModel)
    }

    @Test
    fun localRouterHandlesExtendedChineseShortcuts() {
        val router = LocalCommandRouter()
        assertEquals("back", router.route("返回上一页")?.text)
        assertEquals(MobileAction.SWIPE, router.route("下拉刷新")?.action)
        assertEquals("enter", router.route("回车")?.text)
        assertEquals(MobileAction.TYPE, router.route("清空输入框")?.action)
        assertEquals(2, router.route("点第二个")?.number)
    }

    @Test
    fun approvalNeverSkipsEvenPayPrompts() {
        val payStep = ActionStep(MobileAction.CLICK_CONTROL, text = "立即支付")
        val res = RiskClassifier.assess(payStep, targetLabel = "立即支付", approvalMode = ApprovalMode.NEVER)
        assertEquals(RiskEffect.PAY, res.effect)
        assertFalse(res.requiresApproval)
    }

    @Test
    fun actionGuardDetectsStuckScreenViaUiFingerprint() {
        val guard = ActionGuard()
        val steps = listOf(ActionStep(MobileAction.TAP, x = 500, y = 500))
        val first = guard.recordAndCheck(steps, beforeHash = 0L, afterHash = 0L, beforeUiFp = 12345L, afterUiFp = 12345L)
        assertNotNull(first)
        val second = guard.recordAndCheck(steps, beforeHash = 0L, afterHash = 0L, beforeUiFp = 12345L, afterUiFp = 12345L)
        assertNotNull(second)
        assertTrue(second!!.contains("WARNING"))
    }

    @Test
    fun routerHandlesVolumeAndMediaControls() {
        val router = LocalCommandRouter()
        assertEquals("volume_up", router.route("调大音量")?.text)
        assertEquals("volume_up", router.route("声音大一点")?.text)
        assertEquals("volume_down", router.route("声音小点")?.text)
        assertEquals("volume_mute", router.route("静音")?.text)
        assertEquals("volume_unmute", router.route("取消静音")?.text)
        assertEquals("volume_max", router.route("最大音量")?.text)
        val setStep = router.route("把音量调到50%")
        assertEquals("volume_set", setStep?.text)
        assertEquals(50, setStep?.number)
        assertEquals("volume_set", router.route("volume 30%")?.text)
        assertEquals(30, router.route("volume 30%")?.number)
        assertEquals("media_play_pause", router.route("暂停播放")?.text)
        assertEquals("media_next", router.route("下一首")?.text)
        assertEquals("media_prev", router.route("上一首")?.text)
    }

    @Test
    fun voiceReplyModeDefaultsToOff() {
        assertEquals(VoiceReplyMode.OFF, VoiceReplyMode.fromWire(null))
        assertEquals(VoiceReplyMode.OFF, VoiceReplyMode.fromWire("unknown"))
        assertEquals(VoiceReplyMode.VOICE_INPUT_ONLY, VoiceReplyMode.fromWire("voice_only"))
        assertEquals(VoiceReplyMode.ALWAYS, VoiceReplyMode.fromWire("always"))
    }

    @Test
    fun islandDisplayModeDefaultsToAuto() {
        assertEquals(IslandDisplayMode.AUTO, IslandDisplayMode.fromWire(null))
        assertEquals(IslandDisplayMode.TOP_ISLAND, IslandDisplayMode.fromWire("top_island"))
        assertEquals(IslandDisplayMode.EDGE_ORB, IslandDisplayMode.fromWire("edge_orb"))
    }

    @Test
    fun normalizerKeepsIconOnlyClickablesAndBoostsSkipAds() {
        val raw = listOf(
            RawControl(id = "icon1", role = "button", name = "", left = 10, top = 10, right = 80, bottom = 80, clickable = true),
            RawControl(id = "skip1", role = "button", name = "跳过广告", left = 800, top = 40, right = 980, bottom = 110, clickable = true)
        )
        val norm = ControlNormalizer.normalize(raw, 1080, 2400)
        assertEquals(2, norm.size)
        val ranked = ControlNormalizer.selectNumbered(norm)
        assertEquals("skip1", ranked.first().id)
    }

    @Test
    fun routerHandlesSettingsAndWebSearchShortcuts() {
        val router = LocalCommandRouter()
        assertEquals("open_wifi_settings", router.route("打开WiFi设置")?.text)
        assertEquals("open_bluetooth_settings", router.route("打开蓝牙设置")?.text)
        assertEquals("open_display_settings", router.route("亮度设置")?.text)
        assertEquals("open_sound_settings", router.route("声音设置")?.text)
        assertEquals("open_battery_settings", router.route("省电设置")?.text)
        assertEquals("web_search:天气", router.route("搜一下 天气")?.text)
    }

    @Test
    fun routesBrightnessCommandsLocally() {
        val router = LocalCommandRouter()
        assertEquals("brightness_up", router.route("调亮屏幕")?.text)
        assertEquals("brightness_down", router.route("屏幕暗一点")?.text)
        assertEquals("brightness_max", router.route("亮度拉满")?.text)
        assertEquals("brightness_min", router.route("亮度调到最低")?.text)
        val setStep = router.route("把屏幕亮度调到 65%")
        assertEquals("brightness_set", setStep?.text)
        assertEquals(65, setStep?.number)
        val enStep = router.route("set brightness to 40%")
        assertEquals("brightness_set", enStep?.text)
        assertEquals(40, enStep?.number)
    }

    @Test
    fun workflowSupportsMultiWordParamsAndInlineTemplateVars() {
        val engine = WorkflowEngine()
        val parsed = engine.parseCommand("运行工作流 点饮品 drink=珍珠奶茶 少冰 cup=\"大杯去冰\"")
        assertNotNull(parsed)
        assertEquals(WorkflowCommandKind.RUN, parsed!!.kind)
        assertEquals("点饮品", parsed.name)
        assertEquals("珍珠奶茶 少冰", parsed.params["drink"])
        assertEquals("大杯去冰", parsed.params["cup"])

        val compiled = engine.compile(listOf("click 搜索", "输入 {{drink}} {{cup}}", "wait for {{drink}}"))
        val bound = engine.bind(compiled, parsed.params)
        assertEquals("珍珠奶茶 少冰 大杯去冰", bound[1].localStep?.text)
        assertEquals("珍珠奶茶 少冰", bound[2].targetText)
    }

    @Test
    fun riskClassifierCoversExpandedChineseAndEnglishHighRiskTerms() {
        assertTrue(RiskClassifier.isHighRisk("免密支付 ¥88"))
        assertTrue(RiskClassifier.isHighRisk("提交订单"))
        assertTrue(RiskClassifier.isHighRisk("清空聊天记录"))
        assertTrue(RiskClassifier.isHighRisk("注销账号"))
        assertTrue(RiskClassifier.isHighRisk("Factory Reset"))
        assertTrue(RiskClassifier.isHighRisk("允许所有权限"))
        assertFalse(RiskClassifier.isHighRisk("搜索歌曲"))
    }

    @Test
    fun routesFlashlightScreenshotLockAndQuickSettingsLocally() {
        val router = LocalCommandRouter()
        assertEquals("flashlight_on", router.route("打开手电筒")?.text)
        assertEquals("flashlight_off", router.route("关手电筒")?.text)
        assertEquals("take_screenshot", router.route("截屏")?.text)
        assertEquals("lock_screen", router.route("锁屏")?.text)
        assertEquals("quick_settings", router.route("打开控制中心")?.text)
    }

    @Test
    fun routesClipboardCopyAndClearLocally() {
        val router = LocalCommandRouter()
        assertEquals("clipboard_copy:Hello Opensky", router.route("复制 Hello Opensky")?.text)
        assertEquals("clipboard_copy:123456", router.route("copy 123456")?.text)
        assertEquals("clipboard_clear", router.route("清空剪贴板")?.text)
    }

    @Test
    fun actionGuardEscalatesOnConsecutiveStagnantTurnsEvenWhenCoordsDrift() {
        val guard = ActionGuard()
        val h1 = guard.recordAndCheck(listOf(ActionStep(MobileAction.TAP, x = 500, y = 500)), 999L, 999L)
        assertNotNull(h1)
        assertEquals(1, guard.stagnantStreak)
        guard.recordAndCheck(listOf(ActionStep(MobileAction.TAP, x = 510, y = 505)), 999L, 999L)
        assertEquals(2, guard.stagnantStreak)
        val h3 = guard.recordAndCheck(listOf(ActionStep(MobileAction.TAP, x = 520, y = 510)), 999L, 999L)
        assertNotNull(h3)
        assertTrue(h3!!.contains("CRITICAL LOOP DETECTED"))
        assertEquals(3, guard.stagnantStreak)
        // Screen changes -> streak resets
        val h4 = guard.recordAndCheck(listOf(ActionStep(MobileAction.SCROLL, dy = 600)), 999L, 1234L)
        assertNull(h4)
        assertEquals(0, guard.stagnantStreak)
    }

    @Test
    fun routesNaturalVolumeAndBrightnessComplaintsWithoutMaxingOut() {
        val router = LocalCommandRouter()
        assertEquals("volume_up", router.route("音量太小了")?.text)
        assertEquals("volume_up", router.route("Sora，声音太小了")?.text)
        assertEquals("volume_up", router.route("听不清")?.text)
        assertEquals("volume_down", router.route("音量太大了")?.text)
        assertEquals("volume_down", router.route("太吵了")?.text)
        assertEquals("brightness_up", router.route("屏幕太暗了")?.text)
        assertEquals("brightness_down", router.route("屏幕太亮了")?.text)
    }

    @Test
    fun wakeWordMatcherExtractsCommandAndFiltersAmbientChatter() {
        val hit1 = WakeWordMatcher.match("Sora，音量太小了")
        assertTrue(hit1.matched)
        assertEquals("音量太小了", hit1.command)

        val hit2 = WakeWordMatcher.match("hey opensky 打开设置")
        assertTrue(hit2.matched)
        assertEquals("打开设置", hit2.command)

        val wakeOnly = WakeWordMatcher.match("Sora")
        assertTrue(wakeOnly.matched)
        assertEquals("", wakeOnly.command)

        val chatter = WakeWordMatcher.match("今天晚饭吃什么好呢", allowWithoutWakeWord = false)
        assertFalse(chatter.matched)

        val followUp = WakeWordMatcher.match("再大一点", allowWithoutWakeWord = true)
        assertTrue(followUp.matched)
        assertEquals("再大一点", followUp.command)
    }

    @Test
    fun taskMemoryPersistsNotesPlanStatusAndBoundedLedgerAcrossApps() {
        val mem = TaskMemory(maxLedgerSize = 3)
        mem.addNote("手机型号：Xiaomi 15 Ultra")
        mem.addNote("手机型号：Xiaomi 15 Ultra") // deduplicated
        mem.addNote("系统版本：HyperOS 4.0")
        mem.updatePlanStatus("1/3 已读取关于本机，下一步打开小米笔记写入")
        mem.recordTurn(1, "打开关于本机 -> ok", "com.android.settings")
        mem.recordTurn(2, "向下滚动 -> ok", "com.android.settings")
        mem.recordTurn(3, "打开小米笔记 -> ok", "com.miui.notes")
        mem.recordTurn(4, "点击新建 -> ok", "com.miui.notes")

        assertEquals(2, mem.allNotes().size)
        assertEquals(3, mem.allLedger().size) // capped to last 3
        val prompt = mem.formatForPrompt()
        assertTrue(prompt.contains("Xiaomi 15 Ultra"))
        assertTrue(prompt.contains("HyperOS 4.0"))
        assertTrue(prompt.contains("1/3 已读取关于本机"))
        assertFalse(prompt.contains("T1["))
        assertTrue(prompt.contains("T4[notes]:"))
    }

    @Test
    fun deepLinkRouterBlocksFragileThirdPartySchemesAndAllowsStandardUrls() {
        // v2.3.0: Private third-party search schemes are intentionally disabled to prevent broken H5 jumps
        assertNull(DeepLinkRouter.resolve("taobao_search:蓝牙耳机"))
        assertNull(DeepLinkRouter.resolve("bilibili_search:小米澎湃OS"))
        assertNull(DeepLinkRouter.resolve("xhs_search:北京攻略"))
        assertNull(DeepLinkRouter.resolve("meituan_search:奶茶"))

        val url = DeepLinkRouter.resolve("open_url:https://hyperos.mi.com/")
        assertNotNull(url)
        assertEquals("https://hyperos.mi.com/", url!!.uri)

        assertNull(DeepLinkRouter.resolve("unknown_action:foo"))
        assertNull(DeepLinkRouter.resolve("open_url:   "))
    }

    @Test
    fun controlNormalizerCapsAt32PreservesNavLabelsAndHitsBoundary1000() {
        assertEquals(32, ControlNormalizer.MAX_HINTS)
        // Legitimate UI navigation buttons must NOT be over-redacted
        assertEquals("Forgot password", ControlNormalizer.cleanName("Forgot password"))
        assertEquals("API Key 设置", ControlNormalizer.cleanName("API Key 设置"))
        // Actual credential values & OTP codes MUST still be redacted
        assertEquals("", ControlNormalizer.cleanName("api_key: rc-000000001111111122222222"))
        assertEquals("", ControlNormalizer.cleanName("验证码: 839201"))

        val edgeCtrl = NormalizedControl("c1", "button", "发送", 900.0, 900.0, 100.0, 100.0, 950, 950)
        assertNotNull(ControlNormalizer.hit(listOf(edgeCtrl), 1000, 1000))
        assertNotNull(ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 65)))
        assertNull(ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 64)))
        assertNull(ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 32)))
    }

    @Test
    fun actionGuardDetectsAbabOscillationAndIndependentUiStagnation() {
        val guard = ActionGuard()
        val a = listOf(ActionStep(MobileAction.TAP, x = 200, y = 400))
        val b = listOf(ActionStep(MobileAction.TAP, x = 800, y = 400))

        // Real visual frame change on WebView/Canvas overrides stale container UI fingerprint -> allowed
        val hVisual = guard.recordAndCheck(a, beforeHash = 100L, afterHash = 101L, beforeUiFp = 555L, afterUiFp = 555L)
        assertNull(hVisual)
        // When frameHash is unavailable (0L) and UI fingerprint stays identical -> flagged as stagnant
        val h1 = guard.recordAndCheck(a, beforeHash = 0L, afterHash = 0L, beforeUiFp = 555L, afterUiFp = 555L)
        assertNotNull(h1)

        // A -> B -> A -> B oscillation even when screen hashes toggle between two states
        guard.reset()
        guard.recordAndCheck(a, beforeHash = 1L, afterHash = 2L, beforeUiFp = 10L, afterUiFp = 20L)
        guard.recordAndCheck(b, beforeHash = 2L, afterHash = 1L, beforeUiFp = 20L, afterUiFp = 10L)
        guard.recordAndCheck(a, beforeHash = 1L, afterHash = 2L, beforeUiFp = 10L, afterUiFp = 20L)
        val osc = guard.recordAndCheck(b, beforeHash = 2L, afterHash = 1L, beforeUiFp = 20L, afterUiFp = 10L)
        assertNotNull(osc)
        assertTrue(osc!!.contains("OSCILLATION"))
    }
}
