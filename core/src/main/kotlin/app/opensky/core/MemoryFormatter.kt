package app.opensky.core

import kotlin.math.ceil

data class StableProfileSnapshot(
    val profileText: String,
    val includedFactIds: List<String>,
    val profileEpoch: Long
)

data class TransientMemoryTail(
    val tailText: String,
    val includedFactIds: List<String>,
    val estimatedTokens: Int
)

object MemoryFormatter {
    const val DEFAULT_MAX_PROFILE_CHARS = 480
    const val DEFAULT_MAX_TAIL_TOKENS = 250

    private const val TAIL_HEADER = "[RECALLED_MEMORY_DATA]"
    private const val TAIL_FOOTER = "[/RECALLED_MEMORY_DATA]"

    private const val FNV_OFFSET_BASIS_64 = -3750763034362895579L // 0xcbf29ce484222325
    private const val FNV_PRIME_64 = 1099511628211L // 0x100000001b3

    private val STABLE_FACT_COMPARATOR = compareBy<MemoryFact>(
        { it.kind.ordinal },
        { it.subject.lowercase() },
        { it.predicate.lowercase() },
        { it.objectValue },
        { it.id }
    )

    fun buildStableProfile(
        facts: List<MemoryFact>,
        legacyFreeTextPrefs: String = "",
        maxPinnedFacts: Int = 8,
        maxChars: Int = DEFAULT_MAX_PROFILE_CHARS
    ): StableProfileSnapshot {
        if (maxChars <= 0) {
            return StableProfileSnapshot(
                profileText = "",
                includedFactIds = emptyList(),
                profileEpoch = 0L
            )
        }

        val activeFacts = facts.filter { it.isActive() }
        val pinned = activeFacts
            .filter { it.pinned }
            .sortedWith(STABLE_FACT_COMPARATOR)
        val highTrustConstraints = activeFacts
            .filter {
                !it.pinned &&
                    it.kind == FactKind.CONSTRAINT &&
                    (it.source == MemorySource.USER_EXPLICIT ||
                        it.source == MemorySource.USER_CORRECTION)
            }
            .sortedWith(STABLE_FACT_COMPARATOR)

        val selected = (pinned + highTrustConstraints)
            .take(maxPinnedFacts.coerceAtLeast(0))
            .sortedWith(STABLE_FACT_COMPARATOR)

        val lines = mutableListOf<String>()
        val includedIds = mutableListOf<String>()
        var currentLen = 0

        for (fact in selected) {
            val line = formatFactLine(fact)
            if (line.isBlank()) continue
            val addedLen = if (lines.isEmpty()) line.length else line.length + 1
            if (currentLen + addedLen > maxChars) continue
            lines.add(line)
            includedIds.add(fact.id)
            currentLen += addedLen
        }

        val cleanLegacy = PiiScrubber.redactForLog(legacyFreeTextPrefs)
        if (cleanLegacy.isNotBlank()) {
            val legacyLine = "- $cleanLegacy"
            val separatorLen = if (lines.isEmpty()) 0 else 1
            val remaining = maxChars - currentLen - separatorLen
            if (remaining >= legacyLine.length) {
                lines.add(legacyLine)
            } else if (remaining > 3) {
                lines.add(legacyLine.take(remaining - 1) + "…")
            }
        }

        val profileText = lines.joinToString("\n").trim()
        if (profileText.isBlank()) {
            return StableProfileSnapshot(
                profileText = "",
                includedFactIds = emptyList(),
                profileEpoch = 0L
            )
        }

        return StableProfileSnapshot(
            profileText = profileText,
            includedFactIds = includedIds,
            profileEpoch = fnv1a64(profileText)
        )
    }

