package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class V610LocalPipelineBenchmarkTest {

    companion object {
        val V610_LOCAL_PIPELINE = StageLatencyProfile.V570_BASELINE.copy(
            name = "v6.1.0-local",
            a11yMs = 65L,
            frameHashCollisionMs = 0L,
            swipePreSleepMs = 0L,
            pinchDurationMs = 280L,
            preCaptureSavingsMs = 120L
        )
    }

    @Test
    fun benchmarkV570BaselineVsV610LocalPipeline() {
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

        val baselineSummary = String.format(
            Locale.US,
            "[%s] SR=%.1f%% (%d/%d) | meanTurn=%.1fms | p50=%dms | p90=%dms",
            baselineReport.profileName,
            baselineReport.successRate * 100.0,
            baselineReport.passedScenarios,
            baselineReport.totalScenarios,
            baselineReport.meanTurnMs,
            baselineReport.p50TurnMs,
            baselineReport.p90TurnMs
        )
        val v610Summary = String.format(
            Locale.US,
            "[%s] SR=%.1f%% (%d/%d) | meanTurn=%.1fms | p50=%dms | p90=%dms",
            v610Report.profileName,
            v610Report.successRate * 100.0,
            v610Report.passedScenarios,
            v610Report.totalScenarios,
            v610Report.meanTurnMs,
            v610Report.p50TurnMs,
            v610Report.p90TurnMs
        )
        val deltaSummary = String.format(
            Locale.US,
            "[delta] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v610Report.meanTurnMs - baselineReport.meanTurnMs,
            v610Report.p50TurnMs - baselineReport.p50TurnMs,
            v610Report.p90TurnMs - baselineReport.p90TurnMs
        )

        println(baselineSummary)
        println(v610Summary)
        println(deltaSummary)

        assertTrue(
            "v6.1.0 successRate (${v610Report.successRate}) must be >= baseline (${baselineReport.successRate})",
            v610Report.successRate >= baselineReport.successRate
        )
        assertEquals(
            "v6.1.0 must achieve 100% success rate with zero accuracy regression",
            1.0,
            v610Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.1.0 meanTurnMs (${v610Report.meanTurnMs}) < baseline (${baselineReport.meanTurnMs}) - 150.0",
            v610Report.meanTurnMs < baselineReport.meanTurnMs - 150.0
        )
        assertTrue(
            "Expected v6.1.0 p50TurnMs (${v610Report.p50TurnMs}) < baseline (${baselineReport.p50TurnMs})",
            v610Report.p50TurnMs < baselineReport.p50TurnMs
        )
        assertTrue(
            "Expected v6.1.0 p90TurnMs (${v610Report.p90TurnMs}) < baseline (${baselineReport.p90TurnMs})",
            v610Report.p90TurnMs < baselineReport.p90TurnMs
        )
    }

    @Test
    fun preCaptureFrameBufferHitMissTtlAndInvalidate() {
        val arbiter = HumanPriorityArbiter()
        val epoch = arbiter.beginAgentTurn(foregroundPkg = "com.example.app", nowMs = 1_000L)
        val buffer = PreCaptureFrameBuffer()

        fun sampleFrame(
            pkg: String = "com.example.app",
            uiFp: Long = 0x1234L,
            capturedAtMs: Long = 1_000L
        ) = PreCapturedFrame(
            epochId = epoch,
            packageName = pkg,
            uiFingerprint = uiFp,
            frameHash = 0x00FF00FFL,
            base64Jpeg = "ZmFrZQ==",
            width = 1080,
            height = 2400,
            isLikelySecureBlack = false,
            maxEdgePx = 1080,
            capturedAtMs = capturedAtMs,
            somControlCount = 3
        )

        // Fresh hit on matching package + UI fingerprint
        assertTrue(buffer.store(sampleFrame(), arbiter))
        assertTrue(buffer.hasBufferedFrame())
        val hit = buffer.consumeIfValid(
            arbiter = arbiter,
            packageName = "com.example.app",
            uiFingerprint = 0x1234L,
            requiredMaxEdgePx = 1080,
            requiredSomCount = 3,
            maxAgeMs = 1_400L,
            nowMs = 1_500L
        )
        assertNotNull(hit)
        assertEquals("com.example.app", hit?.packageName)
        assertEquals(0x1234L, hit?.uiFingerprint)
        assertFalse("Buffer must be cleared after consume", buffer.hasBufferedFrame())

        // Miss on package mismatch
        assertTrue(buffer.store(sampleFrame(pkg = "com.example.app"), arbiter))
        val pkgMiss = buffer.consumeIfValid(
            arbiter = arbiter,
            packageName = "com.other.app",
            uiFingerprint = 0x1234L,
            requiredMaxEdgePx = 1080,
            requiredSomCount = 3,
            maxAgeMs = 1_400L,
            nowMs = 1_100L
        )
        assertNull(pkgMiss)
        assertFalse(buffer.hasBufferedFrame())

        // Miss on TTL expiry
        assertTrue(buffer.store(sampleFrame(capturedAtMs = 1_000L), arbiter))
        val ttlMiss = buffer.consumeIfValid(
            arbiter = arbiter,
            packageName = "com.example.app",
            uiFingerprint = 0x1234L,
            requiredMaxEdgePx = 1080,
            requiredSomCount = 3,
            maxAgeMs = 1_400L,
            nowMs = 2_401L
        )
        assertNull(ttlMiss)
        assertFalse(buffer.hasBufferedFrame())

        // invalidate() clears buffered frame cleanly
        assertTrue(buffer.store(sampleFrame(), arbiter))
        assertTrue(buffer.hasBufferedFrame())
        buffer.invalidate()
        assertFalse(buffer.hasBufferedFrame())
        assertNull(
            buffer.consumeIfValid(
                arbiter = arbiter,
                packageName = "com.example.app",
                uiFingerprint = 0x1234L,
                requiredMaxEdgePx = 1080,
                requiredSomCount = 3,
                maxAgeMs = 1_400L,
                nowMs = 1_100L
            )
        )
    }
}
