package app.opensky.core

import kotlin.math.sqrt

enum class VoiceprintZone {
    UNCALIBRATED,
    OWNER,
    UNCERTAIN,
    STRANGER,
}

data class VoiceprintVerdict(
    val zone: VoiceprintZone,
    val score: Float?,
    val allowExecute: Boolean,
    val requireStrictAddresseeCheck: Boolean,
    val calibratedSamples: Int,
)

/**
 * Zero-friction 3-zone adaptive voiceprint gate (v7.6.0), directly absorbing
 * QwenDive's `client/edge_audio.py` calibration and scoring model:
 * - No manual enrollment recording: builds the owner profile from the first
 *   [minCalibrationSamples] verified real commands.
 * - Calibrated evaluation partitions cosine similarity into 3 zones:
 *   - `OWNER` (`>= ownerThreshold`): allow execution and gently EMA-adapt profile.
 *   - `UNCERTAIN` (`strangerThreshold..<ownerThreshold`): allow execution with
 *     stricter cloud addressee verification so the owner is never rigidly locked out.
 *   - `STRANGER` (`< strangerThreshold`): reject silently on-device.
 */
class AdaptiveVoiceprintGate(
    private val ownerThreshold: Float = OWNER_THRESHOLD,
    private val strangerThreshold: Float = STRANGER_THRESHOLD,
    private val emaAlpha: Float = EMA_ALPHA,
    private val minCalibrationSamples: Int = MIN_CALIBRATION_SAMPLES,
) {
    companion object {
        const val OWNER_THRESHOLD = 0.48f
        const val STRANGER_THRESHOLD = 0.30f
        const val EMA_ALPHA = 0.10f
        const val MIN_CALIBRATION_SAMPLES = 2

        private const val NORM_EPSILON = 1e-12

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0f
            var dot = 0.0
            var normASq = 0.0
            var normBSq = 0.0
            for (i in a.indices) {
                val av = a[i].toDouble()
                val bv = b[i].toDouble()
                if (!av.isFinite() || !bv.isFinite()) return 0f
                dot += av * bv
                normASq += av * av
                normBSq += bv * bv
            }
            if (normASq <= NORM_EPSILON * NORM_EPSILON || normBSq <= NORM_EPSILON * NORM_EPSILON) {
                return 0f
            }
            val denom = sqrt(normASq) * sqrt(normBSq)
            if (!denom.isFinite() || denom <= NORM_EPSILON) return 0f
            return (dot / denom).coerceIn(-1.0, 1.0).toFloat()
        }

        private fun l2Normalize(vector: FloatArray): FloatArray? {
            if (vector.isEmpty()) return null
            var sumSq = 0.0
            for (v in vector) {
                val dv = v.toDouble()
                if (!dv.isFinite()) return null
                sumSq += dv * dv
            }
            val norm = sqrt(sumSq)
            if (!norm.isFinite() || norm <= NORM_EPSILON) return null
            return FloatArray(vector.size) { (vector[it] / norm).toFloat() }
        }
    }

    private var ownerProfile: FloatArray? = null
    private var sampleCount: Int = 0

    @Synchronized
    fun isCalibrated(): Boolean = ownerProfile != null && sampleCount >= minCalibrationSamples

    @Synchronized
    fun enrollVerifiedCommand(embedding: FloatArray): Boolean {
        val normalized = l2Normalize(embedding) ?: return false
        val current = ownerProfile
        if (current == null) {
            ownerProfile = normalized
            sampleCount = 1
            return true
        }
        if (current.size != normalized.size) return false

        val updated = if (sampleCount < minCalibrationSamples) {
            val sum = FloatArray(current.size) { i ->
                (current[i].toDouble() * sampleCount + normalized[i].toDouble()).toFloat()
            }
            l2Normalize(sum) ?: return false
        } else {
            emaBlend(current, normalized) ?: return false
        }

        ownerProfile = updated
        sampleCount += 1
        return true
    }

    @Synchronized
    fun evaluate(embedding: FloatArray): VoiceprintVerdict {
        val profile = ownerProfile
        if (profile == null || sampleCount < minCalibrationSamples) {
            return VoiceprintVerdict(
                zone = VoiceprintZone.UNCALIBRATED,
                score = null,
                allowExecute = true,
                requireStrictAddresseeCheck = false,
                calibratedSamples = sampleCount,
            )
        }

        val score = cosineSimilarity(profile, embedding)
        return when {
            score >= ownerThreshold -> {
                val normalized = l2Normalize(embedding)
                if (normalized != null && normalized.size == profile.size) {
                    val updated = emaBlend(profile, normalized)
                    if (updated != null) {
                        ownerProfile = updated
                        sampleCount += 1
                    }
                }
                VoiceprintVerdict(
                    zone = VoiceprintZone.OWNER,
                    score = score,
                    allowExecute = true,
                    requireStrictAddresseeCheck = false,
                    calibratedSamples = sampleCount,
                )
            }
            score >= strangerThreshold -> VoiceprintVerdict(
                zone = VoiceprintZone.UNCERTAIN,
                score = score,
                allowExecute = true,
                requireStrictAddresseeCheck = true,
                calibratedSamples = sampleCount,
            )
            else -> VoiceprintVerdict(
                zone = VoiceprintZone.STRANGER,
                score = score,
                allowExecute = false,
                requireStrictAddresseeCheck = false,
                calibratedSamples = sampleCount,
            )
        }
    }

    @Synchronized
    fun exportProfile(): FloatArray? = ownerProfile?.copyOf()

    @Synchronized
    fun importProfile(profile: FloatArray, sampleCount: Int = minCalibrationSamples) {
        val normalized = l2Normalize(profile) ?: return
        ownerProfile = normalized
        this.sampleCount = sampleCount.coerceAtLeast(0)
    }

    @Synchronized
    fun reset() {
        ownerProfile = null
        sampleCount = 0
    }

    private fun emaBlend(owner: FloatArray, sample: FloatArray): FloatArray? {
        if (owner.size != sample.size) return null
        val alpha = emaAlpha.coerceIn(0f, 1f).toDouble()
        val keep = 1.0 - alpha
        val blended = FloatArray(owner.size) { i ->
            (keep * owner[i].toDouble() + alpha * sample[i].toDouble()).toFloat()
        }
        return l2Normalize(blended)
    }
}
