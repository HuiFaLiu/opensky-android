package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Sora v5.5.0 transient screen-recorder filtering and app-launch
 * confirmation dialog text detection in [OpenskyAccessibilityService].
 */
class PermissionOverlayV550Test {

    @Test
    fun transientSystemUiPackageIncludesMiuiScreenRecorder() {
        assertTrue(OpenskyAccessibilityService.isTransientSystemUiPackage("com.miui.screenrecorder"))
    }

    @Test
    fun transientSystemUiPackageRejectsAmap() {
        assertFalse(OpenskyAccessibilityService.isTransientSystemUiPackage("com.autonavi.minimap"))
    }

    @Test
    fun appLaunchConfirmDialogTextDetectsHyperOsPrompt() {
        assertTrue(
            OpenskyAccessibilityService.isAppLaunchConfirmDialogText("Sora 想打开 高德地图，是否允许？")
        )
        assertTrue(
            OpenskyAccessibilityService.isAppLaunchConfirmDialogText("是否允许打开 高德地图？")
        )
        assertFalse(OpenskyAccessibilityService.isAppLaunchConfirmDialogText("武汉大学"))
        assertFalse(OpenskyAccessibilityService.isAppLaunchConfirmDialogText(""))
    }
}
