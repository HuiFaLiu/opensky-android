package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verification suite for Pillar 2 & Pillar 3 runtime primitives:
 *  - PreCaptureFrameBuffer strict HumanPriorityArbiter gating, epoch/pkg/fp/TTL/resolution invalidation
 *  - FrameDiffGate 64-bit dHash Hamming distance skip logic
 *  - ScreenMutationTracker lock-free callback emission (zero re-entrant deadlock)
 */
class FullDuplexAndPerceptionTest {

    @Test
    fun preCaptureFrameBufferRejectsWhenArbiterDisallowsOrYields() {
        val arbiter = HumanPriorityArbiter()
        val buf = PreCaptureFrameBuffer()
        val f1 = PreCapturedFrame(
            epochId = arbiter.currentEpochId,
            packageName = "com.sankuai.meituan",
            uiFingerprint = 12345L,
            frameHash = 0x11223344L,
            base64Jpeg = "abc",
            width = 560,
            height = 1200,
            isLikelySecureBlack = false,
            maxEdgePx = 640,
            capturedAtMs = 1_000L
        )
        // Before beginAgentTurn, isScreenshotAllowed is false -> MUST refuse store
        assertFalse(buf.store(f1, arbiter))
        assertFalse(buf.hasBufferedFrame())

        // Start agent turn -> store succeeds
        arbiter.beginAgentTurn("com.sankuai.meituan", "12345")
        val f2 = f1.copy(epochId = arbiter.currentEpochId)
        assertTrue(buf.store(f2, arbiter))
        assertTrue(buf.hasBufferedFrame())

        // Human touches outside -> arbiter yields -> consume MUST return null immediately!
        arbiter.onOutsideTouchDetected(1_100L)
        assertNull(
            buf.consumeIfValid(
                arbiter = arbiter,
                packageName = "com.sankuai.meituan",
                uiFingerprint = 12345L,
                requiredMaxEdgePx = 560,
                requiredSomCount = 0,
                nowMs = 1_150L
            )
        )
    }

    @Test
    fun preCaptureFrameBufferValidatesPkgFpTtlAndResolution() {
        val arbiter = HumanPriorityArbiter()
        arbiter.beginAgentTurn("com.taobao.taobao", "999")
        val buf = PreCaptureFrameBuffer()
        val frame = PreCapturedFrame(
            epochId = arbiter.currentEpochId,
            packageName = "com.taobao.taobao",
            uiFingerprint = 999L,
            frameHash = 0x55AA55AAL,
            base64Jpeg = "img_b64",
            width = 640,
            height = 1380,
            isLikelySecureBlack = false,
            maxEdgePx = 640,
            capturedAtMs = 5_000L,
            somControlCount = 0
        )

        // Exact match within TTL -> hit (and single-consume)
        assertTrue(buf.store(frame, arbiter))
        val hit = buf.consumeIfValid(arbiter, "com.taobao.taobao", 999L, 560, 0, maxAgeMs = 1_400L, nowMs = 5_800L)
        assertNotNull(hit)
        assertEquals("img_b64", hit!!.base64Jpeg)
        assertFalse("Frame should be consumed once", buf.hasBufferedFrame())

        // UI fingerprint drift -> miss
        assertTrue(buf.store(frame, arbiter))
        assertNull(buf.consumeIfValid(arbiter, "com.taobao.taobao", 1000L, 560, 0, nowMs = 5_200L))

        // Higher tier requires 960px edge -> 640px buffered frame rejected
        assertTrue(buf.store(frame, arbiter))
        assertNull(buf.consumeIfValid(arbiter, "com.taobao.taobao", 999L, 960, 0, nowMs = 5_200L))

        // Expired TTL -> rejected
        assertTrue(buf.store(frame, arbiter))
        assertNull(buf.consumeIfValid(arbiter, "com.taobao.taobao", 999L, 560, 0, maxAgeMs = 1_000L, nowMs = 6_500L))

        // Secure black frame -> never stored
        assertFalse(buf.store(frame.copy(isLikelySecureBlack = true), arbiter))
    }

    @Test
    fun frameDiffGateToleratesTwoBitCursorBlinkAndRejectsRealMutation() {
        val base = 0b10101010_11110000L
        val blink1Bit = base xor 0b1L
        val blink2Bit = base xor 0b101L
        val realChange4Bit = base xor 0b1111L

        assertTrue(FrameDiffGate.isFrameUnchanged("com.app", 10L, base, "com.app", 10L, base))
        assertTrue(FrameDiffGate.isFrameUnchanged("com.app", 10L, base, "com.app", 10L, blink1Bit))
        assertTrue(FrameDiffGate.isFrameUnchanged("com.app", 10L, base, "com.app", 10L, blink2Bit))
        assertFalse(FrameDiffGate.isFrameUnchanged("com.app", 10L, base, "com.app", 10L, realChange4Bit))
        assertFalse(FrameDiffGate.isFrameUnchanged("com.app", 10L, base, "com.other", 10L, base))
        assertFalse(FrameDiffGate.isFrameUnchanged("com.app", 10L, base, "com.app", 11L, base))
    }

    @Test
    fun screenMutationTrackerEmitsCallbackOutsideLockWithoutDeadlock() {
        val tracker = ScreenMutationTracker()
        var reentrantCount = -1
        tracker.onMutationRecorded = { ev ->
            // Re-entrantly querying synchronized method inside callback must work cleanly
            reentrantCount = tracker.mutationCountSince(ev.timestampMs - 10L)
        }
        val recorded = tracker.recordEvent(
            timestampMs = 1_000L,
            packageName = "com.miui.home",
            isWindowChange = true,
            summary = "window_switch"
        )
        assertTrue(recorded)
        assertEquals(1, reentrantCount)
    }
}
