package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.EnumMap
import java.util.Locale

class V650MultiTierRoutingTest {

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
    }

    @Test
    fun tier0SafeIntentResolvesStandardActionsAndRejectsUnsafeSchemes() {
        val positiveCases = listOf(
            "dial:10086",
            "拨打 10086",
            "sms:13800138000",
            "mailto:test@example.com",
            "geo:首都国际机场",
            "高德地图导航去首都国际机场",
            "settings:wifi",
            "打开蓝牙设置",
            "open_url:https://example.com"
        )
        for (input in positiveCases) {
            val resolved = DeepLinkRouter.resolveSafeIntent(input)
            assertNotNull("Expected safe Tier-0 intent for input='$input'", resolved)
        }

        val negativeCases = listOf(
            "open_url:javascript:alert(1)",
            "open_url:file:///etc/passwd",
            "taobao://s.taobao.com",
            "",
            "   "
        )
        for (input in negativeCases) {
            val resolved = DeepLinkRouter.resolveSafeIntent(input)
            assertNull("Expected unsafe/blank input='$input' to be rejected", resolved)
        }

        val specWithPreferredPackage = DeepLinkRouter.DeepLinkSpec(
            uri = "geo:0,0?q=首都国际机场",
            preferredPackage = "com.autonavi.minimap"
        )
        assertTrue(
            "Matching preferred package must validate",
            DeepLinkRouter.validateLandingPackage(specWithPreferredPackage, "com.autonavi.minimap")
        )
        assertFalse(
            "Mismatched landed package must be rejected",
            DeepLinkRouter.validateLandingPackage(specWithPreferredPackage, "com.other.app")
        )
        assertFalse(
            "Null landed package must be rejected when preferredPackage is set",
            DeepLinkRouter.validateLandingPackage(specWithPreferredPackage, null)
        )
    }

    @Test
    fun visionSkipPolicyAllowsHealthyNativeTreeAndBlocksAllRiskyCases() {
        val healthyTree = TreeHealthReport(
            score = 0.85f,
            isEmptyTree = false,
            hasDominantWebView = false,
            hasDominantSurfaceView = false,
            hasSensitiveContent = false,
            shouldForceScreenshot = false,
            summary = "healthy"
        )

        val baseHealthyInput = VisionSkipInput(
            goal = "打开设置开启深色模式",
            foregroundPackage = "com.android.settings",
            treeHealth = healthyTree,
            interactiveControlCount = 8,
            labeledControlCount = 8
        )

        // Positive case: healthy native Settings tree with non-visual goal
        val positiveDecision = VisionSkipPolicy.evaluate(baseHealthyInput)
        assertTrue("Expected healthy native tree to allow text-only mode", positiveDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_1_TEXT, positiveDecision.tier)

        // Sanity checks on helper predicates
        assertTrue(VisionSkipPolicy.isCanvasOrVisualMediaPackage("com.autonavi.minimap"))
        assertTrue(VisionSkipPolicy.isCanvasOrVisualMediaPackage("com.ss.android.ugc.aweme"))
        assertTrue(VisionSkipPolicy.isVisualSemanticGoal("点赞10个无畏契约相关视频"))

        // Negative cases: all 12 must fall back safely to TIER_2_VISION
        val riskyCases = listOf(
            "empty_tree" to baseHealthyInput.copy(
                treeHealth = healthyTree.copy(isEmptyTree = true)
            ),
            "dominant_webview" to baseHealthyInput.copy(
                treeHealth = healthyTree.copy(hasDominantWebView = true)
            ),
            "dominant_surface_or_flutter" to baseHealthyInput.copy(
                treeHealth = healthyTree.copy(hasDominantSurfaceView = true)
            ),
            "low_tree_health" to baseHealthyInput.copy(
                treeHealth = healthyTree.copy(score = 0.50f)
            ),
            "insufficient_controls" to baseHealthyInput.copy(
                interactiveControlCount = 2,
                labeledControlCount = 2
            ),
            "amap_package" to baseHealthyInput.copy(
                foregroundPackage = "com.autonavi.minimap"
            ),
            "douyin_package" to baseHealthyInput.copy(
                foregroundPackage = "com.ss.android.ugc.aweme"
            ),
            "visual_semantic_goal" to baseHealthyInput.copy(
                foregroundPackage = "com.example.generic",
                goal = "点赞10个无畏契约相关视频"
            ),
            "previous_turn_failed" to baseHealthyInput.copy(
                previousTurnFailed = true
            ),
            "stagnant_turn" to baseHealthyInput.copy(
                stagnantTurnCount = 1
            ),
            "active_dialog_or_overlay" to baseHealthyInput.copy(
                hasActiveDialogOrOverlay = true
            ),
            "force_vision_requested" to baseHealthyInput.copy(
                forceVisionRequested = true
            )
        )

        for ((label, input) in riskyCases) {
            val decision = VisionSkipPolicy.evaluate(input)
            assertFalse("Risky case '$label' must NOT allow text-only mode", decision.allowTextOnly)
            assertEquals(
                "Risky case '$label' must route to TIER_2_VISION",
                ExecutionTier.TIER_2_VISION,
                decision.tier
            )
        }
    }

    @Test
    fun telemetryComputesAccurateTierRatiosAndMeanLatencies() {
        val telemetry = TurnLatencyTelemetry()
        telemetry.record(TurnLatencySample(turn = 1, tier = ExecutionTier.TIER_0_LOCAL, totalMs = 80L))
        telemetry.record(TurnLatencySample(turn = 2, tier = ExecutionTier.TIER_1_TEXT, totalMs = 300L))
        telemetry.record(TurnLatencySample(turn = 3, tier = ExecutionTier.TIER_1_TEXT, totalMs = 500L))
        telemetry.record(TurnLatencySample(turn = 4, tier = ExecutionTier.TIER_2_VISION, totalMs = 1200L))
        telemetry.record(TurnLatencySample(turn = 5, tier = ExecutionTier.TIER_3_RECOVERY, totalMs = 1500L))

        val summary = telemetry.summarize()

        assertEquals(0.2, summary.tierRatios[ExecutionTier.TIER_0_LOCAL] ?: -1.0, 0.0001)
        assertEquals(0.4, summary.tierRatios[ExecutionTier.TIER_1_TEXT] ?: -1.0, 0.0001)
        assertEquals(0.2, summary.tierRatios[ExecutionTier.TIER_2_VISION] ?: -1.0, 0.0001)
        assertEquals(0.2, summary.tierRatios[ExecutionTier.TIER_3_RECOVERY] ?: -1.0, 0.0001)

        assertEquals(80.0, summary.tierMeanMs[ExecutionTier.TIER_0_LOCAL] ?: -1.0, 0.001)
        assertEquals(400.0, summary.tierMeanMs[ExecutionTier.TIER_1_TEXT] ?: -1.0, 0.001)
        assertEquals(1200.0, summary.tierMeanMs[ExecutionTier.TIER_2_VISION] ?: -1.0, 0.001)
        assertEquals(1500.0, summary.tierMeanMs[ExecutionTier.TIER_3_RECOVERY] ?: -1.0, 0.001)

        val breakdown = summary.formatTierBreakdown()
        assertTrue(
            "Expected breakdown '$breakdown' to contain T0=1(20.0%,80ms)",
            breakdown.contains("T0=1(20.0%,80ms)")
        )
        assertTrue(
            "Expected breakdown '$breakdown' to contain T1=2(40.0%,400ms)",
            breakdown.contains("T1=2(40.0%,400ms)")
        )
    }

    @Test
    fun benchmarkV650MultiTierImprovesOverV640WithZeroAccuracyRegression() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        assertEquals("Expected all 22 benchmark scenarios", 22, scenarios.size)

        val baselineReport = LatencyAccuracyHarness.runSuite(
            profile = StageLatencyProfile.V570_BASELINE,
            scenarios = scenarios
        )
        val v610Report = LatencyAccuracyHarness.runSuite(
            profile = V610_LOCAL_PIPELINE,
            scenarios = scenarios
        )
        val v620Report = LatencyAccuracyHarness.runSuite(
            profile = V620_TRANSPORT,
            scenarios = scenarios
        )
        val v630Report = LatencyAccuracyHarness.runSuite(
            profile = V630_PROMPT_CACHE,
            scenarios = scenarios
        )
        val v640Report = LatencyAccuracyHarness.runSuite(
            profile = V640_DSL_STREAMING,
            scenarios = scenarios
        )
        val v650Report = LatencyAccuracyHarness.runSuite(
            profile = V650_MULTI_TIER,
            scenarios = scenarios
        )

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

        // Aggregate tier hit counts across all 22 scenarios for v6.5.0
        val aggregateTierCounts = EnumMap<ExecutionTier, Int>(ExecutionTier::class.java)
        for (tier in ExecutionTier.values()) {
            aggregateTierCounts[tier] = 0
        }
        var totalTurns = 0
        for (result in v650Report.results) {
            totalTurns += result.turnsExecuted
            for (tier in ExecutionTier.values()) {
                aggregateTierCounts[tier] =
                    (aggregateTierCounts[tier] ?: 0) + (result.telemetry.tierCounts[tier] ?: 0)
            }
        }
        val tierHitLine = ExecutionTier.values().joinToString(" | ") { tier ->
            val count = aggregateTierCounts[tier] ?: 0
            val pct = if (totalTurns > 0) (count * 100.0 / totalTurns) else 0.0
            String.format(Locale.US, "%s=%d(%.1f%%)", tier.wire, count, pct)
        }

        val deltaVsV640 = String.format(
            Locale.US,
            "[delta v6.5.0 vs v6.4.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v650Report.meanTurnMs - v640Report.meanTurnMs,
            v650Report.p50TurnMs - v640Report.p50TurnMs,
            v650Report.p90TurnMs - v640Report.p90TurnMs
        )
        val deltaVsV570 = String.format(
            Locale.US,
            "[delta v6.5.0 vs v5.7.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v650Report.meanTurnMs - baselineReport.meanTurnMs,
            v650Report.p50TurnMs - baselineReport.p50TurnMs,
            v650Report.p90TurnMs - baselineReport.p90TurnMs
        )

        println(formatSummary(baselineReport))
        println(formatSummary(v610Report))
        println(formatSummary(v620Report))
        println(formatSummary(v630Report))
        println(formatSummary(v640Report))
        println(formatSummary(v650Report))
        println("[v6.5.0 tiers across 22 scenarios (totalTurns=$totalTurns)] $tierHitLine")
        println(deltaVsV640)
        println(deltaVsV570)

        assertEquals(
            "v6.5.0 must achieve 100% success rate with zero accuracy regression",
            1.0,
            v650Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.5.0 meanTurnMs (${v650Report.meanTurnMs}) < v6.4.0 (${v640Report.meanTurnMs}) - 200.0",
            v650Report.meanTurnMs < v640Report.meanTurnMs - 200.0
        )
        assertTrue(
            "Expected v6.5.0 p50TurnMs (${v650Report.p50TurnMs}) < v6.4.0 (${v640Report.p50TurnMs})",
            v650Report.p50TurnMs < v640Report.p50TurnMs
        )
    }
}
