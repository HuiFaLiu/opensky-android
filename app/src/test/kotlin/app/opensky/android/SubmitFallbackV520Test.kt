package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Sora v5.2.0 submit button label matching and transient SystemUI/IME filtering
 * in [OpenskyAccessibilityService].
 */
class SubmitFallbackV520Test {

    @Test
    fun transientSystemUiPackageMatchesSystemUiAndImes() {
        assertTrue(OpenskyAccessibilityService.isTransientSystemUiPackage("com.android.systemui"))
        assertTrue(OpenskyAccessibilityService.isTransientSystemUiPackage("com.miui.systemui.overlay"))
        assertTrue(OpenskyAccessibilityService.isTransientSystemUiPackage("com.sohu.inputmethod.sogou"))
        assertTrue(OpenskyAccessibilityService.isTransientSystemUiPackage("com.google.android.inputmethod.latin"))
        assertTrue(OpenskyAccessibilityService.isTransientSystemUiPackage("com.tencent.wetype"))
    }

    @Test
    fun transientSystemUiPackageRejectsRegularAppsAndEmpty() {
        assertFalse(OpenskyAccessibilityService.isTransientSystemUiPackage("com.ss.android.ugc.aweme"))
        assertFalse(OpenskyAccessibilityService.isTransientSystemUiPackage("com.tencent.mm"))
        assertFalse(OpenskyAccessibilityService.isTransientSystemUiPackage(""))
        assertFalse(OpenskyAccessibilityService.isTransientSystemUiPackage(null))
    }

    @Test
    fun submitButtonLabelMatchesExactSubmitTargetsCaseInsensitive() {
        assertTrue(OpenskyAccessibilityService.isSubmitButtonLabel("搜索"))
        assertTrue(OpenskyAccessibilityService.isSubmitButtonLabel("发送"))
        assertTrue(OpenskyAccessibilityService.isSubmitButtonLabel("Search"))
        assertTrue(OpenskyAccessibilityService.isSubmitButtonLabel("Send"))
        assertTrue(OpenskyAccessibilityService.isSubmitButtonLabel("  前往  "))
    }

    @Test
    fun submitButtonLabelRejectsHintsAndLongPhrases() {
        assertFalse(OpenskyAccessibilityService.isSubmitButtonLabel("搜索TA的作品"))
        assertFalse(OpenskyAccessibilityService.isSubmitButtonLabel("发消息或按住说话..."))
        assertFalse(OpenskyAccessibilityService.isSubmitButtonLabel(""))
        assertFalse(OpenskyAccessibilityService.isSubmitButtonLabel(null))
    }
}
