package app.opensky.core

import java.util.EnumMap
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToLong

enum class ExecutionTier(val wire: String) {
    TIER_0_LOCAL("T0"),
    TIER_1_TEXT("T1"),
    TIER_2_VISION("T2"),
    TIER_3_RECOVERY("T3")
}

data class TurnLatencySample(
    val turn: Int,
    val tier: ExecutionTier = ExecutionTier.TIER_2_VISION,
    val observeMs: Long = 0L,
    val a11yMs: Long = 0L,
    val captureMs: Long = 0L,
    val promptMs: Long = 0L,
    val ttftMs: Long = 0L,
    val decodeMs: Long = 0L,
    val execMs: Long = 0L,
    val settleMs: Long = 0L,
    val totalMs: Long = 0L,
    val cacheHitTokens: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val speculativeStep0Used: Boolean = false,
    val actionCount: Int = 0
)

data class LatencyPercentiles(
    val count: Int,
    val meanMs: Double,
    val p50Ms: Long,
    val p90Ms: Long,
    val maxMs: Long
) {
    companion object {
        val EMPTY = LatencyPercentiles(
            count = 0,
            meanMs = 0.0,
            p50Ms = 0L,
            p90Ms = 0L,
            maxMs = 0L
        )
    }
}

data class SessionLatencySummary(
    val turnCount: Int,
    val total: LatencyPercentiles,
    val observe: LatencyPercentiles,
    val a11y: LatencyPercentiles,
    val capture: LatencyPercentiles,
    val prompt: LatencyPercentiles,
    val ttft: LatencyPercentiles,
    val decode: LatencyPercentiles,
    val exec: LatencyPercentiles,
    val settle: LatencyPercentiles,
    val tierCounts: Map<ExecutionTier, Int>,
    val totalCacheHitTokens: Long,
    val totalPromptTokens: Long,
    val totalCompletionTokens: Long,
    val cacheHitRate: Double,
    val tierRatios: Map<ExecutionTier, Double> = emptyMap(),
    val tierMeanMs: Map<ExecutionTier, Double> = emptyMap()
) {
    fun formatCompactLog(): String {
        val tiers = ExecutionTier.values().joinToString(",") { tier ->
            "${tier.wire}:${tierCounts[tier] ?: 0}"
        }
        val cachePct = String.format(Locale.US, "%.1f", cacheHitRate * 100.0)
        return "[LatencySummary] turns=$turnCount " +
            "mean=${total.meanMs.roundToLong()}ms " +
            "p50=${total.p50Ms}ms " +
            "p90=${total.p90Ms}ms | " +
            "obs=${observe.p50Ms} " +
            "a11y=${a11y.p50Ms} " +
            "cap=${capture.p50Ms} " +
            "ttft=${ttft.p50Ms} " +
            "dec=${decode.p50Ms} " +
            "exec=${exec.p50Ms} " +
            "settle=${settle.p50Ms} | " +
            "tiers=$tiers | " +
            "cacheHit=$cachePct%"
    }

    fun formatTierBreakdown(): String {
        return ExecutionTier.values().joinToString(" ") { tier ->
            val count = tierCounts[tier] ?: 0
            val pct = String.format(Locale.US, "%.1f", (tierRatios[tier] ?: 0.0) * 100.0)
            val meanMs = (tierMeanMs[tier] ?: 0.0).roundToLong()
            "${tier.wire}=$count($pct%,${meanMs}ms)"
        }
    }
}

class TurnLatencyTelemetry {
    private val lock = Any()
    private val records = mutableListOf<TurnLatencySample>()

    fun record(sample: TurnLatencySample) {
        val sanitized = sample.copy(
            observeMs = sample.observeMs.coerceAtLeast(0L),
            a11yMs = sample.a11yMs.coerceAtLeast(0L),
            captureMs = sample.captureMs.coerceAtLeast(0L),
            promptMs = sample.promptMs.coerceAtLeast(0L),
            ttftMs = sample.ttftMs.coerceAtLeast(0L),
            decodeMs = sample.decodeMs.coerceAtLeast(0L),
            execMs = sample.execMs.coerceAtLeast(0L),
            settleMs = sample.settleMs.coerceAtLeast(0L),
            totalMs = sample.totalMs.coerceAtLeast(0L),
            cacheHitTokens = sample.cacheHitTokens.coerceAtLeast(0),
            promptTokens = sample.promptTokens.coerceAtLeast(0),
            completionTokens = sample.completionTokens.coerceAtLeast(0),
            actionCount = sample.actionCount.coerceAtLeast(0)
        )
        synchronized(lock) {
            records.add(sanitized)
        }
    }

    fun samples(): List<TurnLatencySample> = synchronized(lock) {
        records.toList()
    }

    fun clear() {
        synchronized(lock) {
            records.clear()
        }
    }

