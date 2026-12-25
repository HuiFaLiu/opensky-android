package app.opensky.android

import app.opensky.core.ExecutionTier
import app.opensky.core.HumanPriorityArbiter
import app.opensky.core.MultiTouchGeometry
import app.opensky.core.PreCaptureFrameBuffer
import app.opensky.core.PreCapturedFrame
import app.opensky.core.TurnLatencySample
import app.opensky.core.TurnLatencyTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class LocalPipelineV610Test {

    @Test
    fun controlsAndPageTextDefaultsAndFields() {
        val result = ControlsAndPageText(controls = emptyList(), visiblePageText = "")
        assertTrue(result.controls.isEmpty())
        assertEquals("", result.visiblePageText)
    }

    @Test
    fun preCaptureFrameBufferSemanticsFromAppScope() {
        val arbiter = HumanPriorityArbiter()
        val epoch = arbiter.beginAgentTurn(foregroundPkg = "com.taobao.taobao", nowMs = 5_000L)
        val buffer = PreCaptureFrameBuffer()

        val frame = PreCapturedFrame(
            epochId = epoch,
            packageName = "com.taobao.taobao",
            uiFingerprint = 0xCAFEBABEL,
            frameHash = 0x1122334455667788L,
            base64Jpeg = "c2FtcGxl",
            width = 1080,
            height = 2400,
            isLikelySecureBlack = false,
            maxEdgePx = 1080,
            capturedAtMs = 5_000L,
            somControlCount = 5
        )

        // Fresh hit
        assertTrue(buffer.store(frame, arbiter))
        val hit = buffer.consumeIfValid(
            arbiter = arbiter,
            packageName = "com.taobao.taobao",
            uiFingerprint = 0xCAFEBABEL,
            requiredMaxEdgePx = 1080,
            requiredSomCount = 5,
            maxAgeMs = 1_400L,
            nowMs = 5_400L
        )
        assertNotNull(hit)
        assertEquals("c2FtcGxl", hit?.base64Jpeg)

        // Package mismatch miss
        assertTrue(buffer.store(frame, arbiter))
        assertNull(
            buffer.consumeIfValid(
                arbiter = arbiter,
                packageName = "com.jingdong.app.mall",
                uiFingerprint = 0xCAFEBABEL,
                requiredMaxEdgePx = 1080,
                requiredSomCount = 5,
                maxAgeMs = 1_400L,
                nowMs = 5_200L
            )
        )

        // TTL expiry miss
        assertTrue(buffer.store(frame, arbiter))
        assertNull(
            buffer.consumeIfValid(
                arbiter = arbiter,
                packageName = "com.taobao.taobao",
                uiFingerprint = 0xCAFEBABEL,
                requiredMaxEdgePx = 1080,
                requiredSomCount = 5,
                maxAgeMs = 1_400L,
                nowMs = 6_401L
            )
        )

        // Invalidate clears state cleanly
        assertTrue(buffer.store(frame, arbiter))
        assertTrue(buffer.hasBufferedFrame())
        buffer.invalidate()
        assertFalse(buffer.hasBufferedFrame())
    }

    @Test
    fun multiTouchGeometryComputePinchAndLatencyTelemetry() {
        val pinchOut = MultiTouchGeometry.computePinch(
            cxNorm = 500,
            cyNorm = 500,
            scale = 1.6f,
            screenWidthPx = 1080,
            screenHeightPx = 2400
        )
        assertNotNull(pinchOut)
        pinchOut!!
        val startSpan = hypot(
            (pinchOut.f2StartX - pinchOut.f1StartX).toDouble(),
            (pinchOut.f2StartY - pinchOut.f1StartY).toDouble()
        )
        val endSpan = hypot(
            (pinchOut.f2EndX - pinchOut.f1EndX).toDouble(),
            (pinchOut.f2EndY - pinchOut.f1EndY).toDouble()
        )
        assertTrue("Pinch-out end span ($endSpan) must exceed start span ($startSpan)", endSpan > startSpan)
        assertEquals(280L, MultiTouchGeometry.DEFAULT_PINCH_DURATION_MS)
        assertEquals(280L, MultiTouchGeometry.clampPinchDurationMs(280L))

        val pinchIn = MultiTouchGeometry.computePinch(
            cxNorm = 500,
            cyNorm = 500,
            scale = 0.6f,
            screenWidthPx = 1080,
            screenHeightPx = 2400
        )
        assertNotNull(pinchIn)
        pinchIn!!
        val inStartSpan = hypot(
            (pinchIn.f2StartX - pinchIn.f1StartX).toDouble(),
            (pinchIn.f2StartY - pinchIn.f1StartY).toDouble()
        )
        val inEndSpan = hypot(
            (pinchIn.f2EndX - pinchIn.f1EndX).toDouble(),
            (pinchIn.f2EndY - pinchIn.f1EndY).toDouble()
        )
        assertTrue("Pinch-in end span ($inEndSpan) must be smaller than start span ($inStartSpan)", inEndSpan < inStartSpan)

        // Invalid screen dimensions return null
        assertNull(
            MultiTouchGeometry.computePinch(
                cxNorm = 500,
                cyNorm = 500,
                scale = 1.5f,
                screenWidthPx = 0,
                screenHeightPx = 2400
            )
        )

        // Verify TurnLatencyTelemetry records reduced v6.1.0 local stage timings accurately
        val telemetry = TurnLatencyTelemetry()
        val baselineSample = TurnLatencySample(
            turn = 1,
            tier = ExecutionTier.TIER_2_VISION,
            observeMs = 270L,
            a11yMs = 110L,
            captureMs = 160L,
            execMs = 465L,
            totalMs = 2_890L
        )
        val v610Sample = TurnLatencySample(
            turn = 2,
            tier = ExecutionTier.TIER_2_VISION,
            observeMs = 105L,
            a11yMs = 65L,
            captureMs = 40L,
            execMs = 365L,
            totalMs = 2_625L
        )
        telemetry.record(baselineSample)
        telemetry.record(v610Sample)

        val recorded = telemetry.samples()
        assertEquals(2, recorded.size)
        assertEquals(65L, recorded[1].a11yMs)
        assertEquals(40L, recorded[1].captureMs)
        assertEquals(365L, recorded[1].execMs)
        assertTrue(recorded[1].a11yMs < recorded[0].a11yMs)
        assertTrue(recorded[1].captureMs < recorded[0].captureMs)
        assertTrue(recorded[1].execMs < recorded[0].execMs)

        val summary = telemetry.summarize()
        assertEquals(2, summary.turnCount)
        assertEquals(2, summary.tierCounts[ExecutionTier.TIER_2_VISION] ?: 0)
    }
}
