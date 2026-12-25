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

enum class DecodeProtocolMode {
    FAST_JSON,
    COMPACT_DSL,
    VDROID_SHORT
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
    val actionCount: Int = 0,
    val captureRawMs: Long = 0L,
    val somRenderMs: Long = 0L,
    val encodeMs: Long = 0L,
    val drainMs: Long = 0L,
    val specMismatchDirty: Boolean = false,
    val rollbackMs: Long = 0L,
    val decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON,
    val parseFallback: Boolean = false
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
    val tierMeanMs: Map<ExecutionTier, Double> = emptyMap(),
    val captureRaw: LatencyPercentiles = LatencyPercentiles.EMPTY,
    val somRender: LatencyPercentiles = LatencyPercentiles.EMPTY,
    val encode: LatencyPercentiles = LatencyPercentiles.EMPTY,
    val drain: LatencyPercentiles = LatencyPercentiles.EMPTY,
    val rollback: LatencyPercentiles = LatencyPercentiles.EMPTY,
    val specMismatchCount: Int = 0,
    val dslAttemptCount: Int = 0,
    val dslFallbackCount: Int = 0,
    val dslFallbackRate: Double = 0.0,
    val avgCompletionTokens: Double = 0.0,
    val decodeModeCounts: Map<DecodeProtocolMode, Int> = emptyMap()
) {
    fun formatCompactLog(): String {
        val tiers = ExecutionTier.values().joinToString(",") { tier ->
            "${tier.wire}:${tierCounts[tier] ?: 0}"
        }
        val cachePct = String.format(Locale.US, "%.1f", cacheHitRate * 100.0)
        val extraParts = buildList {
            if (captureRaw.maxMs > 0L) add("capRaw=${captureRaw.p50Ms}")
            if (somRender.maxMs > 0L) add("som=${somRender.p50Ms}")
            if (encode.maxMs > 0L) add("enc=${encode.p50Ms}")
            if (drain.maxMs > 0L) add("drain=${drain.p50Ms}")
            if (rollback.maxMs > 0L) add("rb=${rollback.p50Ms}")
            if (specMismatchCount > 0) add("specDirty=$specMismatchCount")
        }
        val extraSuffix = if (extraParts.isNotEmpty()) " ${extraParts.joinToString(" ")}" else ""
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
            "settle=${settle.p50Ms}$extraSuffix | " +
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
            actionCount = sample.actionCount.coerceAtLeast(0),
            captureRawMs = sample.captureRawMs.coerceAtLeast(0L),
            somRenderMs = sample.somRenderMs.coerceAtLeast(0L),
            encodeMs = sample.encodeMs.coerceAtLeast(0L),
            drainMs = sample.drainMs.coerceAtLeast(0L),
            rollbackMs = sample.rollbackMs.coerceAtLeast(0L)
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

    fun dslFallbackRate(): Double = synchronized(lock) {
        var attempts = 0
        var fallbacks = 0
        for (sample in records) {
            if (sample.decodeMode == DecodeProtocolMode.COMPACT_DSL) {
                attempts++
                if (sample.parseFallback) fallbacks++
            }
        }
        if (attempts > 0) fallbacks.toDouble() / attempts.toDouble() else 0.0
    }

    fun isDslCircuitBroken(
        threshold: Double = DSL_FALLBACK_CIRCUIT_THRESHOLD,
        minSamples: Int = DSL_CIRCUIT_MIN_SAMPLES
    ): Boolean = synchronized(lock) {
        var attempts = 0
        var fallbacks = 0
        for (sample in records) {
            if (sample.decodeMode == DecodeProtocolMode.COMPACT_DSL) {
                attempts++
                if (sample.parseFallback) fallbacks++
            }
        }
        val rate = if (attempts > 0) fallbacks.toDouble() / attempts.toDouble() else 0.0
        attempts >= minSamples && rate > threshold
    }

    fun effectiveDecodeMode(
        requested: DecodeProtocolMode,
        threshold: Double = DSL_FALLBACK_CIRCUIT_THRESHOLD,
        minSamples: Int = DSL_CIRCUIT_MIN_SAMPLES
    ): DecodeProtocolMode {
        return if (requested == DecodeProtocolMode.COMPACT_DSL &&
            isDslCircuitBroken(threshold = threshold, minSamples = minSamples)
        ) {
            DecodeProtocolMode.FAST_JSON
        } else {
            requested
        }
    }

    companion object {
        const val DSL_FALLBACK_CIRCUIT_THRESHOLD: Double = 0.25
        const val DSL_CIRCUIT_MIN_SAMPLES: Int = 4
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
        val decodeModeCounts = EnumMap<DecodeProtocolMode, Int>(DecodeProtocolMode::class.java)
        for (mode in DecodeProtocolMode.values()) {
            decodeModeCounts[mode] = 0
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
                tierMeanMs = tierMeanMs.toMap(),
                dslAttemptCount = 0,
                dslFallbackCount = 0,
                dslFallbackRate = 0.0,
                avgCompletionTokens = 0.0,
                decodeModeCounts = decodeModeCounts.toMap()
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
        val captureRawVals = LongArray(n)
        val somRenderVals = LongArray(n)
        val encodeVals = LongArray(n)
        val drainVals = LongArray(n)
        val rollbackVals = LongArray(n)

        var totalCacheHitTokens = 0L
        var totalPromptTokens = 0L
        var totalCompletionTokens = 0L
        var specMismatchCount = 0
        var dslAttemptCount = 0
        var dslFallbackCount = 0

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
            captureRawVals[i] = s.captureRawMs
            somRenderVals[i] = s.somRenderMs
            encodeVals[i] = s.encodeMs
            drainVals[i] = s.drainMs
            rollbackVals[i] = s.rollbackMs
            if (s.specMismatchDirty) specMismatchCount++

            tierCounts[s.tier] = (tierCounts[s.tier] ?: 0) + 1
            tierTotalMs[s.tier] = (tierTotalMs[s.tier] ?: 0.0) + s.totalMs.toDouble()
            decodeModeCounts[s.decodeMode] = (decodeModeCounts[s.decodeMode] ?: 0) + 1
            if (s.decodeMode == DecodeProtocolMode.COMPACT_DSL) {
                dslAttemptCount++
                if (s.parseFallback) dslFallbackCount++
            }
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
        val dslFallbackRate = if (dslAttemptCount > 0) {
            dslFallbackCount.toDouble() / dslAttemptCount.toDouble()
        } else {
            0.0
        }
        val avgCompletionTokens = totalCompletionTokens.toDouble() / n.toDouble()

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
            tierMeanMs = tierMeanMs.toMap(),
            captureRaw = computePercentiles(captureRawVals),
            somRender = computePercentiles(somRenderVals),
            encode = computePercentiles(encodeVals),
            drain = computePercentiles(drainVals),
            rollback = computePercentiles(rollbackVals),
            specMismatchCount = specMismatchCount,
            dslAttemptCount = dslAttemptCount,
            dslFallbackCount = dslFallbackCount,
            dslFallbackRate = dslFallbackRate,
            avgCompletionTokens = avgCompletionTokens,
            decodeModeCounts = decodeModeCounts.toMap()
        )
    }

    fun formatTurnLog(sample: TurnLatencySample): String {
        val extraParts = buildList {
            if (sample.captureRawMs > 0L) add("capRaw=${sample.captureRawMs}")
            if (sample.somRenderMs > 0L) add("som=${sample.somRenderMs}")
            if (sample.encodeMs > 0L) add("enc=${sample.encodeMs}")
            if (sample.drainMs > 0L) add("drain=${sample.drainMs}")
            if (sample.rollbackMs > 0L) add("rb=${sample.rollbackMs}")
            if (sample.specMismatchDirty) add("specDirty=true")
            if (sample.parseFallback) add("fallback=1")
        }
        val extraSuffix = if (extraParts.isNotEmpty()) " ${extraParts.joinToString(" ")}" else ""
        return "[TurnLatency] t=${sample.turn} " +
            "tier=${sample.tier.wire} " +
            "mode=${sample.decodeMode.name} " +
            "total=${sample.totalMs}ms | " +
            "obs=${sample.observeMs} " +
            "a11y=${sample.a11yMs} " +
            "cap=${sample.captureMs} " +
            "prompt=${sample.promptMs} " +
            "ttft=${sample.ttftMs} " +
            "dec=${sample.decodeMs} " +
            "exec=${sample.execMs} " +
            "settle=${sample.settleMs}$extraSuffix | " +
            "tok=${sample.promptTokens}/${sample.completionTokens} " +
            "outTok=${sample.completionTokens} " +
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
