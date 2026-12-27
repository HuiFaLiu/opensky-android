package app.opensky.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import app.opensky.android.voice.AsrPartialEvent
import app.opensky.android.voice.AudioCaptureHub
import app.opensky.android.voice.CaptureFrame
import app.opensky.android.voice.CaptureHubListener
import app.opensky.android.voice.CaptureMode
import app.opensky.android.voice.StreamingAsrClient
import app.opensky.android.voice.EdgeOfflineVoiceEngine
import app.opensky.android.voice.EdgeOfflineVoiceFactory
import app.opensky.android.voice.VadEngineFactory
import app.opensky.core.AdaptiveEndpointPolicy
import app.opensky.core.ConfidenceGatedTurnDetector
import app.opensky.core.LocalCommandRouter
import app.opensky.core.RuleSemanticTurnDetector
import app.opensky.core.SelfRepairBuffer
import app.opensky.core.SemanticTurnDetector
import app.opensky.core.SpeculativeWarmupController
import app.opensky.core.TurnDetectorInput
import app.opensky.core.TurnDetectorOutput
import app.opensky.core.TurnState
import app.opensky.core.WakeWordMatcher
import app.opensky.core.WarmupAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thin full-duplex voice facade (v3.0 M0/M2) over the single-owner [AudioCaptureHub] +
 * pure OkHttp WSS [StreamingAsrClient] + [app.opensky.android.voice.VoiceFocusRouter].
 *
 * Legacy v2.8/v2.9 competing 3-coroutine AudioRecord loops (`recordJob`/`standbyJob`/`bargeInJob`)
 * and 640ms cumulative WAV HTTP re-uploads are completely deleted.
 *
 * Audio path:
 *  - Primary (Zero-GMS): [AudioCaptureHub] (16kHz PCM16 mono + flavor-selected VadEngine) ->
 *    [StreamingAsrClient] WSS (`fun-asr-realtime` / OpenAI Realtime), with automatic single-shot
 *    HTTP WAV fallback on `onFailure(reason)` or non-WSS providers (Gemini/DeepSeek).
 *  - Offline fallback (no API key): Android [SpeechRecognizer].
 */
internal data class DuplexEndpointEvaluation(
    val turnOutput: TurnDetectorOutput,
    val policyDecision: AdaptiveEndpointPolicy.EndpointDecision,
    val adaptiveSilenceTimeoutMs: Long,
    val targetEndpointFrames: Int,
    val shouldCommit: Boolean
)

/**
 * Pure, Android-free helper encapsulating the exact full-duplex endpointing and self-repair
 * pipeline wired into [VoiceInputManager] so JVM unit tests exercise production logic directly.
 */
internal object VoiceDuplexPipelineHelper {
    const val FRAME_DURATION_MS = 32L
    private const val MIN_ENDPOINT_FRAMES = 20 // 640ms
    private const val MAX_ENDPOINT_FRAMES = 66 // 2112ms
    private const val BARGE_IN_HOLD_REDUCTION_MS = 150L
    private const val LOW_SNR_GRACE_MS = 150L
    private const val LOW_SNR_THRESHOLD_DB = 8f

    fun evaluateEndpoint(
        partialText: String,
        silenceDurationMs: Long,
        speechDurationMs: Long,
        snrDb: Float = 15f,
        isBargeIn: Boolean = false,
        isFinalFromServer: Boolean = false,
        endpointPolicy: AdaptiveEndpointPolicy = AdaptiveEndpointPolicy,
        turnDetector: SemanticTurnDetector = ConfidenceGatedTurnDetector(RuleSemanticTurnDetector())
    ): DuplexEndpointEvaluation {
        val safeSilenceMs = silenceDurationMs.coerceAtLeast(0L)
        val safeSpeechMs = speechDurationMs.coerceAtLeast(0L)
        val turnOutput = turnDetector.predict(
            TurnDetectorInput(
                partialText = partialText,
                silenceDurationMs = safeSilenceMs,
                speechDurationMs = safeSpeechMs,
                isFinalFromServer = isFinalFromServer
            )
        )
        val policyDecision = endpointPolicy.evaluate(
            partialText = partialText,
            silenceDurationMs = safeSilenceMs,
            speechDurationMs = safeSpeechMs,
            isFinalFromServer = isFinalFromServer
        )
        val baseTimeoutMs = maxOf(policyDecision.requiredSilenceMs, turnOutput.recommendedHoldMs)
        val adjustedTimeoutMs = when {
            isFinalFromServer -> 0L
            turnOutput.state == TurnState.WAIT_REPAIR -> baseTimeoutMs
            turnOutput.state == TurnState.UNFINISHED -> baseTimeoutMs
            isBargeIn -> (baseTimeoutMs - BARGE_IN_HOLD_REDUCTION_MS).coerceAtLeast(640L)
            snrDb < LOW_SNR_THRESHOLD_DB -> (baseTimeoutMs + LOW_SNR_GRACE_MS).coerceAtMost(AdaptiveEndpointPolicy.HARD_CEILING_MS)
            else -> baseTimeoutMs
        }.coerceIn(0L, AdaptiveEndpointPolicy.HARD_CEILING_MS)

        val hasText = partialText.trim().isNotEmpty()
        val shouldCommit = isFinalFromServer || (
            hasText && (
                safeSilenceMs >= AdaptiveEndpointPolicy.HARD_CEILING_MS ||
                    ((turnOutput.shouldCommit || turnOutput.state == TurnState.FINISHED) && safeSilenceMs >= adjustedTimeoutMs)
                )
            )

        val targetFrames = if (isFinalFromServer) {
            MIN_ENDPOINT_FRAMES
        } else {
            ((adjustedTimeoutMs + FRAME_DURATION_MS - 1) / FRAME_DURATION_MS)
                .toInt()
                .coerceIn(MIN_ENDPOINT_FRAMES, MAX_ENDPOINT_FRAMES)
        }

        return DuplexEndpointEvaluation(
            turnOutput = turnOutput,
            policyDecision = policyDecision,
            adaptiveSilenceTimeoutMs = adjustedTimeoutMs,
            targetEndpointFrames = targetFrames,
            shouldCommit = shouldCommit
        )
    }

