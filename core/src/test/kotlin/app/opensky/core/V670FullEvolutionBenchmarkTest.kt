package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * WARNING — SYNTHETIC FORMULA ONLY / NOT REAL DEVICE LATENCY.
 *
 * Every profile constant below (`ttftMs`, `decodeMs`, `textOnlyTtftMs`, etc.) is a hardcoded
 * offline arithmetic assumption with zero real HTTP calls, zero accessibility IPC, and zero
 * Android device measurements. This test is quarantined strictly as an internal regression check
 * for the synthetic formula harness and MUST NEVER be cited as real device latency or speedup.
 */
class V670FullEvolutionBenchmarkTest {

    companion object {
        private const val SYNTHETIC_LOG_PREFIX = "[SYNTHETIC_FORMULA_ONLY — NOT REAL DEVICE LATENCY]"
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
        val V670_FINAL = V650_MULTI_TIER.copy(
            name = "v6.7.0-final",
            enableDeltaReplay = true
        )
    }

    @Test
    fun fullEvolutionV570ToV670BenchmarkSummary() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        assertEquals("Expected all 22 benchmark scenarios", 22, scenarios.size)

        val profiles = listOf(
            StageLatencyProfile.V570_BASELINE,
            V610_LOCAL_PIPELINE,
            V620_TRANSPORT,
            V630_PROMPT_CACHE,
            V640_DSL_STREAMING,
            V650_MULTI_TIER,
            V670_FINAL
        )

        val reports = profiles.map { profile ->
            LatencyAccuracyHarness.runSuite(profile, scenarios)
        }

        val v570Report = reports.first()
        val v650Report = reports.first { it.profileName == V650_MULTI_TIER.name }
        val v670Report = reports.last()

        // 1. Full 7-row evolution table
        println("$SYNTHETIC_LOG_PREFIX === Sora Full Evolution Benchmark (v5.7.0 -> v6.7.0, ${scenarios.size} scenarios) ===")
        println("version              | SR     | meanTurn  | p50    | p90    | delta_vs_v570")
        println("---------------------+--------+-----------+--------+--------+--------------")
        for (report in reports) {
            val srPct = String.format(Locale.US, "%5.1f%%", report.successRate * 100.0)
            val deltaMs = report.meanTurnMs - v570Report.meanTurnMs
            val deltaPct = if (v570Report.meanTurnMs > 0.0) {
                (deltaMs / v570Report.meanTurnMs) * 100.0
            } else {
                0.0
            }
            val deltaLabel = if (report.profileName == v570Report.profileName) {
                "baseline"
            } else {
                String.format(Locale.US, "%+.1fms (%+.1f%%)", deltaMs, deltaPct)
            }
            println(
                String.format(
                    Locale.US,
                    "%-20s | %s | %7.1fms | %4dms | %4dms | %s",
                    report.profileName,
                    srPct,
                    report.meanTurnMs,
                    report.p50TurnMs,
                    report.p90TurnMs,
                    deltaLabel
                )
            )
        }

        // 2. Final v6.7.0 Tier-0/1/2/3 distribution
        val totalTurns = v670Report.results.sumOf { it.turnsExecuted }
        val tierDistribution = ExecutionTier.values().joinToString(" | ") { tier ->
            val count = v670Report.results.sumOf { it.telemetry.tierCounts[tier] ?: 0 }
            val pct = if (totalTurns > 0) (count * 100.0) / totalTurns else 0.0
            String.format(Locale.US, "%s=%d (%.1f%%)", tier.wire, count, pct)
        }
        println("$SYNTHETIC_LOG_PREFIX === v6.7.0 Tier Distribution (totalTurns=$totalTurns) ===")
        println(tierDistribution)

        // 3. Prompt compression ratio
        val baselineChars = SystemPromptComposer.LEGACY_PROMPT_CHAR_BASELINE
        val slimChars = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT.length
        val reductionPct = SystemPromptComposer.compressionRatio() * 100.0
        println(
            String.format(
                Locale.US,
                "%s === Prompt Compression ===\n%d chars -> %d chars (%.1f%% reduction)",
                SYNTHETIC_LOG_PREFIX,
                baselineChars,
                slimChars,
                reductionPct
            )
        )

        // 4. Repeated-task DeltaReplay speedup
        val replayIds = scenarios.filter { it.supportsDeltaReplay }.map { it.id }.toSet()
        assertTrue("Expected at least one delta-replay benchmark scenario", replayIds.isNotEmpty())

        fun replayMean(report: HarnessSuiteReport): Double {
            val replayResults = report.results.filter { it.scenarioId in replayIds }
            val totalMs = replayResults.sumOf { it.totalLatencyMs }.toDouble()
            val replayTurns = replayResults.sumOf { it.turnsExecuted }.toDouble()
            return if (replayTurns > 0.0) totalMs / replayTurns else 0.0
        }

        val v570ReplayMean = replayMean(v570Report)
        val v650ReplayMean = replayMean(v650Report)
        val v670ReplayMean = replayMean(v670Report)
        val speedupVsV650 = if (v670ReplayMean > 0.0) v650ReplayMean / v670ReplayMean else 0.0
        val speedupVsV570 = if (v670ReplayMean > 0.0) v570ReplayMean / v670ReplayMean else 0.0

        println(
            String.format(
                Locale.US,
                "%s === Repeated-Task DeltaReplay Speedup ===\nv5.7.0=%.1fms | v6.5.0=%.1fms | v6.7.0=%.1fms | speedup vs v6.5.0=%.2fx | speedup vs v5.7.0=%.2fx",
                SYNTHETIC_LOG_PREFIX,
                v570ReplayMean,
                v650ReplayMean,
                v670ReplayMean,
                speedupVsV650,
                speedupVsV570
            )
        )

        // Assertions
        assertTrue(
            "v6.7.0 successRate (${v670Report.successRate}) must be >= v5.7.0 (${v570Report.successRate})",
            v670Report.successRate >= v570Report.successRate
        )
        assertEquals(
            "v6.7.0 must achieve 100% success rate",
            1.0,
            v670Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.7.0 meanTurnMs (${v670Report.meanTurnMs}) < 950.0",
            v670Report.meanTurnMs < 950.0
        )
        assertTrue(
            "Expected v6.7.0 p50TurnMs (${v670Report.p50TurnMs}) < 750L",
            v670Report.p50TurnMs < 750L
        )
        assertTrue(
            "Expected SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT.length ($slimChars) < 3600",
            slimChars < 3600
        )
    }
}
