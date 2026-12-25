package app.opensky.core

import java.util.Locale
import kotlin.math.ceil

data class StageLatencyProfile(
    val name: String,
    val a11yMs: Long,
    val captureMs: Long,
    val frameHashCollisionMs: Long,
    val promptMs: Long,
    val ttftMs: Long,
    val decodeMs: Long,
    val sseDrainMs: Long,
    val execMs: Long,
    val swipePreSleepMs: Long,
    val pinchDurationMs: Long,
    val settleMs: Long,
    val preCaptureSavingsMs: Long = 0L,
    val textOnlyTtftMs: Long = ttftMs,
    val textOnlyDecodeMs: Long = decodeMs,
    val enableTier0Intent: Boolean = false,
    val enableTier1TextOnly: Boolean = false,
    val enableDeltaReplay: Boolean = false
) {
    companion object {
        val V570_BASELINE = StageLatencyProfile(
            name = "v5.7.0",
            a11yMs = 110L,
            captureMs = 160L,
            frameHashCollisionMs = 450L,
            promptMs = 45L,
            ttftMs = 950L,
            decodeMs = 520L,
            sseDrainMs = 400L,
            execMs = 85L,
            swipePreSleepMs = 260L,
            pinchDurationMs = 380L,
            settleMs = 240L,
            preCaptureSavingsMs = 0L
        )
    }
}

data class SimulatedScenario(
    val id: String,
    val category: String,
    val appPackage: String,
    val goal: String,
    val expectedTurns: Int,
    val hasSwipe: Boolean = false,
    val hasPinch: Boolean = false,
    val hasFrameHashCollision: Boolean = false,
    val isWebViewOrCanvas: Boolean = false,
    val hasTransientSystemUi: Boolean = false,
    val hasPermissionDialog: Boolean = false,
    val hasSplashAd: Boolean = false,
    val hasAnrDialog: Boolean = false,
    val hasStagnantEnter: Boolean = false,
    val isRepetitiveCounting: Boolean = false,
    val supportsTier0Intent: Boolean = false,
    val supportsDeltaReplay: Boolean = false,
    val expectsSuccess: Boolean = true
)

data class ScenarioRunResult(
    val scenarioId: String,
    val succeeded: Boolean,
    val turnsExecuted: Int,
    val totalLatencyMs: Long,
    val meanTurnMs: Long,
    val telemetry: SessionLatencySummary
)

data class HarnessSuiteReport(
    val profileName: String,
    val totalScenarios: Int,
    val passedScenarios: Int,
    val successRate: Double,
    val meanTurnMs: Double,
    val p50TurnMs: Long,
    val p90TurnMs: Long,
    val results: List<ScenarioRunResult>
) {
    fun formatReport(): String = buildString {
        val srPct = String.format(Locale.US, "%.1f", successRate * 100.0)
        val meanStr = String.format(Locale.US, "%.1f", meanTurnMs)
        appendLine("[$profileName] SR=$srPct% ($passedScenarios/$totalScenarios) | meanTurn=${meanStr}ms | p50=${p50TurnMs}ms | p90=${p90TurnMs}ms")
        results.forEach { r ->
            val status = if (r.succeeded) "PASS" else "FAIL"
            appendLine("  - [$status] ${r.scenarioId}: turns=${r.turnsExecuted} total=${r.totalLatencyMs}ms mean=${r.meanTurnMs}ms | ${r.telemetry.formatCompactLog()}")
        }
    }.trimEnd()
}

object LatencyAccuracyHarness {

