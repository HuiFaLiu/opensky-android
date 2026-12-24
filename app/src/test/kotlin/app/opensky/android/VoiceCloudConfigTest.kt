package app.opensky.android

import app.opensky.android.voice.StreamingAsrClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JVM unit tests verifying Sora v4.6.0 cloud voice endpointing & VAD configuration payloads
 * for Gemini Live, DashScope Fun-ASR, and OpenAI Realtime without live WebSockets or Robolectric.
 */
class VoiceCloudConfigTest {

    @Test
    fun `gemini live automaticActivityDetection uses v4_6 defaults`() {
        val cfg = GeminiLiveClient.buildAutomaticActivityDetectionConfig()
        assertEquals(1100, cfg.getInt("silenceDurationMs"))
        assertEquals(400, cfg.getInt("prefixPaddingMs"))
        assertEquals("END_SENSITIVITY_LOW", cfg.getString("endOfSpeechSensitivity"))
    }

    @Test
    fun `gemini live automaticActivityDetection supports optional overrides`() {
        val cfg = GeminiLiveClient.buildAutomaticActivityDetectionConfig(
            silenceDurationMs = 900,
            prefixPaddingMs = 250,
            endOfSpeechSensitivity = "END_SENSITIVITY_HIGH"
        )
        assertEquals(900, cfg.getInt("silenceDurationMs"))
        assertEquals(250, cfg.getInt("prefixPaddingMs"))
        assertEquals("END_SENSITIVITY_HIGH", cfg.getString("endOfSpeechSensitivity"))
    }

    @Test
    fun `gemini live setup payload embeds automaticActivityDetection config`() {
        val setup = GeminiLiveClient.buildSetupJson(model = "gemini-2.5-flash-native-audio-preview-09-2025")
        val aad = setup
            .getJSONObject("setup")
            .getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection")
        assertEquals(1100, aad.getInt("silenceDurationMs"))
        assertEquals(400, aad.getInt("prefixPaddingMs"))
        assertEquals("END_SENSITIVITY_LOW", aad.getString("endOfSpeechSensitivity"))
    }

    @Test
    fun `dashscope run-task payload sets max_sentence_silence to 1300ms`() {
        val raw = StreamingAsrClient.buildDashScopeRunTaskJson(tid = "test-task-id")
        val root = JSONObject(raw)
        val params = root.getJSONObject("payload").getJSONObject("parameters")
        assertEquals("run-task", root.getJSONObject("header").getString("action"))
        assertEquals(1300, params.getInt("max_sentence_silence"))
    }

    @Test
    fun `openai realtime session update configures server_vad turn detection`() {
        val raw = StreamingAsrClient.buildOpenAiSessionUpdateJson()
        val root = JSONObject(raw)
        val td = root.getJSONObject("session").getJSONObject("turn_detection")
        assertEquals("transcription_session.update", root.getString("type"))
        assertEquals("server_vad", td.getString("type"))
        assertEquals(0.55, td.getDouble("threshold"), 1e-6)
        assertEquals(400, td.getInt("prefix_padding_ms"))
        assertEquals(1100, td.getInt("silence_duration_ms"))
    }
}
