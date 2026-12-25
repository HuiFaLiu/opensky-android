package app.opensky.core

/**
 * Pure JVM state machine for detecting Android 10+ microphone silencing/hijack
 * (consecutive all-zero PCM-16 frames) and computing media-aware barge-in thresholds.
 */
class MicHijackRecoveryTracker(
    private val threshold: Int = CONSECUTIVE_ZERO_WINDOW_THRESHOLD,
    private val baseBackoffMs: Long = 250L,
    private val maxBackoffMs: Long = 4000L
) {
    companion object {
        /** 120 × 32ms ≈ 3.84s of all-zero PCM frames indicating Android 10+ mic silencing/hijack. */
        const val CONSECUTIVE_ZERO_WINDOW_THRESHOLD: Int = 120
        const val MEDIA_ACTIVE_BARGE_IN_DBFS: Double = -30.0
        const val MEDIA_IDLE_BARGE_IN_DBFS: Double = -44.0

        fun bargeInThresholdDbfs(isMusicActive: Boolean): Double =
            if (isMusicActive) MEDIA_ACTIVE_BARGE_IN_DBFS else MEDIA_IDLE_BARGE_IN_DBFS

        fun isAllZeroPcm16(samples: ShortArray, length: Int = samples.size): Boolean {
            val count = length.coerceIn(0, samples.size)
            for (i in 0 until count) {
                if (samples[i].toInt() != 0) return false
            }
            return true
        }
    }

    data class FrameAssessment(
        val consecutiveZeroWindows: Int,
        val shouldReopen: Boolean,
        val backoffDelayMs: Long,
        val reopenAttempt: Int
    )

    private var consecutiveZeroWindows: Int = 0
    private var reopenAttempt: Int = 0

    fun onFrame(isAllZero: Boolean): FrameAssessment {
        if (!isAllZero) {
            consecutiveZeroWindows = 0
            reopenAttempt = 0
            return FrameAssessment(
                consecutiveZeroWindows = 0,
                shouldReopen = false,
                backoffDelayMs = 0L,
                reopenAttempt = 0
            )
        }
        consecutiveZeroWindows++
        if (consecutiveZeroWindows >= threshold) {
            reopenAttempt++
            val backoffDelayMs = minOf(
                maxBackoffMs,
                baseBackoffMs * (1L shl (reopenAttempt - 1).coerceAtMost(10))
            )
            consecutiveZeroWindows = 0
            return FrameAssessment(
                consecutiveZeroWindows = threshold,
                shouldReopen = true,
                backoffDelayMs = backoffDelayMs,
                reopenAttempt = reopenAttempt
            )
        }
        return FrameAssessment(
            consecutiveZeroWindows = consecutiveZeroWindows,
            shouldReopen = false,
            backoffDelayMs = 0L,
            reopenAttempt = reopenAttempt
        )
    }

    fun reset() {
        consecutiveZeroWindows = 0
        reopenAttempt = 0
    }
}
