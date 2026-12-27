package app.opensky.android

import app.opensky.android.voice.EdgeModelSourceType
import app.opensky.android.voice.EdgeOfflineVoiceFactory
import app.opensky.android.voice.EdgeVoiceDiagnostics
import app.opensky.android.voice.EdgeVoiceProfileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class V800EdgeVoiceUiAndLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `EdgeVoiceProfileStore clear removes persisted voiceprint file cleanly`() {
        val file = EdgeVoiceProfileStore.defaultProfileFile(tempFolder.root)
        assertNotNull(file)
        assertTrue(EdgeVoiceProfileStore.save(file!!, sampleCount = 2, embedding = floatArrayOf(0.6f, 0.8f)))
        assertTrue(file.isFile)
        assertNotNull(EdgeVoiceProfileStore.load(file))

        assertTrue(EdgeVoiceProfileStore.clear(file))
        assertFalse(file.exists())
        assertNull(EdgeVoiceProfileStore.load(file))
        // Idempotent when already cleared
        assertTrue(EdgeVoiceProfileStore.clear(file))
    }

    @Test
    fun `EdgeVoiceDiagnostics formats accurate Chinese status labels`() {
        val full = EdgeVoiceDiagnostics(
            sourceType = EdgeModelSourceType.BUNDLED_ASSETS,
            hasSenseVoice = true,
            hasCampplus = true,
            hasSileroVad = true,
            voiceprintCalibrated = true,
            voiceprintSampleCount = 3
        )
        assertEquals("端侧就绪 · SenseVoice int8 + CAM++ + Silero VAD", full.formatStatusLabelZh())

        val asrOnly = full.copy(hasCampplus = false, hasSileroVad = false)
        assertEquals("端侧就绪 · SenseVoice int8", asrOnly.formatStatusLabelZh())

        val unavailable = EdgeVoiceDiagnostics(
            sourceType = EdgeModelSourceType.UNAVAILABLE,
            hasSenseVoice = false,
            hasCampplus = false,
            hasSileroVad = false,
            voiceprintCalibrated = false,
            voiceprintSampleCount = 0
        )
        assertEquals("仅云端模式（未检测到端侧模型）", unavailable.formatStatusLabelZh())
    }

    @Test
    fun `EdgeOfflineVoiceEngine reset and reload lifecycle is safe without Android context`() {
        val engine = EdgeOfflineVoiceFactory.create(context = null)
        assertTrue(engine.resetOwnerVoiceprint())
        engine.reloadOwnerVoiceprint()
        val diag = engine.diagnostics()
        assertFalse(diag.hasSenseVoice)
        assertFalse(diag.voiceprintCalibrated)
        assertEquals(0, diag.voiceprintSampleCount)
        engine.release()
    }
}
