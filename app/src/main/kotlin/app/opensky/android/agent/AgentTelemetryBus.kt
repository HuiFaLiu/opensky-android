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
    val vlmP50Ms: Long? = null,
    val vlmP95Ms: Long? = null,
    val promptTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val captureChannel: String = "pending",
    val avgYieldMs: Long? = null,
    val yieldCount: Int = 0,
    val yieldByReason: Map<String, Int> = emptyMap(),
    val totalTurns: Int = 0,
    val batchTurns: Int = 0,
    val splashDismissedCount: Int = 0,
    val anrHealedCount: Int = 0,
    val crashHealedCount: Int = 0,
    val lastTreeHealthScore: Float? = null,
    val lastPlanOutcome: String = "idle",
    val activeBackend: String = "NativeA11yBackend"
) {
    val cacheHitRatePercent: Int
        get() = if (promptTokens <= 0L) 0 else ((cachedTokens * 100L) / promptTokens).toInt().coerceIn(0, 100)

    val batchRatioPercent: Int
        get() = if (totalTurns <= 0) 0 else ((batchTurns * 100) / totalTurns).coerceIn(0, 100)
}

object AgentTelemetryBus {
    private const val MAX_LATENCY_SAMPLES = 64
    private val _snapshot = MutableStateFlow(TelemetrySnapshot())
    val snapshot: StateFlow<TelemetrySnapshot> = _snapshot.asStateFlow()

    private var yieldSumMs: Long = 0L
    private val vlmSamples = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)

    fun recordAsrTtft(ttftMs: Long) {
        _snapshot.update { it.copy(asrTtftMs = ttftMs) }
    }

    fun recordAudioProfile(profile: String, vadName: String) {
        _snapshot.update { it.copy(aecProfile = profile, vadEngineName = vadName) }
    }

    private fun percentile(sorted: List<Long>, p: Double): Long? {
        if (sorted.isEmpty()) return null
        val idx = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[idx]
    }

    fun recordVlmTurn(latencyMs: Long, usage: ProviderTokenUsage?) {
        val safeLatency = latencyMs.coerceAtLeast(0L)
        val (p50, p95) = synchronized(this) {
            if (vlmSamples.size >= MAX_LATENCY_SAMPLES) vlmSamples.removeFirst()
            vlmSamples.addLast(safeLatency)
            val sorted = vlmSamples.sorted()
            percentile(sorted, 0.50) to percentile(sorted, 0.95)
        }
        _snapshot.update { cur ->
            val addPrompt = usage?.promptTokens?.toLong()?.coerceAtLeast(0L) ?: 0L
            val addCached = usage?.cachedPromptTokens?.toLong()?.coerceIn(0L, addPrompt) ?: 0L
            cur.copy(
                vlmLatencyMs = safeLatency,
                vlmP50Ms = p50,
                vlmP95Ms = p95,
                promptTokens = cur.promptTokens + addPrompt,
                cachedTokens = cur.cachedTokens + addCached
            )
        }
    }

    fun recordTurnBatching(stepCount: Int) {
        if (stepCount <= 0) return
        _snapshot.update { cur ->
            cur.copy(
                totalTurns = cur.totalTurns + 1,
                batchTurns = cur.batchTurns + if (stepCount > 1) 1 else 0
            )
        }
    }

    fun recordSelfHeal(kind: String) {
        _snapshot.update { cur ->
            when (kind.uppercase()) {
                "SPLASH" -> cur.copy(splashDismissedCount = cur.splashDismissedCount + 1)
                "ANR" -> cur.copy(anrHealedCount = cur.anrHealedCount + 1)
                "CRASH" -> cur.copy(crashHealedCount = cur.crashHealedCount + 1)
                else -> cur
            }
        }
    }

    fun recordCaptureChannel(channel: String) {
        _snapshot.update { it.copy(captureChannel = channel) }
    }

    fun recordTreeHealth(report: TreeHealthReport) {
        _snapshot.update { it.copy(lastTreeHealthScore = report.score) }
    }

    fun recordHumanYield(latencyMs: Long, reason: String = "UNKNOWN") {
        synchronized(this) {
            val count = _snapshot.value.yieldCount + 1
            yieldSumMs += latencyMs.coerceAtLeast(0L)
            val key = reason.ifBlank { "UNKNOWN" }
            _snapshot.update { cur ->
                val updatedMap = cur.yieldByReason.toMutableMap()
                updatedMap[key] = (updatedMap[key] ?: 0) + 1
                cur.copy(avgYieldMs = yieldSumMs / count, yieldCount = count, yieldByReason = updatedMap)
            }
        }
    }

    fun recordPlanOutcome(label: String) {
        _snapshot.update { it.copy(lastPlanOutcome = label) }
    }

    fun recordActiveBackend(name: String) {
        _snapshot.update { it.copy(activeBackend = name) }
    }

    fun reset() {
        synchronized(this) {
            yieldSumMs = 0L
            vlmSamples.clear()
            _snapshot.value = TelemetrySnapshot()
        }
    }
}