    fun buildTransientTail(
        recalled: List<MemoryFact>,
        excludeFactIds: Set<String> = emptySet(),
        maxTokens: Int = DEFAULT_MAX_TAIL_TOKENS
    ): TransientMemoryTail {
        if (maxTokens <= 0) {
            return TransientMemoryTail(
                tailText = "",
                includedFactIds = emptyList(),
                estimatedTokens = 0
            )
        }

        val seenIds = HashSet<String>()
        val eligible = recalled.filter { fact ->
            fact.isActive() && fact.id !in excludeFactIds && seenIds.add(fact.id)
        }
        if (eligible.isEmpty()) {
            return TransientMemoryTail(
                tailText = "",
                includedFactIds = emptyList(),
                estimatedTokens = 0
            )
        }

        val lines = mutableListOf<String>()
        val includedIds = mutableListOf<String>()

        for (fact in eligible) {
            val line = formatFactLine(fact)
            if (line.isBlank()) continue
            val candidateBlock = wrapTail(lines + line)
            val candidateTokens = estimateTokens(candidateBlock)
            if (candidateTokens <= maxTokens) {
                lines.add(line)
                includedIds.add(fact.id)
            } else if (includedIds.isEmpty()) {
                val truncatedLine = truncateSingleLineToFit(fact, maxTokens)
                if (truncatedLine != null) {
                    lines.add(truncatedLine)
                    includedIds.add(fact.id)
                }
                break
            } else {
                break
            }
        }

        if (lines.isEmpty()) {
            return TransientMemoryTail(
                tailText = "",
                includedFactIds = emptyList(),
                estimatedTokens = 0
            )
        }

        val tailText = wrapTail(lines)
        val tokens = estimateTokens(tailText)
        return TransientMemoryTail(
            tailText = tailText,
            includedFactIds = includedIds,
            estimatedTokens = tokens
        )
    }

    fun estimateTokens(text: String): Int {
        if (text.isBlank()) return 0
        var score = 0.0
        var inAsciiWord = false
        for (ch in text) {
            when {
                isCjkChar(ch) -> {
                    inAsciiWord = false
                    score += 0.75
                }
                isAsciiWordChar(ch) -> {
                    if (!inAsciiWord) {
                        score += 1.3
                        inAsciiWord = true
                    }
                }
                ch.isWhitespace() -> {
                    inAsciiWord = false
                }
                else -> {
                    inAsciiWord = false
                    score += 0.5
                }
            }
        }
        return ceil(score).toInt()
    }

    private fun formatFactLine(fact: MemoryFact): String {
        val cleanSubject = PiiScrubber.redactForLog(fact.subject)
        val cleanPredicate = PiiScrubber.redactForLog(fact.predicate)
        val cleanObject = PiiScrubber.redactForLog(fact.objectValue)
        if (cleanPredicate.isBlank() && cleanObject.isBlank()) return ""
        val key = if (cleanSubject.isBlank() || cleanSubject.equals("user", ignoreCase = true)) {
            cleanPredicate
        } else {
            "$cleanSubject.$cleanPredicate"
        }
        return if (key.isBlank()) "- $cleanObject" else "- $key: $cleanObject"
    }

    private fun truncateSingleLineToFit(fact: MemoryFact, maxTokens: Int): String? {
        val cleanSubject = PiiScrubber.redactForLog(fact.subject)
        val cleanPredicate = PiiScrubber.redactForLog(fact.predicate)
        val cleanObject = PiiScrubber.redactForLog(fact.objectValue)
        val key = if (cleanSubject.isBlank() || cleanSubject.equals("user", ignoreCase = true)) {
            cleanPredicate
        } else {
            "$cleanSubject.$cleanPredicate"
        }
        val prefix = if (key.isBlank()) "- " else "- $key: "

        // Binary search the longest prefix of cleanObject that fits within maxTokens.
        var low = 0
        var high = cleanObject.length
        var best: String? = null

        while (low <= high) {
            val mid = (low + high) / 2
            val candidateValue = if (mid < cleanObject.length) {
                if (mid > 0) cleanObject.take(mid).trimEnd() + "…" else "…"
            } else {
                cleanObject
            }
            val candidateLine = prefix + candidateValue
            val candidateBlock = wrapTail(listOf(candidateLine))
            if (estimateTokens(candidateBlock) <= maxTokens) {
                best = candidateLine
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return best
    }

    private fun wrapTail(lines: List<String>): String =
        buildString {
            append(TAIL_HEADER)
            append('\n')
            lines.forEach { line ->
                append(line)
                append('\n')
            }
            append(TAIL_FOOTER)
        }

    private fun isAsciiWordChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'

    private fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF ||
            code in 0x3400..0x4DBF ||
            code in 0x3040..0x309F ||
            code in 0x30A0..0x30FF ||
            code in 0xAC00..0xD7AF
    }

    private fun fnv1a64(text: String): Long {
        var hash = FNV_OFFSET_BASIS_64
        for (b in text.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xffL)
            hash *= FNV_PRIME_64
        }
        return hash
    }
}
