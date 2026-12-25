package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchImmunityAndWaitSkipV570Test {

    @Test
    fun checkAllowsPinchOnSamePackageWhenUiFingerprintMutates() {
        val steps = listOf(ActionStep(action = MobileAction.PINCH, x = 500, y = 450, scale = 1.8f))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.autonavi.minimap",
            plannedUiFp = 100L,
            livePkg = "com.autonavi.minimap",
            liveUiFp = 999L,
            steps = steps
        )
        assertFalse(verdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, verdict.status)
    }

    @Test
    fun checkStillAbortsPinchWhenForegroundPackageChanges() {
        val steps = listOf(ActionStep(action = MobileAction.PINCH, x = 500, y = 450, scale = 1.8f))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.autonavi.minimap",
            plannedUiFp = 100L,
            livePkg = "com.tencent.mm",
            liveUiFp = 999L,
            steps = steps
        )
        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun checkMidBatchAllowsPinchOnSamePackageWhenUiFingerprintMutates() {
        val last = ActionStep(action = MobileAction.TAP, x = 500, y = 450)
        val next = ActionStep(action = MobileAction.PINCH, x = 500, y = 450, scale = 1.8f)
        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.autonavi.minimap",
            prevUiFp = 100L,
            livePkg = "com.autonavi.minimap",
            liveUiFp = 999L,
            lastExecuted = last,
            nextStep = next
        )
        assertFalse(verdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, verdict.status)
    }

    @Test
    fun checkMidBatchStillAbortsPinchWhenForegroundPackageChanges() {
        val last = ActionStep(action = MobileAction.TAP, x = 500, y = 450)
        val next = ActionStep(action = MobileAction.PINCH, x = 500, y = 450, scale = 1.8f)
        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.autonavi.minimap",
            prevUiFp = 100L,
            livePkg = "com.tencent.mm",
            liveUiFp = 999L,
            lastExecuted = last,
            nextStep = next
        )
        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun shouldSkipRedundantWaitMatchesBroadenedActions() {
        val waitStep = ActionStep(action = MobileAction.WAIT, durationMs = 660)
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.CLICK_NUMBER, waitStep))
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.CLICK_CONTROL, waitStep))
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SYSTEM_ACTION, waitStep))
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SWIPE, waitStep))
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SCROLL, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(MobileAction.OPEN_APP, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(null, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(MobileAction.TAP, waitStep))
    }
}
