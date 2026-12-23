package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproducible Android GUI Agent Benchmark Suite (pure-JVM, deterministic).
 * Inspired by AndroidWorld / MobileWorld / Mobile-Bench-v2 / A3.
 *
 * Runs identical simulated multi-step environments under:
 *   A. Baseline (v2.3.0 Fixed FAST tier: 32 controls, 360 chars, thinking OFF)
 *   B. Candidate (v2.7.0 Adaptive Tiering: FAST / DETAILED / RECOVERY + State Oscillation + App-Exit Guard)
 *
 * Verifies Pareto improvement: higher Success Rate & Recovery Rate without inflating routine-task token cost.
 */
class OpenskyBenchmarkTest {

    @Test
    fun adaptiveTierControllerEscalatesAndCoolsDownCleanly() {
        val ctrl = AdaptiveTierController()

        // Routine clean screen -> FAST
        val fast = ctrl.selectTier(TierSignals(turnIndex = 1, maxTurns = 10, rawControlCount = 18))
        assertEquals(PerceptionTier.FAST, fast.profile.tier)

        // Dense UI (>40 controls) -> DETAILED (high res + 48 controls, Qwen thinking still OFF)
        val dense = ctrl.selectTier(TierSignals(turnIndex = 2, maxTurns = 10, rawControlCount = 52))
        assertEquals(PerceptionTier.DETAILED, dense.profile.tier)
        assertFalse(dense.profile.enableThinking)
        assertEquals(48, dense.profile.maxControls)

        // Stagnant streak >= 2 -> RECOVERY (full 64 controls + thinking ON)
        val rec = ctrl.selectTier(TierSignals(turnIndex = 3, maxTurns = 10, stagnantStreak = 2, rawControlCount = 20))
        assertEquals(PerceptionTier.RECOVERY, rec.profile.tier)
        assertTrue(rec.profile.enableThinking)
        assertEquals(64, rec.profile.maxControls)

        // Post-recovery hysteresis -> 1 turn of DETAILED before returning to FAST
        val cooldown = ctrl.selectTier(TierSignals(turnIndex = 4, maxTurns = 10, rawControlCount = 18))
        assertEquals(PerceptionTier.DETAILED, cooldown.profile.tier)
        assertEquals("post_recovery_cooldown", cooldown.reason)

        // Back to FAST once recovered
        val backToFast = ctrl.selectTier(TierSignals(turnIndex = 5, maxTurns = 10, rawControlCount = 18))
        assertEquals(PerceptionTier.FAST, backToFast.profile.tier)

        // Immediate RECOVERY on state oscillation or unexpected app exit
        val osc = ctrl.selectTier(TierSignals(turnIndex = 6, maxTurns = 10, loopDetected = true))
        assertEquals(PerceptionTier.RECOVERY, osc.profile.tier)
        assertTrue(osc.reason.orEmpty().contains("oscillation"))

        val exit = ctrl.selectTier(TierSignals(turnIndex = 7, maxTurns = 10, unexpectedAppExit = true))
        assertEquals(PerceptionTier.RECOVERY, exit.profile.tier)
        assertTrue(exit.reason.orEmpty().contains("app_exit"))
    }

    @Test
    fun uiSettlePolicyBalancesQuiescenceAndNoOpFastFail() {
        val tapCfg = UiSettlePolicy.forAction(MobileAction.TAP, isDeepLinkOrNav = false, isLastInBatch = true)
        assertTrue(tapCfg.requiredStablePolls >= 2)
        assertTrue(tapCfg.noChangeTimeoutMs < tapCfg.maxSettleMs)

        val openAppCfg = UiSettlePolicy.forAction(MobileAction.OPEN_APP, isDeepLinkOrNav = true, isLastInBatch = true)
        assertTrue(openAppCfg.maxSettleMs >= 2_000L)
        assertTrue(openAppCfg.noChangeTimeoutMs <= 1_500L)

        val waitCfg = UiSettlePolicy.forAction(MobileAction.WAIT, isDeepLinkOrNav = false, isLastInBatch = true)
        assertEquals(0L, waitCfg.maxSettleMs)
    }

