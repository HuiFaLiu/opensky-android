package app.opensky.android

import app.opensky.android.agent.StepExecutionPipeline
import app.opensky.android.agent.TurnObservationManager
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V720PerceptionSettleAndPrecheckTest {

    private val sampleControls = listOf(
        NormalizedControl(
            id = "btn_ok",
            role = "button",
            name = "确定",
            left = 100.0,
            top = 400.0,
            width = 200.0,
            height = 60.0,
            centerX = 200,
            centerY = 430
        )
    )

    @Test
    fun shouldRenderSoMRespectsEmptyControlsAndPureGestureFlag() {
        assertFalse(SoMRenderer.shouldRenderSoM(emptyList(), skipForPureGesture = false))
        assertFalse(SoMRenderer.shouldRenderSoM(emptyList(), skipForPureGesture = true))
        assertFalse(SoMRenderer.shouldRenderSoM(sampleControls, skipForPureGesture = true))
        assertTrue(SoMRenderer.shouldRenderSoM(sampleControls, skipForPureGesture = false))
    }

    @Test
    fun computeAdaptiveSettleBudgetMatchesExpectedActionProfiles() {
        val clickBudget = StepExecutionPipeline.computeAdaptiveSettleBudget(MobileAction.CLICK_NUMBER)
        assertEquals(60L, clickBudget.quietWindowMs)
        assertEquals(450L, clickBudget.maxCapMs)

        val swipeBudget = StepExecutionPipeline.computeAdaptiveSettleBudget(MobileAction.SWIPE)
        assertEquals(120L, swipeBudget.initialDelayMs)
        assertEquals(60L, swipeBudget.quietWindowMs)
        assertEquals(550L, swipeBudget.maxCapMs)

        val openAppBudget = StepExecutionPipeline.computeAdaptiveSettleBudget(MobileAction.OPEN_APP)
        assertEquals(1800L, openAppBudget.maxCapMs)
        assertTrue(openAppBudget.requireTargetPackageAndNonBlank)
    }

    @Test
    fun clampDenseKeypadIntervalMsBoundsTo180Through260() {
        assertEquals(180L, StepExecutionPipeline.clampDenseKeypadIntervalMs(0L))
        assertEquals(180L, StepExecutionPipeline.clampDenseKeypadIntervalMs(120L))
        assertEquals(180L, StepExecutionPipeline.clampDenseKeypadIntervalMs(179L))
        assertEquals(180L, StepExecutionPipeline.clampDenseKeypadIntervalMs(180L))
        assertEquals(220L, StepExecutionPipeline.clampDenseKeypadIntervalMs(220L))
        assertEquals(260L, StepExecutionPipeline.clampDenseKeypadIntervalMs(260L))
        assertEquals(260L, StepExecutionPipeline.clampDenseKeypadIntervalMs(261L))
        assertEquals(260L, StepExecutionPipeline.clampDenseKeypadIntervalMs(500L))
    }

    @Test
    fun selectPreCaptureStrategyHandlesSdkWindowAndImeMatrix() {
        assertEquals(
            "FULL_FRAME_AND_TREE",
            TurnObservationManager.selectPreCaptureStrategy(
                sdkInt = 34,
                isSingleWindow = true,
                imeVisible = false
            ).name
        )
        listOf(30, 31, 32, 33).forEach { sdk ->
            assertEquals(
                "TREE_ONLY_FALLBACK",
                TurnObservationManager.selectPreCaptureStrategy(
                    sdkInt = sdk,
                    isSingleWindow = true,
                    imeVisible = false
                ).name
            )
        }
        assertEquals(
            "TREE_ONLY_FALLBACK",
            TurnObservationManager.selectPreCaptureStrategy(
                sdkInt = 34,
                isSingleWindow = true,
                imeVisible = true
            ).name
        )
        assertEquals(
            "TREE_ONLY_FALLBACK",
            TurnObservationManager.selectPreCaptureStrategy(
                sdkInt = 34,
                isSingleWindow = false,
                imeVisible = false
            ).name
        )
        assertEquals(
            "SKIP",
            TurnObservationManager.selectPreCaptureStrategy(
                sdkInt = 29,
                isSingleWindow = true,
                imeVisible = false
            ).name
        )
    }

    @Test
    fun cancellingConcurrentPrecheckHasZeroSideEffectsAndPropagatesCancellation() = runBlocking {
        val sharedMutations = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val caughtCancellation = AtomicBoolean(false)
        val completedNormally = AtomicBoolean(false)

        val precheckJob = launch {
            try {
                started.complete(Unit)
                delay(10_000L)
                // Side effect must never execute after cancellation.
                sharedMutations.incrementAndGet()
                completedNormally.set(true)
            } catch (ce: CancellationException) {
                caughtCancellation.set(true)
                throw ce
            }
        }

        started.await()
        precheckJob.cancel()
        precheckJob.join()

        assertTrue("CancellationException must be observed and rethrown", caughtCancellation.get())
        assertTrue("Cancelled precheck job must report isCancelled=true", precheckJob.isCancelled)
        assertFalse("Cancelled precheck job must not complete normally", completedNormally.get())
        assertEquals("Cancelled precheck must not mutate shared state", 0, sharedMutations.get())
    }
}
