package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FeedSwipeAndBatchV540Test {

    @Test
    fun checkMidBatchAllowsClickNumberToSwipeOnSamePackageWhenUiMutates() {
        val clickLike = ActionStep(action = MobileAction.CLICK_NUMBER, number = 14)
        val swipeNext = ActionStep(action = MobileAction.SWIPE, x = 500, y = 800, x2 = 500, y2 = 200)

        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 1001L,
            livePkg = "com.ss.android.ugc.aweme",
            liveUiFp = 2002L,
            lastExecuted = clickLike,
            nextStep = swipeNext
        )
        assertEquals(StaleFrameStatus.FRESH, verdict.status)
    }

    @Test
    fun checkMidBatchAllowsTapToSwipeOnSamePackageWhenUiMutates() {
        val tapLike = ActionStep(action = MobileAction.TAP, x = 920, y = 1150)
        val swipeNext = ActionStep(action = MobileAction.SWIPE, x = 500, y = 800, x2 = 500, y2 = 200)

        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 3003L,
            livePkg = "com.ss.android.ugc.aweme",
            liveUiFp = 4004L,
            lastExecuted = tapLike,
            nextStep = swipeNext
        )
        assertEquals(StaleFrameStatus.FRESH, verdict.status)
    }

    @Test
    fun checkMidBatchStillAbortsSwipeOnRealPackageChange() {
        val clickLike = ActionStep(action = MobileAction.CLICK_NUMBER, number = 14)
        val swipeNext = ActionStep(action = MobileAction.SWIPE, x = 500, y = 800, x2 = 500, y2 = 200)

        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 1001L,
            livePkg = "com.tencent.mm",
            liveUiFp = 2002L,
            lastExecuted = clickLike,
            nextStep = swipeNext
        )
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun checkMidBatchStillAbortsClickNumberToTapWhenUiMutates() {
        val clickLike = ActionStep(action = MobileAction.CLICK_NUMBER, number = 14)
        val followUpTap = ActionStep(action = MobileAction.TAP, x = 500, y = 500)

        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 1001L,
            livePkg = "com.ss.android.ugc.aweme",
            liveUiFp = 2002L,
            lastExecuted = clickLike,
            nextStep = followUpTap
        )
        assertEquals(StaleFrameStatus.STALE_UI_MUTATED, verdict.status)
    }
}
