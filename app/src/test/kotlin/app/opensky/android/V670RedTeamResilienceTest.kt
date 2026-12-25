package app.opensky.android

import app.opensky.android.memory.ReplayCachePersistence
import app.opensky.core.ActionStep
import app.opensky.core.MobileAction
import app.opensky.core.TransitionEdge
import app.opensky.core.TransitionReplayCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.SecureRandom

/**
 * Sora v6.7.0 pure-JVM Android-module resilience tests (no Robolectric).
 */
class V670RedTeamResilienceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldAttachScreenshotEdgeCases() {
        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = false, screenshotBase64 = null))
        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = false, screenshotBase64 = ""))
        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = false, screenshotBase64 = "   "))
        assertTrue(VisionAiClient.shouldAttachScreenshot(textOnlyMode = false, screenshotBase64 = "base64data"))

        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = true, screenshotBase64 = null))
        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = true, screenshotBase64 = ""))
        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = true, screenshotBase64 = "   "))
        assertFalse(VisionAiClient.shouldAttachScreenshot(textOnlyMode = true, screenshotBase64 = "base64data"))
    }

    @Test
    fun normalizeSystemActionNameEdgeCases() {
        assertEquals("back", VisionAiClient.normalizeSystemActionName("press_back"))
        assertEquals("home", VisionAiClient.normalizeSystemActionName("GO_HOME"))
        assertEquals("enter", VisionAiClient.normalizeSystemActionName("ime_enter"))
        assertEquals("", VisionAiClient.normalizeSystemActionName("  "))
        assertEquals("unknown_key", VisionAiClient.normalizeSystemActionName("unknown_key"))
    }

    @Test
    fun replayCachePersistenceHandlesCorruptedTruncatedAndWrongKeyFilesSafely() {
        val rng = SecureRandom()
        val keyA = ByteArray(32).also { rng.nextBytes(it) }
        val keyB = ByteArray(32).also { rng.nextBytes(it) }

        val cacheFile = tempFolder.newFile("replay_cache.bin")
        val savePersistence = ReplayCachePersistence(
            file = cacheFile,
            encryptFn = { ReplayCachePersistence.aesGcmEncrypt(it, keyA) },
            decryptFn = { ReplayCachePersistence.aesGcmDecrypt(it, keyA) }
        )

        val sourceCache = TransitionReplayCache(maxEntries = 16)
        sourceCache.recordTransition(
            TransitionEdge(
                packageName = "com.example.shop",
                normalizedGoalTemplate = "打开购物车",
                structuralUiSignature = "sig_v1",
                actionTemplate = ActionStep(action = MobileAction.CLICK_CONTROL, text = "购物车")
            )
        )
        assertEquals(1, savePersistence.save(sourceCache))

        // 1. Valid decrypt with wrong AES-GCM key must return 0 without throwing
        val wrongKeyPersistence = ReplayCachePersistence(
            file = cacheFile,
            encryptFn = { ReplayCachePersistence.aesGcmEncrypt(it, keyB) },
            decryptFn = { ReplayCachePersistence.aesGcmDecrypt(it, keyB) }
        )
        val targetWrongKey = TransitionReplayCache(maxEntries = 16)
        assertEquals(0, wrongKeyPersistence.loadInto(targetWrongKey))
        assertEquals(0, targetWrongKey.size())

        // 2. Truncated ciphertext must return 0 without throwing
        val originalBytes = cacheFile.readBytes()
        cacheFile.writeBytes(originalBytes.copyOf(originalBytes.size / 2))
        val targetTruncated = TransitionReplayCache(maxEntries = 16)
        assertEquals(0, savePersistence.loadInto(targetTruncated))
        assertEquals(0, targetTruncated.size())

        // 3. Pure garbage bytes must return 0 without throwing
        cacheFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x13, 0x37, 0x42, 0x7F))
        val targetGarbage = TransitionReplayCache(maxEntries = 16)
        assertEquals(0, savePersistence.loadInto(targetGarbage))
        assertEquals(0, targetGarbage.size())
    }
}
