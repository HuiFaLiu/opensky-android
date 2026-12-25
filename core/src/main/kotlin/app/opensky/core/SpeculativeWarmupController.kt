package app.opensky.core

enum class WarmupAction {
    NONE,
    TRIGGER_WARMUP,
    CANCEL_AND_DISCARD
}

class SpeculativeWarmupController(
    val triggerSilenceMs: Long = 200L,
    val minVoicedMs: Long = 120L
) {
    @Volatile
    var isWarmupActive: Boolean = false
        private set

    @Synchronized
    fun onAudioFrame(
        isVoiced: Boolean,
        voicedDurationMs: Long,
        trailingSilenceMs: Long
    ): WarmupAction {
        if (isVoiced) {
            return if (isWarmupActive) {
                isWarmupActive = false
                WarmupAction.CANCEL_AND_DISCARD
            } else {
                WarmupAction.NONE
            }
        }
        if (!isWarmupActive && voicedDurationMs >= minVoicedMs && trailingSilenceMs >= triggerSilenceMs) {
            isWarmupActive = true
            return WarmupAction.TRIGGER_WARMUP
        }
        return WarmupAction.NONE
    }

    @Synchronized
    fun onUtteranceCommitted() {
        isWarmupActive = false
    }

    @Synchronized
    fun reset() {
        isWarmupActive = false
    }
}