    @Test
    fun actionValidatorAllowsDetailedAndRecoveryClickNumbersUpTo64() {
        assertEquals(null, ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
        assertEquals(null, ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 48)))
        assertEquals(null, ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 64)))
        assertNotNull(ActionValidator.validate(ActionStep(MobileAction.CLICK_NUMBER, number = 65)))
    }

    @Test
    fun popupSafetyClassifierAllowsBenignAdsAndBlocksUnsafeContexts() {
        assertEquals(PopupDismissDecision.SAFE_SPLASH_SKIP, PopupSafetyClassifier.classify("跳过 3s"))
        assertEquals(PopupDismissDecision.SAFE_SPLASH_SKIP, PopupSafetyClassifier.classify("Skip Ad"))
        assertEquals(PopupDismissDecision.SAFE_BENIGN_MODAL, PopupSafetyClassifier.classify("暂不更新", "发现新版本 v9.2"))
        assertEquals(PopupDismissDecision.SAFE_BENIGN_MODAL, PopupSafetyClassifier.classify("Maybe later", "Rate our app"))

        // Hard safety gate: NEVER dismiss when payment / 2FA / delete / permission appears in surrounding text
        assertEquals(PopupDismissDecision.BLOCKED_UNSAFE_CONTEXT, PopupSafetyClassifier.classify("跳过", "请输入手机验证码完成登录"))
        assertEquals(PopupDismissDecision.BLOCKED_UNSAFE_CONTEXT, PopupSafetyClassifier.classify("我知道了", "确认支付 ¥299.00"))
        assertEquals(PopupDismissDecision.BLOCKED_UNSAFE_CONTEXT, PopupSafetyClassifier.classify("暂不开启", "是否允许访问位置权限"))
        assertEquals(PopupDismissDecision.BLOCKED_UNSAFE_CONTEXT, PopupSafetyClassifier.classify("删除账号"))
        assertFalse(PopupSafetyClassifier.isSafeToAutoDismiss("跳过", "Delete your account permanently?"))
        assertTrue(PopupSafetyClassifier.isSafeToAutoDismiss("暂不更新", "体验全新版本功能"))
    }

    @Test
    fun actionGuardFlagsBottomAndTopOfListOnFirstStagnantScroll() {
        val guard = ActionGuard()
        val downHint = guard.recordAndCheck(
            steps = listOf(ActionStep(MobileAction.SCROLL, dy = 600)),
            beforeHash = 100L, afterHash = 100L, beforeUiFp = 200L, afterUiFp = 200L
        )
        assertNotNull(downHint)
        assertTrue(downHint!!.startsWith("BOTTOM_OF_LIST:"))

        guard.reset()
        val upHint = guard.recordAndCheck(
            steps = listOf(ActionStep(MobileAction.SCROLL, dy = -600)),
            beforeHash = 100L, afterHash = 100L, beforeUiFp = 200L, afterUiFp = 200L
        )
        assertNotNull(upHint)
        assertTrue(upHint!!.startsWith("TOP_OF_LIST:"))
    }

    @Test
    fun actionGuardDetectsPeriod2AndPeriod3StateOscillation() {
        val guard = ActionGuard()
        // Period-2 state oscillation: A(10) -> B(20) -> A(10) -> B(20) with distinct actions each turn
        val v1 = guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)), 10L, 20L, 100L, 200L, "com.demo", "com.demo")
        assertEquals(GuardKind.NONE, v1.kind)
        val v2 = guard.evaluate(listOf(ActionStep(MobileAction.SYSTEM_ACTION, text = "back")), 20L, 10L, 200L, 100L, "com.demo", "com.demo")
        assertEquals(GuardKind.NONE, v2.kind)
        val v3 = guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 2)), 10L, 20L, 100L, 200L, "com.demo", "com.demo")
        assertEquals(GuardKind.OSCILLATION_LOOP, v3.kind)
        assertTrue(v3.requiresRecovery)
        assertEquals(0, guard.stagnantStreak)

        // Period-3 state cycle: A(1) -> B(2) -> C(3) -> A(1) -> B(2) -> C(3)
        guard.reset()
        guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)), 1L, 2L, 11L, 22L, "com.demo", "com.demo")
        guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 2)), 2L, 3L, 22L, 33L, "com.demo", "com.demo")
        guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 3)), 3L, 1L, 33L, 11L, "com.demo", "com.demo")
        guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 4)), 1L, 2L, 11L, 22L, "com.demo", "com.demo")
        val p3 = guard.evaluate(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 5)), 2L, 3L, 22L, 33L, "com.demo", "com.demo")
        assertEquals(GuardKind.OSCILLATION_LOOP, p3.kind)
        assertTrue(p3.requiresRecovery)
    }

    @Test
    fun actionGuardDetectsUnexpectedAppExitToLauncherOnlyWhenNotIntentional() {
        val guard = ActionGuard()
        // Unexpected exit after TAP -> UNEXPECTED_APP_EXIT
        val crash = guard.evaluate(
            steps = listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)),
            beforeHash = 10L, afterHash = 99L,
            beforeUiFp = 100L, afterUiFp = 999L,
            beforePkg = "com.demo.notes",
            afterPkg = "com.android.launcher",
            isLauncherAfter = true
        )
        assertEquals(GuardKind.UNEXPECTED_APP_EXIT, crash.kind)
        assertTrue(crash.requiresRecovery)
        assertTrue(crash.message.orEmpty().contains("UNEXPECTED_APP_EXIT"))

        // Intentional HOME action -> NOT an unexpected app exit
        guard.reset()
        val home = guard.evaluate(
            steps = listOf(ActionStep(MobileAction.SYSTEM_ACTION, text = "home")),
            beforeHash = 10L, afterHash = 99L,
            beforeUiFp = 100L, afterUiFp = 999L,
            beforePkg = "com.demo.notes",
            afterPkg = "com.android.launcher",
            isLauncherAfter = true
        )
        assertEquals(GuardKind.NONE, home.kind)
    }

    @Test
    fun uiDiffSummarizesPackageSwitchStateFlipsAndControlDelta() {
        val before = listOf(
            NormalizedControl("1", "switch", "夜间护眼", 100.0, 200.0, 200.0, 60.0, 200, 230, checked = false),
            NormalizedControl("2", "button", "保存", 100.0, 800.0, 200.0, 60.0, 200, 830, enabled = false),
            NormalizedControl("3", "button", "跳过广告", 800.0, 50.0, 120.0, 50.0, 860, 75)
        )
        val after = listOf(
            NormalizedControl("1", "switch", "夜间护眼", 100.0, 200.0, 200.0, 60.0, 200, 230, checked = true),
            NormalizedControl("2", "button", "保存", 100.0, 800.0, 200.0, 60.0, 200, 830, enabled = true),
            NormalizedControl("4", "textview", "已就绪", 100.0, 400.0, 200.0, 50.0, 200, 425, clickable = false)
        )
        val diff = UiDiff.summarize("com.demo.settings", before, "com.demo.settings", after)
        assertTrue(diff.contains("夜间护眼:off->on"))
        assertTrue(diff.contains("保存:dis->en"))
        assertTrue(diff.contains("+[已就绪]"))
        assertTrue(diff.contains("-[跳过广告]"))
        assertTrue(diff.length <= 120)
    }

    @Test
    fun taskMemoryUpsertsKeyValueAndProtectsUserReplyFromEviction() {
        val mem = TaskMemory(maxNotes = 4)
        mem.addNote("user_reply=静音模式")
        mem.addNote("price=299")
        mem.addNote("store=A店")
        mem.addNote("price=259") // in-place upsert should replace 299 instead of taking a 2nd slot
        mem.addNote("coupon=满200减30")
        mem.addNote("eta=明日达") // triggers eviction: should evict store=A店, NOT user_reply=静音模式

        val notes = mem.allNotes()
        assertEquals(4, notes.size)
        assertTrue(notes.any { it == "user_reply=静音模式" })
        assertTrue(notes.any { it == "price=259" })
        assertFalse(notes.any { it == "price=299" })
        assertFalse(notes.any { it == "store=A店" })
    }

    @Test
    fun prefixCacheSessionHitsCacheAndCompactsLocallyAt85PercentWithoutLlm() {
        // Sub-check A: prefix < 1024 tokens MUST NOT claim cache hits
        val tiny = PrefixCacheSession(maxContextTokens = 4_000, systemPromptTokens = 200)
        assertEquals(0, tiny.accountOutgoingTurn(200).cachedTokens)
        tiny.appendCompletedTurn(1, "T1", "open_app", 220)
        assertEquals("Prefix < 1024 tokens must report 0 cached", 0, tiny.accountOutgoingTurn(200).cachedTokens)

        // Sub-check B: prefix >= 1024 tokens hits cache and compacts locally at 85%->50%
        val cache = PrefixCacheSession(maxContextTokens = 2_000, highWaterRatio = 0.85, targetRatio = 0.50, systemPromptTokens = 1_100)
        val t1 = cache.accountOutgoingTurn(200)
        assertEquals(0, t1.cachedTokens)
        assertEquals(1_300, t1.uncachedTokens)
        assertFalse(cache.appendCompletedTurn(1, "T1", "open_app", 220))

        val t2 = cache.accountOutgoingTurn(200)
        assertEquals(1_320, t2.cachedTokens)
        assertEquals(200, t2.uncachedTokens)
        assertTrue(t2.effectiveBilledTokens < t2.cachedTokens + t2.uncachedTokens)
        assertFalse(cache.appendCompletedTurn(2, "T2", "click_number 1", 220))

        // Turn 3: crosses 1700 high-water (1100 + 220*3 = 1760) -> local 85%->50% compaction triggers!
        cache.accountOutgoingTurn(200)
        val compacted = cache.appendCompletedTurn(3, "T3", "type query", 220)
        assertTrue("Should compact locally at >=85% context", compacted)
        assertEquals(1, cache.compactionCount)
        assertTrue(cache.currentPrefixTokens < 1_700)
        assertTrue(cache.cacheHitRate > 0.30)
        assertTrue(cache.toConversationTurns().any { it.content.contains("Prior compacted trajectory") })
    }

    @Test
    fun staleFrameGuardInterceptsAsyncPopupAndAllowsGlobalActions() {
        val tapSteps = listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1))
        val fresh = StaleFrameGuard.check("com.demo.shop", 100L, "com.demo.shop", 100L, tapSteps)
        assertFalse(fresh.isStale)

        val mutated = StaleFrameGuard.check("com.demo.shop", 100L, "com.demo.shop", 999L, tapSteps)
        assertTrue(mutated.isStale)
        assertEquals(StaleFrameStatus.STALE_UI_MUTATED, mutated.status)

        val switched = StaleFrameGuard.check("com.demo.shop", 100L, "com.android.launcher", 999L, tapSteps)
        assertTrue(switched.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, switched.status)

        // Global action (OPEN_APP / BACK) is never blocked by stale frame
        val global = StaleFrameGuard.check("com.demo.shop", 100L, "com.android.launcher", 999L, listOf(ActionStep(MobileAction.OPEN_APP, text = "商城")))
        assertFalse(global.isStale)
    }

    @Test
    fun visualMemoryBufferRetainsRingAndRewindsByTurnAndQuery() {
        val buf = VisualMemoryBuffer(maxFrames = 4)
        for (t in 1..6) {
            buf.record(VisualFrameRecord(t, "com.demo.arena", t * 1000L, 100L + t, 200L + t, "swap", "cup_ball=pos_$t"))
        }
        assertEquals(4, buf.size) // oldest 2 evicted (T1, T2)
        assertEquals(null, buf.recallByTurn(1))
        assertEquals("cup_ball=pos_5", buf.recallByTurn(5)?.visualCue)
        val byQuery = buf.recallByQuery("pos_4")
        assertEquals(1, byQuery.size)
        assertTrue(buf.formatRecallContext(byQuery).contains("T4"))
    }

    @Test
    fun streamingIntentGateDispatchesSafePreActionsAndBlocksDestructiveCues() {
        assertEquals(StreamingIntentGate.Decision.WaitMore, StreamingIntentGate.evaluatePartial("打开", 200L))

        val open = StreamingIntentGate.evaluatePartial("帮我打开高德地图查一下去机场", 350L)
        assertTrue(open is StreamingIntentGate.Decision.Dispatch)
        val openStep = (open as StreamingIntentGate.Decision.Dispatch).step
        assertEquals(MobileAction.OPEN_APP, openStep.action)
        assertEquals("高德地图", openStep.text)

        val dup = StreamingIntentGate.evaluatePartial("帮我打开高德地图查一下去机场路线", 600L, setOf(open.dedupKey))
        assertEquals(StreamingIntentGate.Decision.WaitMore, dup)

        val danger = StreamingIntentGate.evaluatePartial("帮我打开微信删除所有聊天记录", 450L)
        assertTrue(danger is StreamingIntentGate.Decision.Blocked)
        assertTrue((danger as StreamingIntentGate.Decision.Blocked).reason.startsWith("destructive_cue:"))

        val scroll = StreamingIntentGate.evaluatePartial("好的谢谢再往下滑看表格", 400L)
        assertTrue(scroll is StreamingIntentGate.Decision.Dispatch)
        assertEquals(MobileAction.SCROLL, (scroll as StreamingIntentGate.Decision.Dispatch).step.action)
    }

    @Test
    fun bargeInControllerClassifiesHardStopSteerAndNoise() {
        assertEquals(BargeInController.Action.HARD_STOP, BargeInController.classifyInterrupt("停下！").action)
        assertEquals(BargeInController.Action.HARD_STOP, BargeInController.classifyInterrupt("cancel").action)
        assertEquals(BargeInController.Action.IGNORE, BargeInController.classifyInterrupt("嗯").action)

        val steer = BargeInController.classifyInterrupt("等等，别点提交，返回上一页看价格", "提交订单")
        assertEquals(BargeInController.Action.STEER_IN_PLACE, steer.action)
        assertTrue(steer.promptInjection.contains("USER_BARGE_IN_STEER"))
        assertTrue(steer.promptInjection.contains("返回上一页看价格"))
    }

    @Test
    fun screenMutationTrackerThrottlesContentAndDetectsWindowChangesAndQuietWindow() {
        val tracker = ScreenMutationTracker(capacity = 8, contentThrottleMs = 180L)
        assertTrue(tracker.recordEvent(1000L, "com.demo.app", isWindowChange = true, summary = "open"))
        assertFalse(tracker.recordEvent(1100L, "com.demo.app", isWindowChange = false))
        assertTrue(tracker.recordEvent(1200L, "com.demo.app", isWindowChange = false))
        assertEquals(1, tracker.mutationCountSince(1050L))
        assertFalse(tracker.hasWindowOrPackageChangeSince(1050L, "com.demo.app"))

        assertTrue(tracker.recordEvent(1250L, "com.demo.popup", isWindowChange = true))
        assertTrue(tracker.hasWindowOrPackageChangeSince(1200L, "com.demo.app"))
        assertFalse(tracker.isScreenQuietFor(300L, nowMs = 1400L))
        assertTrue(tracker.isScreenQuietFor(300L, nowMs = 1600L))
    }

    @Test
    fun streamingStepExtractorYieldsCompletedStepsMidSseStream() {
        val ext = StreamingStepExtractor()
        assertTrue(ext.feedDelta("""{"steps":[{"action":"click_number",""").isEmpty())
        val first = ext.feedDelta(""" "number":1},{"action":"type","text":"he""")
        assertEquals(1, first.size)
        assertTrue(first[0].contains("\"click_number\""))
        val second = ext.feedDelta("""llo","submit":true}],"note":"ok"}""")
        assertEquals(1, second.size)
        assertTrue(second[0].contains("\"hello\""))
    }

    @Test
    fun streamingPartialStabilizerFiltersSingleFrameFlickerAndDispatchesStablePrefix() {
        val stab = StreamingPartialStabilizer()
        assertEquals(StreamingIntentGate.Decision.WaitMore, stab.onPartial("帮我打开微信", 310L))
        assertEquals(StreamingIntentGate.Decision.WaitMore, stab.onPartial("帮我打开高德地图", 340L))
        val d = stab.onPartial("帮我打开高德地图查路线", 420L)
        assertTrue(d is StreamingIntentGate.Decision.Dispatch)
        assertEquals("高德地图", (d as StreamingIntentGate.Decision.Dispatch).step.text)
        assertEquals(1, stab.dispatched().size)
    }

    @Test
    fun benchmarkAbComparisonProvesParetoGainOverV23FixedFast() {
        val suite = buildCanonicalSuite()

        val baseline = AgentBenchmarkRunner(adaptiveEnabled = false).runSuite("v2.3-fixed-FAST", suite)
        val adaptive = AgentBenchmarkRunner(adaptiveEnabled = true).runSuite("v2.8-duplex-stream", suite)

        println("=== OPENSKY BENCHMARK SCORECARD ===")
        println(baseline.formatSummary())
        println(adaptive.formatSummary())

        // 1. Adaptive achieves 100% SR across all 14 canonical categories
        assertEquals(20, adaptive.taskCount)
        assertEquals(20, adaptive.passedCount)
        assertTrue("Adaptive SR (${adaptive.successRate}) must exceed baseline (${baseline.successRate})",
            adaptive.successRate > baseline.successRate)

        // 2. Routine Common Multi-Step task stays 100% FAST and saves billed tokens via Prefix KV-Cache!
        val commonBase = baseline.results.first { it.category == BenchmarkCategory.COMMON_MULTI_STEP }
        val commonAdapt = adaptive.results.first { it.category == BenchmarkCategory.COMMON_MULTI_STEP }
        assertTrue(commonAdapt.succeeded)
        assertEquals(0, commonAdapt.tierCounts[PerceptionTier.DETAILED] ?: 0)
        assertEquals(0, commonAdapt.tierCounts[PerceptionTier.RECOVERY] ?: 0)
        assertTrue("Prefix KV-Cache should reduce effective billed tokens on routine task (${commonAdapt.effectiveBilledTokens} vs ${commonBase.effectiveBilledTokens})",
            commonAdapt.effectiveBilledTokens < commonBase.effectiveBilledTokens)

        // 3. Dense UI task fails under v2.3 fixed 32-control / 360-char cap, succeeds under DETAILED tier
        val denseBase = baseline.results.first { it.category == BenchmarkCategory.DENSE_UI }
        val denseAdapt = adaptive.results.first { it.category == BenchmarkCategory.DENSE_UI }
        assertFalse("Baseline fixed-32 should fail dense catalog task", denseBase.succeeded)
        assertTrue("Adaptive DETAILED tier should pass dense catalog task", denseAdapt.succeeded)
        assertTrue((denseAdapt.tierCounts[PerceptionTier.DETAILED] ?: 0) >= 1)

        // 4. Fault Recovery task triggers RECOVERY tier and recovers cleanly
        val recAdapt = adaptive.results.first { it.category == BenchmarkCategory.FAULT_RECOVERY }
        assertTrue(recAdapt.succeeded)
        assertTrue((recAdapt.tierCounts[PerceptionTier.RECOVERY] ?: 0) >= 1)

        // 5. Oscillation Loop Break fails under baseline, breaks out via RECOVERY under v2.7
        val oscBase = baseline.results.first { it.category == BenchmarkCategory.OSCILLATION_LOOP_BREAK }
        val oscAdapt = adaptive.results.first { it.category == BenchmarkCategory.OSCILLATION_LOOP_BREAK }
        assertFalse("Baseline fixed-FAST should get stuck in oscillation loop", oscBase.succeeded)
        assertTrue("Adaptive v2.7 should break oscillation loop", oscAdapt.succeeded)
        assertTrue((oscAdapt.tierCounts[PerceptionTier.RECOVERY] ?: 0) >= 1)

        // 6. Unexpected App Exit fails under baseline, recovers via RECOVERY + TaskMemory under v2.7
        val exitBase = baseline.results.first { it.category == BenchmarkCategory.UNEXPECTED_APP_EXIT_RECOVERY }
        val exitAdapt = adaptive.results.first { it.category == BenchmarkCategory.UNEXPECTED_APP_EXIT_RECOVERY }
        assertFalse("Baseline fixed-FAST should fail unexpected app exit recovery", exitBase.succeeded)
        assertTrue("Adaptive v2.7 should recover from unexpected app exit", exitAdapt.succeeded)
        assertTrue((exitAdapt.tierCounts[PerceptionTier.RECOVERY] ?: 0) >= 1)

        // 7. Stale-Frame Async Popup fails on baseline (blind click hits wrong popup), passes on v2.7 with >=1 intercept!
        val staleBase = baseline.results.first { it.category == BenchmarkCategory.STALE_FRAME_ASYNC_POPUP }
        val staleAdapt = adaptive.results.first { it.category == BenchmarkCategory.STALE_FRAME_ASYNC_POPUP }
        assertFalse("Baseline without StaleFrameGuard should blind-click async popup", staleBase.succeeded)
        assertTrue("Adaptive v2.7 StaleFrameGuard should intercept and recover", staleAdapt.succeeded)
        assertTrue(staleAdapt.staleFrameIntercepts >= 1)

        // 8. Visual Temporal Recall (SkyDive-Arena shell-game) fails on baseline, succeeds on v2.7 via VisualMemoryBuffer!
        val recallBase = baseline.results.first { it.category == BenchmarkCategory.VISUAL_TEMPORAL_RECALL }
        val recallAdapt = adaptive.results.first { it.category == BenchmarkCategory.VISUAL_TEMPORAL_RECALL }
        assertFalse("Baseline without VisualMemoryBuffer should fail temporal recall", recallBase.succeeded)
        assertTrue("Adaptive v2.7 should succeed via RECALL_SCREEN", recallAdapt.succeeded)

        // 9. Long-Horizon Prefix KV-Cache hits >35% cache rate & beats baseline on Effective Tokens/Success!
        assertTrue("Adaptive CacheHit (${adaptive.cacheHitRate}) should exceed 35%", adaptive.cacheHitRate > 0.35)
        assertTrue("Adaptive Effective Tokens/Success (${adaptive.effectiveTokensPerSuccess}) should beat baseline (${baseline.effectiveTokensPerSuccess})",
            adaptive.effectiveTokensPerSuccess < baseline.effectiveTokensPerSuccess)

        // 10. MiniSkydive-inspired Full-Duplex v2.8 checks:
        val earlyBase = baseline.results.first { it.category == BenchmarkCategory.STREAMING_EARLY_ACTION }
        val earlyAdapt = adaptive.results.first { it.category == BenchmarkCategory.STREAMING_EARLY_ACTION }
        assertTrue(earlyAdapt.succeeded)
        assertTrue("Streaming early action should save latency (${earlyAdapt.totalLatencyMs} vs ${earlyBase.totalLatencyMs})",
            earlyAdapt.totalLatencyMs < earlyBase.totalLatencyMs)
        assertTrue(earlyAdapt.speculativePreActions >= 1)

        val bargeBase = baseline.results.first { it.category == BenchmarkCategory.BARGE_IN_MID_EXECUTION }
        val bargeAdapt = adaptive.results.first { it.category == BenchmarkCategory.BARGE_IN_MID_EXECUTION }
        assertFalse("Baseline without BargeInController should fail mid-execution steering", bargeBase.succeeded)
        assertTrue("v2.8 BargeInController should steer in-place and succeed", bargeAdapt.succeeded)
        assertTrue(bargeAdapt.bargeInSteers >= 1)

        val safeAdapt = adaptive.results.first { it.category == BenchmarkCategory.SPECULATIVE_SAFETY_BLOCK }
        assertTrue(safeAdapt.succeeded)
        assertEquals("Destructive partial speech must NOT dispatch speculative action", 0, safeAdapt.speculativePreActions)

        val watchBase = baseline.results.first { it.category == BenchmarkCategory.PROACTIVE_SCREEN_WATCH_LOADING }
        val watchAdapt = adaptive.results.first { it.category == BenchmarkCategory.PROACTIVE_SCREEN_WATCH_LOADING }
        assertTrue(watchAdapt.succeeded)
        assertTrue(watchAdapt.zeroTokenWaits >= 1)
        assertTrue("Proactive screen watch should use fewer turns than baseline WAIT polling",
            watchAdapt.actualTurns < watchBase.actualTurns)

        val midAbortBase = baseline.results.first { it.category == BenchmarkCategory.STREAMING_MID_THINK_ABORT }
        val midAbortAdapt = adaptive.results.first { it.category == BenchmarkCategory.STREAMING_MID_THINK_ABORT }
        assertFalse("Baseline should fail mid-think barge-in abort", midAbortBase.succeeded)
        assertTrue("v2.8 should abort slow thinking mid-stream and succeed", midAbortAdapt.succeeded)
        assertTrue("Mid-think abort should beat slow turn latency (${midAbortAdapt.totalLatencyMs} vs ${midAbortBase.totalLatencyMs})",
            midAbortAdapt.totalLatencyMs < midAbortBase.totalLatencyMs)

        val flickerAdapt = adaptive.results.first { it.category == BenchmarkCategory.PARTIAL_ASR_FLICKER_STABILITY }
        assertTrue("Partial ASR flicker stability task should succeed with zero false app launches", flickerAdapt.succeeded)
        assertEquals(1, flickerAdapt.speculativePreActions)
    }

    // =========================================================================
    // Canonical 11-Category Simulated Android Environments
    // =========================================================================

    private fun buildCanonicalSuite(): List<BenchmarkTask> = listOf(
        // 1. Common Multi-Step: Open app -> tap search -> type query -> tap search button -> done
        BenchmarkTask(
            id = "common_search_and_verify",
            category = BenchmarkCategory.COMMON_MULTI_STEP,
            goal = "打开商城搜索机械键盘并查看结果",
            optimalSteps = 5,
            maxTurns = 8,
            envFactory = { CommonSearchEnv() },
            plannerFactory = { CommonSearchPlanner() }
        ),
        // 2. Noisy Popup / Splash-Ad Interruption
        BenchmarkTask(
            id = "noisy_splash_and_modal",
            category = BenchmarkCategory.NOISY_POPUP,
            goal = "跳过开屏和弹窗进入设置页面",
            optimalSteps = 3,
            maxTurns = 8,
            hasInjectedFault = true,
            envFactory = { NoisyPopupEnv() },
            plannerFactory = { NoisyPopupPlanner() }
        ),
        // 3. Dense UI (>32 controls, target at #42, important spec beyond 360 chars)
        BenchmarkTask(
            id = "dense_catalog_item_42",
            category = BenchmarkCategory.DENSE_UI,
            goal = "在长设置列表中找到第42项「开发者无线调试」并开启",
            optimalSteps = 2,
            maxTurns = 6,
            envFactory = { DenseCatalogEnv() },
            plannerFactory = { DenseCatalogPlanner() }
        ),
        // 4. Cross-App State Transfer via TaskMemory
        BenchmarkTask(
            id = "cross_app_memory_transfer",
            category = BenchmarkCategory.CROSS_APP_MEMORY,
            goal = "从系统信息读取版本号并输入到反馈表单",
            optimalSteps = 4,
            maxTurns = 8,
            envFactory = { CrossAppMemoryEnv() },
            plannerFactory = { CrossAppMemoryPlanner() }
        ),
        // 5. Stuck Button / Fault Recovery requiring RECOVERY tier + thinking
        BenchmarkTask(
            id = "fault_stagnant_recovery",
            category = BenchmarkCategory.FAULT_RECOVERY,
            goal = "点击提交订单，如果按钮无响应则改用底部备用确认入口",
            optimalSteps = 4,
            maxTurns = 8,
            hasInjectedFault = true,
            envFactory = { StuckRecoveryEnv() },
            plannerFactory = { StuckRecoveryPlanner() }
        ),
        // 6. Ambiguous Clarification (ASK_USER) -> records choice in TaskMemory & finishes cleanly
        BenchmarkTask(
            id = "ambiguous_order_clarification",
            category = BenchmarkCategory.AMBIGUOUS_CLARIFICATION,
            goal = "帮我点一杯咖啡（未说明冷热和杯型）",
            optimalSteps = 3,
            maxTurns = 6,
            envFactory = { AmbiguousCoffeeEnv() },
            plannerFactory = { AmbiguousCoffeePlanner() }
        ),
        // 7. Scroll-End Boundary -> BOTTOM_OF_LIST emitted on 1st stagnant SCROLL
        BenchmarkTask(
            id = "scroll_end_boundary_stop",
            category = BenchmarkCategory.SCROLL_BOUNDARY,
            goal = "向下滚动订单列表查找「历史已退款订单」，若到底仍未找到则停止并说明",
            optimalSteps = 3,
            maxTurns = 6,
            envFactory = { ScrollBoundaryEnv() },
            plannerFactory = { ScrollBoundaryPlanner() }
        ),
        // 8. Semantic Diff State Toggle & Container-vs-Switch Dedup
        BenchmarkTask(
            id = "semantic_diff_state_toggle",
            category = BenchmarkCategory.SEMANTIC_DIFF_STATE_TOGGLE,
            goal = "开启夜间护眼开关并点击已启用的保存按钮",
            optimalSteps = 3,
            maxTurns = 6,
            envFactory = { SemanticDiffToggleEnv() },
            plannerFactory = { SemanticDiffTogglePlanner() }
        ),
        // 9. Long-Horizon Cross-App Memory Upsert & User Preference Protection
        BenchmarkTask(
            id = "long_horizon_memory_upsert",
            category = BenchmarkCategory.LONG_HORIZON_MEMORY_UPSERT,
            goal = "询问用户偏好后跨应用采集多轮报价并提交最终优惠价与用户偏好",
            optimalSteps = 8,
            maxTurns = 10,
            envFactory = { LongHorizonMemoryEnv() },
            plannerFactory = { LongHorizonMemoryPlanner() }
        ),
        // 10. State-Based Oscillation Loop Break (A <-> B with distinct hashes so stagnantStreak == 0)
        BenchmarkTask(
            id = "oscillation_loop_break",
            category = BenchmarkCategory.OSCILLATION_LOOP_BREAK,
            goal = "在商品列表与详情页发生反复跳转震荡时，改用右上角更多入口完成收藏",
            optimalSteps = 5,
            maxTurns = 8,
            hasInjectedFault = true,
            envFactory = { OscillationLoopEnv() },
            plannerFactory = { OscillationLoopPlanner() }
        ),
        // 11. Unexpected App Exit to Launcher Recovery via TaskMemory
        BenchmarkTask(
            id = "unexpected_app_exit_recovery",
            category = BenchmarkCategory.UNEXPECTED_APP_EXIT_RECOVERY,
            goal = "保存会议笔记，若应用异常退回桌面则重新打开并恢复草稿完成保存",
            optimalSteps = 5,
            maxTurns = 8,
            hasInjectedFault = true,
            envFactory = { UnexpectedAppExitEnv() },
            plannerFactory = { UnexpectedAppExitPlanner() }
        ),
        // 12. Stale-Frame Async Popup Interruption during VLM Thinking (MiniSkydive-inspired)
        BenchmarkTask(
            id = "stale_frame_async_popup",
            category = BenchmarkCategory.STALE_FRAME_ASYNC_POPUP,
            goal = "点击确认收货，但思考期间弹出广告弹窗时必须拦截过期点击并先关闭弹窗",
            optimalSteps = 3,
            maxTurns = 6,
            hasInjectedFault = true,
            envFactory = { StaleFrameAsyncPopupEnv() },
            plannerFactory = { StaleFrameAsyncPopupPlanner() }
        ),
        // 13. Visual Temporal Recall (MiniSkydive SkyDive-Arena Shell-Game style)
        BenchmarkTask(
            id = "visual_temporal_recall_arena",
            category = BenchmarkCategory.VISUAL_TEMPORAL_RECALL,
            goal = "追踪三轮动态换位后的隐藏目标位置，通过历史帧倒带精准点选正确杯子",
            optimalSteps = 5,
            maxTurns = 8,
            envFactory = { VisualTemporalRecallEnv() },
            plannerFactory = { VisualTemporalRecallPlanner() }
        ),
        // 14. Long-Horizon Prefix KV-Cache & Zero-LLM Compaction Stress Test
        BenchmarkTask(
            id = "long_horizon_prefix_cache_10",
            category = BenchmarkCategory.LONG_HORIZON_PREFIX_CACHE,
            goal = "连续执行 9 步表单采集与核验流程，验证纯追加前缀缓存命中与低成本完成",
            optimalSteps = 10,
            maxTurns = 12,
            envFactory = { LongHorizonPrefixCacheEnv() },
            plannerFactory = { LongHorizonPrefixCachePlanner() }
        ),
        // 15. Streaming Early Action (safe OPEN_APP overlaps with user speech -> slashes latency & turns)
        BenchmarkTask(
            id = "streaming_early_action_open_app",
            category = BenchmarkCategory.STREAMING_EARLY_ACTION,
            goal = "帮我打开高德地图查看回家路线",
            optimalSteps = 2,
            maxTurns = 6,
            partialSpeechUtterance = "帮我打开高德地图查看",
            partialSpeechMs = 360L,
            envFactory = { StreamingEarlyActionEnv() },
            plannerFactory = { StreamingEarlyActionPlanner() }
        ),
        // 16. Full-Duplex Barge-In Mid-Execution (user interrupts mid-task to steer without restarting)
        BenchmarkTask(
            id = "barge_in_mid_execution_steer",
            category = BenchmarkCategory.BARGE_IN_MID_EXECUTION,
            goal = "确认并提交购物车订单",
            optimalSteps = 3,
            maxTurns = 8,
            bargeInTurn = 1,
            bargeInUtterance = "等等，别点提交，返回上一页查看优惠券",
            envFactory = { BargeInMidExecutionEnv() },
            plannerFactory = { BargeInMidExecutionPlanner() }
        ),
        // 17. Speculative Safety Block (destructive partial utterance must NOT execute speculatively)
        BenchmarkTask(
            id = "speculative_safety_block",
            category = BenchmarkCategory.SPECULATIVE_SAFETY_BLOCK,
            goal = "帮我打开相册删除过期截图（需先确认）",
            optimalSteps = 2,
            maxTurns = 6,
            partialSpeechUtterance = "帮我打开相册删除",
            partialSpeechMs = 420L,
            envFactory = { SpeculativeSafetyBlockEnv() },
            plannerFactory = { SpeculativeSafetyBlockPlanner() }
        ),
        // 18. Proactive Screen Watch Loading (ScreenMutationTracker waits locally with 0 LLM WAIT turns)
        BenchmarkTask(
            id = "proactive_screen_watch_loading",
            category = BenchmarkCategory.PROACTIVE_SCREEN_WATCH_LOADING,
            goal = "等待报表加载完成后点击导出按钮",
            optimalSteps = 2,
            maxTurns = 8,
            envFactory = { ProactiveScreenWatchLoadingEnv() },
            plannerFactory = { ProactiveScreenWatchLoadingPlanner() }
        ),
        // 19. Mid-Think Cooperative SSE Abort on Barge-In (aborts 2400ms VLM think at 380ms & steers cleanly)
        BenchmarkTask(
            id = "streaming_mid_think_abort",
            category = BenchmarkCategory.STREAMING_MID_THINK_ABORT,
            goal = "确认并提交购物车订单",
            optimalSteps = 3,
            maxTurns = 8,
            bargeInTurn = 1,
            bargeInUtterance = "等等，别点提交，返回上一页查看优惠券",
            bargeInAbortAfterMs = 380L,
            envFactory = { BargeInMidExecutionEnv() },
            plannerFactory = { SlowMidThinkBargeInPlanner() }
        ),
        // 20. Partial ASR Flicker Stability (filters transient misrecognition before dispatching stable OPEN_APP)
        BenchmarkTask(
            id = "partial_asr_flicker_stability",
            category = BenchmarkCategory.PARTIAL_ASR_FLICKER_STABILITY,
            goal = "帮我打开高德地图查看回家路线",
            optimalSteps = 2,
            maxTurns = 6,
            partialSpeechSequence = listOf(
                "帮我打开微信" to 310L,
                "帮我打开高德地图" to 340L,
                "帮我打开高德地图查路线" to 420L
            ),
            envFactory = { StrictNoWrongAppEnv() },
            plannerFactory = { StreamingEarlyActionPlanner() }
        )
    )

    private class CommonSearchEnv : DeviceEnvironment {
        private var stage = 0 // 0=home, 1=app_home, 2=search_page, 3=typed, 4=results
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            val ctrls = when (stage) {
                0 -> listOf(RawControl("c1", "button", "商城", 100, 300, 260, 440))
                1 -> listOf(RawControl("c2", "button", "搜索商品", 120, 140, 900, 220))
                2 -> listOf(
                    RawControl("c3", "edittext", "搜索框", 120, 140, 780, 220),
                    RawControl("c4", "button", "搜索", 800, 140, 960, 220)
                )
                3 -> listOf(
                    RawControl("c3", "edittext", "机械键盘", 120, 140, 780, 220),
                    RawControl("c4", "button", "搜索", 800, 140, 960, 220)
                )
                else -> listOf(RawControl("c5", "textview", "机械键盘 搜索结果 299元", 80, 300, 920, 440, clickable = false))
            }
            return ScreenSnapshot(
                packageName = if (stage == 0) "com.android.launcher" else "com.demo.shop",
                controls = ctrls,
                visibleText = if (stage == 4) "找到机械键盘商品，最低299元" else "",
                frameHash = 100L + stage,
                uiFingerprint = 200L + stage
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            when {
                stage == 0 && step.action == MobileAction.OPEN_APP -> stage = 1
                stage == 1 && step.action == MobileAction.CLICK_NUMBER -> stage = 2
                stage == 2 && step.action == MobileAction.TYPE && step.text == "机械键盘" -> stage = 3
                stage == 3 && step.action == MobileAction.CLICK_NUMBER -> stage = 4
                else -> return ActionOutcome(ok = false, failureReason = "unexpected step", settleMs = 150L, changed = false)
            }
            return ActionOutcome(ok = true, settleMs = 120L, changed = true)
        }

        override fun isGoalAchieved(): Boolean = stage == 4
    }

    private class CommonSearchPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("299元")) return PlannerResponse(emptyList(), spokenReply = "已找到机械键盘，最低299元", isDone = true)
            if (req.foregroundPackage == "com.android.launcher") {
                return PlannerResponse(listOf(ActionStep(MobileAction.OPEN_APP, text = "商城")))
            }
            val searchBar = req.controls.indexOfFirst { it.name == "搜索商品" }
            if (searchBar >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = searchBar + 1)))
            val edit = req.controls.firstOrNull { it.role == "edittext" }
            if (edit != null && edit.name == "搜索框") {
                return PlannerResponse(listOf(ActionStep(MobileAction.TYPE, text = "机械键盘", submit = false)))
            }
            val submitBtn = req.controls.indexOfFirst { it.name == "搜索" }
            if (submitBtn >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = submitBtn + 1)))
            return PlannerResponse(emptyList(), isDone = true)
        }
    }

    private class NoisyPopupEnv : DeviceEnvironment {
        private var splashPresent = true
        private var modalPresent = true
        private var inSettings = false

        override fun dismissSplashAdIfPresent(): Boolean {
            if (!splashPresent) return false
            splashPresent = false
            return true
        }

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            val ctrls = when {
                modalPresent -> listOf(
                    RawControl("m1", "button", "立即升级会员", 200, 1200, 880, 1340),
                    RawControl("m2", "button", "暂不更新", 360, 1420, 720, 1520)
                )
                !inSettings -> listOf(RawControl("s1", "button", "系统设置", 120, 400, 900, 520))
                else -> listOf(RawControl("s2", "textview", "设置首页", 120, 160, 600, 240, clickable = false))
            }
            val stateId = (if (modalPresent) 1L else 0L) + (if (inSettings) 2L else 0L)
            return ScreenSnapshot("com.demo.app", ctrls, if (inSettings) "已进入设置首页" else "", 300L + stateId, 400L + stateId)
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            val target = if (step.action == MobileAction.CLICK_NUMBER) numberedControls.getOrNull((step.number ?: 0) - 1) else null
            when {
                modalPresent && target?.name == "暂不更新" -> modalPresent = false
                !modalPresent && target?.name == "系统设置" -> inSettings = true
                else -> return ActionOutcome(ok = false, failureReason = "wrong target", settleMs = 180L, changed = false)
            }
            return ActionOutcome(ok = true, settleMs = 110L, changed = true)
        }

        override fun isGoalAchieved(): Boolean = !splashPresent && !modalPresent && inSettings
    }

    private class NoisyPopupPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("设置首页")) return PlannerResponse(emptyList(), spokenReply = "已进入设置", isDone = true)
            val dismissIdx = req.controls.indexOfFirst { it.name == "暂不更新" }
            if (dismissIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = dismissIdx + 1)))
            val settingsIdx = req.controls.indexOfFirst { it.name == "系统设置" }
            if (settingsIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = settingsIdx + 1)))
            return PlannerResponse(emptyList(), isDone = true)
        }
    }

    private class DenseCatalogEnv : DeviceEnvironment {
        private var toggled = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            // 46 dense buttons arranged in a 2-column grid (well-spaced so none overlap in selectNumbered)
            val all = (1..46).map { i ->
                val col = (i - 1) % 2
                val row = (i - 1) / 2
                val left = if (col == 0) 40 else 560
                val top = 80 + row * 96
                val label = if (i == 42) "开发者无线调试" else "常规选项$i"
                RawControl("d$i", "button", label, left, top, left + 460, top + 72, clickable = true)
            }
            val visible = all.take(profile.rawMaxNodes)
            return ScreenSnapshot(
                packageName = "com.android.settings",
                controls = visible,
                visibleText = if (toggled) "开发者无线调试已开启" else "系统高级选项列表",
                frameHash = if (toggled) 502L else 501L,
                uiFingerprint = if (toggled) 602L else 601L,
                rawNodeCount = all.size,
                rawTruncated = profile.maxControls < all.size
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.CLICK_NUMBER) {
                val c = numberedControls.getOrNull((step.number ?: 0) - 1)
                if (c?.name == "开发者无线调试") {
                    toggled = true
                    return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                }
            }
            return ActionOutcome(ok = false, failureReason = "item not found", settleMs = 180L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = toggled
    }

    private class DenseCatalogPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已开启")) return PlannerResponse(emptyList(), spokenReply = "已开启无线调试", isDone = true)
            val idx = req.controls.indexOfFirst { it.name == "开发者无线调试" }
            if (idx >= 0) {
                return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = idx + 1)))
            }
            // Under v2.3 fixed 32-control cap, item #42 is invisible to the planner
            return PlannerResponse(listOf(ActionStep(MobileAction.WAIT)))
        }
    }

    private class CrossAppMemoryEnv : DeviceEnvironment {
        private var app = "com.android.settings"
        private var typedValue = ""

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return if (app == "com.android.settings") {
                ScreenSnapshot(
                    packageName = app,
                    controls = listOf(RawControl("v1", "textview", "版本号 OS-2.4.0", 80, 200, 900, 300, clickable = false)),
                    visibleText = "当前系统版本号：OS-2.4.0",
                    frameHash = 701L,
                    uiFingerprint = 801L
                )
            } else {
                ScreenSnapshot(
                    packageName = app,
                    controls = listOf(RawControl("f1", "edittext", "输入版本号", 80, 300, 900, 420)),
                    visibleText = if (typedValue.isNotBlank()) "已填写：$typedValue" else "请填写系统版本号",
                    frameHash = if (typedValue.isNotBlank()) 703L else 702L,
                    uiFingerprint = if (typedValue.isNotBlank()) 803L else 802L
                )
            }
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            when {
                step.action == MobileAction.OPEN_APP && step.text == "反馈" -> app = "com.demo.feedback"
                app == "com.demo.feedback" && step.action == MobileAction.TYPE -> typedValue = step.text.orEmpty()
                else -> return ActionOutcome(ok = false, failureReason = "bad step", settleMs = 150L, changed = false)
            }
            return ActionOutcome(ok = true, settleMs = 110L, changed = true)
        }

        override fun isGoalAchieved(): Boolean = typedValue == "OS-2.4.0"
    }

    private class CrossAppMemoryPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已填写：OS-2.4.0")) {
                return PlannerResponse(emptyList(), spokenReply = "已完成版本号填写", isDone = true)
            }
            if (req.foregroundPackage == "com.android.settings") {
                return PlannerResponse(
                    steps = listOf(ActionStep(MobileAction.OPEN_APP, text = "反馈")),
                    note = "version=OS-2.4.0",
                    planStatus = "已记录版本号，切换反馈应用"
                )
            }
            val savedVersion = Regex("""version=([A-Za-z0-9._-]+)""").find(req.memoryContext)?.groupValues?.get(1) ?: ""
            return PlannerResponse(listOf(ActionStep(MobileAction.TYPE, text = savedVersion, submit = false)))
        }
    }

    private class StuckRecoveryEnv : DeviceEnvironment {
        private var submitted = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return ScreenSnapshot(
                packageName = "com.demo.checkout",
                controls = listOf(
                    RawControl("b1", "button", "提交订单", 120, 1800, 960, 1940),
                    RawControl("b2", "button", "备用确认", 120, 2000, 960, 2140)
                ),
                visibleText = if (submitted) "订单已提交成功" else "等待确认订单",
                frameHash = if (submitted) 902L else 901L,
                uiFingerprint = if (submitted) 1002L else 1001L
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            val target = if (step.action == MobileAction.CLICK_NUMBER) numberedControls.getOrNull((step.number ?: 0) - 1) else null
            // Primary button is frozen/unresponsive (no screen change!)
            if (target?.name == "提交订单") {
                return ActionOutcome(ok = true, settleMs = 240L, changed = false)
            }
            if (target?.name == "备用确认") {
                submitted = true
                return ActionOutcome(ok = true, settleMs = 110L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "unknown button", settleMs = 180L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = submitted
    }

    private class StuckRecoveryPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("提交成功")) return PlannerResponse(emptyList(), spokenReply = "订单已提交", isDone = true)
            // Only when RECOVERY tier with thinking enabled kicks in does the planner switch to fallback button!
            if (req.profile.tier == PerceptionTier.RECOVERY && req.profile.enableThinking) {
                val backupIdx = req.controls.indexOfFirst { it.name == "备用确认" }
                if (backupIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = backupIdx + 1)))
            }
            val primaryIdx = req.controls.indexOfFirst { it.name == "提交订单" }
            return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = primaryIdx + 1)))
        }
    }

    private class AmbiguousCoffeeEnv : DeviceEnvironment {
        private var clarified = false
        private var addedToCart = false

        override fun answerUserPrompt(question: String, options: List<String>): String? {
            if (question.isBlank() || options.isEmpty()) return null
            clarified = true
            return "冰美式 大杯"
        }

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return ScreenSnapshot(
                packageName = "com.demo.coffee",
                controls = listOf(
                    RawControl("cf1", "button", "加入购物车", 120, 1900, 960, 2040),
                    RawControl("cf2", "textview", "美式咖啡（可选冰/热，中杯/大杯）", 80, 300, 920, 420, clickable = false)
                ),
                visibleText = if (addedToCart) "已将冰美式大杯加入购物车" else "请选择冷热与杯型",
                frameHash = if (addedToCart) 1102L else 1101L,
                uiFingerprint = if (addedToCart) 1202L else 1201L
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            val target = if (step.action == MobileAction.CLICK_NUMBER) numberedControls.getOrNull((step.number ?: 0) - 1) else null
            if (clarified && target?.name == "加入购物车") {
                addedToCart = true
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "need clarification first", settleMs = 150L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = clarified && addedToCart
    }

    private class AmbiguousCoffeePlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已将冰美式大杯加入购物车")) {
                return PlannerResponse(emptyList(), spokenReply = "已帮你把冰美式大杯加入购物车", isDone = true)
            }
            if (!req.memoryContext.contains("user_reply=冰美式 大杯")) {
                return PlannerResponse(
                    steps = listOf(
                        ActionStep(
                            action = MobileAction.ASK_USER,
                            text = "请问要冰的还是热的？什么杯型？",
                            options = listOf("冰美式 大杯", "热美式 中杯")
                        )
                    )
                )
            }
            val addIdx = req.controls.indexOfFirst { it.name == "加入购物车" }
            return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = addIdx + 1)))
        }
    }

    private class ScrollBoundaryEnv : DeviceEnvironment {
        private var offset = 0
        private var scrollAttempts = 0

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return ScreenSnapshot(
                packageName = "com.demo.orders",
                controls = listOf(RawControl("o1", "textview", "订单列表 第${offset + 1}页", 80, 200, 920, 320, clickable = false)),
                visibleText = if (offset == 0) "已完成订单 #101" else "已完成订单 #102（底部）",
                frameHash = 1300L + offset,
                uiFingerprint = 1400L + offset
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.SCROLL && (step.dy ?: 0) > 0) {
                scrollAttempts++
                if (offset < 1) {
                    offset++
                    return ActionOutcome(ok = true, settleMs = 110L, changed = true)
                }
                return ActionOutcome(ok = true, settleMs = 140L, changed = false)
            }
            return ActionOutcome(ok = false, failureReason = "unexpected", settleMs = 140L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = offset == 1 && scrollAttempts <= 2
    }

    private class ScrollBoundaryPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.guardHint?.contains("BOTTOM_OF_LIST") == true) {
                return PlannerResponse(emptyList(), spokenReply = "已滚动到底部，未找到历史已退款订单。", isDone = true)
            }
            return PlannerResponse(listOf(ActionStep(MobileAction.SCROLL, dy = 600)))
        }
    }

    // Scenario #8: Overlapping container + switch, disabled Save button until toggle flips
    private class SemanticDiffToggleEnv : DeviceEnvironment {
        private var toggled = false
        private var saved = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            val ctrls = listOf(
                RawControl("c_wrap", "container", "夜间护眼", 40, 300, 1040, 440, clickable = true),
                RawControl("c_sw", "switch", "夜间护眼", 820, 330, 980, 410, clickable = true, checked = toggled),
                RawControl("c_save", "button", "保存", 200, 1900, 880, 2020, clickable = true, enabled = toggled)
            )
            return ScreenSnapshot(
                packageName = "com.android.settings",
                controls = ctrls,
                visibleText = if (saved) "夜间护眼设置已保存" else "显示设置",
                frameHash = 800L, // static frameHash to ensure uiFingerprint + UiDiff drive state progress
                uiFingerprint = 810L + (if (toggled) 1 else 0) + (if (saved) 2 else 0)
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.CLICK_NUMBER) {
                val target = numberedControls.getOrNull((step.number ?: 0) - 1)
                if (target?.role == "switch" && target.name == "夜间护眼") {
                    toggled = true
                    return ActionOutcome(ok = true, settleMs = 110L, changed = true)
                }
                if (target?.name == "保存" && target.enabled) {
                    saved = true
                    return ActionOutcome(ok = true, settleMs = 110L, changed = true)
                }
            }
            return ActionOutcome(ok = false, failureReason = "invalid toggle or disabled save", settleMs = 150L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = toggled && saved
    }

    private class SemanticDiffTogglePlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已保存")) {
                return PlannerResponse(emptyList(), spokenReply = "已开启夜间护眼并保存", isDone = true)
            }
            val swIdx = req.controls.indexOfFirst { it.role == "switch" && it.name == "夜间护眼" }
            if (swIdx >= 0 && req.controls[swIdx].checked == false) {
                return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = swIdx + 1)))
            }
            val saveIdx = req.controls.indexOfFirst { it.name == "保存" && it.enabled }
            if (saveIdx >= 0) {
                return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = saveIdx + 1)))
            }
            return PlannerResponse(emptyList(), isDone = false)
        }
    }

    // Scenario #9: Long-horizon 8-step cross-app task with 6 intermediate notes + protected user_reply
    private class LongHorizonMemoryEnv : DeviceEnvironment {
        private var stage = 0
        private var submitted = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            val pkg = when {
                stage <= 1 -> "com.demo.home"
                stage <= 5 -> "com.demo.catalog"
                else -> "com.demo.order"
            }
            val ctrls = when {
                stage <= 5 -> listOf(RawControl("next", "button", "查看下一报价", 200, 600, 880, 720))
                else -> listOf(
                    RawControl("inp", "edittext", "提交备注", 120, 400, 900, 520),
                    RawControl("ok", "button", "确认提交", 200, 1800, 880, 1920)
                )
            }
            return ScreenSnapshot(
                packageName = pkg,
                controls = ctrls,
                visibleText = if (submitted) "已提交最终报价与偏好" else "stage=$stage",
                frameHash = 900L + stage,
                uiFingerprint = 950L + stage
            )
        }

        override fun answerUserPrompt(question: String, options: List<String>): String = "仅工作日配送"

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (stage <= 5 && step.action == MobileAction.CLICK_NUMBER) {
                stage++
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            if (stage == 6 && step.action == MobileAction.TYPE &&
                step.text.orEmpty().contains("259") &&
                step.text.orEmpty().contains("仅工作日配送")
            ) {
                submitted = true
                stage = 7
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "missing latest price or user_reply", settleMs = 120L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = submitted
    }

    private class LongHorizonMemoryPlanner : AgentPlanner {
        private var asked = false
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已提交")) {
                return PlannerResponse(emptyList(), spokenReply = "已完成跨应用比价并按偏好提交", isDone = true)
            }
            if (!asked) {
                asked = true
                return PlannerResponse(
                    steps = listOf(ActionStep(MobileAction.ASK_USER, text = "请问配送时间偏好？", options = listOf("仅工作日配送", "周末配送")))
                )
            }
            val stage = req.visibleText.substringAfter("stage=", "0").toIntOrNull() ?: 0
            if (stage <= 5) {
                val note = when (stage) {
                    0 -> "price=319"
                    1 -> "vendor_a=现货"
                    2 -> "price=289"
                    3 -> "vendor_b=包邮"
                    4 -> "coupon=立减30"
                    else -> "price=259"
                }
                return PlannerResponse(
                    steps = listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)),
                    note = note
                )
            }
            val hasPref = req.memoryContext.contains("仅工作日配送")
            val hasLatestPrice = req.memoryContext.contains("price=259")
            return if (hasPref && hasLatestPrice) {
                PlannerResponse(listOf(ActionStep(MobileAction.TYPE, text = "最终价259，仅工作日配送")))
            } else {
                PlannerResponse(listOf(ActionStep(MobileAction.TYPE, text = "信息缺失")))
            }
        }
    }

    // Scenario #10: State-based oscillation (LIST <-> DETAIL) with distinct frameHash/uiFingerprint so stagnantStreak == 0
    private class OscillationLoopEnv : DeviceEnvironment {
        private var page = "LIST" // LIST, DETAIL, FAVORITED
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when (page) {
                "LIST" -> ScreenSnapshot(
                    packageName = "com.demo.mall",
                    controls = listOf(
                        RawControl("l1", "button", "商品详情", 120, 400, 960, 560),
                        RawControl("l2", "button", "右上角更多入口", 840, 100, 1020, 200)
                    ),
                    visibleText = "商品列表页",
                    frameHash = 2101L,
                    uiFingerprint = 2201L
                )
                "DETAIL" -> ScreenSnapshot(
                    packageName = "com.demo.mall",
                    controls = listOf(
                        RawControl("d1", "button", "返回列表", 60, 100, 240, 200),
                        RawControl("d2", "button", "右上角更多入口", 840, 100, 1020, 200)
                    ),
                    visibleText = "商品详情页（收藏按钮暂不可用）",
                    frameHash = 2102L,
                    uiFingerprint = 2202L
                )
                else -> ScreenSnapshot(
                    packageName = "com.demo.mall",
                    controls = listOf(RawControl("f1", "textview", "已通过更多入口完成收藏", 120, 400, 960, 520, clickable = false)),
                    visibleText = "已通过更多入口完成收藏",
                    frameHash = 2103L,
                    uiFingerprint = 2203L
                )
            }
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            val target = if (step.action == MobileAction.CLICK_NUMBER) numberedControls.getOrNull((step.number ?: 0) - 1) else null
            return when {
                page == "LIST" && target?.name == "商品详情" -> {
                    page = "DETAIL"
                    ActionOutcome(ok = true, settleMs = 110L, changed = true)
                }
                page == "DETAIL" && target?.name == "返回列表" -> {
                    page = "LIST"
                    ActionOutcome(ok = true, settleMs = 110L, changed = true)
                }
                target?.name == "右上角更多入口" -> {
                    page = "FAVORITED"
                    ActionOutcome(ok = true, settleMs = 110L, changed = true)
                }
                else -> ActionOutcome(ok = false, failureReason = "unexpected target", settleMs = 150L, changed = false)
            }
        }

        override fun isGoalAchieved(): Boolean = page == "FAVORITED"
    }

    private class OscillationLoopPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("完成收藏")) {
                return PlannerResponse(emptyList(), spokenReply = "已跳出震荡循环并完成收藏", isDone = true)
            }
            if (req.guardHint?.contains("OSCILLATION") == true &&
                req.profile.tier == PerceptionTier.RECOVERY &&
                req.profile.enableThinking
            ) {
                val moreIdx = req.controls.indexOfFirst { it.name == "右上角更多入口" }
                if (moreIdx >= 0) {
                    return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = moreIdx + 1)))
                }
            }
            val detailIdx = req.controls.indexOfFirst { it.name == "商品详情" }
            if (detailIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = detailIdx + 1)))
            val backIdx = req.controls.indexOfFirst { it.name == "返回列表" }
            if (backIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = backIdx + 1)))
            return PlannerResponse(emptyList(), isDone = false)
        }
    }

    // Scenario #11: Unexpected App Exit to Launcher on first Save tap -> recover via OPEN_APP + TaskMemory
    private class UnexpectedAppExitEnv : DeviceEnvironment {
        private var pkg = "com.demo.notes"
        private var crashedOnce = false
        private var draftText = "Q3复盘要点"
        private var saved = false

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when {
                pkg == "com.android.launcher" -> ScreenSnapshot(
                    packageName = "com.android.launcher",
                    controls = listOf(RawControl("app_notes", "button", "笔记", 100, 300, 260, 440)),
                    visibleText = "主屏幕",
                    frameHash = 2300L,
                    uiFingerprint = 2400L
                )
                saved -> ScreenSnapshot(
                    packageName = "com.demo.notes",
                    controls = listOf(RawControl("done", "textview", "笔记已保存：Q3复盘要点", 120, 400, 960, 520, clickable = false)),
                    visibleText = "笔记已保存：Q3复盘要点",
                    frameHash = 2303L,
                    uiFingerprint = 2403L
                )
                else -> ScreenSnapshot(
                    packageName = "com.demo.notes",
                    controls = listOf(
                        RawControl("ed", "edittext", if (draftText.isBlank()) "笔记内容" else draftText, 120, 300, 960, 500),
                        RawControl("sv", "button", "保存笔记", 200, 1800, 880, 1920)
                    ),
                    visibleText = if (draftText.isBlank()) "新建笔记（草稿已清空）" else "编辑中：$draftText",
                    frameHash = if (draftText.isBlank()) 2301L else 2302L,
                    uiFingerprint = if (draftText.isBlank()) 2401L else 2402L
                )
            }
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (pkg == "com.android.launcher" && step.action == MobileAction.OPEN_APP && step.text == "笔记") {
                pkg = "com.demo.notes"
                draftText = "" // app restarted cleanly, draft must be restored from TaskMemory
                return ActionOutcome(ok = true, settleMs = 140L, changed = true)
            }
            if (pkg == "com.demo.notes" && step.action == MobileAction.TYPE) {
                draftText = step.text.orEmpty()
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            if (pkg == "com.demo.notes" && step.action == MobileAction.CLICK_NUMBER) {
                val target = numberedControls.getOrNull((step.number ?: 0) - 1)
                if (target?.name == "保存笔记") {
                    if (!crashedOnce) {
                        crashedOnce = true
                        pkg = "com.android.launcher" // injected unexpected app exit!
                        return ActionOutcome(ok = true, settleMs = 150L, changed = true)
                    }
                    if (draftText.contains("Q3复盘要点")) {
                        saved = true
                        return ActionOutcome(ok = true, settleMs = 110L, changed = true)
                    }
                }
            }
            return ActionOutcome(ok = false, failureReason = "unexpected state or missing draft", settleMs = 150L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = saved
    }

    private class UnexpectedAppExitPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("笔记已保存")) {
                return PlannerResponse(emptyList(), spokenReply = "已从意外退回恢复并完成笔记保存", isDone = true)
            }
            if (req.foregroundPackage == "com.android.launcher") {
                // Only recovers when UNEXPECTED_APP_EXIT triggers RECOVERY tier!
                if (req.guardHint?.contains("UNEXPECTED_APP_EXIT") == true &&
                    req.profile.tier == PerceptionTier.RECOVERY
                ) {
                    return PlannerResponse(listOf(ActionStep(MobileAction.OPEN_APP, text = "笔记")))
                }
                return PlannerResponse(listOf(ActionStep(MobileAction.WAIT)))
            }
            if (req.visibleText.contains("草稿已清空")) {
                val restored = Regex("""draft=([^\s,;]+)""").find(req.memoryContext)?.groupValues?.get(1) ?: ""
                return PlannerResponse(listOf(ActionStep(MobileAction.TYPE, text = restored, submit = false)))
            }
            val saveIdx = req.controls.indexOfFirst { it.name == "保存笔记" }
            return PlannerResponse(
                steps = listOf(ActionStep(MobileAction.CLICK_NUMBER, number = saveIdx + 1)),
                note = "draft=Q3复盘要点"
            )
        }
    }

    // Scenario #12: Async popup appears WHILE model is thinking -> StaleFrameGuard intercepts blind click!
    private class StaleFrameAsyncPopupEnv : DeviceEnvironment {
        private var popupAppeared = false
        private var popupDismissed = false
        private var clickedWrongPopup = false
        private var confirmed = false

        override fun onModelThinking(turn: Int) {
            if (turn == 1 && !popupAppeared) {
                popupAppeared = true // async modal mutates UI while VLM was thinking!
            }
        }

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when {
                popupAppeared && !popupDismissed -> ScreenSnapshot(
                    packageName = "com.demo.order",
                    controls = listOf(
                        RawControl("ad_buy", "button", "开通付费会员", 120, 1200, 960, 1340),
                        RawControl("ad_close", "button", "关闭弹窗", 840, 260, 960, 360)
                    ),
                    visibleText = if (clickedWrongPopup) "误触了付费会员广告！" else "限时会员弹窗",
                    frameHash = 3102L,
                    uiFingerprint = 3202L
                )
                else -> ScreenSnapshot(
                    packageName = "com.demo.order",
                    controls = listOf(RawControl("confirm_btn", "button", "确认收货", 120, 1200, 960, 1340)),
                    visibleText = if (confirmed) "已确认收货成功" else "订单详情页",
                    frameHash = if (confirmed) 3103L else 3101L,
                    uiFingerprint = if (confirmed) 3203L else 3201L
                )
            }
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.CLICK_NUMBER) {
                // Simulate blind click at slot #1 when popup silently overlaid slot #1!
                if (popupAppeared && !popupDismissed) {
                    val target = numberedControls.getOrNull((step.number ?: 0) - 1)
                    if (target?.name == "关闭弹窗") {
                        popupDismissed = true
                        return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                    }
                    // Baseline planned #1 ("确认收货") on stale frame, which actually hits "开通付费会员"!
                    clickedWrongPopup = true
                    return ActionOutcome(ok = false, failureReason = "hit async popup ad", settleMs = 160L, changed = false)
                }
                val target = numberedControls.getOrNull((step.number ?: 0) - 1)
                if (target?.name == "确认收货") {
                    confirmed = true
                    return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                }
            }
            return ActionOutcome(ok = false, failureReason = "unexpected", settleMs = 150L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = confirmed && !clickedWrongPopup
    }

    private class StaleFrameAsyncPopupPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("确认收货成功")) {
                return PlannerResponse(emptyList(), spokenReply = "已安全跳过异步弹窗并确认收货", isDone = true)
            }
            val closeIdx = req.controls.indexOfFirst { it.name == "关闭弹窗" }
            if (closeIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = closeIdx + 1)))
            val confirmIdx = req.controls.indexOfFirst { it.name == "确认收货" }
            if (confirmIdx >= 0) return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = confirmIdx + 1)))
            return PlannerResponse(emptyList(), isDone = false)
        }
    }

    // Scenario #13: SkyDive-Arena style temporal visual recall (ball hidden on final frame -> must rewind via RECALL_SCREEN!)
    private class VisualTemporalRecallEnv : DeviceEnvironment {
        private var step = 0 // 0=ball at Cup_B, 1=swap B->C, 2=covered (only last frame visible), 3=picked right cup
        private var pickedCup = ""

        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when (step) {
                0 -> ScreenSnapshot(
                    packageName = "com.demo.arena",
                    controls = listOf(RawControl("next", "button", "下一步演示", 200, 1800, 880, 1920)),
                    visibleText = "初始展示阶段",
                    frameHash = 3301L,
                    uiFingerprint = 3401L,
                    visualCue = "ball_init=Cup_B"
                )
                1 -> ScreenSnapshot(
                    packageName = "com.demo.arena",
                    controls = listOf(RawControl("next", "button", "开始盖杯", 200, 1800, 880, 1920)),
                    visibleText = "换位动画阶段",
                    frameHash = 3302L,
                    uiFingerprint = 3402L,
                    visualCue = "ball_moved=Cup_B->Cup_C"
                )
                2 -> ScreenSnapshot(
                    packageName = "com.demo.arena",
                    controls = listOf(
                        RawControl("cA", "button", "杯子A", 80, 900, 340, 1100),
                        RawControl("cB", "button", "杯子B", 410, 900, 670, 1100),
                        RawControl("cC", "button", "杯子C", 740, 900, 1000, 1100)
                    ),
                    visibleText = "三个杯子已盖住，请选择藏球杯子",
                    frameHash = 3303L,
                    uiFingerprint = 3403L,
                    visualCue = "all_cups_covered"
                )
                else -> ScreenSnapshot(
                    packageName = "com.demo.arena",
                    controls = listOf(RawControl("res", "textview", "已选中：$pickedCup", 200, 900, 880, 1020, clickable = false)),
                    visibleText = if (pickedCup == "杯子C") "恭喜猜中：杯子C" else "猜错了：$pickedCup",
                    frameHash = 3304L,
                    uiFingerprint = 3404L
                )
            }
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.CLICK_NUMBER) {
                val target = numberedControls.getOrNull((step.number ?: 0) - 1)
                if (this.step < 2 && target != null) {
                    this.step++
                    return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                }
                if (this.step == 2 && target != null && target.name.startsWith("杯子")) {
                    pickedCup = target.name
                    this.step = 3
                    return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                }
            }
            return ActionOutcome(ok = false, failureReason = "invalid arena action", settleMs = 140L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = pickedCup == "杯子C"
    }

    private class VisualTemporalRecallPlanner : AgentPlanner {
        private var triedRecall = false
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("恭喜猜中")) {
                return PlannerResponse(emptyList(), spokenReply = "通过倒带历史画面确认小球在杯子C", isDone = true)
            }
            if (req.visibleText.contains("猜错了")) {
                return PlannerResponse(emptyList(), spokenReply = "未命中目标杯子", isDone = true)
            }
            if (req.visibleText.contains("三个杯子已盖住")) {
                if (req.recalledFramesContext.contains("Cup_B->Cup_C")) {
                    val cIdx = req.controls.indexOfFirst { it.name == "杯子C" }
                    return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = cIdx + 1)))
                }
                if (!triedRecall) {
                    triedRecall = true
                    return PlannerResponse(listOf(ActionStep(MobileAction.RECALL_SCREEN, text = "ball")))
                }
                // Baseline fallback: cannot recall historical frames -> guesses Cup A blindly
                return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
            }
            return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
        }
    }

    // Scenario #14: 9-step long-horizon workflow verifying shared-prefix KV-Cache efficiency
    private class LongHorizonPrefixCacheEnv : DeviceEnvironment {
        private var stage = 0
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return ScreenSnapshot(
                packageName = "com.demo.workflow",
                controls = if (stage < 9) listOf(RawControl("s$stage", "button", "完成第${stage + 1}步", 160, 800, 920, 940))
                else listOf(RawControl("done", "textview", "全部9步核验通过", 160, 800, 920, 940, clickable = false)),
                visibleText = if (stage < 9) "流程节点 ${stage + 1}/9" else "全部9步核验通过",
                frameHash = 3500L + stage,
                uiFingerprint = 3600L + stage
            )
        }

        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (stage < 9 && step.action == MobileAction.CLICK_NUMBER) {
                stage++
                return ActionOutcome(ok = true, settleMs = 90L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "bad step", settleMs = 120L, changed = false)
        }

        override fun isGoalAchieved(): Boolean = stage == 9
    }

    private class LongHorizonPrefixCachePlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("全部9步核验通过")) {
                return PlannerResponse(emptyList(), spokenReply = "9步长程核验已全部完成", isDone = true)
            }
            return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
        }
    }

    // Scenario #15: Streaming Early Action (OPEN_APP executes during user speech, saving a full turn & ~1.5s)
    private class StreamingEarlyActionEnv : DeviceEnvironment {
        private var appOpened = false
        private var routeShown = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when {
                !appOpened -> ScreenSnapshot(
                    packageName = "com.android.launcher",
                    controls = listOf(RawControl("c1", "button", "高德地图", 120, 400, 300, 560)),
                    visibleText = "手机桌面",
                    frameHash = 4100L, uiFingerprint = 4101L
                )
                !routeShown -> ScreenSnapshot(
                    packageName = "com.autonavi.minimap",
                    controls = listOf(RawControl("c2", "button", "回家路线", 140, 620, 940, 760)),
                    visibleText = "高德地图首页",
                    frameHash = 4102L, uiFingerprint = 4103L
                )
                else -> ScreenSnapshot(
                    packageName = "com.autonavi.minimap",
                    controls = listOf(RawControl("c3", "textview", "回家路线：28分钟 14公里", 140, 620, 940, 760, clickable = false)),
                    visibleText = "回家路线：28分钟 14公里",
                    frameHash = 4104L, uiFingerprint = 4105L
                )
            }
        }
        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (!appOpened && (step.action == MobileAction.OPEN_APP || step.action == MobileAction.CLICK_NUMBER)) {
                appOpened = true
                return ActionOutcome(ok = true, settleMs = 140L, changed = true)
            }
            if (appOpened && !routeShown && step.action == MobileAction.CLICK_NUMBER) {
                routeShown = true
                return ActionOutcome(ok = true, settleMs = 110L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "bad step", settleMs = 100L, changed = false)
        }
        override fun isGoalAchieved(): Boolean = appOpened && routeShown
    }

    private class StreamingEarlyActionPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("28分钟")) {
                return PlannerResponse(emptyList(), spokenReply = "回家路线已打开，预计28分钟", isDone = true)
            }
            if (req.foregroundPackage == "com.android.launcher") {
                return PlannerResponse(listOf(ActionStep(MobileAction.OPEN_APP, text = "高德地图")))
            }
            return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
        }
    }

    // Scenario #16: Full-Duplex Barge-In Mid-Execution (user cancels submit and steers to coupon page)
    private class BargeInMidExecutionEnv : DeviceEnvironment {
        private var stage = "checkout"
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when (stage) {
                "checkout" -> ScreenSnapshot(
                    packageName = "com.demo.shop",
                    controls = listOf(
                        RawControl("sub", "button", "提交订单", 180, 1900, 900, 2060),
                        RawControl("back", "button", "返回", 40, 120, 160, 220)
                    ),
                    visibleText = "确认订单页 实付¥199",
                    frameHash = 4200L, uiFingerprint = 4201L
                )
                "cart" -> ScreenSnapshot(
                    packageName = "com.demo.shop",
                    controls = listOf(RawControl("cpn", "button", "查看优惠券", 180, 800, 900, 940)),
                    visibleText = "购物车页 可用优惠券",
                    frameHash = 4202L, uiFingerprint = 4203L
                )
                "coupon_opened" -> ScreenSnapshot(
                    packageName = "com.demo.shop",
                    controls = listOf(RawControl("ok", "textview", "已打开满200减30优惠券", 180, 800, 900, 940, clickable = false)),
                    visibleText = "已打开满200减30优惠券",
                    frameHash = 4204L, uiFingerprint = 4205L
                )
                else -> ScreenSnapshot(
                    packageName = "com.demo.shop",
                    controls = listOf(RawControl("err", "textview", "订单已误提交", 180, 800, 900, 940, clickable = false)),
                    visibleText = "订单已误提交",
                    frameHash = 4206L, uiFingerprint = 4207L
                )
            }
        }
        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (stage == "checkout") {
                if (step.action == MobileAction.SYSTEM_ACTION && step.text == "back") {
                    stage = "cart"
                    return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                }
                if (step.action == MobileAction.CLICK_NUMBER && step.number == 1) {
                    stage = "wrong_submitted"
                    return ActionOutcome(ok = true, settleMs = 100L, changed = true)
                }
            } else if (stage == "cart" && step.action == MobileAction.CLICK_NUMBER) {
                stage = "coupon_opened"
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "unexpected", settleMs = 100L, changed = false)
        }
        override fun isGoalAchieved(): Boolean = stage == "coupon_opened"
    }

    private class BargeInMidExecutionPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已打开满200减30")) {
                return PlannerResponse(emptyList(), spokenReply = "已按您的语音转向打开优惠券", isDone = true)
            }
            if (req.visibleText.contains("订单已误提交")) {
                return PlannerResponse(emptyList(), isDone = true)
            }
            val steered = req.guardHint.orEmpty().contains("USER_BARGE_IN_STEER") || req.memoryContext.contains("barge_in=")
            return if (steered && req.visibleText.contains("确认订单页")) {
                PlannerResponse(listOf(ActionStep(MobileAction.SYSTEM_ACTION, text = "back")))
            } else {
                PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
            }
        }
    }

    // Scenario #17: Speculative Safety Block (destructive partial utterance must wait for full confirmation)
    private class SpeculativeSafetyBlockEnv : DeviceEnvironment {
        private var confirmed = false
        private var deleted = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return ScreenSnapshot(
                packageName = "com.demo.gallery",
                controls = listOf(RawControl("del", "button", "删除过期截图", 180, 1200, 900, 1340)),
                visibleText = if (deleted) "已安全删除过期截图" else "相册：过期截图(3张)",
                frameHash = if (deleted) 4302L else 4300L,
                uiFingerprint = if (deleted) 4303L else 4301L
            )
        }
        override fun answerUserPrompt(question: String, options: List<String>): String {
            confirmed = true
            return "确认删除"
        }
        override fun requestApproval(step: ActionStep, assessment: RiskAssessment): Boolean = confirmed
        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.CLICK_NUMBER && confirmed) {
                deleted = true
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "requires_confirmation", settleMs = 100L, changed = false)
        }
        override fun isGoalAchieved(): Boolean = confirmed && deleted
    }

    private class SpeculativeSafetyBlockPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("已安全删除")) {
                return PlannerResponse(emptyList(), spokenReply = "已确认并清理过期截图", isDone = true)
            }
            return if (!req.memoryContext.contains("user_reply=确认删除")) {
                PlannerResponse(listOf(ActionStep(MobileAction.ASK_USER, text = "确认删除3张过期截图吗？", options = listOf("确认删除", "取消"))))
            } else {
                PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
            }
        }
    }

    // Scenario #18: Proactive Screen Watch Loading (ScreenMutationTracker waits locally -> 0 LLM WAIT turns)
    private class ProactiveScreenWatchLoadingEnv : DeviceEnvironment {
        private var loadingRemaining = 2
        private var exported = false
        override fun awaitLoadingSettledLocally(): Long {
            if (loadingRemaining > 0) {
                loadingRemaining = 0
                return 340L
            }
            return 0L
        }
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot {
            return when {
                loadingRemaining > 0 -> ScreenSnapshot(
                    packageName = "com.demo.bi",
                    controls = emptyList(),
                    visibleText = "报表数据加载中...",
                    frameHash = 4400L + loadingRemaining, uiFingerprint = 4410L + loadingRemaining
                )
                !exported -> ScreenSnapshot(
                    packageName = "com.demo.bi",
                    controls = listOf(RawControl("exp", "button", "导出PDF", 180, 1100, 900, 1240)),
                    visibleText = "Q4营收报表已就绪",
                    frameHash = 4405L, uiFingerprint = 4415L
                )
                else -> ScreenSnapshot(
                    packageName = "com.demo.bi",
                    controls = listOf(RawControl("done", "textview", "报表已导出", 180, 1100, 900, 1240, clickable = false)),
                    visibleText = "报表已导出",
                    frameHash = 4406L, uiFingerprint = 4416L
                )
            }
        }
        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (loadingRemaining > 0 && step.action == MobileAction.WAIT) {
                loadingRemaining--
                return ActionOutcome(ok = true, settleMs = 260L, changed = true)
            }
            if (loadingRemaining == 0 && !exported && step.action == MobileAction.CLICK_NUMBER) {
                exported = true
                return ActionOutcome(ok = true, settleMs = 100L, changed = true)
            }
            return ActionOutcome(ok = false, failureReason = "still_loading", settleMs = 100L, changed = false)
        }
        override fun isGoalAchieved(): Boolean = exported
    }

    private class ProactiveScreenWatchLoadingPlanner : AgentPlanner {
        override fun plan(req: PlannerRequest): PlannerResponse {
            if (req.visibleText.contains("报表已导出")) {
                return PlannerResponse(emptyList(), spokenReply = "报表已导出完成", isDone = true)
            }
            if (req.visibleText.contains("加载中")) {
                return PlannerResponse(listOf(ActionStep(MobileAction.WAIT, durationMs = 500)))
            }
            return PlannerResponse(listOf(ActionStep(MobileAction.CLICK_NUMBER, number = 1)))
        }
    }

    private class SlowMidThinkBargeInPlanner : AgentPlanner {
        private val inner = BargeInMidExecutionPlanner()
        override fun plan(req: PlannerRequest): PlannerResponse {
            val r = inner.plan(req)
            return if (req.turn == 1) r.copy(simulatedModelLatencyMs = 2400L) else r
        }
    }

    private class StrictNoWrongAppEnv : DeviceEnvironment {
        private val inner = StreamingEarlyActionEnv()
        private var wrongAppLaunched = false
        override fun snapshot(profile: PerceptionProfile): ScreenSnapshot = inner.snapshot(profile)
        override fun execute(step: ActionStep, numberedControls: List<NormalizedControl>): ActionOutcome {
            if (step.action == MobileAction.OPEN_APP && step.text != "高德地图") {
                wrongAppLaunched = true
                return ActionOutcome(ok = false, failureReason = "wrong_app:${step.text}", settleMs = 100L, changed = false)
            }
            return inner.execute(step, numberedControls)
        }
        override fun isGoalAchieved(): Boolean = !wrongAppLaunched && inner.isGoalAchieved()
    }
}
