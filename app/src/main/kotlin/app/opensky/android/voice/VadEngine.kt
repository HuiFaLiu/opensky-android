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
 *  - Endpointing: >= 650ms (21 frames) trailing unvoiced silence
 *  - ZCR human-voice band [0.02..0.38] rejects low-frequency table thumps & broadband fan hiss
 *  - Asymmetric +6dB continuation rule prevents clipping quiet trailing syllables
 *  - Steady-noise escape after 15s of flat energy recalibrates noise floor automatically
 */
class AdaptiveEnergyZcrVad(
    private val onsetFrames: Int = 10,     // 10 * 32ms = 320ms (>= 300ms)
    private val endpointFrames: Int = 21,  // 21 * 32ms = 672ms (>= 650ms)
    private val steadyNoiseMaxFrames: Int = 468 // ~15s
) : VadEngine {
    override val name: String = "adaptive_energy_zcr_v1"
    override val frameSamples: Int = 512

    private var calibratedFrames = 0
    private var noiseFloorDbfs = -58f
    private var voicedRun = 0
    private var unvoicedRun = 0
    private var inSpeech = false
    private var steadyRun = 0
    private var prevRmsDbfs = -60f

    override fun reset() {
        calibratedFrames = 0
        noiseFloorDbfs = -58f
        voicedRun = 0
        unvoicedRun = 0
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
            snrDb >= 6f && rmsDbfs >= (minFloorDbfs - 4f) && zcr in 0.01f..0.45f
        }

        var isSpeechOnset = false
        var isEndpoint = false
        var shouldInvalidateEarly = false

        if (isVoicedNow) {
            voicedRun++
            unvoicedRun = 0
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
                steadyRun = 0
                noiseFloorDbfs = rmsDbfs.coerceIn(-75f, -35f)
            }
        } else {
            unvoicedRun++
            steadyRun = 0
            if (!inSpeech) {
                voicedRun = 0
                // Slow EMA noise floor update during silence
                if (rmsDbfs > -90f) {
                    noiseFloorDbfs = (noiseFloorDbfs * 0.985f + rmsDbfs * 0.015f).coerceIn(-75f, -35f)
                }
            } else if (unvoicedRun >= endpointFrames) {
                inSpeech = false
                isEndpoint = true
                voicedRun = 0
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
