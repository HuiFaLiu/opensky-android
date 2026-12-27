package app.opensky.android

import app.opensky.android.voice.EdgeModelSourceType
import app.opensky.android.voice.EdgeOfflineVoiceFactory
import app.opensky.android.voice.EdgeVoiceAudioUtil
import app.opensky.android.voice.EdgeVoiceProfileStore
import app.opensky.android.voice.SileroVadEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class V790EdgeOfflineVoiceEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `pcm16LeToFloatArray converts zero positive max and negative min accurately`() {
        // 0 (0x0000), +32767 (0x7FFF -> FF 7F), -32768 (0x8000 -> 00 80), trailing odd byte ignored
        val pcm = byteArrayOf(
            0x00, 0x00,
            0xFF.toByte(), 0x7F,
            0x00, 0x80.toByte(),
            0x42 // odd trailing byte
        )
        val floats = EdgeVoiceAudioUtil.pcm16LeToFloatArray(pcm)
        assertEquals(3, floats.size)
        assertEquals(0.0f, floats[0], 1e-5f)
        assertEquals(32767.0f / 32768.0f, floats[1], 1e-5f)
        assertEquals(-1.0f, floats[2], 1e-5f)
    }

    @Test
    fun `resolveExternalModelSpec returns null when required senseVoice files are missing`() {
        val dir = tempFolder.newFolder("offline_asr_incomplete")
        File(dir, "silero_vad.onnx").writeBytes(byteArrayOf(1, 2, 3))
        assertNull(EdgeVoiceAudioUtil.resolveExternalModelSpec(dir))
    }

    @Test
    fun `resolveExternalModelSpec resolves full external override directory`() {
        val dir = tempFolder.newFolder("offline_asr_full")
        val svDir = File(dir, "sense-voice-int8").apply { mkdirs() }
        File(svDir, "model.int8.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(svDir, "tokens.txt").writeText("a 0\n")
        File(dir, "3dspeaker_campplus.onnx").writeBytes(byteArrayOf(4, 5, 6))
        File(dir, "silero_vad.onnx").writeBytes(byteArrayOf(7, 8, 9))

        val spec = EdgeVoiceAudioUtil.resolveExternalModelSpec(dir)
        assertNotNull(spec)
        assertEquals(EdgeModelSourceType.EXTERNAL_OVERRIDE, spec!!.sourceType)
        assertTrue(spec.hasAsr)
        assertTrue(spec.hasSpeakerEmbedding)
        assertTrue(spec.hasSileroVad)
    }

    @Test
    fun `EdgeVoiceProfileStore saves and reloads owner embedding cleanly`() {
        val file = File(tempFolder.root, "owner_voiceprint.bin")
        val embedding = floatArrayOf(0.5f, -0.5f, 0.5f, 0.5f)

        assertTrue(EdgeVoiceProfileStore.save(file, sampleCount = 3, embedding = embedding))
        val loaded = EdgeVoiceProfileStore.load(file)
        assertNotNull(loaded)
        assertEquals(3, loaded!!.sampleCount)
        assertArrayEquals(embedding, loaded.embedding, 1e-6f)
    }

    @Test
    fun `EdgeVoiceProfileStore rejects corrupted or truncated files`() {
        val badMagic = File(tempFolder.root, "bad_magic.bin").apply {
            writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x02))
        }
        assertNull(EdgeVoiceProfileStore.load(badMagic))

        val truncated = File(tempFolder.root, "truncated.bin").apply {
            writeBytes(byteArrayOf(0x53, 0x4F, 0x52, 0x56))
        }
        assertNull(EdgeVoiceProfileStore.load(truncated))
    }

    @Test
    fun `EdgeOfflineVoiceFactory degrades gracefully without Android context on JVM`() {
        val engine = EdgeOfflineVoiceFactory.create(context = null)
        assertFalse(engine.isAvailable)
        assertFalse(engine.warmup())
        assertNull(engine.transcribeAndVerify(ByteArray(6400)))
        assertFalse(engine.enrollOwnerVoice(ByteArray(6400)))
        engine.release()
    }

    @Test
    fun `SileroVadEngine falls back safely to energy ZCR on JVM without native context`() {
        val vad = SileroVadEngine(context = null)
        assertEquals("silero_vad_fallback_energy_zcr", vad.name)
        val silence = ShortArray(512)
        val decision = vad.processFrame(silence, 512, ttsSpeaking = false, musicActive = false)
        assertFalse(decision.isSpeechOnset)
        vad.reset()
        vad.release()
    }
}
