package app.opensky.android.agent

import app.opensky.core.ProviderTokenUsage
import app.opensky.core.TreeHealthReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Real-time engine telemetry snapshot (v3.0 M2/M3).
 * Consumed directly by `HomeTabScreen` diagnostic strip and `DiagnosticSheet`.
 */
data class TelemetrySnapshot(
    val asrTtftMs: Long? = null,
    val aecProfile: String = "DUPLEX_AEC",
    val vadEngineName: String = "adaptive_energy_zcr_v1",
    val vlmLatencyMs: Long? = null,
    val promptTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val captureChannel: String = "pending",
    val avgYieldMs: Long? = null,
    val yieldCount: Int = 0,
    val lastTreeHealthScore: Float? = null,
    val lastPlanOutcome: String = "idle",
    val activeBackend: String = "NativeA11yBackend"
) {
    val cacheHitRatePercent: Int
        get() = if (promptTokens <= 0L) 0 else ((cachedTokens * 100L) / promptTokens).toInt().coerceIn(0, 100)
}

object AgentTelemetryBus {
    private val _snapshot = MutableStateFlow(TelemetrySnapshot())
    val snapshot: StateFlow<TelemetrySnapshot> = _snapshot.asStateFlow()

    private var yieldSumMs: Long = 0L

    fun recordAsrTtft(ttftMs: Long) {
        _snapshot.update { it.copy(asrTtftMs = ttftMs) }
    }

    fun recordAudioProfile(profile: String, vadName: String) {
        _snapshot.update { it.copy(aecProfile = profile, vadEngineName = vadName) }
    }

    fun recordVlmTurn(latencyMs: Long, usage: ProviderTokenUsage?) {
        _snapshot.update { cur ->
            val addPrompt = usage?.promptTokens?.toLong()?.coerceAtLeast(0L) ?: 0L
            val addCached = usage?.cachedPromptTokens?.toLong()?.coerceIn(0L, addPrompt) ?: 0L
            cur.copy(
                vlmLatencyMs = latencyMs,
                promptTokens = cur.promptTokens + addPrompt,
                cachedTokens = cur.cachedTokens + addCached
            )
        }
    }

    fun recordCaptureChannel(channel: String) {
        _snapshot.update { it.copy(captureChannel = channel) }
    }

    fun recordTreeHealth(report: TreeHealthReport) {
        _snapshot.update { it.copy(lastTreeHealthScore = report.score) }
    }

    fun recordHumanYield(latencyMs: Long) {
        synchronized(this) {
            val count = _snapshot.value.yieldCount + 1
            yieldSumMs += latencyMs.coerceAtLeast(0L)
            _snapshot.update { it.copy(avgYieldMs = yieldSumMs / count, yieldCount = count) }
        }
    }

    fun recordPlanOutcome(label: String) {
        _snapshot.update { it.copy(lastPlanOutcome = label) }
    }

    fun recordActiveBackend(name: String) {
        _snapshot.update { it.copy(activeBackend = name) }
    }

    fun reset() {
        synchronized(this) { yieldSumMs = 0L }
        _snapshot.value = TelemetrySnapshot()
    }
}
