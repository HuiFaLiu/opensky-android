package app.opensky.android.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * `fullNeuralVad` flavor Silero VAD engine behind the shared [VadEngine] SPI.
 *
 * When `sora_edge_voice/silero_vad.onnx` (or legacy `silero_vad.onnx`) and the `sherpa-onnx`
 * native JNI runtime are packaged in the APK, instantiates a real [com.k2fsa.sherpa.onnx.Vad]
 * session (512 samples / 32ms @ 16kHz) with:
 *  - Dual-condition residual echo floor (-50 dBFS quiet / -44 dBFS TTS / -30 dBFS music)
 *  - Asymmetric onset (0.50, 3 frames = 96ms) & continuation (0.35) hysteresis
 *  - 15s steady-noise escape
 *
 * Gracefully degrades to [AdaptiveEnergyZcrVad] on JVM unit tests or devices where the native
 * ONNX library or `silero_vad.onnx` asset is absent (zero crash).
 */
class SileroVadEngine(
    private val context: Context?,
    private val onsetFrames: Int = 3,
    private val endpointFrames: Int = 30,
    private val steadyNoiseMaxFrames: Int = 468
) : VadEngine {
    override val frameSamples: Int = 512

    private val fallback = AdaptiveEnergyZcrVad(endpointFrames = endpointFrames)
    private val released = AtomicBoolean(false)
    private val nativeVad: Vad?
    private val nativeReady: Boolean
    private val floatScratch = FloatArray(frameSamples)

    @Volatile private var dynamicEndpointFrames: Int = endpointFrames.coerceIn(
        AdaptiveEnergyZcrVad.MIN_DYNAMIC_ENDPOINT_FRAMES,
        AdaptiveEnergyZcrVad.MAX_DYNAMIC_ENDPOINT_FRAMES
    )
    private var inSpeech = false
    private var consecutiveVoiced = 0
    private var consecutiveSilent = 0
    private var steadyNoiseFrames = 0
    private var prevRmsDbfs = -65f

    init {
        nativeVad = tryCreateNativeVad(context)
        nativeReady = nativeVad != null
    }

    override val name: String
        get() = if (nativeReady) "silero_vad_onnx_v5" else "silero_vad_fallback_energy_zcr"

    override fun setDynamicEndpointFrames(frames: Int) {
        val clamped = frames.coerceIn(
            AdaptiveEnergyZcrVad.MIN_DYNAMIC_ENDPOINT_FRAMES,
            AdaptiveEnergyZcrVad.MAX_DYNAMIC_ENDPOINT_FRAMES
        )
        dynamicEndpointFrames = clamped
        fallback.setDynamicEndpointFrames(clamped)
    }

    override fun reset() {
        dynamicEndpointFrames = endpointFrames.coerceIn(
            AdaptiveEnergyZcrVad.MIN_DYNAMIC_ENDPOINT_FRAMES,
            AdaptiveEnergyZcrVad.MAX_DYNAMIC_ENDPOINT_FRAMES
        )
        inSpeech = false
        consecutiveVoiced = 0
        consecutiveSilent = 0
        steadyNoiseFrames = 0
        prevRmsDbfs = -65f
        runCatching { nativeVad?.reset() }
        fallback.reset()
    }

    override fun processFrame(
        pcm16: ShortArray,
        sampleCount: Int,
        ttsSpeaking: Boolean,
        musicActive: Boolean
    ): VadFrameDecision {
        val vad = nativeVad
        if (!nativeReady || vad == null || released.get()) {
            return fallback.processFrame(pcm16, sampleCount, ttsSpeaking, musicActive)
        }
        val n = sampleCount.coerceAtMost(pcm16.size).coerceAtLeast(1)
        var sumSq = 0.0
        for (i in 0 until n) {
            val v = pcm16[i].toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / n)
        val rmsDbfs = if (rms <= 1.0) -96f else (20.0 * log10(rms / 32768.0)).toFloat().coerceIn(-96f, 0f)
        val echoFloorDbfs = when {
            musicActive -> -30f
            ttsSpeaking -> -44f
            else -> -50f
        }

        val baseDec = fallback.processFrame(pcm16, sampleCount, ttsSpeaking, musicActive)

        // Feed exact 512-sample normalized Float32 frame into Silero VAD v5 ONNX
        val copyCount = n.coerceAtMost(frameSamples)
        for (i in 0 until copyCount) {
            floatScratch[i] = (pcm16[i] / 32768.0f).coerceIn(-1.0f, 1.0f)
        }
        for (i in copyCount until frameSamples) {
            floatScratch[i] = 0f
        }
        val prob = runCatching { vad.compute(floatScratch).coerceIn(0f, 1f) }
            .getOrDefault(baseDec.speechProb)

        val voicedNow = if (!inSpeech) {
            prob >= 0.50f && rmsDbfs >= echoFloorDbfs
        } else {
            prob >= 0.35f && rmsDbfs >= (echoFloorDbfs - 4f)
        }

        var onset = false
        var endpoint = false
        var invalidateEarly = false

        if (voicedNow) {
            consecutiveVoiced++
            consecutiveSilent = 0
            if (!inSpeech && consecutiveVoiced >= onsetFrames) {
                inSpeech = true
                onset = true
            }
            if (inSpeech && abs(rmsDbfs - prevRmsDbfs) < 1.5f) {
                steadyNoiseFrames++
                if (steadyNoiseFrames >= steadyNoiseMaxFrames) {
                    inSpeech = false
                    endpoint = true
                    invalidateEarly = true
                    steadyNoiseFrames = 0
                    consecutiveVoiced = 0
                }
            } else {
                steadyNoiseFrames = 0
            }
        } else {
            consecutiveVoiced = 0
            steadyNoiseFrames = 0
            if (inSpeech) {
                consecutiveSilent++
                if (consecutiveSilent >= dynamicEndpointFrames) {
                    inSpeech = false
                    endpoint = true
                    consecutiveSilent = 0
                }
            }
        }
        prevRmsDbfs = rmsDbfs

        return VadFrameDecision(
            speechProb = prob,
            rmsDbfs = rmsDbfs,
            zcr = baseDec.zcr,
            snrDb = baseDec.snrDb,
            isSpeechOnset = onset,
            isEndpoint = endpoint,
            shouldInvalidateEarly = invalidateEarly
        )
    }

    override fun release() {
        if (released.compareAndSet(false, true)) {
            runCatching { nativeVad?.release() }
            fallback.release()
        }
    }

    companion object {
        private val ASSET_CANDIDATES = listOf(
            EdgeVoiceAudioUtil.ASSET_SILERO_VAD,
            "silero_vad.onnx"
        )

        private fun tryCreateNativeVad(context: Context?): Vad? {
            if (context == null) return null
            val assetPath = ASSET_CANDIDATES.firstOrNull { candidate ->
                runCatching { context.assets.open(candidate).use { true } }.getOrDefault(false)
            } ?: return null

            return runCatching {
                val cfg = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = assetPath,
                        threshold = 0.50f,
                        minSilenceDuration = 0.50f,
                        minSpeechDuration = 0.25f,
                        windowSize = 512,
                        maxSpeechDuration = 18.0f
                    ),
                    sampleRate = 16_000,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false
                )
                Vad(assetManager = context.assets, config = cfg)
            }.getOrNull()
        }
    }
}

object VadEngineFactory {
    fun create(context: Context? = null): VadEngine = SileroVadEngine(context)
}