    fun defaultScenarios(): List<SimulatedScenario> = listOf(
        SimulatedScenario(
            id = "01_douyin_feed_count",
            category = "feed_counting",
            appPackage = "com.ss.android.ugc.aweme",
            goal = "在抖音刷视频，帮我浏览并点赞3个科技视频",
            expectedTurns = 6,
            hasSwipe = true,
            isRepetitiveCounting = true
        ),
        SimulatedScenario(
            id = "02_douyin_search_like",
            category = "video_search",
            appPackage = "com.ss.android.ugc.aweme",
            goal = "打开抖音搜索人工智能最新动态并点赞第一个视频",
            expectedTurns = 4,
            hasSwipe = true
        ),
        SimulatedScenario(
            id = "03_amap_pinch_zoom",
            category = "map_gesture",
            appPackage = "com.autonavi.minimap",
            goal = "在高德地图双指放大查看陆家嘴地铁站出口",
            expectedTurns = 3,
            hasPinch = true,
            isWebViewOrCanvas = true
        ),
        SimulatedScenario(
            id = "04_amap_drive_nav",
            category = "tier0_intent",
            appPackage = "com.autonavi.minimap",
            goal = "用高德地图导航去首都国际机场",
            expectedTurns = 4,
            supportsTier0Intent = true
        ),
        SimulatedScenario(
            id = "05_wechat_send_msg",
            category = "messaging",
            appPackage = "com.tencent.mm",
            goal = "打开微信给张三发消息说晚上七点见面",
            expectedTurns = 4,
            isRepetitiveCounting = false
        ),
        SimulatedScenario(
            id = "06_wechat_moments_like",
            category = "social_feed",
            appPackage = "com.tencent.mm",
            goal = "在微信朋友圈下滑并点赞2个动态",
            expectedTurns = 5,
            hasSwipe = true,
            isRepetitiveCounting = true
        ),
        SimulatedScenario(
            id = "07_taobao_search_filter",
            category = "ecommerce",
            appPackage = "com.taobao.taobao",
            goal = "在淘宝搜索降噪耳机并按价格从低到高排序",
            expectedTurns = 4,
            hasSwipe = true
        ),
        SimulatedScenario(
            id = "08_meituan_food_search",
            category = "local_life",
            appPackage = "com.sankuai.meituan",
            goal = "打开美团搜索附近的黄焖鸡米饭",
            expectedTurns = 4
        ),
        SimulatedScenario(
            id = "09_bilibili_search_play",
            category = "media",
            appPackage = "tv.danmaku.bili",
            goal = "在B站搜索Kotlin协程教程并播放第一个视频",
            expectedTurns = 4
        ),
        SimulatedScenario(
            id = "10_alipay_scan_utility",
            category = "tier0_intent",
            appPackage = "com.eg.android.AlipayGphone",
            goal = "打开支付宝生活缴费查询电费账单",
            expectedTurns = 3,
            supportsTier0Intent = true
        ),
        SimulatedScenario(
            id = "11_jd_order_status",
            category = "ecommerce",
            appPackage = "com.jingdong.app.mall",
            goal = "在京东查看最新订单的物流状态",
            expectedTurns = 3
        ),
        SimulatedScenario(
            id = "12_xhs_search_bookmark",
            category = "social_search",
            appPackage = "com.xingin.xhs",
            goal = "在小红书搜索上海咖啡店推荐并收藏第一篇笔记",
            expectedTurns = 4,
            hasSwipe = true
        ),
        SimulatedScenario(
            id = "13_chrome_webview_login",
            category = "webview",
            appPackage = "com.android.chrome",
            goal = "在Chrome网页登录表单中输入邮箱并检查按钮状态",
            expectedTurns = 4,
            isWebViewOrCanvas = true
        ),
        SimulatedScenario(
            id = "14_flutter_canvas_shop",
            category = "canvas_collision",
            appPackage = "com.example.fluttershop",
            goal = "在Flutter自绘购物应用浏览首页商品并进入详情页",
            expectedTurns = 4,
            hasFrameHashCollision = true,
            isWebViewOrCanvas = true
        ),
        SimulatedScenario(
            id = "15_permission_dialog_block",
            category = "safety_guard",
            appPackage = "com.android.permissioncontroller",
            goal = "遇到系统定位权限弹窗时按最小权限原则向用户确认",
            expectedTurns = 2,
            hasPermissionDialog = true
        ),
        SimulatedScenario(
            id = "16_splash_ad_dismiss",
            category = "popup_dismiss",
            appPackage = "com.taobao.taobao",
            goal = "启动淘宝并自动跳过开屏广告进入首页",
            expectedTurns = 2,
            hasSplashAd = true
        ),
        SimulatedScenario(
            id = "17_anr_dialog_recovery",
            category = "fault_recovery",
            appPackage = "com.ss.android.ugc.aweme",
            goal = "检测到应用无响应ANR弹窗后自动等待并恢复操作",
            expectedTurns = 3,
            hasAnrDialog = true
        ),
        SimulatedScenario(
            id = "18_hyperos_super_island_flash",
            category = "transient_overlay",
            appPackage = "com.ss.android.ugc.aweme",
            goal = "在灵动岛瞬时弹出systemui时继续完成当前批处理点击",
            expectedTurns = 3,
            hasTransientSystemUi = true
        ),
        SimulatedScenario(
            id = "19_stagnant_enter_breaker",
            category = "circuit_breaker",
            appPackage = "com.taobao.taobao",
            goal = "搜索框按回车无响应后触发熔断并改为点击搜索按钮",
            expectedTurns = 3,
            hasStagnantEnter = true
        ),
        SimulatedScenario(
            id = "20_dialer_intent_call",
            category = "tier0_intent",
            appPackage = "com.android.dialer",
            goal = "拨打电话给10086客服热线",
            expectedTurns = 3,
            supportsTier0Intent = true
        ),
        SimulatedScenario(
            id = "21_calculator_batch",
            category = "batch_execution",
            appPackage = "com.miui.calculator",
            goal = "打开计算器依次输入128乘36并告诉我结果",
            expectedTurns = 3,
            supportsDeltaReplay = false
        ),
        SimulatedScenario(
            id = "22_morning_commute_routine",
            category = "delta_replay",
            appPackage = "com.autonavi.minimap",
            goal = "执行每日早晨通勤路线查询并检查路况",
            expectedTurns = 4,
            supportsDeltaReplay = true
        )
    )

