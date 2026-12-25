package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class PinchSpeedGeometryV570Test {

    @Test
    fun defaultPinchDurationIs280Ms() {
        assertEquals(280L, MultiTouchGeometry.DEFAULT_PINCH_DURATION_MS)
        assertEquals(200L, MultiTouchGeometry.MIN_PINCH_DURATION_MS)
        assertEquals(500L, MultiTouchGeometry.MAX_PINCH_DURATION_MS)
    }

    @Test
    fun clampPinchDurationBoundsTo200To500Ms() {
        assertEquals(200L, MultiTouchGeometry.clampPinchDurationMs(50L))
        assertEquals(280L, MultiTouchGeometry.clampPinchDurationMs(280L))
        assertEquals(500L, MultiTouchGeometry.clampPinchDurationMs(2000L))
    }

    @Test
    fun computePinchAt500x400ProducesWideZoomInStrokes() {
        val pair = MultiTouchGeometry.computePinch(500, 400, 1.8f, 1080, 2400)
        assertNotNull(pair)
        pair!!
        val startSpan = hypot(pair.f2StartX - pair.f1StartX, pair.f2StartY - pair.f1StartY)
        val endSpan = hypot(pair.f2EndX - pair.f1EndX, pair.f2EndY - pair.f1EndY)
        assertTrue("Expected endSpan > startSpan ($endSpan <= $startSpan)", endSpan > startSpan)
        assertTrue("Expected startSpan >= 350f, got $startSpan", startSpan >= 350f)
    }
}
