package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleFrameAndPinchGuardV550Test {

    @Test
    fun transientOverlayPackageRecognizesScreenRecorderAndSecurityCenter() {
        assertTrue(StaleFrameGuard.isTransientOverlayPackage("com.miui.screenrecorder"))
        assertTrue(StaleFrameGuard.isTransientOverlayPackage("com.miui.securitycenter"))
        assertFalse(StaleFrameGuard.isTransientOverlayPackage("com.tencent.mm"))
    }

    @Test
    fun checkDoesNotAbortOnAwemeToScreenRecorderTransition() {
        val steps = listOf(ActionStep(action = MobileAction.TAP, x = 500, y = 500))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 100L,
            livePkg = "com.miui.screenrecorder",
            liveUiFp = 100L,
            steps = steps
        )
        assertFalse(verdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, verdict.status)
    }

    @Test
    fun checkStillAbortsOnAwemeToWeChatTransition() {
        val steps = listOf(ActionStep(action = MobileAction.TAP, x = 500, y = 500))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 100L,
            livePkg = "com.tencent.mm",
            liveUiFp = 100L,
            steps = steps
        )
        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun shouldSkipRedundantWaitAfterSwipeOrScroll() {
        val waitStep = ActionStep(action = MobileAction.WAIT)
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SWIPE, waitStep))
        assertTrue(ActionValidator.shouldSkipRedundantWait(MobileAction.SCROLL, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(MobileAction.TAP, waitStep))
        assertFalse(ActionValidator.shouldSkipRedundantWait(null, waitStep))
    }
}
