package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V570LatencyBaselineBenchmarkTest {

    @Test
    fun testDefaultCatalogCoversAtLeast22DiverseScenarios() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        assertTrue(
            "Expected at least 22 default scenarios, got ${scenarios.size}",
            scenarios.size >= 22
        )

        val uniqueIds = scenarios.map { it.id }.toSet()
        assertEquals(
            "All default scenario IDs must be unique",
            scenarios.size,
            uniqueIds.size
        )

        val descriptors = scenarios.map { "${it.id} $it".lowercase() }
        val requiredCategories = mapOf(
            "WebView/Canvas" to listOf("webview", "canvas"),
            "Pinch" to listOf("pinch"),
            "Swipe" to listOf("swipe"),
            "Transient SystemUI" to listOf("systemui", "system_ui", "transient"),
            "Permission Dialog" to listOf("permission"),
            "ANR" to listOf("anr"),
            "Stagnant Enter" to listOf("stagnant", "enter"),
            "Repetitive Counting" to listOf("count", "repetitive", "repeat"),
            "Tier-0 Intent" to listOf("tier0", "tier_0", "tier-0", "intent"),
            "DeltaReplay" to listOf("deltareplay", "delta_replay", "delta")
        )

        for ((label, keywords) in requiredCategories) {
            val covered = descriptors.any { desc -> keywords.any { kw -> kw in desc } }
            assertTrue("Expected default scenario catalog to cover '$label' ($keywords)", covered)
        }
    }

    @Test
    fun testV570BaselineSuccessRateAndLatencyFloor() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        val report = LatencyAccuracyHarness.runSuite(StageLatencyProfile.V570_BASELINE, scenarios)
        println(report.formatReport())

        assertTrue(
            "Expected baseline successRate >= 0.99, got ${report.successRate}",
            report.successRate >= 0.99
        )
        assertEquals(
            "Expected all default scenarios to pass under v5.7.0 baseline",
            report.totalScenarios,
            report.passedScenarios
        )
        assertTrue(
            "Expected baseline meanTurnMs >= 2000.0, got ${report.meanTurnMs}",
            report.meanTurnMs >= 2000.0
        )
        assertTrue(
            "Expected p90TurnMs (${report.p90TurnMs}) >= p50TurnMs (${report.p50TurnMs})",
            report.p90TurnMs >= report.p50TurnMs
        )
    }

    @Test
    fun testTargetV6OptimizationsStrictlyReduceLatencyWithoutLosingAccuracy() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        val baselineReport = LatencyAccuracyHarness.runSuite(
            StageLatencyProfile.V570_BASELINE,
            scenarios
        )

        val targetV6Profile = StageLatencyProfile.V570_BASELINE.copy(
            name = "v6-target",
            a11yMs = 55L,
            frameHashCollisionMs = 0L,
            promptMs = 18L,
            ttftMs = 620L,
            decodeMs = 240L,
            sseDrainMs = 60L,
            swipePreSleepMs = 0L,
            pinchDurationMs = 280L,
            preCaptureSavingsMs = 140L,
            textOnlyTtftMs = 340L,
            textOnlyDecodeMs = 140L,
            enableTier0Intent = true,
            enableTier1TextOnly = true,
            enableDeltaReplay = true
        )

        val v6Report = LatencyAccuracyHarness.runSuite(targetV6Profile, scenarios)
        println(baselineReport.formatReport())
        println(v6Report.formatReport())

        assertTrue(
            "Expected v6 successRate (${v6Report.successRate}) >= baseline (${baselineReport.successRate})",
            v6Report.successRate >= baselineReport.successRate
        )
        assertTrue(
            "Expected v6 meanTurnMs (${v6Report.meanTurnMs}) < 65% of baseline (${baselineReport.meanTurnMs * 0.65})",
            v6Report.meanTurnMs < baselineReport.meanTurnMs * 0.65
        )
    }

    @Test
    fun testPerScenarioTelemetryPopulated() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        val report = LatencyAccuracyHarness.runSuite(StageLatencyProfile.V570_BASELINE, scenarios)

        assertEquals(scenarios.size, report.results.size)
        for (result in report.results) {
            assertTrue(
                "Expected turnsExecuted > 0 for scenario result $result",
                result.turnsExecuted > 0
            )
            val summary = result.telemetry
            assertEquals(
                "Expected telemetry.turnCount == turnsExecuted for scenario result $result",
                result.turnsExecuted,
                summary.turnCount
            )
            assertNonNegativePercentiles("total", summary.total)
            assertNonNegativePercentiles("observe", summary.observe)
            assertNonNegativePercentiles("a11y", summary.a11y)
            assertNonNegativePercentiles("capture", summary.capture)
            assertNonNegativePercentiles("prompt", summary.prompt)
            assertNonNegativePercentiles("ttft", summary.ttft)
            assertNonNegativePercentiles("decode", summary.decode)
            assertNonNegativePercentiles("exec", summary.exec)
            assertNonNegativePercentiles("settle", summary.settle)
        }
    }

    private fun assertNonNegativePercentiles(stage: String, p: LatencyPercentiles) {
        assertTrue("$stage meanMs must be >= 0.0, got ${p.meanMs}", p.meanMs >= 0.0)
        assertTrue("$stage p50Ms must be >= 0, got ${p.p50Ms}", p.p50Ms >= 0L)
        assertTrue("$stage p90Ms must be >= 0, got ${p.p90Ms}", p.p90Ms >= 0L)
        assertTrue("$stage maxMs must be >= 0, got ${p.maxMs}", p.maxMs >= 0L)
        assertTrue(
            "$stage p90Ms (${p.p90Ms}) must be >= p50Ms (${p.p50Ms})",
            p.p90Ms >= p.p50Ms
        )
        assertTrue(
            "$stage maxMs (${p.maxMs}) must be >= p90Ms (${p.p90Ms})",
            p.maxMs >= p.p90Ms
        )
    }
}
