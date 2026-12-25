package app.opensky.android

import app.opensky.android.agent.StepExecutionPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineLatencyV570Test {

    @Test
    fun waitClampConstants_matchV570Targets() {
        assertEquals(150L, StepExecutionPipeline.MIN_WAIT_MS)
        assertEquals(500L, StepExecutionPipeline.MAX_WAIT_MS)
        assertEquals(280L, StepExecutionPipeline.DEFAULT_WAIT_MS)
    }

    @Test
    fun clampWaitDurationMs_enforcesV570Bounds() {
        assertEquals(280L, StepExecutionPipeline.clampWaitDurationMs(null))
        assertEquals(150L, StepExecutionPipeline.clampWaitDurationMs(50))
        assertEquals(500L, StepExecutionPipeline.clampWaitDurationMs(2000))
        assertEquals(320L, StepExecutionPipeline.clampWaitDurationMs(320))
    }

    @Test
    fun settleMaxWaitConstants_withinV570Budget() {
        assertTrue(
            "PINCH_SETTLE_MAX_WAIT_MS should be <= 260ms, got ${StepExecutionPipeline.PINCH_SETTLE_MAX_WAIT_MS}",
            StepExecutionPipeline.PINCH_SETTLE_MAX_WAIT_MS <= 260L
        )
        assertTrue(
            "BACK_SETTLE_MAX_WAIT_MS should be <= 240ms, got ${StepExecutionPipeline.BACK_SETTLE_MAX_WAIT_MS}",
            StepExecutionPipeline.BACK_SETTLE_MAX_WAIT_MS <= 240L
        )
    }
}
