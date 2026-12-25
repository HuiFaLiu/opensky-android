package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Sora v5.6.0 app alias resolution, Amap/AJX3 gesture-tap
 * fallback preference, and blocking permission dialog detection in
 * [OpenskyAccessibilityService].
 */
class AmapClickAndBiliAliasV560Test {

    @Test
    fun resolveAppAliasCandidatesMapsBilibiliToPackageAndChineseLabel() {
        val candidates = OpenskyAccessibilityService.resolveAppAliasCandidates("bilibili")
        assertTrue(candidates.contains("tv.danmaku.bili"))
        assertTrue(candidates.contains("哔哩哔哩"))
    }

    @Test
    fun resolveAppAliasCandidatesMapsAmapToAutonaviPackage() {
        val candidates = OpenskyAccessibilityService.resolveAppAliasCandidates("amap")
        assertTrue(candidates.contains("com.autonavi.minimap"))
    }

    @Test
    fun prefersGestureTapOverA11yClickForAmapAndAjx3RichText() {
        assertTrue(
            OpenskyAccessibilityService.prefersGestureTapOverA11yClick("com.autonavi.minimap", "北京南站")
        )
        assertTrue(
            OpenskyAccessibilityService.prefersGestureTapOverA11yClick(
                "com.ss.android.ugc.aweme",
                "<font color='red'>热</font>"
            )
        )
        assertFalse(
            OpenskyAccessibilityService.prefersGestureTapOverA11yClick("com.ss.android.ugc.aweme", "首页")
        )
    }

    @Test
    fun isBlockingPermissionDialogMatchesSystemDialogWithAppLaunchTextOnly() {
        assertTrue(
            OpenskyAccessibilityService.isBlockingPermissionDialog(
                "com.miui.securitycenter",
                listOf("Sora 想打开 高德地图，是否允许？", "始终允许")
            )
        )
        assertFalse(
            OpenskyAccessibilityService.isBlockingPermissionDialog(
                "com.autonavi.minimap",
                listOf("北京南站")
            )
        )
    }
}
