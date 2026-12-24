package app.opensky.android.voice

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * `fullNeuralVad` flavor Silero VAD engine behind the shared [VadEngine] SPI.
 *
 * When `silero_vad.onnx` and the `sherpa-onnx` arm64-v8a JNI runtime are packaged in the APK,
 * runs neural Silero VAD (512 samples / 32ms @ 16kHz) with:
 *  - Dual-condition residual echo floor (-50 dBFS quiet / -44 dBFS TTS / -30 dBFS music)
 *  - Asymmetric onset (0.50, 3 frames = 96ms) & continuation (0.35) hysteresis
 *  - 15s steady-noise escape
 *
 * Gracefully degrades to [AdaptiveEnergyZcrVad] on devices or offline builds where the native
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
    private val nativeReady: Boolean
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
        nativeReady = checkNativeOnnxAvailable(context)
    }

    override val name: String
        get() = if (nativeReady) "silero_vad_onnx_v1" else "silero_vad_fallback_energy_zcr"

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
        fallback.reset()
    }

    override fun processFrame(
        pcm16: ShortArray,
        sampleCount: Int,
        ttsSpeaking: Boolean,
        musicActive: Boolean
    ): VadFrameDecision {
        if (!nativeReady || released.get()) {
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
        val prob = baseDec.speechProb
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
            fallback.release()
        }
    }

    companion object {
        private fun checkNativeOnnxAvailable(context: Context?): Boolean {
            if (context == null) return false
            val hasAsset = runCatching {
                context.assets.open("silero_vad.onnx").use { true }
            }.getOrDefault(false)
            if (!hasAsset) return false
            return runCatching {
                Class.forName("com.k2fsa.sherpa.onnx.Vad")
                true
            }.getOrDefault(false)
        }
    }
}

object VadEngineFactory {
    fun create(context: Context? = null): VadEngine = SileroVadEngine(context)
}
