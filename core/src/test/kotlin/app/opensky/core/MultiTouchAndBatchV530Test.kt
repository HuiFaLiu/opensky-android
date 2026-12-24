package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class MultiTouchAndBatchV530Test {

    @Test
    fun pinchWireAliasesAndValidation() {
        assertEquals(MobileAction.PINCH, MobileAction.fromWire("pinch"))
        assertEquals(MobileAction.PINCH, MobileAction.fromWire("pinch_zoom"))
        assertEquals(MobileAction.PINCH, MobileAction.fromWire("multi_touch_pinch"))

        assertNull(ActionValidator.validate(ActionStep(action = MobileAction.PINCH)))
        assertNull(ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = 1.8f)))
        assertNull(ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 0, y = 1000, scale = 0.5f)))

        assertEquals(
            "Pinch coordinates out of 0..1000 range",
            ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = -1, y = 500, scale = 1.5f))
        )
        assertEquals(
            "Pinch coordinates out of 0..1000 range",
            ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 500, y = 1001, scale = 1.5f))
        )
        assertEquals(
            "Pinch scale must be positive",
            ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = 0f))
        )
        assertEquals(
            "Pinch scale must be positive",
            ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = -1.2f))
        )
        assertEquals(
            "Pinch scale must be positive",
            ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = Float.NaN))
        )
        assertEquals(
            "Pinch scale must be positive",
            ActionValidator.validate(ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = Float.POSITIVE_INFINITY))
        )
    }

    @Test
    fun computePinchZoomInZoomOutAndEdgeClamping() {
        assertNull(MultiTouchGeometry.computePinch(500, 500, 1.5f, 0, 2400))
        assertNull(MultiTouchGeometry.computePinch(500, 500, 1.5f, 1080, 0))

        val zoomIn = MultiTouchGeometry.computePinch(500, 500, 1.8f, 1080, 2400)
        assertNotNull(zoomIn)
        zoomIn!!
        val startSpanIn = hypot(zoomIn.f2StartX - zoomIn.f1StartX, zoomIn.f2StartY - zoomIn.f1StartY)
        val endSpanIn = hypot(zoomIn.f2EndX - zoomIn.f1EndX, zoomIn.f2EndY - zoomIn.f1EndY)
        assertTrue("Expected zoom-in start span >= 380px, got $startSpanIn", startSpanIn >= 380f)
        assertTrue("Expected zoom-in end span > start span ($endSpanIn <= $startSpanIn)", endSpanIn > startSpanIn)

        val zoomOut = MultiTouchGeometry.computePinch(500, 500, 0.5f, 1080, 2400)
        assertNotNull(zoomOut)
        zoomOut!!
        val startSpanOut = hypot(zoomOut.f2StartX - zoomOut.f1StartX, zoomOut.f2StartY - zoomOut.f1StartY)
        val endSpanOut = hypot(zoomOut.f2EndX - zoomOut.f1EndX, zoomOut.f2EndY - zoomOut.f1EndY)
        assertTrue("Expected zoom-out end span < start span ($endSpanOut >= $startSpanOut)", endSpanOut < startSpanOut)

        val edge = MultiTouchGeometry.computePinch(10, 10, 2.0f, 1080, 2400)
        assertNotNull(edge)
        edge!!
        listOf(edge.f1StartX, edge.f1EndX, edge.f2StartX, edge.f2EndX).forEach { x ->
            assertTrue("Expected clamped x in [16, 1064], got $x", x in 16f..1064f)
        }
        listOf(edge.f1StartY, edge.f1EndY, edge.f2StartY, edge.f2EndY).forEach { y ->
            assertTrue("Expected clamped y in [16, 2384], got $y", y in 16f..2384f)
        }
    }

    @Test
    fun pipelineEligibilityGateAllowsSafeStepZeroOnly() {
        val clickControl = ActionStep(action = MobileAction.CLICK_CONTROL, text = "Search", effect = RiskEffect.NONE)
        val swipe = ActionStep(action = MobileAction.SWIPE, x = 500, y = 800, x2 = 500, y2 = 200, effect = RiskEffect.NONE)
        val scroll = ActionStep(action = MobileAction.SCROLL, dy = 400, effect = RiskEffect.NONE)
        val pinch = ActionStep(action = MobileAction.PINCH, x = 500, y = 500, scale = 1.6f, effect = RiskEffect.NONE)

        assertTrue(PipelineEligibilityGate.canSpeculativelyExecute(0, clickControl, isTargetVerified = false))
        assertTrue(PipelineEligibilityGate.canSpeculativelyExecute(0, swipe, isTargetVerified = false))
        assertTrue(PipelineEligibilityGate.canSpeculativelyExecute(0, scroll, isTargetVerified = false))
        assertTrue(PipelineEligibilityGate.canSpeculativelyExecute(0, pinch, isTargetVerified = false))

        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(1, clickControl, isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(1, swipe, isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(1, scroll, isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(1, pinch, isTargetVerified = true))

        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(0, clickControl.copy(effect = RiskEffect.SEND), isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(0, swipe.copy(effect = RiskEffect.SEND), isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(0, scroll.copy(effect = RiskEffect.SEND), isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(0, pinch.copy(effect = RiskEffect.SEND), isTargetVerified = true))
        assertFalse(PipelineEligibilityGate.canSpeculativelyExecute(0, clickControl.copy(text = "  "), isTargetVerified = true))
    }

    @Test
    fun staleFrameGuardAllowsClickControlMidBatchOnSamePackage() {
        val typeStep = ActionStep(action = MobileAction.TYPE, text = "coffee")
        val clickNumStep = ActionStep(action = MobileAction.CLICK_NUMBER, number = 3)
        val clickControlStep = ActionStep(action = MobileAction.CLICK_CONTROL, text = "Search")

        val afterType = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.example.app",
            prevUiFp = 100L,
            livePkg = "com.example.app",
            liveUiFp = 200L,
            lastExecuted = typeStep,
            nextStep = clickControlStep
        )
        assertEquals(StaleFrameStatus.FRESH, afterType.status)

        val afterClickNum = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.example.app",
            prevUiFp = 100L,
            livePkg = "com.example.app",
            liveUiFp = 200L,
            lastExecuted = clickNumStep,
            nextStep = clickControlStep
        )
        assertEquals(StaleFrameStatus.STALE_UI_MUTATED, afterClickNum.status)

        val pkgChanged = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.example.app",
            prevUiFp = 100L,
            livePkg = "com.other.app",
            liveUiFp = 200L,
            lastExecuted = clickNumStep,
            nextStep = clickControlStep
        )
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, pkgChanged.status)
    }
}
