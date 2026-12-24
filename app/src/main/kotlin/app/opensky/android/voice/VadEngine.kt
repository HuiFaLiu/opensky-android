package app.opensky.android.voice

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class VadFrameDecision(
    val speechProb: Float,
    val rmsDbfs: Float,
    val zcr: Float,
    val snrDb: Float,
    val isSpeechOnset: Boolean,
    val isEndpoint: Boolean,
    val shouldInvalidateEarly: Boolean
)

/**
 * Pluggable VAD SPI (v2.9 ships zero-bloat pure-Kotlin AdaptiveEnergyZcrVad;
 * v3.0 can plug SileroVadEngine behind this exact interface without touching callers).
 */
interface VadEngine {
    val name: String
    val frameSamples: Int
    fun reset()
    fun setDynamicEndpointFrames(frames: Int) {}
    fun processFrame(
        pcm16: ShortArray,
        sampleCount: Int = pcm16.size,
        ttsSpeaking: Boolean = false,
        musicActive: Boolean = false
    ): VadFrameDecision
    fun release()
}

/**
 * Zero-bloat pure-Kotlin Adaptive Energy + Zero-Crossing Rate VAD (ADR-01: +0 MB APK).
 *
 * Frame geometry: 512 samples = 32ms @ 16kHz PCM16.
 *  - Onset hysteresis: >= 300ms (10 frames) sustained voiced speech
 *  - Endpointing: >= 960ms (30 frames) trailing unvoiced silence (dynamically clamped 20..66 frames)
 *  - ZCR human-voice band [0.02..0.38] rejects low-frequency table thumps & broadband fan hiss
 *  - Asymmetric +4.5dB continuation rule + 3-frame fricative hangover prevents clipping quiet Mandarin fricatives
 *  - Steady-noise escape after 15s of flat energy recalibrates noise floor automatically
 */
