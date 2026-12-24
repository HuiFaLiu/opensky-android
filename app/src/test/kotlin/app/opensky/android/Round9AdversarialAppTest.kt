package app.opensky.android

import android.graphics.Bitmap
import app.opensky.android.agent.AgentTelemetryBus
import app.opensky.android.agent.SoraLog
import app.opensky.android.ui.MainUiState
import app.opensky.core.NormalizedControl
import app.opensky.core.ProviderTokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Round 9 App-layer adversarial regression tests:
 * - R9-05: SoMRenderer dense overlapping toolbar rendering & SeekBar badge safety
 * - R9-06: SoraLog redaction/newline sanitization & AgentTelemetryBus p50/p95/batching/self-heal/yieldByReason
 * - R9-07: MainUiState.toString() secret redaction
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Round9AdversarialAppTest {

    @Test
    fun `R9-05 SoMRenderer renders 14 dense overlapping controls and seekbar without mutating source`() {
        val src = Bitmap.createBitmap(720, 1600, Bitmap.Config.ARGB_8888)
        val controls = (1..12).map { i ->
            NormalizedControl(
                id = "c_$i",
                role = if (i % 3 == 0) "button" else "imageview",
                name = "Icon $i",
                left = (40 + (i - 1) * 52).toDouble(),
                top = 900.0,
                width = 48.0,
                height = 36.0,
                centerX = 64 + (i - 1) * 52,
                centerY = 918,
                clickable = true
            )
        } + listOf(
            NormalizedControl(
                id = "slider_1",
                role = "seekbar",
                name = "亮度",
                left = 100.0,
                top = 500.0,
                width = 800.0,
                height = 40.0,
                centerX = 500,
                centerY = 520,
                clickable = true
            ),
            NormalizedControl(
                id = "edit_1",
                role = "edittext",
                name = "搜索",
                left = 80.0,
                top = 120.0,
                width = 840.0,
                height = 48.0,
                centerX = 500,
                centerY = 144,
                clickable = true
            )
        )

        val annotated = SoMRenderer.annotateCopy(src, controls)
        assertNotNull(annotated)
        assertNotSame(src, annotated)
        assertEquals(src.width, annotated!!.width)
        assertEquals(src.height, annotated.height)
        annotated.recycle()
        src.recycle()
    }

    @Test
    fun `R9-06 SoraLog sanitizes secrets and newlines and AgentTelemetryBus aggregates p50 p95 batching and self-heal`() {
        val dirty = "err\nBearer eyJhbGciOiJIUzI1NiJ9_secret\rAIzaSyDummyKey1234567890abcdef sk-proj1234567890abcd user@example.com"
        val clean = SoraLog.sanitize(dirty, 200)
        assertFalse("Newlines must be stripped", clean.contains('\n') || clean.contains('\r'))
        assertFalse("Bearer token must be redacted", clean.contains("eyJhbGci"))
        assertFalse("Gemini key must be redacted", clean.contains("AIzaSyDummy"))
        assertFalse("OpenAI key must be redacted", clean.contains("sk-proj1234"))
        assertFalse("Email must be redacted", clean.contains("user@example.com"))
        assertTrue("Redaction placeholder must appear", clean.contains("[REDACTED]"))

        AgentTelemetryBus.reset()
        listOf(300L, 400L, 500L, 600L, 2000L).forEach { ms ->
            AgentTelemetryBus.recordVlmTurn(ms, ProviderTokenUsage(promptTokens = 1000, cachedPromptTokens = 800))
        }
        AgentTelemetryBus.recordTurnBatching(1)
        AgentTelemetryBus.recordTurnBatching(3)
        AgentTelemetryBus.recordTurnBatching(2)
        AgentTelemetryBus.recordSelfHeal("SPLASH")
        AgentTelemetryBus.recordSelfHeal("ANR")
        AgentTelemetryBus.recordSelfHeal("CRASH")
        AgentTelemetryBus.recordHumanYield(12L, "PHYSICAL_SCREEN_TOUCH")
        AgentTelemetryBus.recordHumanYield(28L, "PHYSICAL_SCREEN_TOUCH")
        AgentTelemetryBus.recordHumanYield(20L, "SECURITY_BARRIER")

        val snap = AgentTelemetryBus.snapshot.value
        assertEquals(500L, snap.vlmP50Ms)
        assertEquals(2000L, snap.vlmP95Ms)
        assertEquals(80, snap.cacheHitRatePercent)
        assertEquals(3, snap.totalTurns)
        assertEquals(2, snap.batchTurns)
        assertEquals(66, snap.batchRatioPercent)
        assertEquals(1, snap.splashDismissedCount)
        assertEquals(1, snap.anrHealedCount)
        assertEquals(1, snap.crashHealedCount)
        assertEquals(3, snap.yieldCount)
        assertEquals(20L, snap.avgYieldMs)
        assertEquals(2, snap.yieldByReason["PHYSICAL_SCREEN_TOUCH"])
        assertEquals(1, snap.yieldByReason["SECURITY_BARRIER"])
    }

    @Test
    fun `R9-07 MainUiState toString redacts apiKey and sensitive fields`() {
        val state = MainUiState(
            apiKey = "AIzaSySuperSecretProductionKey123456",
            userPreferences = "住在北京市朝阳区，手机尾号 8888",
            mcpServersJson = """[{"url":"https://mcp.internal","token":"sk-secret123456789"}]"""
        )
        val rendered = state.toString()
        assertFalse("Plaintext API key must never appear in toString()", rendered.contains("AIzaSySuperSecret"))
        assertFalse("User preferences must not appear in toString()", rendered.contains("朝阳区"))
        assertFalse("MCP JSON secrets must not appear in toString()", rendered.contains("sk-secret"))
        assertTrue(rendered.contains("<redacted:"))
    }
}
