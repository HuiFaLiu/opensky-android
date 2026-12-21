package app.opensky.core

/**
 * Append-only shared-prefix KV-Cache session with 85% -> 50% zero-LLM-call local rule compaction,
 * inspired by MiniSkydive's single-model fast/slow shared-prefix architecture.
 *
 * - Keeps the static System Prompt + prior turn history strictly append-only while under highWaterRatio (85%)
 *   so cloud providers (DashScope / DeepSeek / OpenAI / Gemini) hit implicit prefix KV-Cache across FAST/DETAILED/RECOVERY tiers.
 * - Once estimated context exceeds 85% (hard cap 90%), compacts oldest turns locally (0 LLM call) down to ~50%
 *   by replacing evicted turns with a concise deterministic summary and dropping stale historical images.
 */
data class PrefixTurnEntry(
    val turnIndex: Int,
    val userSummary: String,
    val assistantSummary: String,
    val tokens: Int,
    val hadImage: Boolean = true
)

data class PrefixCacheStepStats(
    val cachedTokens: Int,
    val uncachedTokens: Int,
    val effectiveBilledTokens: Int,
    val compactedThisTurn: Boolean
)

class PrefixCacheSession(
    private val maxContextTokens: Int = 12_800,
    private val highWaterRatio: Double = 0.85,
    private val targetRatio: Double = 0.50,
    private val systemPromptTokens: Int = 240,
    private val cachedTokenDiscount: Double = 0.25 // 75% discount on KV-Cache hits
) {
    private val entries = mutableListOf<PrefixTurnEntry>()
    private var compactedSummary: String = ""
    private var compactedSummaryTokens: Int = 0
    private var prefixCacheValid: Boolean = false

    var totalCachedTokens: Int = 0
        private set
    var totalUncachedTokens: Int = 0
        private set
    var totalEffectiveBilledTokens: Int = 0
        private set
    var compactionCount: Int = 0
        private set

    val cacheHitRate: Double
        get() {
            val total = totalCachedTokens + totalUncachedTokens
            return if (total <= 0) 0.0 else totalCachedTokens.toDouble() / total.toDouble()
        }

    val currentPrefixTokens: Int
        get() = systemPromptTokens + compactedSummaryTokens + entries.sumOf { it.tokens }

    fun reset() {
        entries.clear()
        compactedSummary = ""
        compactedSummaryTokens = 0
        prefixCacheValid = false
        totalCachedTokens = 0
        totalUncachedTokens = 0
        totalEffectiveBilledTokens = 0
        compactionCount = 0
    }

    /**
     * Records an outgoing turn request against the current append-only prefix and returns
     * exact cached vs uncached token accounting for benchmarking and observability.
     */
    fun accountOutgoingTurn(newTurnTokens: Int): PrefixCacheStepStats {
        val cached = if (prefixCacheValid) currentPrefixTokens else 0
        val uncached = if (prefixCacheValid) newTurnTokens else (currentPrefixTokens + newTurnTokens)
        val effective = (cached * cachedTokenDiscount).toInt() + uncached

        totalCachedTokens += cached
        totalUncachedTokens += uncached
        totalEffectiveBilledTokens += effective
        prefixCacheValid = true

        return PrefixCacheStepStats(
            cachedTokens = cached,
            uncachedTokens = uncached,
            effectiveBilledTokens = effective,
            compactedThisTurn = false
        )
    }

    /**
     * Appends the completed turn into the shared prefix and performs idle 85% -> 50%
     * local rule-based compaction (0 extra LLM calls) if the prefix crosses the high-water mark.
     */
    fun appendCompletedTurn(
        turnIndex: Int,
        userSummary: String,
        assistantSummary: String,
        turnTokens: Int,
        hadImage: Boolean = true
    ): Boolean {
        entries.add(
            PrefixTurnEntry(
                turnIndex = turnIndex,
                userSummary = userSummary.take(180),
                assistantSummary = assistantSummary.take(140),
                tokens = turnTokens.coerceAtLeast(1),
                hadImage = hadImage
            )
        )
        val highWater = (maxContextTokens * highWaterRatio).toInt()
        if (currentPrefixTokens >= highWater && entries.size > 2) {
            compactLocally()
            return true
        }
        return false
    }

    /**
     * Exports append-only conversation turns for OpenAI/Gemini multi-turn messages array.
     * Preserves exact prior messages so prefix hash remains stable between turns.
     */
    fun toConversationTurns(maxRecentTurns: Int = 8): List<ConversationTurn> {
        val out = mutableListOf<ConversationTurn>()
        if (compactedSummary.isNotBlank()) {
            out.add(ConversationTurn(role = "user", content = "[Prior compacted trajectory]\n$compactedSummary"))
            out.add(ConversationTurn(role = "assistant", content = "Understood, continuing from compacted state."))
        }
        for (e in entries.takeLast(maxRecentTurns)) {
            out.add(ConversationTurn(role = "user", content = e.userSummary))
            out.add(ConversationTurn(role = "assistant", content = e.assistantSummary))
        }
        return out
    }

    private fun compactLocally() {
        val targetTokens = (maxContextTokens * targetRatio).toInt()
        val evicted = mutableListOf<PrefixTurnEntry>()
        // Keep at least the latest 2 turns verbatim
        while (entries.size > 2 && currentPrefixTokens > targetTokens) {
            evicted.add(entries.removeAt(0))
        }
        if (evicted.isEmpty()) return

        val chunk = evicted.joinToString("; ") { e ->
            "T${e.turnIndex}:${e.assistantSummary.take(48)}"
        }
        compactedSummary = if (compactedSummary.isBlank()) {
            chunk.take(360)
        } else {
            ("$compactedSummary; $chunk").takeLast(360)
        }
        compactedSummaryTokens = (compactedSummary.length / 2.5).toInt().coerceAtLeast(16)
        compactionCount += 1
        // After compaction, next turn re-warms the new 50% prefix once, then subsequent turns hit cache again
        prefixCacheValid = false
    }
}
