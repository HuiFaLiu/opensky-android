package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V720StaleFrameAnimationSuppressionTest {

    private fun ctrl(
        id: String,
        name: String,
        role: String = "button",
        left: Double = 100.0,
        top: Double = 200.0,
        width: Double = 200.0,
        height: Double = 60.0
    ): NormalizedControl = NormalizedControl(
        id = id,
        role = role,
        name = name,
        left = left,
        top = top,
        width = width,
        height = height,
        centerX = (left + width / 2.0).toInt(),
        centerY = (top + height / 2.0).toInt()
    )

    private val feedScreenAnchors = listOf(
        ctrl("nav_home", "首页", role = "tab", left = 20.0, top = 920.0),
        ctrl("nav_discover", "发现", role = "tab", left = 260.0, top = 920.0),
        ctrl("nav_msg", "消息", role = "tab", left = 520.0, top = 920.0),
        ctrl("nav_me", "我", role = "tab", left = 780.0, top = 920.0),
        ctrl("btn_search", "搜索", role = "button", left = 840.0, top = 60.0),
        ctrl("btn_like", "点赞", role = "button", left = 880.0, top = 560.0),
        ctrl("btn_comment", "评论", role = "button", left = 880.0, top = 660.0),
        ctrl("btn_share", "分享", role = "button", left = 880.0, top = 760.0),
        ctrl("author_name", "创作者A", role = "textview", left = 40.0, top = 760.0),
        ctrl("video_caption", "今日分享视频", role = "textview", left = 40.0, top = 810.0)
    )

    @Test
    fun localizedFeedAnimationWithHighAnchorOverlapIsSuppressed() {
        val afterControls = feedScreenAnchors.dropLast(1) + listOf(
            ctrl("video_caption_frame2", "今日分享视频 00:03", role = "textview", left = 40.0, top = 810.0),
            ctrl("gif_badge", "动图播放中", role = "imageview", left = 120.0, top = 320.0)
        )
        assertTrue(
            StaleFrameGuard.isLikelyBusyScreenAnimation(
                beforePackage = "com.ss.android.ugc.aweme",
                afterPackage = "com.ss.android.ugc.aweme",
                beforeControls = feedScreenAnchors,
                afterControls = afterControls,
                pixelDiffRatio = 0.18f
            )
        )
    }

    @Test
    fun differentPackageTransitionIsNotSuppressed() {
        assertFalse(
            StaleFrameGuard.isLikelyBusyScreenAnimation(
                beforePackage = "com.ss.android.ugc.aweme",
                afterPackage = "com.tencent.mm",
                beforeControls = feedScreenAnchors,
                afterControls = feedScreenAnchors,
                pixelDiffRatio = 0.18f
            )
        )
    }

    @Test
    fun samePackageNavigationWithLowStructuralOverlapIsNotSuppressed() {
        val newScreenControls = listOf(
            ctrl("settings_back", "返回", role = "button", left = 20.0, top = 60.0),
            ctrl("settings_title", "设置", role = "textview", left = 420.0, top = 60.0),
            ctrl("item_account", "账号与安全", role = "button", left = 40.0, top = 180.0),
            ctrl("item_privacy", "隐私设置", role = "button", left = 40.0, top = 280.0),
            ctrl("item_notify", "通知管理", role = "button", left = 40.0, top = 380.0),
            ctrl("item_cache", "清理缓存", role = "button", left = 40.0, top = 480.0),
            ctrl("item_about", "关于我们", role = "button", left = 40.0, top = 580.0),
            ctrl("btn_logout", "退出登录", role = "button", left = 100.0, top = 800.0),
            ctrl("nav_me", "我", role = "tab", left = 780.0, top = 920.0),
            ctrl("btn_search", "搜索", role = "button", left = 840.0, top = 60.0)
        )
        assertFalse(
            StaleFrameGuard.isLikelyBusyScreenAnimation(
                beforePackage = "com.ss.android.ugc.aweme",
                afterPackage = "com.ss.android.ugc.aweme",
                beforeControls = feedScreenAnchors,
                afterControls = newScreenControls,
                pixelDiffRatio = 0.18f
            )
        )
    }

    @Test
    fun largeVisualTransitionIsNotSuppressed() {
        assertFalse(
            StaleFrameGuard.isLikelyBusyScreenAnimation(
                beforePackage = "com.ss.android.ugc.aweme",
                afterPackage = "com.ss.android.ugc.aweme",
                beforeControls = feedScreenAnchors,
                afterControls = feedScreenAnchors,
                pixelDiffRatio = 0.60f
            )
        )
    }

    @Test
    fun checkDoesNotAbortOnBusyScreenAnimationWhenTargetIntact() {
        val afterControls = feedScreenAnchors.dropLast(1) + listOf(
            ctrl("video_progress", "00:04", role = "textview", left = 40.0, top = 810.0)
        )
        val steps = listOf(ActionStep(action = MobileAction.CLICK_NUMBER, number = 6))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 1001L,
            livePkg = "com.ss.android.ugc.aweme",
            liveUiFp = 1002L,
            steps = steps,
            beforeControls = feedScreenAnchors,
            afterControls = afterControls,
            pixelDiffRatio = 0.18f
        )
        assertFalse(verdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, verdict.status)
    }

    @Test
    fun checkStillFlagsStaleOnRealPageSwitch() {
        val steps = listOf(ActionStep(action = MobileAction.CLICK_NUMBER, number = 6))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 1001L,
            livePkg = "com.tencent.mm",
            liveUiFp = 2002L,
            steps = steps,
            beforeControls = feedScreenAnchors,
            afterControls = feedScreenAnchors,
            pixelDiffRatio = 0.18f
        )
        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun checkStillFlagsStaleWhenTargetControlMissingAfterUiMutation() {
        val afterControls = feedScreenAnchors.filterNot { it.id == "btn_like" }
        val steps = listOf(ActionStep(action = MobileAction.CLICK_NUMBER, number = 6))
        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 1001L,
            livePkg = "com.ss.android.ugc.aweme",
            liveUiFp = 1002L,
            steps = steps,
            beforeControls = feedScreenAnchors,
            afterControls = afterControls,
            pixelDiffRatio = 0.18f
        )
        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_UI_MUTATED, verdict.status)
    }
}