    fun summarize(): SessionLatencySummary {
        val snapshot = samples()
        val tierCounts = EnumMap<ExecutionTier, Int>(ExecutionTier::class.java)
        val tierRatios = EnumMap<ExecutionTier, Double>(ExecutionTier::class.java)
        val tierMeanMs = EnumMap<ExecutionTier, Double>(ExecutionTier::class.java)
        val tierTotalMs = EnumMap<ExecutionTier, Double>(ExecutionTier::class.java)
        for (tier in ExecutionTier.values()) {
            tierCounts[tier] = 0
            tierRatios[tier] = 0.0
            tierMeanMs[tier] = 0.0
            tierTotalMs[tier] = 0.0
        }

        if (snapshot.isEmpty()) {
            return SessionLatencySummary(
                turnCount = 0,
                total = LatencyPercentiles.EMPTY,
                observe = LatencyPercentiles.EMPTY,
                a11y = LatencyPercentiles.EMPTY,
                capture = LatencyPercentiles.EMPTY,
                prompt = LatencyPercentiles.EMPTY,
                ttft = LatencyPercentiles.EMPTY,
                decode = LatencyPercentiles.EMPTY,
                exec = LatencyPercentiles.EMPTY,
                settle = LatencyPercentiles.EMPTY,
                tierCounts = tierCounts.toMap(),
                totalCacheHitTokens = 0L,
                totalPromptTokens = 0L,
                totalCompletionTokens = 0L,
                cacheHitRate = 0.0,
                tierRatios = tierRatios.toMap(),
                tierMeanMs = tierMeanMs.toMap()
            )
        }

        val n = snapshot.size
        val totalVals = LongArray(n)
        val observeVals = LongArray(n)
        val a11yVals = LongArray(n)
        val captureVals = LongArray(n)
        val promptVals = LongArray(n)
        val ttftVals = LongArray(n)
        val decodeVals = LongArray(n)
        val execVals = LongArray(n)
        val settleVals = LongArray(n)

        var totalCacheHitTokens = 0L
        var totalPromptTokens = 0L
        var totalCompletionTokens = 0L

        for (i in 0 until n) {
            val s = snapshot[i]
            totalVals[i] = s.totalMs
            observeVals[i] = s.observeMs
            a11yVals[i] = s.a11yMs
            captureVals[i] = s.captureMs
            promptVals[i] = s.promptMs
            ttftVals[i] = s.ttftMs
            decodeVals[i] = s.decodeMs
            execVals[i] = s.execMs
            settleVals[i] = s.settleMs

            tierCounts[s.tier] = (tierCounts[s.tier] ?: 0) + 1
            tierTotalMs[s.tier] = (tierTotalMs[s.tier] ?: 0.0) + s.totalMs.toDouble()
            totalCacheHitTokens += s.cacheHitTokens.toLong()
            totalPromptTokens += s.promptTokens.toLong()
            totalCompletionTokens += s.completionTokens.toLong()
        }

        for (tier in ExecutionTier.values()) {
            val count = tierCounts[tier] ?: 0
            tierRatios[tier] = count.toDouble() / n.toDouble()
            tierMeanMs[tier] = if (count > 0) (tierTotalMs[tier] ?: 0.0) / count.toDouble() else 0.0
        }

        val cacheHitRate = if (totalPromptTokens > 0L) {
            (totalCacheHitTokens.toDouble() / totalPromptTokens.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }

        return SessionLatencySummary(
            turnCount = n,
            total = computePercentiles(totalVals),
            observe = computePercentiles(observeVals),
            a11y = computePercentiles(a11yVals),
            capture = computePercentiles(captureVals),
            prompt = computePercentiles(promptVals),
            ttft = computePercentiles(ttftVals),
            decode = computePercentiles(decodeVals),
            exec = computePercentiles(execVals),
            settle = computePercentiles(settleVals),
            tierCounts = tierCounts.toMap(),
            totalCacheHitTokens = totalCacheHitTokens,
            totalPromptTokens = totalPromptTokens,
            totalCompletionTokens = totalCompletionTokens,
            cacheHitRate = cacheHitRate,
            tierRatios = tierRatios.toMap(),
            tierMeanMs = tierMeanMs.toMap()
        )
    }

    fun formatTurnLog(sample: TurnLatencySample): String {
        return "[TurnLatency] t=${sample.turn} " +
            "tier=${sample.tier.wire} " +
            "total=${sample.totalMs}ms | " +
            "obs=${sample.observeMs} " +
            "a11y=${sample.a11yMs} " +
            "cap=${sample.captureMs} " +
            "prompt=${sample.promptMs} " +
            "ttft=${sample.ttftMs} " +
            "dec=${sample.decodeMs} " +
            "exec=${sample.execMs} " +
            "settle=${sample.settleMs} | " +
            "tok=${sample.promptTokens}/${sample.completionTokens} " +
            "hit=${sample.cacheHitTokens} " +
            "act=${sample.actionCount} " +
            "spec0=${sample.speculativeStep0Used}"
    }

    private fun computePercentiles(values: LongArray): LatencyPercentiles {
        val n = values.size
        if (n == 0) return LatencyPercentiles.EMPTY
        values.sort()
        var sum = 0.0
        for (v in values) {
            sum += v.toDouble()
        }
        return LatencyPercentiles(
            count = n,
            meanMs = sum / n.toDouble(),
            p50Ms = nearestRank(values, 50.0),
            p90Ms = nearestRank(values, 90.0),
            maxMs = values[n - 1]
        )
    }

    private fun nearestRank(sorted: LongArray, percentile: Double): Long {
        val n = sorted.size
        val rank = ceil((percentile / 100.0) * n).toInt().coerceIn(1, n)
        return sorted[rank - 1]
    }
}
