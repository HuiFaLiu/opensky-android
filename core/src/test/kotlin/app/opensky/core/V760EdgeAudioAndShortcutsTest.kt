package app.opensky.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V760EdgeAudioAndShortcutsTest {

    // --- AsrTextPostProcessor ---

    @Test
    fun asrPostProcessorDropsHallucinationPhrases() {
        val phrases = listOf("谢谢观看", "感谢观看", "Thank you for watching")
        for (phrase in phrases) {
            val result = AsrTextPostProcessor.process(phrase)
            assertTrue("Expected drop for '$phrase'", result.shouldDrop)
            assertEquals("asr_hallucination", result.dropReason)
            assertEquals("", result.cleanText)
        }
    }

    @Test
    fun asrPostProcessorDropsPureNonSpeechAedEvents() {
        val bgm = AsrTextPostProcessor.process("<|zh|><|NEUTRAL|><|BGM|>")
        assertTrue(bgm.shouldDrop)
        assertEquals("non_speech_aed", bgm.dropReason)
        assertEquals(listOf("BGM"), bgm.detectedAedTags)
        assertEquals("", bgm.cleanText)

        val laughter = AsrTextPostProcessor.process("<|zh|><|Laughter|>哈")
        assertTrue(laughter.shouldDrop)
        assertEquals("non_speech_aed", laughter.dropReason)
        assertEquals(listOf("Laughter"), laughter.detectedAedTags)
        assertEquals("", laughter.cleanText)
    }

    @Test
    fun asrPostProcessorStripsStrayJapaneseAndKoreanScripts() {
        val katakana = AsrTextPostProcessor.process("打开ソラ设置")
        assertFalse(katakana.shouldDrop)
        assertEquals("打开设置", katakana.cleanText)

        val hiragana = AsrTextPostProcessor.process("打开そら设置")
        assertFalse(hiragana.shouldDrop)
        assertEquals("打开设置", hiragana.cleanText)

        val hangul = AsrTextPostProcessor.process("打开설정设置")
        assertFalse(hangul.shouldDrop)
        assertEquals("打开设置", hangul.cleanText)
    }

    @Test
    fun asrPostProcessorNormalizesTechHomophones() {
        val github = AsrTextPostProcessor.process("打开基特哈布")
        assertFalse(github.shouldDrop)
        assertEquals("打开GitHub", github.cleanText)
        assertTrue(github.homophoneApplied)

        val soraVsCode = AsrTextPostProcessor.process("索拉打开vs扣的")
        assertFalse(soraVsCode.shouldDrop)
        assertEquals("Sora打开VS Code", soraVsCode.cleanText)
        assertTrue(soraVsCode.homophoneApplied)
    }

    // --- AdaptiveVoiceprintGate ---

    private fun calibratedOwnerGate(): AdaptiveVoiceprintGate {
        val gate = AdaptiveVoiceprintGate()
        assertTrue(gate.enrollVerifiedCommand(floatArrayOf(1f, 0f, 0f, 0f)))
        assertTrue(gate.enrollVerifiedCommand(floatArrayOf(1f, 0f, 0f, 0f)))
        assertTrue(gate.isCalibrated())
        return gate
    }

    @Test
    fun voiceprintGateRemainsUncalibratedBeforeTwoSamples() {
        val gate = AdaptiveVoiceprintGate()
        assertFalse(gate.isCalibrated())

        val initial = gate.evaluate(floatArrayOf(0.10f, 0.995f, 0f, 0f))
        assertEquals(VoiceprintZone.UNCALIBRATED, initial.zone)
        assertTrue(initial.allowExecute)
        assertFalse(initial.requireStrictAddresseeCheck)
        assertNull(initial.score)
        assertEquals(0, initial.calibratedSamples)

        assertTrue(gate.enrollVerifiedCommand(floatArrayOf(1f, 0f, 0f, 0f)))
        assertFalse(gate.isCalibrated())

        val afterOne = gate.evaluate(floatArrayOf(0.10f, 0.995f, 0f, 0f))
        assertEquals(VoiceprintZone.UNCALIBRATED, afterOne.zone)
        assertTrue(afterOne.allowExecute)
        assertFalse(afterOne.requireStrictAddresseeCheck)
        assertNull(afterOne.score)
        assertEquals(1, afterOne.calibratedSamples)
    }

    @Test
    fun voiceprintGatePartitionsOwnerUncertainAndStrangerZones() {
        val gate = calibratedOwnerGate()

        // Evaluate non-owner zones before OWNER so EMA adaptation does not shift the baseline profile.
        val stranger = gate.evaluate(floatArrayOf(0.10f, 0.995f, 0f, 0f))
        assertEquals(VoiceprintZone.STRANGER, stranger.zone)
        assertFalse(stranger.allowExecute)
        assertNotNull(stranger.score)
        assertTrue(stranger.score!! < AdaptiveVoiceprintGate.STRANGER_THRESHOLD)

        val borderline = gate.evaluate(floatArrayOf(0.40f, 0.9165f, 0f, 0f))
        assertEquals(VoiceprintZone.UNCERTAIN, borderline.zone)
        assertTrue(borderline.allowExecute)
        assertTrue(borderline.requireStrictAddresseeCheck)
        assertNotNull(borderline.score)
        assertTrue(borderline.score!! >= AdaptiveVoiceprintGate.STRANGER_THRESHOLD)
        assertTrue(borderline.score!! < AdaptiveVoiceprintGate.OWNER_THRESHOLD)

        val owner = gate.evaluate(floatArrayOf(0.95f, 0.31f, 0f, 0f))
        assertEquals(VoiceprintZone.OWNER, owner.zone)
        assertTrue(owner.allowExecute)
        assertFalse(owner.requireStrictAddresseeCheck)
        assertNotNull(owner.score)
        assertTrue(owner.score!! >= AdaptiveVoiceprintGate.OWNER_THRESHOLD)
    }

    @Test
    fun voiceprintGateExportImportRoundTripPreservesCalibration() {
        val source = calibratedOwnerGate()
        val exported = source.exportProfile()
        assertNotNull(exported)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f), exported, 1e-5f)

        val restored = AdaptiveVoiceprintGate()
        assertFalse(restored.isCalibrated())
        restored.importProfile(exported!!)
        assertTrue(restored.isCalibrated())

        val stranger = restored.evaluate(floatArrayOf(0.10f, 0.995f, 0f, 0f))
        assertEquals(VoiceprintZone.STRANGER, stranger.zone)
        assertFalse(stranger.allowExecute)

        val borderline = restored.evaluate(floatArrayOf(0.40f, 0.9165f, 0f, 0f))
        assertEquals(VoiceprintZone.UNCERTAIN, borderline.zone)
        assertTrue(borderline.allowExecute)
        assertTrue(borderline.requireStrictAddresseeCheck)

        val owner = restored.evaluate(floatArrayOf(0.95f, 0.31f, 0f, 0f))
        assertEquals(VoiceprintZone.OWNER, owner.zone)
        assertTrue(owner.allowExecute)
        assertFalse(owner.requireStrictAddresseeCheck)
    }

    // --- LocalCommandRouter.routeSystemShortcut ---

    @Test
    fun routeSystemShortcutMatchesEverydayOsCommands() {
        val router = LocalCommandRouter()
        assertEquals(SystemShortcutKind.VOLUME_UP, router.routeSystemShortcut("调大音量"))
        assertEquals(SystemShortcutKind.VOLUME_MUTE, router.routeSystemShortcut("静音"))
        assertEquals(SystemShortcutKind.MEDIA_NEXT, router.routeSystemShortcut("下一首"))
        assertEquals(SystemShortcutKind.TAKE_SCREENSHOT, router.routeSystemShortcut("截屏"))
    }

    @Test
    fun routeSystemShortcutRejectsCompoundMultiStepCommands() {
        val router = LocalCommandRouter()
        assertNull(router.routeSystemShortcut("截屏然后发给张三"))
    }
}
