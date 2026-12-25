package app.opensky.android

import app.opensky.android.agent.TurnObservationManager
import app.opensky.core.PerceptionProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObservationLatencyV570Test {

    @Test
    fun settleWaitWindowsAreTightenedAndBounded() {
        // Standard observation settle window (was 220L / 950L)
        assertTrue(TurnObservationManager.OBSERVE_QUIET_MS in 1L until TurnObservationManager.OBSERVE_MAX_WAIT_MS)
        assertEquals(110L, TurnObservationManager.OBSERVE_QUIET_MS)
        assertTrue(TurnObservationManager.OBSERVE_MAX_WAIT_MS <= 450L)

        // Fast retry settle window (was 150L / 450L)
        assertTrue(
            TurnObservationManager.RETRY_CAPTURE_QUIET_MS in 1L until TurnObservationManager.RETRY_CAPTURE_MAX_WAIT_MS
        )
        assertEquals(80L, TurnObservationManager.RETRY_CAPTURE_QUIET_MS)
        assertTrue(TurnObservationManager.RETRY_CAPTURE_MAX_WAIT_MS <= 260L)

        // Blank transitional frame retry settle window (was 260L / 800L)
        assertTrue(
            TurnObservationManager.BLANK_RETRY_QUIET_MS in 1L until TurnObservationManager.BLANK_RETRY_MAX_WAIT_MS
        )
        assertEquals(130L, TurnObservationManager.BLANK_RETRY_QUIET_MS)
        assertTrue(TurnObservationManager.BLANK_RETRY_MAX_WAIT_MS <= 420L)
    }

    @Test
    fun fastImageBudgetIsStrictlyLeanerThanDetailed() {
        assertTrue(TurnObservationManager.FAST_JPEG_QUALITY < TurnObservationManager.DETAILED_JPEG_QUALITY)
        assertTrue(TurnObservationManager.FAST_MAX_EDGE_PX < TurnObservationManager.DETAILED_MAX_EDGE_PX)
        assertTrue(
            TurnObservationManager.FAST_MAX_EDGE_NO_SOM_PX < TurnObservationManager.DETAILED_MAX_EDGE_NO_SOM_PX
        )
        assertTrue(TurnObservationManager.FAST_MAX_EDGE_NO_SOM_PX < TurnObservationManager.FAST_MAX_EDGE_PX)

        assertTrue(TurnObservationManager.FAST_JPEG_QUALITY <= 60)
        assertTrue(TurnObservationManager.FAST_MAX_EDGE_PX in 640..768)
    }

    @Test
    fun tuneProfileForCaptureTightensFastAndPreservesDetailedAndRecovery() {
        val fast = TurnObservationManager.tuneProfileForCapture(PerceptionProfile.FAST)
        assertEquals(TurnObservationManager.FAST_JPEG_QUALITY, fast.jpegQuality)
        assertEquals(TurnObservationManager.FAST_MAX_EDGE_PX, fast.maxEdgePx)
        assertEquals(TurnObservationManager.FAST_MAX_EDGE_NO_SOM_PX, fast.maxEdgeNoSomPx)
        assertTrue(fast.jpegQuality < PerceptionProfile.FAST.jpegQuality)
        assertTrue(fast.maxEdgePx < PerceptionProfile.FAST.maxEdgePx)
        assertTrue(fast.maxEdgeNoSomPx < PerceptionProfile.FAST.maxEdgeNoSomPx)

        val detailed = TurnObservationManager.tuneProfileForCapture(PerceptionProfile.DETAILED)
        assertEquals(TurnObservationManager.DETAILED_JPEG_QUALITY, detailed.jpegQuality)
        assertEquals(TurnObservationManager.DETAILED_MAX_EDGE_PX, detailed.maxEdgePx)
        assertEquals(TurnObservationManager.DETAILED_MAX_EDGE_NO_SOM_PX, detailed.maxEdgeNoSomPx)
        assertEquals(0, detailed.maxEdgePx % 32)
        assertEquals(0, detailed.maxEdgeNoSomPx % 32)

        val recovery = TurnObservationManager.tuneProfileForCapture(PerceptionProfile.RECOVERY)
        assertEquals(0, recovery.maxEdgePx % 32)
        assertEquals(0, recovery.maxEdgeNoSomPx % 32)
    }
}
