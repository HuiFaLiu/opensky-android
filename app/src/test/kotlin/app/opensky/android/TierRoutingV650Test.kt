package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TierRoutingV650Test {

    @Test
    fun shouldAttachScreenshotRespectsTextOnlyModeAndBase64Presence() {
        assertFalse(
            "Text-only mode must not attach screenshot even when base64 is present",
            VisionAiClient.shouldAttachScreenshot(textOnlyMode = true, screenshotBase64 = "abc")
        )
        assertTrue(
            "Vision mode with non-empty base64 must attach screenshot",
            VisionAiClient.shouldAttachScreenshot(textOnlyMode = false, screenshotBase64 = "abc")
        )
        assertFalse(
            "Empty base64 must not attach screenshot even in vision mode",
            VisionAiClient.shouldAttachScreenshot(textOnlyMode = false, screenshotBase64 = "")
        )
    }
}