    fun feedAndResolveRepair(
        buffer: SelfRepairBuffer,
        transcript: String
    ): SelfRepairBuffer.RepairResult {
        val cleaned = transcript.trim()
        if (cleaned.isNotEmpty()) {
            buffer.update(cleaned)
        }
        return buffer.resolve()
    }

    fun resetBuffer(buffer: SelfRepairBuffer) {
        buffer.clear()
    }
}

class VoiceInputManager(
    private val context: Context,
    private val router: LocalCommandRouter,
    private val prefs: PrefsStore? = null,
    private val aiClient: VisionAiClient? = null,
    private val onPartial: (String) -> Unit,
    private val onFinalCommand: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onAmplitude: ((Float) -> Unit)? = null,
    private val isTtsSpeaking: () -> Boolean = { false },
    private val onSpeculativePartial: ((String, Long) -> Unit)? = null,
    private val onDualColorPartial: ((stable: String, tentative: String, ttftMs: Long?) -> Unit)? = null,
    private val onAsrTtftMeasured: ((Long) -> Unit)? = null,
    private val onSpeechOnsetBargeIn: (() -> Unit)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val vadEngine = VadEngineFactory.create(context.applicationContext)
    private val edgeOfflineEngine: EdgeOfflineVoiceEngine = EdgeOfflineVoiceFactory.create(context.applicationContext)
    private val endpointPolicy = AdaptiveEndpointPolicy
    private val selfRepairLock = Any()
    private val selfRepairBuffer = SelfRepairBuffer()
    private val turnDetector: SemanticTurnDetector = ConfidenceGatedTurnDetector(RuleSemanticTurnDetector())
    private val speculativeWarmup = SpeculativeWarmupController()

    var onSpeculativeWarmupTrigger: (() -> Unit)? = null
    var onSpeculativeWarmupCancel: (() -> Unit)? = null
    var onTrailingSilencePrewarm: (() -> Unit)? = null
    var onSpeechResumedDiscardPrewarm: (() -> Unit)? = null

    val captureHub: AudioCaptureHub = AudioCaptureHub(
        context = context.applicationContext,
        vadEngine = vadEngine,
        onDemotedToMediaSafePersist = { demoted -> prefs?.aecFallbackToMediaSafe = demoted },
        initialAecDemoted = prefs?.aecFallbackToMediaSafe == true,
        ttsSpeakingProvider = isTtsSpeaking
    )

    private var recognizer: SpeechRecognizer? = null
    private val asrClientLock = Any()
    @Volatile private var asrClient: StreamingAsrClient? = null
    private var lastAsrKeyHash: Int = 0

    private val listening = AtomicBoolean(false)
    private val standbyActive = AtomicBoolean(false)
    private val bargeInActive = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)
    private val wssFailedForUtterance = AtomicBoolean(false)
    val routingProfileFlow get() = captureHub.routingProfile
    private val utteranceSeq = AtomicLong(0L)
    private val activeUtteranceId = AtomicLong(0L)
    private val finalDispatchedForUtterance = AtomicLong(-1L)
    private val finishedForUtterance = AtomicLong(-1L)
    @Volatile private var wssFallbackJob: kotlinx.coroutines.Job? = null

    @Volatile private var activeBargeInToken: Long = 0L
    @Volatile private var activeBargeInCallback: ((String) -> Unit)? = null
    @Volatile private var activeBargeInPartialCallback: ((String) -> Unit)? = null
    @Volatile private var lastUrgentPartialDispatched: String = ""
    @Volatile private var lastUrgentPartialUtteranceId: Long = -1L
    @Volatile private var followUpUntilMs: Long = 0L
    @Volatile private var nativeBrokenInSession = false
    @Volatile private var utteranceStartMs: Long = 0L
    @Volatile private var lastVoicedAtMs: Long = 0L
    @Volatile private var latestWssText: String = ""
    @Volatile private var lastAmpPostMs: Long = 0L
    @Volatile private var lastPostedAmp: Float = -1f
    @Volatile private var bargeInConsecutiveFrames: Int = 0
    @Volatile private var bargeInTriggeredForUtterance: Boolean = false

    // Bounded 480ms pre-speech ring + 18s fallback PCM buffer (single-shot HTTP fallback on WSS error)
    private val pcmLock = Any()
    private val preSpeechRing = ArrayDeque<ByteArray>()
    private var preSpeechBytes = 0
    private val utterancePcm = ByteArrayOutputStream(64_000)
    @Volatile private var speechStarted = false

    companion object {
        private const val PRE_SPEECH_MAX_BYTES = 15_360    // 480ms @ 16kHz PCM16 (> 320ms onsetFrames + 160ms margin)
        private const val FALLBACK_PCM_MAX_BYTES = 576_000 // 18s @ 16kHz PCM16
        private const val MIN_UTTERANCE_BYTES = 6_400      // 200ms
        private const val DEFAULT_ENDPOINT_FRAMES = 30     // 960ms @ 32ms/frame
        private const val EXTENDED_ENDPOINT_FRAMES = 46    // 1472ms @ 32ms/frame for incomplete/repair tails
        private const val TTS_BARGE_IN_HYSTERESIS_FRAMES = 6 // ~192ms @ 32ms/frame consecutive frames

        private val INCOMPLETE_MANDARIN_TAIL_CUES = listOf(
            "的", "把", "给", "在", "然后", "还有", "顺便",
            "帮我", "打开", "查一下", "点一杯", "不对", "不是", "换成", "改成"
        )

        val URGENT_BARGE_IN_PARTIAL_CUES = listOf(
            "停", "别点", "别买", "别发", "别动", "取消", "算了", "不要", "不对", "不是", "换成", "改成", "换一个",
            "stop", "cancel", "abort", "wait"
        )

        fun encodePcm16ToWav(pcm: ByteArray, sampleRate: Int = 16_000, channels: Int = 1): ByteArray {
            val byteRate = sampleRate * channels * 2
            val totalDataLen = pcm.size + 36
            val buf = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(totalDataLen)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1)
            buf.putShort(channels.toShort())
            buf.putInt(sampleRate)
            buf.putInt(byteRate)
            buf.putShort((channels * 2).toShort())
            buf.putShort(16)
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(pcm.size)
            buf.put(pcm)
            return buf.array()
        }
    }

    fun isListening(): Boolean = listening.get()
    fun isStandbyActive(): Boolean = standbyActive.get()
    fun isCaptureActive(): Boolean = captureHub.currentMode != CaptureMode.IDLE_OFF
    fun getLastSpeechSnrDb(): Float = captureHub.getLastSpeechSnrDb()
    fun isExternalMediaPlaying(): Boolean = captureHub.isExternalMediaPlaying()

    fun openPostTaskFollowUpWindow(durationMs: Long = 10_000L) {
        followUpUntilMs = System.currentTimeMillis() + durationMs
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun getOrCreateAsrClient(): StreamingAsrClient? {
        val key = prefs?.apiKey?.trim().orEmpty()
        val url = prefs?.apiBaseUrl?.trim().orEmpty()
        if (key.isEmpty()) return null
        val h = 31 * key.hashCode() + url.hashCode()
        return synchronized(asrClientLock) {
            val current = asrClient
            if (current == null || h != lastAsrKeyHash) {
                current?.abortSession()
                StreamingAsrClient(apiKey = key, baseUrl = url).also {
                    asrClient = it
                    lastAsrKeyHash = h
                }
            } else {
                current
            }
        }
    }

    fun start() {
        if (destroyed.get()) return
        standbyActive.set(false)
        bargeInActive.set(false)
        if (!hasMicPermission()) {
            mainHandler.post { onStatus("错误：请先在首页授予麦克风权限后再使用语音") }
            return
        }
        val canUseCloud = (prefs?.cloudAsrEnabled != false) && !prefs?.apiKey.isNullOrBlank() && aiClient != null
        val nativeAvailable = !nativeBrokenInSession &&
            runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

        if (canUseCloud) {
            startHubCapture(CaptureMode.ACTIVE_DICTATION)
        } else if (nativeAvailable) {
            startNativeRecognizer()
        } else {
            mainHandler.post { onStatus("错误：当前系统无内置语音引擎，请在首页配置百炼或 Gemini API Key 开启免 GMS 云端语音") }
        }
    }

    fun startAlwaysReadyStandby() {
        if (destroyed.get() || !hasMicPermission()) return
        if (prefs?.cloudAsrEnabled == false || prefs?.apiKey.isNullOrBlank() || aiClient == null) return
        if (listening.get() || bargeInActive.get()) return
        standbyActive.set(true)
        startHubCapture(CaptureMode.STANDBY_WAKE)
    }

    fun stopAlwaysReadyStandby() {
        if (!standbyActive.getAndSet(false)) return
        if (!listening.get() && !bargeInActive.get()) {
            ioScope.launch { captureHub.switchMode(CaptureMode.IDLE_OFF, null) }
        }
    }

    fun startActiveTaskBargeInMonitor(token: Long, onInterruptTranscript: (String) -> Unit) {
        transitionToTaskBargeIn(token, onInterruptTranscript, onPartialInterrupt = null)
    }

    /**
     * Zero-deaf-window hot-mic handoff from ACTIVE_DICTATION (or any already-capturing mode)
     * directly into TASK_BARGE_IN without tearing down AudioRecord (IDLE_OFF).
     * Returns true if an active capture stream was handed off in-place; false if a cold start was needed.
     */
    fun transitionToTaskBargeIn(
        token: Long,
        onInterruptTranscript: (String) -> Unit,
        onPartialInterrupt: ((String) -> Unit)? = null
    ): Boolean {
        if (destroyed.get() || !hasMicPermission()) return false
        if (prefs?.cloudAsrEnabled == false || prefs?.apiKey.isNullOrBlank() || aiClient == null) return false
        val alreadyCapturing = captureHub.currentMode != CaptureMode.IDLE_OFF
        activeBargeInToken = token
        activeBargeInCallback = onInterruptTranscript
        activeBargeInPartialCallback = onPartialInterrupt
        bargeInActive.set(true)
        standbyActive.set(false)
        listening.set(false)
        wssFallbackJob?.cancel()
        lastUrgentPartialDispatched = ""
        lastUrgentPartialUtteranceId = -1L
        startHubCapture(CaptureMode.TASK_BARGE_IN)
        return alreadyCapturing
    }

    fun stopActiveTaskBargeInMonitor(token: Long? = null) {
        if (token != null && activeBargeInToken != token) return
        bargeInActive.set(false)
        activeBargeInCallback = null
        activeBargeInPartialCallback = null
        lastUrgentPartialDispatched = ""
        lastUrgentPartialUtteranceId = -1L
        asrClient?.abortSession()
        if (!listening.get() && !standbyActive.get()) {
            ioScope.launch { captureHub.switchMode(CaptureMode.IDLE_OFF, null) }
        }
    }

    fun stop(cancel: Boolean = false) {
        listening.set(false)
        wssFallbackJob?.cancel()
        if (cancel) {
            asrClient?.abortSession()
            clearUtteranceBuffers()
            ioScope.launch {
                if (!standbyActive.get() && !bargeInActive.get()) {
                    captureHub.switchMode(CaptureMode.IDLE_OFF, null)
                }
            }
        } else {
            // Manual tap to finish active dictation immediately
            finishActiveUtterance(CaptureMode.ACTIVE_DICTATION, activeUtteranceId.get())
        }
        mainHandler.post { runCatching { recognizer?.cancel() } }
    }

    suspend fun stopAndAwaitRelease(cancel: Boolean = true) {
        wssFallbackJob?.cancel()
        listening.set(false)
        standbyActive.set(false)
        bargeInActive.set(false)
        activeBargeInCallback = null
        activeBargeInPartialCallback = null
        lastUrgentPartialDispatched = ""
        lastUrgentPartialUtteranceId = -1L
        if (cancel) asrClient?.abortSession() else asrClient?.finishUtterance()
        clearUtteranceBuffers()
        captureHub.stopAndAwaitRelease()
        mainHandler.post { runCatching { recognizer?.cancel() } }
    }

    fun reloadEdgeVoiceProfile() {
        runCatching { edgeOfflineEngine.reloadOwnerVoiceprint() }
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        wssFallbackJob?.cancel()
        listening.set(false)
        standbyActive.set(false)
        bargeInActive.set(false)
        speculativeWarmup.reset()
        synchronized(asrClientLock) {
            asrClient?.abortSession()
            asrClient = null
        }
        edgeOfflineEngine.release()
        captureHub.destroy()
        ioScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    private fun startHubCapture(mode: CaptureMode) {
        clearUtteranceBuffers()
        vadEngine.setDynamicEndpointFrames(DEFAULT_ENDPOINT_FRAMES)
        wssFailedForUtterance.set(false)
        latestWssText = ""
        val isDictation = (mode == CaptureMode.ACTIVE_DICTATION)
        listening.set(isDictation)
        if (isDictation) {
            mainHandler.post {
                onStatus("正在流式聆听（说完自动识别）...")
                onPartial("正在聆听...")
                onDualColorPartial?.invoke("", "正在聆听...", null)
            }
        }

        ioScope.launch {
            val epoch = captureHub.switchMode(mode, object : CaptureHubListener {
                override fun onFrame(frame: CaptureFrame) {
                    handleCaptureFrame(frame)
                }

                override fun onMicSilenced(silenced: Boolean, reason: String) {
                    if (silenced && listening.get()) {
                        mainHandler.post { onStatus("麦克风被系统静音（$reason），正在尝试恢复...") }
                    }
                }
            })
            val uttId = utteranceSeq.incrementAndGet()
            activeUtteranceId.set(uttId)
            if (edgeOfflineEngine.isAvailable && (mode == CaptureMode.STANDBY_WAKE || prefs?.onDemandOfflineAsrPackEnabled == true)) {
                ioScope.launch { runCatching { edgeOfflineEngine.warmup() } }
            }
            val shouldPreWarm = isDictation || mode == CaptureMode.TASK_BARGE_IN
            val stillActive = if (mode == CaptureMode.TASK_BARGE_IN) bargeInActive.get() else listening.get()
            if (shouldPreWarm && !destroyed.get() && stillActive && epoch == captureHub.sessionEpoch) {
                openWssForEpoch(epoch, uttId, mode)
            }
        }
    }

    private fun openWssForEpoch(epoch: Long, uttId: Long, mode: CaptureMode) {
        val modeActive = if (mode == CaptureMode.TASK_BARGE_IN) bargeInActive.get() else listening.get()
        if (destroyed.get() || !modeActive || epoch != captureHub.sessionEpoch) return
        val client = getOrCreateAsrClient()
        if (client == null || !client.isWssAvailable()) {
            wssFailedForUtterance.set(true)
            return
        }
        wssFailedForUtterance.set(false)
        val ok = client.openSession(
            sessionEpoch = epoch,
            onEvent = { ev -> handleAsrEvent(ev, uttId, mode) },
            onFailure = { _ -> wssFailedForUtterance.set(true) }
        )
        if (!ok) wssFailedForUtterance.set(true)
    }

    private fun maybeTriggerTtsBargeIn(frame: CaptureFrame) {
        if (frame.mode != CaptureMode.TASK_BARGE_IN || bargeInTriggeredForUtterance) return
        val ttsNow = isTtsSpeaking()
        val mediaNow = captureHub.isExternalMediaPlaying()
        val requiredOnsetSnrDb = when {
            ttsNow && mediaNow -> 20f
            ttsNow -> 18f
            mediaNow -> 16f
            else -> 12f
        }
        val vad = frame.vad
        // Require consecutive qualified frames during TTS playback so brief coughs/spikes
        // do not prematurely mute TTS; WSS utterance still opens for full transcript evaluation.
        if (vad.snrDb >= requiredOnsetSnrDb && vad.speechProb >= 0.65f) {
            bargeInConsecutiveFrames++
            if (!ttsNow || bargeInConsecutiveFrames >= TTS_BARGE_IN_HYSTERESIS_FRAMES) {
                bargeInTriggeredForUtterance = true
                onSpeechOnsetBargeIn?.invoke()
            }
        } else {
            bargeInConsecutiveFrames = 0
        }
    }

    private fun hasIncompleteMandarinTail(text: String): Boolean {
        val cleaned = text.trim().trimEnd('，', ',', '、', '。', '…', '.', ' ', '　')
        if (cleaned.isEmpty()) return false
        return INCOMPLETE_MANDARIN_TAIL_CUES.any { cleaned.endsWith(it) }
    }

    private fun handleCaptureFrame(frame: CaptureFrame) {
        // Normalize RMS dBFS (-60..0) -> 0..1 amplitude for CompactVoiceWaveView
        val normAmp = ((frame.rmsDbfs + 60f) / 45f).coerceIn(0.04f, 1f)
        if (frame.mode == CaptureMode.ACTIVE_DICTATION || frame.mode == CaptureMode.TASK_BARGE_IN) {
            val nowMs = frame.capturedAtMs
            if (nowMs - lastAmpPostMs >= 50L && kotlin.math.abs(normAmp - lastPostedAmp) >= 0.03f) {
                lastAmpPostMs = nowMs
                lastPostedAmp = normAmp
                mainHandler.post { onAmplitude?.invoke(normAmp) }
            }
        }

        val pcmBytes = shortsToLeBytes(frame.pcm16, frame.sampleCount)
        val vad = frame.vad

        if (!speechStarted) {
            synchronized(pcmLock) {
                preSpeechRing.addLast(pcmBytes)
                preSpeechBytes += pcmBytes.size
                while (preSpeechBytes > PRE_SPEECH_MAX_BYTES && preSpeechRing.isNotEmpty()) {
                    preSpeechBytes -= preSpeechRing.removeFirst().size
                }
            }
            if (vad.isSpeechOnset) {
                speechStarted = true
                utteranceStartMs = frame.capturedAtMs
                lastVoicedAtMs = frame.capturedAtMs
                bargeInConsecutiveFrames = 0
                bargeInTriggeredForUtterance = false
                if (frame.mode == CaptureMode.TASK_BARGE_IN) {
                    maybeTriggerTtsBargeIn(frame)
                    val curUtt = activeUtteranceId.get()
                    if (finishedForUtterance.get() >= curUtt) {
                        val nextUtt = utteranceSeq.incrementAndGet()
                        activeUtteranceId.set(nextUtt)
                        ioScope.launch { openWssForEpoch(frame.sessionEpoch, nextUtt, frame.mode) }
                    }
                }
                val preChunks = synchronized(pcmLock) {
                    val list = preSpeechRing.toList()
                    preSpeechRing.clear()
                    preSpeechBytes = 0
                    utterancePcm.reset()
                    for (c in list) utterancePcm.write(c)
                    list
                }
                if (!wssFailedForUtterance.get() && frame.mode != CaptureMode.STANDBY_WAKE) {
                    for (c in preChunks) asrClient?.pushPcm16(c)
                }
            }
            return
        }

        if (frame.mode == CaptureMode.TASK_BARGE_IN) {
            maybeTriggerTtsBargeIn(frame)
        }

        val isVoiced = vad.speechProb >= 0.45f
        if (isVoiced) {
            lastVoicedAtMs = frame.capturedAtMs
        }

        synchronized(pcmLock) {
            if (utterancePcm.size() + pcmBytes.size <= FALLBACK_PCM_MAX_BYTES) {
                utterancePcm.write(pcmBytes)
            }
        }
        if (!wssFailedForUtterance.get() && frame.mode != CaptureMode.STANDBY_WAKE) {
            asrClient?.pushPcm16(pcmBytes)
        }

        val partialSnapshot = latestWssText.trim()
        val speechDurationMs = (frame.capturedAtMs - utteranceStartMs).coerceAtLeast(0L)
        val silenceDurationMs = if (lastVoicedAtMs > 0L) {
            (frame.capturedAtMs - lastVoicedAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        when (speculativeWarmup.onAudioFrame(isVoiced, speechDurationMs, silenceDurationMs)) {
            WarmupAction.TRIGGER_WARMUP -> {
                runCatching { onSpeculativeWarmupTrigger?.invoke() }
                runCatching { onTrailingSilencePrewarm?.invoke() }
            }
            WarmupAction.CANCEL_AND_DISCARD -> {
                runCatching { onSpeculativeWarmupCancel?.invoke() }
                runCatching { onSpeechResumedDiscardPrewarm?.invoke() }
            }
            WarmupAction.NONE -> Unit
        }
        val duplexEval = VoiceDuplexPipelineHelper.evaluateEndpoint(
            partialText = partialSnapshot,
            silenceDurationMs = silenceDurationMs,
            speechDurationMs = speechDurationMs,
            snrDb = vad.snrDb,
            isBargeIn = frame.mode == CaptureMode.TASK_BARGE_IN,
            isFinalFromServer = false,
            endpointPolicy = endpointPolicy,
            turnDetector = turnDetector
        )
        if (partialSnapshot.isNotEmpty()) {
            vadEngine.setDynamicEndpointFrames(duplexEval.targetEndpointFrames)
        }

        if (vad.shouldInvalidateEarly && partialSnapshot.isEmpty()) {
            discardInvalidatedUtterance(frame.mode, activeUtteranceId.get())
        } else if (vad.shouldInvalidateEarly || duplexEval.shouldCommit || (vad.isEndpoint && partialSnapshot.isEmpty())) {
            finishActiveUtterance(frame.mode, activeUtteranceId.get())
        }
    }

    private fun handleAsrEvent(ev: AsrPartialEvent, uttId: Long, mode: CaptureMode) {
        if (destroyed.get() ||
            ev.sessionEpoch != captureHub.sessionEpoch ||
            uttId <= finalDispatchedForUtterance.get()
        ) {
            return
        }
        if (ev.ttftMs != null) {
            val ms = ev.ttftMs
            mainHandler.post { onAsrTtftMeasured?.invoke(ms) }
        }
        val combined = ev.combinedText.trim()
        if (combined.isNotEmpty()) {
            if (combined != latestWssText) {
                lastVoicedAtMs = System.currentTimeMillis()
            }
            latestWssText = combined
            synchronized(selfRepairLock) {
                selfRepairBuffer.update(combined)
            }
        }
        if (mode == CaptureMode.ACTIVE_DICTATION) {
            mainHandler.post {
                onPartial(combined)
                onDualColorPartial?.invoke(ev.stableText, ev.tentativeText, ev.ttftMs)
            }
            if (!ev.isFinal && combined.isNotEmpty()) {
                val nowMs = System.currentTimeMillis()
                val elapsed = (nowMs - utteranceStartMs).coerceAtLeast(0L)
                val silenceMs = if (lastVoicedAtMs > 0L) (nowMs - lastVoicedAtMs).coerceAtLeast(0L) else 0L
                val eval = VoiceDuplexPipelineHelper.evaluateEndpoint(
                    partialText = combined,
                    silenceDurationMs = silenceMs,
                    speechDurationMs = elapsed,
                    snrDb = captureHub.getLastSpeechSnrDb(),
                    isBargeIn = false,
                    isFinalFromServer = false,
                    endpointPolicy = endpointPolicy,
                    turnDetector = turnDetector
                )
                vadEngine.setDynamicEndpointFrames(eval.targetEndpointFrames)
                mainHandler.post { onSpeculativePartial?.invoke(combined, elapsed) }
            }
        } else if (mode == CaptureMode.TASK_BARGE_IN && !ev.isFinal && combined.isNotEmpty()) {
            if (isUrgentBargeInPartial(combined) &&
                (uttId != lastUrgentPartialUtteranceId || combined != lastUrgentPartialDispatched)
            ) {
                lastUrgentPartialUtteranceId = uttId
                lastUrgentPartialDispatched = combined
                val partialCb = activeBargeInPartialCallback
                if (partialCb != null) {
                    mainHandler.post { partialCb(combined) }
                }
            }
        }
        if (ev.isFinal) {
            dispatchFinalTranscriptOnce(mode, uttId, combined)
        }
    }

    private fun isUrgentBargeInPartial(text: String): Boolean {
        val lower = text.trim().lowercase()
        if (lower.isEmpty()) return false
        return URGENT_BARGE_IN_PARTIAL_CUES.any { lower.contains(it) }
    }

    private fun discardInvalidatedUtterance(mode: CaptureMode, uttId: Long) {
        while (true) {
            val prev = finishedForUtterance.get()
            if (uttId <= prev) return
            if (finishedForUtterance.compareAndSet(prev, uttId)) break
        }
        wssFallbackJob?.cancel()
        latestWssText = ""
        vadEngine.setDynamicEndpointFrames(DEFAULT_ENDPOINT_FRAMES)
        clearUtteranceBuffers()
        asrClient?.abortSession()
        if (mode == CaptureMode.ACTIVE_DICTATION) {
            listening.set(false)
            ioScope.launch { captureHub.switchMode(CaptureMode.IDLE_OFF, null) }
            mainHandler.post { onStatus("未检测到有效语音") }
        }
    }

    private fun finishActiveUtterance(mode: CaptureMode, uttId: Long) {
        while (true) {
            val prev = finishedForUtterance.get()
            if (uttId <= prev) return
            if (finishedForUtterance.compareAndSet(prev, uttId)) break
        }
        speculativeWarmup.onUtteranceCommitted()
        val rawPcm = synchronized(pcmLock) {
            val bytes = utterancePcm.toByteArray()
            utterancePcm.reset()
            preSpeechRing.clear()
            preSpeechBytes = 0
            speechStarted = false
            bargeInConsecutiveFrames = 0
            bargeInTriggeredForUtterance = false
            bytes
        }
        vadEngine.setDynamicEndpointFrames(DEFAULT_ENDPOINT_FRAMES)
        if (mode == CaptureMode.ACTIVE_DICTATION) {
            listening.set(false)
            // Keep AudioCaptureHub warm on valid utterances so launchCommand() can perform
            // a 0ms hot-mic handoff to TASK_BARGE_IN without tearing down AudioRecord.
            if (rawPcm.size < MIN_UTTERANCE_BYTES) {
                ioScope.launch { captureHub.switchMode(CaptureMode.IDLE_OFF, null) }
            }
        }
        if (rawPcm.size < MIN_UTTERANCE_BYTES) {
            asrClient?.abortSession()
            return
        }

        if (mode == CaptureMode.STANDBY_WAKE) {
            // Standby wake: prefer on-device SenseVoice + CAM++ (0 audio upload) when bundled, else HTTP WAV fallback
            if (edgeOfflineEngine.isAvailable) {
                transcribeEdgeOfflineOrFallback(mode, uttId, rawPcm)
            } else {
                transcribeSingleShotHttpFallback(mode, uttId, rawPcm)
            }
            return
        }

        if (prefs?.onDemandOfflineAsrPackEnabled == true && edgeOfflineEngine.isAvailable) {
            asrClient?.abortSession()
            transcribeEdgeOfflineOrFallback(mode, uttId, rawPcm)
            return
        }

        if (!wssFailedForUtterance.get() && asrClient?.isWssAvailable() == true) {
            asrClient?.finishUtterance()
            // Cancellable 1.5s WSS-final safety fallback
            wssFallbackJob?.cancel()
            wssFallbackJob = ioScope.launch {
                kotlinx.coroutines.delay(1_500L)
                if (!destroyed.get() && finalDispatchedForUtterance.get() < uttId) {
                    val text = latestWssText.trim()
                    if (text.isNotEmpty()) {
                        dispatchFinalTranscriptOnce(mode, uttId, text)
                    } else {
                        transcribeSingleShotHttpFallback(mode, uttId, rawPcm)
                    }
                }
            }
        } else if (edgeOfflineEngine.isAvailable) {
            transcribeEdgeOfflineOrFallback(mode, uttId, rawPcm)
        } else {
            transcribeSingleShotHttpFallback(mode, uttId, rawPcm)
        }
    }

    private fun transcribeEdgeOfflineOrFallback(mode: CaptureMode, uttId: Long, pcmBytes: ByteArray) {
        ioScope.launch {
            val result = runCatching {
                edgeOfflineEngine.transcribeAndVerify(
                    pcm16LeBytes = pcmBytes,
                    sampleRate = 16_000,
                    isBargeIn = mode == CaptureMode.TASK_BARGE_IN
                )
            }.getOrNull()

            if (result == null) {
                transcribeSingleShotHttpFallback(mode, uttId, pcmBytes)
                return@launch
            }
            if (result.shouldDrop || result.cleanText.isBlank()) {
                if (mode == CaptureMode.ACTIVE_DICTATION) {
                    if (!listening.get() && !bargeInActive.get() && !standbyActive.get()) {
                        captureHub.switchMode(CaptureMode.IDLE_OFF, null)
                    }
                    mainHandler.post { onStatus("未检测到有效语音") }
                }
                return@launch
            }
            dispatchFinalTranscriptOnce(mode, uttId, result.cleanText)
        }
    }

    private fun transcribeSingleShotHttpFallback(mode: CaptureMode, epoch: Long, pcmBytes: ByteArray) {
        val client = aiClient ?: return
        val wav = encodePcm16ToWav(pcmBytes, sampleRate = 16_000, channels = 1)
        ioScope.launch {
            val text = runCatching { client.transcribeAudioWav(wav) }.getOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                dispatchFinalTranscriptOnce(mode, epoch, text)
            } else if (mode == CaptureMode.ACTIVE_DICTATION) {
                if (!listening.get() && !bargeInActive.get() && !standbyActive.get()) {
                    captureHub.switchMode(CaptureMode.IDLE_OFF, null)
                }
                mainHandler.post { onStatus("未识别到有效语音，请重试") }
            }
        }
    }

    private fun dispatchFinalTranscriptOnce(mode: CaptureMode, uttId: Long, rawText: String) {
        val repairResult = synchronized(selfRepairLock) {
            VoiceDuplexPipelineHelper.feedAndResolveRepair(selfRepairBuffer, rawText)
        }
        val text = repairResult.resolvedText.ifBlank { rawText }.trim()
        if (text.isEmpty()) return
        while (true) {
            val prev = finalDispatchedForUtterance.get()
            if (uttId <= prev) return
            if (finalDispatchedForUtterance.compareAndSet(prev, uttId)) break
        }
        when (mode) {
            CaptureMode.STANDBY_WAKE -> {
                val wakeWord = prefs?.wakeWord ?: "Sora"
                val inFollowUp = System.currentTimeMillis() <= followUpUntilMs
                val match = WakeWordMatcher.match(text, wakeWord)
                when {
                    match.matched && match.command.isNotBlank() -> {
                        mainHandler.post { onFinalCommand(match.command) }
                    }
                    match.matched -> {
                        // Zero-ms in-place swap from STANDBY_WAKE -> ACTIVE_DICTATION!
                        standbyActive.set(false)
                        startHubCapture(CaptureMode.ACTIVE_DICTATION)
                    }
                    inFollowUp && text.length >= 2 -> {
                        followUpUntilMs = 0L
                        mainHandler.post { onFinalCommand(text) }
                    }
                }
            }
            CaptureMode.TASK_BARGE_IN -> {
                val cb = activeBargeInCallback ?: return
                mainHandler.post { cb(text) }
            }
            CaptureMode.ACTIVE_DICTATION -> {
                mainHandler.post {
                    onPartial(text)
                    onDualColorPartial?.invoke(text, "", null)
                    onFinalCommand(text)
                }
            }
            else -> Unit
        }
    }

    private fun clearUtteranceBuffers() {
        synchronized(pcmLock) {
            preSpeechRing.clear()
            preSpeechBytes = 0
            utterancePcm.reset()
            speechStarted = false
            lastVoicedAtMs = 0L
            bargeInConsecutiveFrames = 0
            bargeInTriggeredForUtterance = false
        }
        synchronized(selfRepairLock) {
            VoiceDuplexPipelineHelper.resetBuffer(selfRepairBuffer)
        }
        speculativeWarmup.reset()
    }

    private fun startNativeRecognizer() {
        if (destroyed.get() || listening.getAndSet(true)) return
        mainHandler.post {
            if (destroyed.get() || !listening.get()) return@post
            onStatus("正在使用系统语音聆听...")
            val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { recognizer = it }
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) {
                    onAmplitude?.invoke(((rmsdB + 2f) / 12f).coerceIn(0.05f, 1f))
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onError(error: Int) {
                    listening.set(false)
                    if (error == SpeechRecognizer.ERROR_SERVER || error == SpeechRecognizer.ERROR_NETWORK) {
                        nativeBrokenInSession = true
                    }
                    onStatus("系统语音识别失败（code=$error）")
                }
                override fun onResults(results: Bundle?) {
                    listening.set(false)
                    val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (best.isNotEmpty()) onFinalCommand(best)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (p.isNotEmpty()) {
                        onPartial(p)
                        onDualColorPartial?.invoke("", p, null)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            runCatching { sr.startListening(intent) }.onFailure {
                listening.set(false)
                nativeBrokenInSession = true
                onStatus("系统语音启动失败：${it.message}")
            }
        }
    }

    private fun shortsToLeBytes(src: ShortArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = src[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

}
