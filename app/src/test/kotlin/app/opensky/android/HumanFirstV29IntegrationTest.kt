package app.opensky.android

import app.opensky.android.overlay.InteractiveSheetLayer
import app.opensky.android.voice.AdaptiveEnergyZcrVad
import app.opensky.android.voice.AudioCaptureHub
import app.opensky.android.voice.AudioRecorderFactory
import app.opensky.android.voice.AudioRecorderHandle
import app.opensky.android.voice.AudioRoutingProfile
import app.opensky.android.voice.CaptureFrame
import app.opensky.android.voice.CaptureHubListener
import app.opensky.android.voice.CaptureMode
import app.opensky.android.voice.RoutedVoiceOutcome
import app.opensky.android.voice.VoiceFocusRouter
import app.opensky.android.voice.VoiceOverlayState
import app.opensky.core.BargeInController
import app.opensky.core.RiskEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HumanFirstV29IntegrationTest {

    @Test
    fun `B-03 AudioCaptureHub single-owner concurrency stress never opens more than 1 AudioRecord`() = runBlocking {
        val openNow = AtomicInteger(0)
        val maxConcurrentOpen = AtomicInteger(0)

        val fakeFactory = object : AudioRecorderFactory {
            override fun isHardwareAecAvailable(): Boolean = true
            override fun open(profile: AudioRoutingProfile, sampleRateHz: Int, frameSamples: Int): AudioRecorderHandle {
                val cur = openNow.incrementAndGet()
                maxConcurrentOpen.accumulateAndGet(cur) { a, b -> maxOf(a, b) }
                return object : AudioRecorderHandle {
                    override val audioSessionId: Int = 42
                    override fun startRecording() {}
                    override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                        Thread.sleep(2L)
                        for (i in 0 until size) buffer[offset + i] = 120
                        return size
                    }
                    override fun stopAndRelease() {
                        openNow.decrementAndGet()
                    }
                }
            }
        }

        val hub = AudioCaptureHub(
            context = null,
            recorderFactory = fakeFactory,
            ioDispatcher = Dispatchers.Default
        )
        val dummyListener = object : CaptureHubListener {
            override fun onFrame(frame: CaptureFrame) {}
        }

        val modes = listOf(
            CaptureMode.STANDBY_WAKE,
            CaptureMode.ACTIVE_DICTATION,
            CaptureMode.TASK_BARGE_IN,
            CaptureMode.IDLE_OFF
        )
        val jobs = (0 until 40).map { i ->
            async(Dispatchers.Default) {
                hub.switchMode(modes[i % modes.size], dummyListener)
            }
        }
        jobs.awaitAll()
        hub.stopAndAwaitRelease()

        assertTrue("Max concurrent AudioRecord must be <= 1, was ${maxConcurrentOpen.get()}", maxConcurrentOpen.get() <= 1)
        assertEquals(0, openNow.get())
        assertEquals(CaptureMode.IDLE_OFF, hub.currentMode)
        hub.destroy()
    }

    @Test
    fun `B-03 AudioCaptureHub zero-frame watchdog triggers reopen and echo-leak demotes DUPLEX_AEC to MEDIA_SAFE`() = runBlocking {
        val watchdogReopens = AtomicInteger(0)
        val persistedDemote = AtomicInteger(0)
        val zeroFactory = object : AudioRecorderFactory {
            override fun isHardwareAecAvailable(): Boolean = true
            override fun open(profile: AudioRoutingProfile, sampleRateHz: Int, frameSamples: Int): AudioRecorderHandle {
                return object : AudioRecorderHandle {
                    override val audioSessionId: Int = 99
                    override fun startRecording() {}
                    override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
                        buffer.fill(0, offset, offset + size)
                        return size
                    }
                    override fun stopAndRelease() {}
                }
            }
        }

        val hub = AudioCaptureHub(
            context = null,
            recorderFactory = zeroFactory,
            ioDispatcher = Dispatchers.Default,
            onDemotedToMediaSafePersist = { if (it) persistedDemote.incrementAndGet() }
        )

        assertEquals(AudioRoutingProfile.DUPLEX_AEC, hub.routingProfile.value)

        hub.switchMode(CaptureMode.STANDBY_WAKE, object : CaptureHubListener {
            override fun onFrame(frame: CaptureFrame) {}
            override fun onWatchdogReopen(attempt: Int, reason: String) {
                if (reason == "120_zero_frames") watchdogReopens.incrementAndGet()
            }
        })

        // Wait briefly for 120 zero-frame reads (~a few ms with fake synchronous read)
        delay(250L)
        assertTrue("Zero-frame watchdog must trigger reopen", watchdogReopens.get() >= 1)

        // 2 consecutive echo leaks demote DUPLEX_AEC -> MEDIA_SAFE
        assertFalse(hub.reportEchoLeakDetected("leak1"))
        assertTrue(hub.reportEchoLeakDetected("leak2"))
        assertEquals(AudioRoutingProfile.MEDIA_SAFE, hub.routingProfile.value)
        assertTrue(hub.isAecDemoted)
        assertEquals(1, persistedDemote.get())

        hub.stopAndAwaitRelease()
        hub.destroy()
    }

    @Test
    fun `AdaptiveEnergyZcrVad detects speech onset and silence endpoint cleanly`() {
        val vad = AdaptiveEnergyZcrVad(onsetFrames = 4, endpointFrames = 5)
        val quiet = ShortArray(512) { 10 }
        // Calibrate noise floor
        repeat(8) { vad.processFrame(quiet) }

        // Feed human-band sine (~400Hz @ 16kHz -> ZCR ~0.05)
        val voiced = ShortArray(512) { i -> (sin(2.0 * PI * 400.0 * i / 16000.0) * 12000.0).toInt().toShort() }
        var sawOnset = false
        repeat(6) {
            if (vad.processFrame(voiced).isSpeechOnset) sawOnset = true
        }
        assertTrue("Expected VAD speech onset", sawOnset)

        var sawEndpoint = false
        repeat(7) {
            if (vad.processFrame(quiet).isEndpoint) sawEndpoint = true
        }
        assertTrue("Expected VAD silence endpoint", sawEndpoint)
    }

    @Test
    fun `B-06 VoiceFocusRouter routes CLARIFY directly and blocks high-risk voice approve while allowing cancel`() {
        // 1. NEED_INPUT_CLARIFY routes straight to ClarifyReply with option match (never barge-in)
        val clarify = VoiceFocusRouter.route(
            state = VoiceOverlayState.NEED_INPUT_CLARIFY,
            utterance = "冰美式大杯",
            isFinal = true,
            clarifyOptions = listOf("热拿铁", "冰美式大杯", "生椰拿铁")
        )
        assertTrue(clarify is RoutedVoiceOutcome.ClarifyReply)
        assertEquals(1, (clarify as RoutedVoiceOutcome.ClarifyReply).matchedOptionIndex)

        // 2. HIGH_RISK_APPROVAL blocks voice approve on PAY / DELETE / RUN
        for (risk in listOf(RiskEffect.PAY, RiskEffect.DELETE, RiskEffect.RUN)) {
            val blocked = VoiceFocusRouter.route(
                state = VoiceOverlayState.HIGH_RISK_APPROVAL,
                utterance = "允许",
                isFinal = true,
                approvalRisk = risk,
                requireManualTap = true
            )
            assertTrue("Voice approve must be blocked for $risk", blocked is RoutedVoiceOutcome.ApprovalBlockedHighRisk)

            val cancelled = VoiceFocusRouter.route(
                state = VoiceOverlayState.HIGH_RISK_APPROVAL,
                utterance = "取消",
                isFinal = true,
                approvalRisk = risk,
                requireManualTap = true
            )
            assertTrue("Voice cancel must ALWAYS be allowed for $risk", cancelled is RoutedVoiceOutcome.ApprovalCancel)
        }

        // 3. EXECUTING_COMPACT rejects casual 3-char chatter via BargeInController
        val ignored = VoiceFocusRouter.route(
            state = VoiceOverlayState.EXECUTING_COMPACT,
            utterance = "吃饭了",
            isFinal = true
        )
        assertEquals(RoutedVoiceOutcome.Ignored, ignored)

        val steered = VoiceFocusRouter.route(
            state = VoiceOverlayState.EXECUTING_COMPACT,
            utterance = "等等，换成第二个",
            isFinal = true
        )
        assertTrue(steered is RoutedVoiceOutcome.BargeIn)
        assertEquals(BargeInController.Action.STEER_IN_PLACE, (steered as RoutedVoiceOutcome.BargeIn).decision.action)
    }

    @Test
    fun `B-09 VoiceOutputManager rejects stale utterance callbacks onDone and onStop`() {
        val ctx = RuntimeEnvironment.getApplication()
        val tts = VoiceOutputManager(ctx)
        val uid1 = tts.beginUtteranceTracking()
        val uid2 = tts.beginUtteranceTracking()
        assertEquals(uid2, tts.currentActiveUtteranceId())
        assertTrue(tts.isSpeakingOrCoolingDown(0L))

        // Stale callback from uid1 MUST NOT clear speaking state of uid2
        tts.handleUtteranceEnded(uid1)
        assertTrue("Stale uid1 end must not clear uid2", tts.isSpeakingOrCoolingDown(0L))
        assertEquals(uid2, tts.currentActiveUtteranceId())

        // Active uid2 end clears speaking state cleanly
        tts.handleUtteranceEnded(uid2)
        assertEquals(null, tts.currentActiveUtteranceId())
        tts.shutdown()
    }

    @Test
    fun `B-05 InteractiveSheetLayer splits dual-color stable and tentative subtitle segments`() {
        val (s1, t1) = InteractiveSheetLayer.splitStableAndTentative("", "打开")
        assertEquals("", s1)
        assertEquals("打开", t1)

        val (s2, t2) = InteractiveSheetLayer.splitStableAndTentative("打开高德", "打开高德地图")
        assertEquals("打开高德", s2)
        assertEquals("地图", t2)
    }
}