class AdaptiveEnergyZcrVad(
    private val onsetFrames: Int = 10,     // 10 * 32ms = 320ms (>= 300ms)
    private val endpointFrames: Int = 30,  // 30 * 32ms = 960ms (v4.6.0 default)
    private val steadyNoiseMaxFrames: Int = 468 // ~15s
) : VadEngine {
    companion object {
        const val MIN_DYNAMIC_ENDPOINT_FRAMES = 20 // 640ms
        const val MAX_DYNAMIC_ENDPOINT_FRAMES = 66 // 2112ms
        private const val FRICATIVE_HANGOVER_MAX_FRAMES = 3 // ~96ms soft hangover
    }

    override val name: String = "adaptive_energy_zcr_v1"
    override val frameSamples: Int = 512

    @Volatile private var dynamicEndpointFrames: Int = endpointFrames.coerceAtLeast(1)
    private var calibratedFrames = 0
    private var noiseFloorDbfs = -58f
    private var voicedRun = 0
    private var unvoicedRun = 0
    private var fricativeHangoverRun = 0
    private var inSpeech = false
    private var steadyRun = 0
    private var prevRmsDbfs = -60f

    override fun setDynamicEndpointFrames(frames: Int) {
        dynamicEndpointFrames = frames.coerceIn(MIN_DYNAMIC_ENDPOINT_FRAMES, MAX_DYNAMIC_ENDPOINT_FRAMES)
    }

    override fun reset() {
        dynamicEndpointFrames = endpointFrames.coerceAtLeast(1)
        calibratedFrames = 0
        noiseFloorDbfs = -58f
        voicedRun = 0
        unvoicedRun = 0
        fricativeHangoverRun = 0
        inSpeech = false
        steadyRun = 0
        prevRmsDbfs = -60f
    }

    override fun processFrame(
        pcm16: ShortArray,
        sampleCount: Int,
        ttsSpeaking: Boolean,
        musicActive: Boolean
    ): VadFrameDecision {
        val n = sampleCount.coerceIn(0, pcm16.size)
        if (n <= 1) {
            return VadFrameDecision(0f, -96f, 0f, 0f, false, false, false)
        }

        var sumSq = 0.0
        var crossings = 0
        var prevSign = pcm16[0] >= 0
        for (i in 0 until n) {
            val s = pcm16[i].toDouble()
            sumSq += s * s
            if (i > 0) {
                val curSign = pcm16[i] >= 0
                if (curSign != prevSign) crossings++
                prevSign = curSign
            }
        }
        val rms = sqrt(sumSq / n)
        val rmsDbfs = if (rms <= 1e-6) -96f else (20.0 * log10(rms / 32768.0)).toFloat().coerceIn(-96f, 0f)
        val zcr = crossings.toFloat() / (n - 1).toFloat()

        // Initial 8-frame (~256ms) noise floor calibration
        if (calibratedFrames < 8) {
            noiseFloorDbfs = if (calibratedFrames == 0) {
                rmsDbfs.coerceIn(-75f, -35f)
            } else {
                (noiseFloorDbfs * 0.7f + rmsDbfs * 0.3f).coerceIn(-75f, -35f)
            }
            calibratedFrames++
        }

        val snrDb = rmsDbfs - noiseFloorDbfs
        val onsetSnrThreshold = when {
            ttsSpeaking && musicActive -> 20f
            ttsSpeaking -> 18f
            musicActive -> 16f
            else -> 12f
        }
        val minFloorDbfs = when {
            musicActive -> -30f
            ttsSpeaking -> -32f
            else -> -44f
        }
        val zcrInSpeechBand = zcr in 0.02f..0.38f

        val isVoicedNow = if (!inSpeech) {
            snrDb >= onsetSnrThreshold && rmsDbfs >= minFloorDbfs && zcrInSpeechBand
        } else {
            snrDb >= 4.5f && rmsDbfs >= (minFloorDbfs - 6f) && zcr in 0.01f..0.55f
        }
        val isQuietFricativeDip = inSpeech &&
            !isVoicedNow &&
            snrDb >= 2.5f &&
            rmsDbfs >= (minFloorDbfs - 10f) &&
            zcr in 0.15f..0.68f

        var isSpeechOnset = false
        var isEndpoint = false
        var shouldInvalidateEarly = false

        if (isVoicedNow) {
            voicedRun++
            unvoicedRun = 0
            fricativeHangoverRun = 0
            if (abs(rmsDbfs - prevRmsDbfs) < 1.5f) {
                steadyRun++
            } else {
                steadyRun = 0
            }
            if (!inSpeech && voicedRun >= onsetFrames) {
                inSpeech = true
                isSpeechOnset = true
            }
            // Steady-noise escape (e.g., constant fan/AC noise accidentally locked as speech)
            if (inSpeech && steadyRun >= steadyNoiseMaxFrames) {
                inSpeech = false
                isEndpoint = true
                shouldInvalidateEarly = true
                voicedRun = 0
                fricativeHangoverRun = 0
                steadyRun = 0
                noiseFloorDbfs = rmsDbfs.coerceIn(-75f, -35f)
            }
        } else if (isQuietFricativeDip && fricativeHangoverRun < FRICATIVE_HANGOVER_MAX_FRAMES) {
            // Soft hangover for brief quiet Mandarin fricatives (s/sh/x/f/c/ch/q) without advancing silence count
            fricativeHangoverRun++
            steadyRun = 0
        } else {
            unvoicedRun++
            steadyRun = 0
            if (!inSpeech) {
                voicedRun = 0
                fricativeHangoverRun = 0
                // Slow EMA noise floor update during silence
                if (rmsDbfs > -90f) {
                    noiseFloorDbfs = (noiseFloorDbfs * 0.985f + rmsDbfs * 0.015f).coerceIn(-75f, -35f)
                }
            } else if (unvoicedRun >= dynamicEndpointFrames) {
                inSpeech = false
                isEndpoint = true
                voicedRun = 0
                fricativeHangoverRun = 0
            }
        }

        prevRmsDbfs = rmsDbfs
        val prob = ((snrDb - 4f) / 14f).coerceIn(0f, 1f) * if (zcrInSpeechBand) 1f else 0.4f
        return VadFrameDecision(
            speechProb = prob,
            rmsDbfs = rmsDbfs,
            zcr = zcr,
            snrDb = snrDb,
            isSpeechOnset = isSpeechOnset,
            isEndpoint = isEndpoint,
            shouldInvalidateEarly = shouldInvalidateEarly
        )
    }

    override fun release() {
        reset()
    }
}