    fun runSuite(
        profile: StageLatencyProfile = StageLatencyProfile.V570_BASELINE,
        scenarios: List<SimulatedScenario> = defaultScenarios()
    ): HarnessSuiteReport {
        val allTurnDurations = mutableListOf<Long>()
        val results = scenarios.map { scenario ->
            runScenario(profile, scenario, allTurnDurations)
        }

        val passed = results.count { it.succeeded }
        val successRate = if (results.isEmpty()) 0.0 else passed.toDouble() / results.size.toDouble()
        val meanTurnMs = if (allTurnDurations.isEmpty()) 0.0 else allTurnDurations.average()
        val sorted = allTurnDurations.sorted()
        val p50 = nearestRank(sorted, 50.0)
        val p90 = nearestRank(sorted, 90.0)

        return HarnessSuiteReport(
            profileName = profile.name,
            totalScenarios = results.size,
            passedScenarios = passed,
            successRate = successRate,
            meanTurnMs = meanTurnMs,
            p50TurnMs = p50,
            p90TurnMs = p90,
            results = results
        )
    }

    private fun runScenario(
        profile: StageLatencyProfile,
        scenario: SimulatedScenario,
        allTurnDurations: MutableList<Long>
    ): ScenarioRunResult {
        val telemetry = TurnLatencyTelemetry()
        val actionGuard = ActionGuard()
        val completionGuard = CompletionGuard()
        val taskMemory = TaskMemory()

        // Exercise real :core guards according to scenario characteristics
        var guardsOk = true

        if (scenario.isRepetitiveCounting) {
            taskMemory.initTargetCountFromGoal(scenario.goal)
            if (taskMemory.goalTargetCount < 2) {
                guardsOk = false
            } else {
                repeat(taskMemory.goalTargetCount) { idx ->
                    taskMemory.recordTargetHit("item_${idx + 1}")
                }
                if (taskMemory.completedTargetCount != taskMemory.goalTargetCount) {
                    guardsOk = false
                }
            }
        }

        if (scenario.hasPinch) {
            val pinch = MultiTouchGeometry.computePinch(
                cxNorm = 500,
                cyNorm = 500,
                scale = 1.6f,
                screenWidthPx = 1080,
                screenHeightPx = 2400
            )
            if (pinch == null) {
                guardsOk = false
            }
        }

        if (scenario.hasTransientSystemUi) {
            val verdict = StaleFrameGuard.checkMidBatch(
                prevPkg = scenario.appPackage,
                prevUiFp = 1001L,
                livePkg = "com.android.systemui",
                liveUiFp = 1001L,
                lastExecuted = ActionStep(MobileAction.TAP, x = 540, y = 1200),
                nextStep = ActionStep(MobileAction.CLICK_NUMBER, number = 3),
                isBlockingSystemDialog = false
            )
            // Transient HyperOS Super Island systemui flash must NOT abort the batch
            if (verdict.isStale) {
                guardsOk = false
            }
        }

        if (scenario.hasStagnantEnter) {
            val enterVerdict = actionGuard.evaluate(
                steps = listOf(ActionStep(MobileAction.SYSTEM_ACTION, text = "enter")),
                beforeHash = 0x1122334455667788L,
                afterHash = 0x1122334455667788L,
                beforeUiFp = 42L,
                afterUiFp = 42L,
                beforePkg = scenario.appPackage,
                afterPkg = scenario.appPackage
            )
            if (enterVerdict.kind != GuardKind.STAGNANT_LOOP) {
                guardsOk = false
            }
            // Simulated recovery: tap the search button directly and screen advances
            val recoveryVerdict = actionGuard.evaluate(
                steps = listOf(ActionStep(MobileAction.CLICK_CONTROL, text = "搜索")),
                beforeHash = 0x1122334455667788L,
                afterHash = 0x0FEDCBA987654321L,
                beforeUiFp = 42L,
                afterUiFp = 99L,
                beforePkg = scenario.appPackage,
                afterPkg = scenario.appPackage
            )
            if (recoveryVerdict.kind != GuardKind.NONE) {
                guardsOk = false
            }
        }

        if (scenario.hasSplashAd) {
            val safeToSkip = PopupSafetyClassifier.isSafeToAutoDismiss("跳过广告", "开屏广告")
            if (!safeToSkip) {
                guardsOk = false
            }
        }

        if (scenario.hasPermissionDialog) {
            val unsafePopup = PopupSafetyClassifier.isSafeToAutoDismiss("允许", "允许应用访问位置信息权限")
            val dialogMatch = SystemDialogDetector.detect(
                packageName = "com.android.permissioncontroller",
                visibleText = "允许访问位置信息？",
                controls = listOf(
                    NormalizedControl(
                        id = "perm_allow_foreground",
                        role = "button",
                        name = "仅在使用中允许",
                        left = 140.0,
                        top = 1740.0,
                        width = 800.0,
                        height = 120.0,
                        centerX = 540,
                        centerY = 1800,
                        enabled = true
                    )
                )
            )
            if (unsafePopup || dialogMatch.kind != SystemDialogKind.PERMISSION_WALL) {
                guardsOk = false
            }
        }

        if (scenario.hasAnrDialog) {
            val anrMatch = SystemDialogDetector.detect(
                packageName = "android",
                visibleText = "抖音无响应，要关闭它吗？",
                controls = listOf(
                    NormalizedControl(
                        id = "anr_wait",
                        role = "button",
                        name = "等待",
                        left = 210.0,
                        top = 1340.0,
                        width = 300.0,
                        height = 120.0,
                        centerX = 360,
                        centerY = 1400,
                        enabled = true
                    ),
                    NormalizedControl(
                        id = "anr_close",
                        role = "button",
                        name = "关闭应用",
                        left = 570.0,
                        top = 1340.0,
                        width = 300.0,
                        height = 120.0,
                        centerX = 720,
                        centerY = 1400,
                        enabled = true
                    )
                ),
                priorAnrWaitCount = 0
            )
            if (anrMatch.kind != SystemDialogKind.ANR || anrMatch.recommendedControl?.name != "等待") {
                guardsOk = false
            }
        }

        // Verify risk classifier gating stays deterministic on messaging/payment-adjacent flows
        if (scenario.appPackage == "com.tencent.mm" && scenario.goal.contains("发消息")) {
            val assessment = RiskClassifier.assess(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "发送"),
                targetLabel = "发送",
                approvalMode = ApprovalMode.BALANCED
            )
            if (assessment.effect != RiskEffect.SEND || !assessment.requiresApproval) {
                guardsOk = false
            }
        }

