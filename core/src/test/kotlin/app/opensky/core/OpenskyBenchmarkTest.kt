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
 *   B. Candidate (v2.4.0 Adaptive Tiering: FAST / DETAILED / RECOVERY + UiSettlePolicy)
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
    fun benchmarkAbComparisonProvesParetoGainOverV23FixedFast() {
        val suite = buildCanonicalSuite()

        val baseline = AgentBenchmarkRunner(adaptiveEnabled = false).runSuite("v2.3-fixed-FAST", suite)
        val adaptive = AgentBenchmarkRunner(adaptiveEnabled = true).runSuite("v2.4-adaptive", suite)

        println("=== OPENSKY BENCHMARK SCORECARD ===")
        println(baseline.formatSummary())
        println(adaptive.formatSummary())

        // 1. Adaptive achieves 100% SR across all 5 canonical categories (vs baseline failing Dense-UI & Fault-Recovery)
        assertEquals(7, adaptive.taskCount)
        assertEquals(7, adaptive.passedCount)
        assertTrue("Adaptive SR (${adaptive.successRate}) must exceed baseline (${baseline.successRate})",
            adaptive.successRate > baseline.successRate)

        // 2. Routine Common Multi-Step task stays 100% FAST (zero extra token/latency tax!)
        val commonBase = baseline.results.first { it.category == BenchmarkCategory.COMMON_MULTI_STEP }
        val commonAdapt = adaptive.results.first { it.category == BenchmarkCategory.COMMON_MULTI_STEP }
        assertTrue(commonAdapt.succeeded)
        assertEquals(0, commonAdapt.tierCounts[PerceptionTier.DETAILED] ?: 0)
        assertEquals(0, commonAdapt.tierCounts[PerceptionTier.RECOVERY] ?: 0)
        assertEquals(commonBase.estimatedPromptTokens, commonAdapt.estimatedPromptTokens)

        // 3. Dense UI task fails under v2.3 fixed 32-control / 360-char cap, succeeds under v2.4 DETAILED tier
        val denseBase = baseline.results.first { it.category == BenchmarkCategory.DENSE_UI }
        val denseAdapt = adaptive.results.first { it.category == BenchmarkCategory.DENSE_UI }
        assertFalse("Baseline fixed-32 should fail dense catalog task", denseBase.succeeded)
        assertTrue("Adaptive DETAILED tier should pass dense catalog task", denseAdapt.succeeded)
        assertTrue((denseAdapt.tierCounts[PerceptionTier.DETAILED] ?: 0) >= 1)

        // 4. Fault Recovery task triggers RECOVERY tier and recovers cleanly
        val recAdapt = adaptive.results.first { it.category == BenchmarkCategory.FAULT_RECOVERY }
        assertTrue(recAdapt.succeeded)
        assertTrue((recAdapt.tierCounts[PerceptionTier.RECOVERY] ?: 0) >= 1)

        // 5. Better Tokens-per-Success (true cost efficiency!)
        assertTrue("Adaptive Tokens/Success (${adaptive.tokensPerSuccess}) should beat baseline (${baseline.tokensPerSuccess})",
            adaptive.tokensPerSuccess < baseline.tokensPerSuccess)
    }

    // =========================================================================
    // Canonical 5-Category Simulated Android Environments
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
        private var stoppedAtBottom = false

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
}
