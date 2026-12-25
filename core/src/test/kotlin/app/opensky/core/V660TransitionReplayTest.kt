package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class V660TransitionReplayTest {

    companion object {
        val V610_LOCAL_PIPELINE = StageLatencyProfile.V570_BASELINE.copy(
            name = "v6.1.0-local",
            a11yMs = 65L,
            frameHashCollisionMs = 0L,
            swipePreSleepMs = 0L,
            pinchDurationMs = 280L,
            preCaptureSavingsMs = 120L
        )
        val V620_TRANSPORT = V610_LOCAL_PIPELINE.copy(
            name = "v6.2.0-transport",
            promptMs = 22L,
            sseDrainMs = 60L,
            preCaptureSavingsMs = 140L
        )
        val V630_PROMPT_CACHE = V620_TRANSPORT.copy(
            name = "v6.3.0-prompt-cache",
            promptMs = 14L,
            ttftMs = 680L,
            decodeMs = 460L
        )
        val V640_DSL_STREAMING = V630_PROMPT_CACHE.copy(
            name = "v6.4.0-dsl-streaming",
            decodeMs = 190L,
            settleMs = 155L
        )
        val V650_MULTI_TIER = V640_DSL_STREAMING.copy(
            name = "v6.5.0-multitier",
            textOnlyTtftMs = 260L,
            textOnlyDecodeMs = 110L,
            enableTier0Intent = true,
            enableTier1TextOnly = true
        )
        val V660_REPLAY = V650_MULTI_TIER.copy(
            name = "v6.6.0-replay",
            enableDeltaReplay = true
        )
    }

    @Test
    fun routeAExactMatchAndRouteBParamSubstitutionAndRouteCFallback() {
        val cache = TransitionReplayCache(maxEntries = 16)
        val pkg = "com.taobao.taobao"
        val homeSig = "sig_taobao_home_v1"
        val searchSig = "sig_taobao_search_v1"

        val exactEdge = TransitionEdge(
            packageName = pkg,
            normalizedGoalTemplate = "打开淘宝首页点击搜索框",
            structuralUiSignature = homeSig,
            actionTemplate = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索框"),
            targetControlFingerprint = ReplayControlFingerprint(
                text = "搜索框",
                role = "button",
                packageName = pkg
            )
        )
        val paramEdge = TransitionEdge(
            packageName = pkg,
            normalizedGoalTemplate = "打开淘宝搜索${GoalTemplateNormalizer.PARAM_TOKEN}",
            structuralUiSignature = searchSig,
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            ),
            targetControlFingerprint = ReplayControlFingerprint(
                text = "搜索商品",
                role = "textbox",
                packageName = pkg
            ),
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
        )

        assertTrue(cache.recordTransition(exactEdge))
        assertTrue(cache.recordTransition(paramEdge))

        // Route A: exact structural match
        val routeA = cache.lookup(pkg, "打开淘宝首页点击搜索框", homeSig)
        assertEquals(ReplayRoute.ROUTE_A_EXACT, routeA.route)
        assertNotNull(routeA.resolvedStep)
        assertEquals(MobileAction.CLICK_CONTROL, routeA.resolvedStep?.action)
        assertEquals("搜索框", routeA.resolvedStep?.text)

        // Route B: parameterized TYPE substitution without auto-submit
        val routeB = cache.lookup(pkg, "打开淘宝搜索蓝牙键盘", searchSig)
        assertEquals(ReplayRoute.ROUTE_B_PARAM_SUBSTITUTED, routeB.route)
        assertNotNull(routeB.resolvedStep)
        assertEquals(MobileAction.TYPE, routeB.resolvedStep?.action)
        assertEquals("蓝牙键盘", routeB.resolvedStep?.text)
        assertFalse("Substituted TYPE step must keep submit = false", routeB.resolvedStep?.submit ?: true)

        // Route C: changed structural UI signature falls back to cloud
        val routeC = cache.lookup(pkg, "打开淘宝搜索蓝牙键盘", "sig_taobao_search_redesigned_v2")
        assertEquals(ReplayRoute.ROUTE_C_CLOUD_FALLBACK, routeC.route)
        assertEquals(null, routeC.resolvedStep)
        assertEquals(null, routeC.matchedEdge)
    }

    @Test
    fun lruEvictionEnforcesMaxEntriesCap() {
        val cache = TransitionReplayCache(maxEntries = 3)
        val pkg = "com.example.app"
        val sig = "sig_v1"

        fun makeEdge(goal: String) = TransitionEdge(
            packageName = pkg,
            normalizedGoalTemplate = goal,
            structuralUiSignature = sig,
            actionTemplate = ActionStep(MobileAction.CLICK_CONTROL, text = goal)
        )

        assertTrue(cache.recordTransition(makeEdge("goal_1")))
        assertTrue(cache.recordTransition(makeEdge("goal_2")))
        assertTrue(cache.recordTransition(makeEdge("goal_3")))
        assertEquals(3, cache.size())

        // Touch edge 1 so edge 2 becomes least recently used
        val touched = cache.lookup(pkg, "goal_1", sig)
        assertEquals(ReplayRoute.ROUTE_A_EXACT, touched.route)

        // Insert edge 4 -> should evict edge 2
        assertTrue(cache.recordTransition(makeEdge("goal_4")))
        assertEquals(3, cache.size())

        assertEquals(
            "Least-recently-used edge 2 must be evicted",
            ReplayRoute.ROUTE_C_CLOUD_FALLBACK,
            cache.lookup(pkg, "goal_2", sig).route
        )
        assertEquals(ReplayRoute.ROUTE_A_EXACT, cache.lookup(pkg, "goal_1", sig).route)
        assertEquals(ReplayRoute.ROUTE_A_EXACT, cache.lookup(pkg, "goal_3", sig).route)
        assertEquals(ReplayRoute.ROUTE_A_EXACT, cache.lookup(pkg, "goal_4", sig).route)
    }

    @Test
    fun safetyGateBlocksHighRiskActionsSubmitAndControlMismatches() {
        val pkg = "com.taobao.taobao"
        val searchFp = ReplayControlFingerprint(
            text = "搜索",
            role = "button",
            packageName = pkg
        )
        val liveControls = listOf(
            searchFp,
            ReplayControlFingerprint(text = "取消", role = "button", packageName = pkg)
        )

        val blockedCases = listOf(
            "risk_send" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "发送", effect = RiskEffect.SEND),
                targetLabel = "发送",
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            ),
            "risk_pay" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "付款", effect = RiskEffect.PAY),
                targetLabel = "付款",
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            ),
            "risk_delete" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "删除", effect = RiskEffect.DELETE),
                targetLabel = "删除",
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            ),
            "type_submit_true" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.TYPE, text = "蓝牙键盘", submit = true),
                targetLabel = "搜索框",
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            ),
            "confirm_payment_label" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "确认支付"),
                targetLabel = "确认支付",
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            ),
            "package_mismatch" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索", effect = RiskEffect.NONE),
                targetLabel = "搜索",
                targetFingerprint = searchFp,
                liveControls = liveControls,
                currentPackage = "com.tencent.mm",
                structuralUiSignature = "sig_ok"
            ),
            "blank_ui_signature" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索", effect = RiskEffect.NONE),
                targetLabel = "搜索",
                targetFingerprint = searchFp,
                liveControls = liveControls,
                currentPackage = pkg,
                structuralUiSignature = "   "
            ),
            "missing_triple_match_wrong_role" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索", effect = RiskEffect.NONE),
                targetLabel = "搜索",
                targetFingerprint = searchFp,
                liveControls = listOf(
                    ReplayControlFingerprint(text = "搜索", role = "textbox", packageName = pkg)
                ),
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            ),
            "missing_triple_match_wrong_pkg" to ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索", effect = RiskEffect.NONE),
                targetLabel = "搜索",
                targetFingerprint = searchFp,
                liveControls = listOf(
                    ReplayControlFingerprint(text = "搜索", role = "button", packageName = "com.other.app")
                ),
                currentPackage = pkg,
                structuralUiSignature = "sig_ok"
            )
        )

        for ((label, verdict) in blockedCases) {
            assertFalse("Case '$label' must be blocked (reason=${verdict.reason})", verdict.allowed)
        }

        // Allowed case: RiskEffect.NONE CLICK_CONTROL("搜索") with exact (text, role, packageName) match
        val allowedStep = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索", effect = RiskEffect.NONE)
        val allowedVerdict = ReplaySafetyGate.canCacheOrReplay(
            step = allowedStep,
            targetLabel = "搜索",
            targetFingerprint = searchFp,
            liveControls = liveControls,
            currentPackage = pkg,
            structuralUiSignature = "sig_ok"
        )
        assertTrue(
            "Safe CLICK_CONTROL('搜索') with triple-match must be allowed (reason=${allowedVerdict.reason})",
            allowedVerdict.allowed
        )
        assertTrue(ReplaySafetyGate.isStepSafeToCache(allowedStep, targetLabel = "搜索"))
    }

    @Test
    fun uiRedesignAutoInvalidatesEdgeAndFallsBackToCloud() {
        val cache = TransitionReplayCache(maxEntries = 16)
        val pkg = "com.autonavi.minimap"
        val sig = "sig_amap_commute_v1"
        val goal = "查看早高峰通勤路况"

        val edge = TransitionEdge(
            packageName = pkg,
            normalizedGoalTemplate = goal,
            structuralUiSignature = sig,
            actionTemplate = ActionStep(MobileAction.CLICK_CONTROL, text = "通勤路况"),
            targetControlFingerprint = ReplayControlFingerprint(
                text = "通勤路况",
                role = "button",
                packageName = pkg
            )
        )
        assertTrue(cache.recordTransition(edge))

        val firstHit = cache.lookup(pkg, goal, sig)
        assertEquals(ReplayRoute.ROUTE_A_EXACT, firstHit.route)
        assertNotNull(firstHit.matchedEdge)

        // Simulate UI redesign failure -> auto-invalidate matched edge
        assertTrue(cache.invalidateEdge(firstHit.matchedEdge!!))

        val afterInvalidation = cache.lookup(pkg, goal, sig)
        assertEquals(ReplayRoute.ROUTE_C_CLOUD_FALLBACK, afterInvalidation.route)
        assertEquals(null, afterInvalidation.resolvedStep)
    }

    @Test
    fun benchmarkV660DeltaReplayImprovesRepeatedTasksWithZeroAccuracyRegression() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        assertEquals("Expected all 22 benchmark scenarios", 22, scenarios.size)

        val v570Report = LatencyAccuracyHarness.runSuite(StageLatencyProfile.V570_BASELINE, scenarios)
        val v610Report = LatencyAccuracyHarness.runSuite(V610_LOCAL_PIPELINE, scenarios)
        val v620Report = LatencyAccuracyHarness.runSuite(V620_TRANSPORT, scenarios)
        val v630Report = LatencyAccuracyHarness.runSuite(V630_PROMPT_CACHE, scenarios)
        val v640Report = LatencyAccuracyHarness.runSuite(V640_DSL_STREAMING, scenarios)
        val v650Report = LatencyAccuracyHarness.runSuite(V650_MULTI_TIER, scenarios)
        val v660Report = LatencyAccuracyHarness.runSuite(V660_REPLAY, scenarios)

        fun formatSummary(report: HarnessSuiteReport): String = String.format(
            Locale.US,
            "[%s] SR=%.1f%% (%d/%d) | meanTurn=%.1fms | p50=%dms | p90=%dms",
            report.profileName,
            report.successRate * 100.0,
            report.passedScenarios,
            report.totalScenarios,
            report.meanTurnMs,
            report.p50TurnMs,
            report.p90TurnMs
        )

        val replayIds = scenarios.filter { it.supportsDeltaReplay }.map { it.id }.toSet()
        assertTrue("Expected at least one delta-replay benchmark scenario", replayIds.isNotEmpty())

        fun replayMean(report: HarnessSuiteReport): Double {
            val replayResults = report.results.filter { it.scenarioId in replayIds }
            val totalMs = replayResults.sumOf { it.totalLatencyMs }.toDouble()
            val totalTurns = replayResults.sumOf { it.turnsExecuted }.toDouble()
            return if (totalTurns > 0.0) totalMs / totalTurns else 0.0
        }

        val v570ReplayMean = replayMean(v570Report)
        val v650ReplayMean = replayMean(v650Report)
        val v660ReplayMean = replayMean(v660Report)
        val speedupVsV650 = v650ReplayMean / v660ReplayMean
        val speedupVsV570 = v570ReplayMean / v660ReplayMean

        println(formatSummary(v570Report))
        println(formatSummary(v610Report))
        println(formatSummary(v620Report))
        println(formatSummary(v630Report))
        println(formatSummary(v640Report))
        println(formatSummary(v650Report))
        println(formatSummary(v660Report))
        println(
            String.format(
                Locale.US,
                "[v6.6.0 repeated-task replay] v5.7.0=%.1fms | v6.5.0=%.1fms | v6.6.0=%.1fms | speedup vs v6.5.0=%.2fx | speedup vs v5.7.0=%.2fx",
                v570ReplayMean,
                v650ReplayMean,
                v660ReplayMean,
                speedupVsV650,
                speedupVsV570
            )
        )

        assertEquals(
            "v6.6.0 must achieve 100% success rate with zero accuracy regression",
            1.0,
            v660Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.6.0 meanTurnMs (${v660Report.meanTurnMs}) < v6.5.0 (${v650Report.meanTurnMs})",
            v660Report.meanTurnMs < v650Report.meanTurnMs
        )
        assertTrue(
            "Expected repeated-task speedup vs v5.7.0 (${String.format(Locale.US, "%.2fx", speedupVsV570)}) > 3.0x",
            speedupVsV570 > 3.0
        )
    }
}
