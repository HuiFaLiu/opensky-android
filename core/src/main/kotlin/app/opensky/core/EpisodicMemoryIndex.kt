package app.opensky.core

/**
 * Single persisted interaction snapshot stored in [EpisodicMemoryIndex].
 */
data class EpisodeRecord(
    val id: Long,
    val timestampMs: Long,
    val packageName: String,
    val userText: String,
    val aiReply: String = "",
    val actionsSummary: String = "",
    val thumbnailRef: String = "",
)

/**
 * Thread-safe bounded rolling episodic memory with Chinese/English relative
 * time-range parsing and keyword-based recall (adapted from QwenDive's
 * `client/memory_store.py`).
 */
class EpisodicMemoryIndex(
    private val maxEpisodes: Int = MAX_EPISODES,
) {
    init {
        require(maxEpisodes > 0) { "maxEpisodes must be positive, got $maxEpisodes" }
    }

    private val episodes: ArrayDeque<EpisodeRecord> = ArrayDeque()
    private var nextId: Long = 1L

    companion object {
        const val MAX_EPISODES: Int = 220

        private const val MINUTE_MS: Long = 60_000L
        private const val FIVE_MIN_MS: Long = 5L * MINUTE_MS
        private const val FORTY_FIVE_MIN_MS: Long = 45L * MINUTE_MS
        private const val TWENTY_FOUR_HOURS_MS: Long = 24L * 60L * MINUTE_MS

        private val MINUTES_AGO_REGEX = Regex("(\\d+)\\s*分钟前")
        private val HOURS_AGO_REGEX = Regex("(\\d+)\\s*小时前")
        private val JUST_NOW_REGEX = Regex("刚才|刚刚|just\\s+now", RegexOption.IGNORE_CASE)
        private val HALF_HOUR_AGO_REGEX = Regex("半小时前")
        private val TODAY_REGEX = Regex("今天|today", RegexOption.IGNORE_CASE)

        private val TIME_PHRASE_REGEXES = listOf(
            MINUTES_AGO_REGEX,
            HOURS_AGO_REGEX,
            HALF_HOUR_AGO_REGEX,
            JUST_NOW_REGEX,
            TODAY_REGEX,
        )

        private val ENGLISH_FILLER_REGEX = Regex(
            "\\b(?:what did i do|what happened|please|earlier|find|show|tell|me|ago|the|that|this|my)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val CJK_FILLER_PHRASES = listOf(
            "帮我找一下",
            "帮我查一下",
            "帮我看看",
            "帮我找",
            "帮我查",
            "帮我",
            "干了什么",
            "做了什么",
            "说了什么",
            "发生什么",
            "干嘛了",
            "有什么",
            "什么",
            "那个",
            "这个",
            "那些",
            "这些",
            "一下",
            "之前",
            "以前",
            "的时候",
            "的",
            "了",
            "吗",
            "呢",
            "啊",
            "吧",
            "找",
            "查",
            "看",
            "问",
            "我",
            "你",
            "在",
        )

        private val TOKEN_SPLIT_REGEX = Regex("[\\s,，。！？!?、：:；;\"'“”‘’()（）\\[\\]{}<>《》]+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        /**
         * Parses relative Chinese/English time expressions into a lookback window in milliseconds.
         * Returns `null` when no supported time expression is present.
         */
        fun parseRelativeLookbackMs(query: String): Long? {
            if (query.isBlank()) return null

            MINUTES_AGO_REGEX.find(query)?.let { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: return null
                return (minutes * 2L).coerceAtLeast(5L) * MINUTE_MS
            }

            if (HALF_HOUR_AGO_REGEX.containsMatchIn(query)) {
                return FORTY_FIVE_MIN_MS
            }

            HOURS_AGO_REGEX.find(query)?.let { match ->
                val hours = match.groupValues[1].toLongOrNull() ?: return null
                return hours.coerceAtLeast(1L) * 90L * MINUTE_MS
            }

            if (JUST_NOW_REGEX.containsMatchIn(query)) {
                return FIVE_MIN_MS
            }

            if (TODAY_REGEX.containsMatchIn(query)) {
                return TWENTY_FOUR_HOURS_MS
            }

            return null
        }
    }

    /**
     * Records a new episode into the bounded FIFO buffer, evicting the oldest
     * entry when [maxEpisodes] is exceeded.
     */
    @Synchronized
    fun record(
        timestampMs: Long,
        packageName: String,
        userText: String,
        aiReply: String = "",
        actionsSummary: String = "",
        thumbnailRef: String = "",
    ): EpisodeRecord {
        val entry = EpisodeRecord(
            id = nextId++,
            timestampMs = timestampMs,
            packageName = packageName.trim(),
            userText = userText.trim(),
            aiReply = aiReply.trim(),
            actionsSummary = actionsSummary.trim(),
            thumbnailRef = thumbnailRef.trim(),
        )
        episodes.addLast(entry)
        while (episodes.size > maxEpisodes) {
            episodes.removeFirst()
        }
        return entry
    }

    /**
     * Returns the current number of stored episodes.
     */
    @Synchronized
    fun size(): Int = episodes.size

    /**
     * Recalls up to [limit] episodes matching [query] relative to [nowMs].
     *
     * Applies relative time-range filtering when [parseRelativeLookbackMs] returns a window.
     * Extracts content keywords by stripping time phrases and filler words; falls back to
     * the most recent time-filtered episodes when the query is pure time-range.
     */
    @Synchronized
    fun recall(query: String, nowMs: Long, limit: Int = 5): List<EpisodeRecord> {
        if (limit <= 0 || episodes.isEmpty()) return emptyList()

        val lookbackMs = parseRelativeLookbackMs(query)
        val candidates = if (lookbackMs != null) {
            val cutoffMs = nowMs - lookbackMs
            episodes.filter { it.timestampMs >= cutoffMs }
        } else {
            episodes.toList()
        }
        if (candidates.isEmpty()) return emptyList()

        val keywords = extractKeywords(query)
        if (keywords.isEmpty()) {
            return candidates
                .sortedWith(compareByDescending<EpisodeRecord> { it.timestampMs }.thenByDescending { it.id })
                .take(limit)
        }

        return candidates
            .map { ep -> ep to scoreEpisode(ep, keywords) }
            .filter { (_, score) -> score > 0 }
            .sortedWith(
                compareByDescending<Pair<EpisodeRecord, Int>> { it.second }
                    .thenByDescending { it.first.timestampMs }
                    .thenByDescending { it.first.id },
            )
            .take(limit)
            .map { it.first }
    }

    /**
     * Returns compact chronological summaries of the most recent [limit] episodes
     * formatted as `[pkg] U:... | Act:...`.
     */
    @Synchronized
    fun recentSummary(limit: Int = 6): List<String> {
        if (limit <= 0 || episodes.isEmpty()) return emptyList()
        val startIdx = (episodes.size - limit).coerceAtLeast(0)
        return episodes.toList()
            .subList(startIdx, episodes.size)
            .map { ep ->
                val pkg = ep.packageName.ifEmpty { "unknown" }
                val user = compactText(ep.userText, 80)
                val act = compactText(ep.actionsSummary, 60)
                "[$pkg] U:$user | Act:${act.ifEmpty { "-" }}"
            }
    }

    /**
     * Removes all stored episodes from memory.
     */
    @Synchronized
    fun clear() {
        episodes.clear()
    }

    private fun extractKeywords(query: String): List<String> {
        var cleaned = query.lowercase()
        for (regex in TIME_PHRASE_REGEXES) {
            cleaned = regex.replace(cleaned, " ")
        }
        cleaned = ENGLISH_FILLER_REGEX.replace(cleaned, " ")
        for (filler in CJK_FILLER_PHRASES) {
            cleaned = cleaned.replace(filler, " ")
        }
        return cleaned
            .split(TOKEN_SPLIT_REGEX)
            .map { it.trim() }
            .filter { token ->
                token.isNotEmpty() && (token.length >= 2 || token.any { isCjkOrDigit(it) })
            }
            .distinct()
    }

    private fun scoreEpisode(ep: EpisodeRecord, keywords: List<String>): Int {
        val userLower = ep.userText.lowercase()
        val actLower = ep.actionsSummary.lowercase()
        val pkgLower = ep.packageName.lowercase()
        val replyLower = ep.aiReply.lowercase()
        val combined = "$pkgLower $userLower $replyLower $actLower"

        var score = 0
        for (kw in keywords) {
            var matchedExact = false
            if (userLower.contains(kw)) {
                score += 3
                matchedExact = true
            }
            if (actLower.contains(kw)) {
                score += 2
                matchedExact = true
            }
            if (pkgLower.contains(kw)) {
                score += 2
                matchedExact = true
            }
            if (replyLower.contains(kw)) {
                score += 1
                matchedExact = true
            }
            // Partial CJK bigram fallback for unsegmented phrases (e.g. "微信转账" vs "打开微信")
            if (!matchedExact && kw.length >= 4 && kw.any { isCjk(it) }) {
                for (i in 0..kw.length - 2) {
                    val bigram = kw.substring(i, i + 2)
                    if (combined.contains(bigram)) {
                        score += 1
                    }
                }
            }
        }
        return score
    }

    private fun compactText(text: String, maxLen: Int): String {
        val singleLine = text.replace(WHITESPACE_REGEX, " ").trim()
        if (singleLine.length <= maxLen) return singleLine
        return singleLine.substring(0, (maxLen - 1).coerceAtLeast(1)) + "…"
    }

    private fun isCjk(c: Char): Boolean {
        return c in '\u4E00'..'\u9FFF' ||
            c in '\u3400'..'\u4DBF' ||
            c in '\uF900'..'\uFAFF'
    }

    private fun isCjkOrDigit(c: Char): Boolean {
        return isCjk(c) || c.isDigit()
    }
}
