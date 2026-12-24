package app.opensky.android

import app.opensky.android.ui.yieldReasonLabelZh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Round 10 (v4.0.0) App-layer final release verification tests:
 * - R10-06: GeminiLiveClient.redactSecrets strips ?key=, AIza, Bearer, sk- tokens before UI status
 * - R10-07: DiagnosticSheet yieldReasonLabelZh maps all TakeoverReason keys to clean Chinese labels
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Round10FinalReleaseAppTest {

    @Test
    fun `R10-06 GeminiLiveClient redactSecrets strips WebSocket key query and tokens`() {
        val raw = "Failed to connect wss://generativelanguage.googleapis.com/ws/foo?key=AIzaSySecretKey1234567890abcd Bearer tok_secret_999 sk-live1234567890"
        val clean = GeminiLiveClient.redactSecrets(raw)
        assertFalse("Query key must be redacted", clean.contains("AIzaSySecretKey"))
        assertFalse("Bearer token must be redacted", clean.contains("tok_secret_999"))
        assertFalse("sk- token must be redacted", clean.contains("sk-live1234"))
        assertTrue("Redacted placeholder must appear", clean.contains("[REDACTED]"))
    }

    @Test
    fun `R10-07 DiagnosticSheet yieldReasonLabelZh maps all TakeoverReason names`() {
        assertEquals("触控打断", yieldReasonLabelZh("OUTSIDE_PHYSICAL_TOUCH"))
        assertEquals("手势取消", yieldReasonLabelZh("GESTURE_CANCELLED_BY_HUMAN"))
        assertEquals("手动操作", yieldReasonLabelZh("UNEXPECTED_A11Y_INTERACTION"))
        assertEquals("切换应用", yieldReasonLabelZh("FOREGROUND_APP_ESCAPE"))
        assertEquals("音量键", yieldReasonLabelZh("HARDWARE_KEY_STOP"))
        assertEquals("隐私保护", yieldReasonLabelZh("SECURITY_OR_PRIVACY_BARRIER"))
        assertEquals("手动暂停", yieldReasonLabelZh("MANUAL_PAUSE_BUTTON"))
        assertEquals("无响应", yieldReasonLabelZh("NO_OP_STALL"))
    }
}
