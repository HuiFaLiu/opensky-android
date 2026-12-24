package app.opensky.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiiScrubberPromptRedactionTest {

    @Test
    fun `redactForPrompt preserves 600 plus char multiline recalled memory block without truncation`() {
        val header = "[RECALLED_MEMORY_DATA]"
        val footer = "[/RECALLED_MEMORY_DATA]"
        val line1 = "1. User prefers dark mode and concise answers across all productivity applications when working late."
        val line2 = "2. Always open the official account tab before liking or commenting on any creator's latest post."
        val line3 = "3. Contact backup phone: 13812345678 for urgent delivery notifications only."
        val line4 = "4. Card hint: 4111 1111 1111 1111 must never enter the prompt context."
        val line5 = "5. Password: mySecretPassword123 and OTP 验证码 482910 should both be redacted."
        val line6 = "6. API key sk-proj1234567890abcdef1234 must never leak into model inputs."
        val line7 = "7. Additional preference padding to ensure the total block comfortably exceeds 600 characters in length for regression testing."
        val raw = listOf(header, line1, line2, line3, line4, line5, line6, line7, footer).joinToString("\n")
        assertTrue("Test fixture must exceed 600 chars, was ${raw.length}", raw.length > 600)

        val redacted = PiiScrubber.redactForPrompt(raw)

        // Must preserve full length, newlines, and closing tag (no 360-char truncation)
        assertTrue("Expected length > 500, got ${redacted.length}", redacted.length > 500)
        assertTrue("Newlines must be preserved", redacted.contains('\n'))
        assertTrue("Opening tag preserved", redacted.startsWith(header))
        assertTrue("Closing tag preserved", redacted.endsWith(footer))
        assertFalse("Must not append truncation ellipsis", redacted.endsWith("…"))

        // Sensitive values must be redacted
        assertFalse("Phone must be redacted", redacted.contains("13812345678"))
        assertTrue("Phone placeholder present", redacted.contains("[REDACTED_PHONE]"))

        assertFalse("Bank card must be redacted", redacted.contains("4111 1111 1111 1111"))
        assertTrue("Bank card placeholder present", redacted.contains("[REDACTED_BANK_CARD]"))

        assertFalse("Password must be redacted", redacted.contains("mySecretPassword123"))
        assertTrue("Password placeholder present", redacted.contains("[REDACTED_PASSWORD]"))

        assertFalse("OTP must be redacted", redacted.contains("482910"))
        assertTrue("OTP placeholder present", redacted.contains("[REDACTED_OTP]"))

        assertFalse("API key must be redacted", redacted.contains("sk-proj1234567890abcdef1234"))
        assertTrue("API key placeholder present", redacted.contains("[REDACTED_API_KEY]"))

        // Non-sensitive lines remain intact
        assertTrue(redacted.contains("User prefers dark mode"))
        assertTrue(redacted.contains("Additional preference padding"))

        // Contrast with redactForLog which still flattens newlines and truncates at 360 chars
        val logged = PiiScrubber.redactForLog(raw)
        assertTrue("redactForLog must truncate long text", logged.length == 361 && logged.endsWith("…"))
        assertFalse("redactForLog must flatten newlines", logged.contains('\n'))
    }
}