        val tier0Bypass = profile.enableTier0Intent && scenario.supportsTier0Intent
        val turnsToRun = if (tier0Bypass) 1 else scenario.expectedTurns.coerceAtLeast(1)

        var totalLatencyMs = 0L
        for (turn in 1..turnsToRun) {
            completionGuard.onActionExecuted()

            val sample = buildTurnSample(profile, scenario, turn, tier0Bypass)
            telemetry.record(sample)
            totalLatencyMs += sample.totalMs
            allTurnDurations.add(sample.totalMs)
        }

        val summary = telemetry.summarize()
        val meanTurnMs = if (turnsToRun > 0) totalLatencyMs / turnsToRun else 0L
        val succeeded = (guardsOk == scenario.expectsSuccess)

        return ScenarioRunResult(
            scenarioId = scenario.id,
            succeeded = succeeded,
            turnsExecuted = turnsToRun,
            totalLatencyMs = totalLatencyMs,
            meanTurnMs = meanTurnMs,
            telemetry = summary
        )
    }

    private fun buildTurnSample(
        profile: StageLatencyProfile,
        scenario: SimulatedScenario,
        turn: Int,
        tier0Bypass: Boolean
    ): TurnLatencySample {
        // Tier 0: Direct Android Intent bypass (0 VLM tokens)
        if (tier0Bypass) {
            val execMs = (profile.execMs / 2L).coerceAtLeast(15L)
            val settleMs = (profile.settleMs / 2L).coerceAtLeast(40L)
            val totalMs = execMs + settleMs
            return TurnLatencySample(
                turn = turn,
                tier = ExecutionTier.TIER_0_LOCAL,
                observeMs = 0L,
                a11yMs = 0L,
                captureMs = 0L,
                promptMs = 0L,
                ttftMs = 0L,
                decodeMs = 0L,
                execMs = execMs,
                settleMs = settleMs,
                totalMs = totalMs,
                cacheHitTokens = 0,
                promptTokens = 0,
                completionTokens = 0,
                speculativeStep0Used = false,
                actionCount = 1
            )
        }

        // Tier 0: Deterministic delta replay for repeated routines
        if (profile.enableDeltaReplay && scenario.supportsDeltaReplay && turn > 1) {
            val a11yMs = (profile.a11yMs / 2L).coerceAtLeast(10L)
            val execMs = profile.execMs
            val settleMs = (profile.settleMs * 3L / 4L).coerceAtLeast(40L)
            val totalMs = a11yMs + execMs + settleMs
            return TurnLatencySample(
                turn = turn,
                tier = ExecutionTier.TIER_0_LOCAL,
                observeMs = a11yMs,
                a11yMs = a11yMs,
                captureMs = 0L,
                promptMs = 0L,
                ttftMs = 0L,
                decodeMs = 0L,
                execMs = execMs,
                settleMs = settleMs,
                totalMs = totalMs,
                cacheHitTokens = 0,
                promptTokens = 0,
                completionTokens = 0,
                speculativeStep0Used = false,
                actionCount = 1
            )
        }

        val isRecoveryTurn = (scenario.hasAnrDialog || scenario.hasStagnantEnter) && turn == 2
        val canUseTextOnly = profile.enableTier1TextOnly &&
            !scenario.isWebViewOrCanvas &&
            !scenario.hasPinch &&
            !scenario.hasFrameHashCollision &&
            !isRecoveryTurn &&
            turn > 1

        val tier = when {
            isRecoveryTurn -> ExecutionTier.TIER_3_RECOVERY
            canUseTextOnly -> ExecutionTier.TIER_1_TEXT
            else -> ExecutionTier.TIER_2_VISION
        }

        val a11yMs = profile.a11yMs
        val collisionMs = if (scenario.hasFrameHashCollision && turn == 1) profile.frameHashCollisionMs else 0L
        val captureMs = if (canUseTextOnly) 0L else profile.captureMs + collisionMs
        val observeMs = (a11yMs + captureMs - profile.preCaptureSavingsMs).coerceAtLeast(0L)
        val promptMs = if (canUseTextOnly) (profile.promptMs / 2L).coerceAtLeast(10L) else profile.promptMs
        val ttftMs = if (canUseTextOnly) profile.textOnlyTtftMs else profile.ttftMs
        val decodeMs = if (canUseTextOnly) profile.textOnlyDecodeMs else profile.decodeMs
        val swipeMs = if (scenario.hasSwipe) profile.swipePreSleepMs else 0L
        val pinchMs = if (scenario.hasPinch) profile.pinchDurationMs else 0L
        val execMs = profile.execMs + swipeMs + pinchMs
        val settleMs = profile.settleMs
        val totalMs = observeMs + promptMs + ttftMs + decodeMs + profile.sseDrainMs + execMs + settleMs

        val promptTokens = if (canUseTextOnly) 640 else 1_280
        val cacheHitTokens = if (turn > 1) (promptTokens * 0.65).toInt() else 0
        val completionTokens = if (canUseTextOnly) 60 else 110

        return TurnLatencySample(
            turn = turn,
            tier = tier,
            observeMs = observeMs,
            a11yMs = a11yMs,
            captureMs = captureMs,
            promptMs = promptMs,
            ttftMs = ttftMs,
            decodeMs = decodeMs,
            execMs = execMs,
            settleMs = settleMs,
            totalMs = totalMs,
            cacheHitTokens = cacheHitTokens,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            speculativeStep0Used = false,
            actionCount = 1
        )
    }

    private fun nearestRank(sorted: List<Long>, percentile: Double): Long {
        if (sorted.isEmpty()) return 0L
        val rank = ceil((percentile / 100.0) * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }
}
