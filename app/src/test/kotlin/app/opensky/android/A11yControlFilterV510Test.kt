package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Sora v5.1.0 accessibility control filtering (`shouldExcludeSystemOverlayNode`).
 * Covers T14 regression (excluding Sora's own status-bar/Super Island pill) while preserving
 * real app controls and system permission dialogs.
 */
class A11yControlFilterV510Test {

    private val ownPkg = "app.opensky.android"
    private val statusBarHeightPx = 104

    @Test
    fun excludesSoraPillTextInSystemUiEvenBelowStatusBar() {
        assertTrue(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.android.systemui",
                text = "Sora:13/60",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 220,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertTrue(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.miui.systemui.overlay",
                text = null,
                contentDesc = "Sora 正在运行",
                ownPkg = ownPkg,
                topPx = 260,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertTrue(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.xiaomi.xmsf",
                text = "Sora·执行中",
                contentDesc = "",
                ownPkg = ownPkg,
                topPx = 300,
                statusBarHeightPx = statusBarHeightPx
            )
        )
    }

    @Test
    fun excludesStatusBarClockAndBatteryInSystemUi() {
        assertTrue(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.android.systemui",
                text = "12:34",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 12,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertTrue(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.android.systemui",
                text = null,
                contentDesc = "Battery 85%",
                ownPkg = ownPkg,
                topPx = 12,
                statusBarHeightPx = statusBarHeightPx
            )
        )
    }

    @Test
    fun excludesOwnPackageNodes() {
        assertTrue(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = ownPkg,
                text = "暂停",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 500,
                statusBarHeightPx = statusBarHeightPx
            )
        )
    }

    @Test
    fun preservesRealAppControlsAndPermissionDialogs() {
        assertFalse(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.ss.android.ugc.aweme",
                text = "搜索",
                contentDesc = "搜索",
                ownPkg = ownPkg,
                topPx = 120,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertFalse(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.ss.android.ugc.aweme",
                text = "发送",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 1800,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertFalse(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.lbe.security.miui",
                text = "允许",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 1200,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertFalse(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "com.google.android.permissioncontroller",
                text = "Allow",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 1200,
                statusBarHeightPx = statusBarHeightPx
            )
        )
        assertFalse(
            OpenskyAccessibilityService.shouldExcludeSystemOverlayNode(
                pkg = "android",
                text = "确定",
                contentDesc = null,
                ownPkg = ownPkg,
                topPx = 1200,
                statusBarHeightPx = statusBarHeightPx
            )
        )
    }
}
