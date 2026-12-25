package app.opensky.core

/**
 * Append-only 4-segment shared-prefix KV-Cache session (v3.0).
 *
 * 4-Segment Prefix-Invariant Layout:
 *  1. Static System Prompt + Tool Schema (byte-identical across turns)
 *  2. Semi-Static Goal + CustomInstructions (fixed for task; change bumps [prefixEpoch])
 *  3. Strict Append-Only Text-Only Turn History (zero sliding-window truncation, zero historical images;
 *     supports ephemeral noop probes via [buildMessagesWithEphemeralUser] and lossless `[INTERRUPTED_BY_USER]`
 *     synthetic assistant turns on barge-in)
 *  4. Transient Tail (single live screenshot + current turn observation; never retained in prefix)
 *
 * Cache accounting enforces the real cloud provider 1024-token minimum cacheable prefix threshold
 * and ingests real `cached_tokens` / `cachedContentTokenCount` from provider responses.
 */
data class PrefixTurnEntry(
    val turnIndex: Int,
    val userSummary: String,
    val assistantSummary: String,
    val tokens: Int,
    val hadImage: Boolean = false,
    val imageTokenTag: String? = null
)

data class ProviderTokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedPromptTokens: Int = 0,
    val source: String = "estimated"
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
    private val systemPromptTokens: Int = DEFAULT_SYSTEM_PROMPT_TOKENS,
    private val cachedTokenDiscount: Double = 0.25,
    private val minCacheablePrefixTokens: Int = 1_024
) {
    companion object {
        /** Calibrated for the v7.0.0 static core prompt (~1,050–1,250 tokens), crossing the 1,024-token cache floor. */
        const val DEFAULT_SYSTEM_PROMPT_TOKENS = 1_120

        /** Evict historical image tags in one atomic batch every N turns to preserve KV-cache prefix stability. */
        const val BATCH_EVICTION_STRIDE = 16

        /** Default number of most recent historical images retained during a batch eviction sweep. */
        const val DEFAULT_KEEP_RECENT_IMAGES = 2

        /**
         * Estimates token count for mixed CJK/ASCII text (~1.5 chars/token for CJK, ~4 chars/token for ASCII/other).
         */
        fun estimateTextTokens(text: String): Int {
            if (text.isEmpty()) return 0
            var cjkCount = 0
            var otherCount = 0
            for (ch in text) {
                val code = ch.code
                if (code in 0x2E80..0x9FFF ||
                    code in 0x3000..0x303F ||
                    code in 0xAC00..0xD7AF ||
                    code in 0xF900..0xFAFF ||
                    code in 0xFF00..0xFFEF
                ) {
                    cjkCount++
                } else {
                    otherCount++
                }
            }
            val estimate = (cjkCount / 1.5) + (otherCount / 4.0)
            return kotlin.math.ceil(estimate).toInt().coerceAtLeast(1)
        }
    }

    private val entries = mutableListOf<PrefixTurnEntry>()
    private var semiStaticGoal: String = ""
    private var semiStaticInstructions: String = ""
    private var semiStaticTokens: Int = 0
    private var compactedSummary: String = ""
    private var compactedSummaryTokens: Int = 0
    private var prefixCacheValid: Boolean = false
    private var pendingEphemeralUser: String? = null

    var prefixEpoch: Long = 1L
        private set
    var totalCachedTokens: Int = 0
        private set
    var totalUncachedTokens: Int = 0
        private set
    var totalEffectiveBilledTokens: Int = 0
        private set
    var realProviderPromptTokens: Long = 0L
        private set
    var realProviderCachedTokens: Long = 0L
        private set
    var compactionCount: Int = 0
        private set
    var lastBatchEvictionTurn: Int = 0
        private set

    val cacheHitRate: Double
        get() {
            if (realProviderPromptTokens > 0L) {
                return realProviderCachedTokens.toDouble() / realProviderPromptTokens.toDouble()
            }
            val total = totalCachedTokens + totalUncachedTokens
            return if (total <= 0) 0.0 else totalCachedTokens.toDouble() / total.toDouble()
        }

    val currentPrefixTokens: Int
        get() = systemPromptTokens + semiStaticTokens + compactedSummaryTokens + entries.sumOf { it.tokens }

    @Synchronized
    fun reset() {
        entries.clear()
        semiStaticGoal = ""
        semiStaticInstructions = ""
        semiStaticTokens = 0
        compactedSummary = ""
        compactedSummaryTokens = 0
        prefixCacheValid = false
        pendingEphemeralUser = null
        prefixEpoch += 1L
        totalCachedTokens = 0
        totalUncachedTokens = 0
        totalEffectiveBilledTokens = 0
        realProviderPromptTokens = 0L
        realProviderCachedTokens = 0L
        compactionCount = 0
        lastBatchEvictionTurn = 0
    }

    /** Segment 2: Semi-static Goal + CustomInstructions. Bumps [prefixEpoch] only if changed. */
    @Synchronized
    fun setSemiStaticContext(goal: String, customInstructions: String = ""): Boolean {
        val g = goal.trim()
        val c = customInstructions.trim()
        if (g == semiStaticGoal && c == semiStaticInstructions) return false
        semiStaticGoal = g
        semiStaticInstructions = c
        semiStaticTokens = ((g.length + c.length) / 2.5).toInt().coerceAtLeast(if (g.isEmpty() && c.isEmpty()) 0 else 12)
        prefixEpoch += 1L
        prefixCacheValid = false
        return true
    }

    /**
     * Records an outgoing turn request against the current append-only prefix.
     * Enforces [minCacheablePrefixTokens] (1024 tokens) so tiny prompts cannot spoof cache hits.
     */
    @Synchronized
    fun accountOutgoingTurn(newTurnTokens: Int): PrefixCacheStepStats {
        val meetsFloor = currentPrefixTokens >= minCacheablePrefixTokens
        val cached = if (prefixCacheValid && meetsFloor) currentPrefixTokens else 0
        val uncached = if (cached > 0) newTurnTokens else (currentPrefixTokens + newTurnTokens)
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

    /** Records real provider usage (`cached_tokens` / `cachedContentTokenCount`) from API responses. */
    @Synchronized
    fun recordProviderUsage(usage: ProviderTokenUsage) {
        if (usage.promptTokens <= 0) return
        realProviderPromptTokens += usage.promptTokens.toLong()
        realProviderCachedTokens += usage.cachedPromptTokens.coerceIn(0, usage.promptTokens).toLong()
        prefixCacheValid = true
    }

    /**
     * Builds the full append-only conversation turns plus an ephemeral probe user message
     * (e.g., noop / screenshot-only observation) without mutating the committed prefix until [commitEphemeral].
     */
    @Synchronized
    fun buildMessagesWithEphemeralUser(ephemeralUserText: String): List<ConversationTurn> {
        pendingEphemeralUser = ephemeralUserText.trim().take(240)
        val out = toConversationTurns().toMutableList()
        if (pendingEphemeralUser!!.isNotEmpty()) {
            out.add(ConversationTurn(role = "user", content = pendingEphemeralUser!!))
        }
        return out
    }

    /** Commits the pending ephemeral user probe with its assistant response into the append-only prefix. */
    @Synchronized
    fun commitEphemeral(
        turnIndex: Int,
        assistantSummary: String,
        usage: ProviderTokenUsage? = null
    ): Boolean {
        val userText = pendingEphemeralUser ?: ""
        pendingEphemeralUser = null
        if (usage != null) recordProviderUsage(usage)
        val estTokens = usage?.completionTokens?.takeIf { it > 0 }
            ?: (((userText.length + assistantSummary.length) / 2.5).toInt().coerceAtLeast(16))
        return appendCompletedTurn(
            turnIndex = turnIndex,
            userSummary = userText,
            assistantSummary = assistantSummary,
            turnTokens = estTokens,
            hadImage = false
        )
    }

    /**
     * Discards any pending ephemeral user probe without appending to [entries], so transient
     * `noop` / `WAIT` probes never pollute the committed append-only KV prefix.
     *
     * @return true if a pending ephemeral probe was present and discarded, false otherwise.
     */
    @Synchronized
    fun discardPendingEphemeral(): Boolean {
        val hadPending = pendingEphemeralUser != null
        pendingEphemeralUser = null
        return hadPending
    }

    /**
     * Appends a synthetic `[INTERRUPTED_BY_USER]` assistant turn on mid-think barge-in or human takeover
     * so alternating `user -> assistant` structure stays valid and prefix KV-Cache survives without reset.
     */
    @Synchronized
    fun appendInterruptedByUser(turnIndex: Int, reason: String, userProbeSummary: String = ""): Boolean {
        val userText = (pendingEphemeralUser ?: userProbeSummary).ifBlank { "Turn $turnIndex observation" }
        pendingEphemeralUser = null
        val assistantText = "[INTERRUPTED_BY_USER reason=${reason.take(48)}]"
        val estTokens = ((userText.length + assistantText.length) / 2.5).toInt().coerceAtLeast(16)
        return appendCompletedTurn(
            turnIndex = turnIndex,
            userSummary = userText,
            assistantSummary = assistantText,
            turnTokens = estTokens,
            hadImage = false
        )
    }

    /**
     * Appends the completed turn into the shared prefix (strictly text-only) and performs idle
     * 85% -> 50% local rule-based compaction (0 extra LLM calls) if the prefix crosses high-water.
     */
    @Synchronized
    fun appendCompletedTurn(
        turnIndex: Int,
        userSummary: String,
        assistantSummary: String,
        turnTokens: Int,
        hadImage: Boolean = false
    ): Boolean {
        pendingEphemeralUser = null
        entries.add(
            PrefixTurnEntry(
                turnIndex = turnIndex,
                userSummary = userSummary.take(200),
                assistantSummary = assistantSummary.take(160),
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
     * Returns true strictly on batch eviction stride boundaries (e.g., turns 16, 32, 48, ...).
     */
    fun shouldBatchEvict(turnIndex: Int): Boolean =
        turnIndex > 0 && turnIndex % BATCH_EVICTION_STRIDE == 0

    /**
     * Records a turn with strict TEXT_BEFORE_IMAGE ordering and keeps all prior entries
     * byte-identical during non-eviction turns (1..15 of each 16-turn window).
     *
     * On stride boundaries where [shouldBatchEvict] is true (e.g. turn 16, 32, ...), strips
     * [imageTokenTag] from all older entries except the most recent [keepRecentImages] in one
     * atomic batch, updates [lastBatchEvictionTurn], and returns true.
     */
    @Synchronized
    fun recordTurnAndMaybeBatchEvict(
        turnIndex: Int,
        textInstruction: String,
        imageTokenTag: String? = null,
        keepRecentImages: Int = DEFAULT_KEEP_RECENT_IMAGES
    ): Boolean {
        pendingEphemeralUser = null
        val cleanText = textInstruction.trim().ifEmpty { "Turn $turnIndex" }
        val cleanTag = imageTokenTag?.trim()?.takeIf { it.isNotEmpty() }
        val userSummary = if (cleanTag != null) "$cleanText\n$cleanTag" else cleanText
        val estTokens = estimateTextTokens(userSummary).coerceAtLeast(1)

        entries.add(
            PrefixTurnEntry(
                turnIndex = turnIndex,
                userSummary = userSummary,
                assistantSummary = "",
                tokens = estTokens,
                hadImage = cleanTag != null,
                imageTokenTag = cleanTag
            )
        )

        if (!shouldBatchEvict(turnIndex)) {
            return false
        }

        val imageIndices = entries.indices.filter { entries[it].imageTokenTag != null }
        val retainCount = keepRecentImages.coerceAtLeast(0)
        val evictCount = (imageIndices.size - retainCount).coerceAtLeast(0)
        for (i in 0 until evictCount) {
            val idx = imageIndices[i]
            val old = entries[idx]
            val tag = old.imageTokenTag ?: continue
            val stripped = old.userSummary
                .replace("\n$tag", "")
                .replace(tag, "")
                .trimEnd()
            entries[idx] = old.copy(
                userSummary = stripped,
                tokens = estimateTextTokens(stripped).coerceAtLeast(1),
                imageTokenTag = null
            )
        }
        lastBatchEvictionTurn = turnIndex
        return true
    }

    /**
     * Returns a deterministic serialized snapshot of the stable prefix up to the first [upToTurns]
     * committed entries so callers and tests can assert byte-for-byte prefix stability.
     */
    @Synchronized
    fun stablePrefixSnapshot(upToTurns: Int): String {
        val count = upToTurns.coerceIn(0, entries.size)
        val sb = StringBuilder()
        sb.append("SYS:").append(systemPromptTokens).append('\n')
        if (semiStaticGoal.isNotBlank() || semiStaticInstructions.isNotBlank()) {
            sb.append("GOAL:").append(semiStaticGoal).append('\n')
            if (semiStaticInstructions.isNotBlank()) {
                sb.append("INST:").append(semiStaticInstructions).append('\n')
            }
        }
        if (compactedSummary.isNotBlank()) {
            sb.append("COMP:").append(compactedSummary).append('\n')
        }
        for (i in 0 until count) {
            val e = entries[i]
            sb.append("T").append(e.turnIndex)
                .append(":U=").append(e.userSummary)
                .append("|A=").append(e.assistantSummary)
                .append('\n')
        }
        return sb.toString()
    }

    /**
     * Verifies the TEXT_BEFORE_IMAGE invariant across all retained entries containing an image tag.
     */
    @Synchronized
    fun isTextBeforeImageOrdered(): Boolean {
        for (e in entries) {
            val tag = e.imageTokenTag ?: continue
            val imgIdx = e.userSummary.indexOf(tag)
            if (imgIdx <= 0) return false
            if (e.userSummary.substring(0, imgIdx).isBlank()) return false
        }
        return true
    }

    /**
     * Exports ALL committed append-only conversation turns (ZERO sliding-window truncation!)
     * so cloud providers hit implicit prefix KV-Cache across turns until 85%->50% compaction fires.
     */
    @Synchronized
    fun toConversationTurns(): List<ConversationTurn> {
        val out = mutableListOf<ConversationTurn>()
        if (semiStaticGoal.isNotBlank() || semiStaticInstructions.isNotBlank()) {
            val sb = StringBuilder("[Session Goal] ").append(semiStaticGoal)
            if (semiStaticInstructions.isNotBlank()) {
                sb.append("\n[Custom Instructions] ").append(semiStaticInstructions)
            }
            out.add(ConversationTurn(role = "user", content = sb.toString()))
            out.add(ConversationTurn(role = "assistant", content = "Goal and instructions acknowledged."))
        }
        if (compactedSummary.isNotBlank()) {
            out.add(ConversationTurn(role = "user", content = "[Prior compacted trajectory]\n$compactedSummary"))
            out.add(ConversationTurn(role = "assistant", content = "Understood, continuing from compacted state."))
        }
        for (e in entries) {
            out.add(ConversationTurn(role = "user", content = e.userSummary))
            out.add(ConversationTurn(role = "assistant", content = e.assistantSummary))
        }
        return out
    }

    private fun compactLocally() {
        val targetTokens = (maxContextTokens * targetRatio).toInt()
        val evicted = mutableListOf<PrefixTurnEntry>()
        while (entries.size > 2 && currentPrefixTokens > targetTokens) {
            evicted.add(entries.removeAt(0))
        }
        if (evicted.isEmpty()) return

        val chunk = evicted.joinToString("; ") { e ->
            "T${e.turnIndex}:${e.assistantSummary.take(48)}"
        }
        compactedSummary = if (compactedSummary.isBlank()) {
            chunk.take(420)
        } else {
            ("$compactedSummary; $chunk").takeLast(420)
        }
        compactedSummaryTokens = (compactedSummary.length / 2.5).toInt().coerceAtLeast(16)
        compactionCount += 1
        prefixEpoch += 1L
        prefixCacheValid = false
    }
}
