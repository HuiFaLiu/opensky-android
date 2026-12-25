package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityCenterAndMidBatchV560Test {

    @Test
    fun checkMidBatchAbortsTrailingBackAfterCrossAppLaunch() {
        val lastExecuted = ActionStep(action = MobileAction.CLICK_NUMBER, number = 12, text = "哔哩哔哩")
        val nextStep = ActionStep(action = MobileAction.SYSTEM_ACTION, text = "back")

        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.miui.home",
            prevUiFp = 100L,
            livePkg = "tv.danmaku.bili",
            liveUiFp = 200L,
            lastExecuted = lastExecuted,
            nextStep = nextStep
        )

        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun checkMidBatchAbortsTrailingWaitAfterCrossAppLaunch() {
        val lastExecuted = ActionStep(action = MobileAction.CLICK_NUMBER, number = 12, text = "哔哩哔哩")
        val nextStep = ActionStep(action = MobileAction.WAIT, durationMs = 1000)

        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.miui.home",
            prevUiFp = 100L,
            livePkg = "tv.danmaku.bili",
            liveUiFp = 200L,
            lastExecuted = lastExecuted,
            nextStep = nextStep
        )

        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun checkAbortsOnSecurityCenterWhenBlockingSystemDialogIsTrue() {
        val steps = listOf(ActionStep(action = MobileAction.TAP, x = 500, y = 500))

        val blockingVerdict = StaleFrameGuard.check(
            plannedPkg = "com.miui.home",
            plannedUiFp = 100L,
            livePkg = "com.miui.securitycenter",
            liveUiFp = 100L,
            steps = steps,
            isBlockingSystemDialog = true
        )
        assertTrue(blockingVerdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, blockingVerdict.status)

        val transientVerdict = StaleFrameGuard.check(
            plannedPkg = "com.miui.home",
            plannedUiFp = 100L,
            livePkg = "com.miui.securitycenter",
            liveUiFp = 100L,
            steps = steps,
            isBlockingSystemDialog = false
        )
        assertFalse(transientVerdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, transientVerdict.status)
    }
}
