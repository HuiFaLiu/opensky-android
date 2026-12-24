package app.opensky.core

/**
 * Clause-aware Mandarin/English endpointing policy (v4.6.0).
 *
 * Balances snappiness on complete short commands (~850ms hold) against patience on
 * mid-clause pauses (1350–1550ms) and active self-repairs (1550–1700ms), while
 * enforcing a hard upper ceiling (2100ms) so pure silence never stalls indefinitely.
 */
object AdaptiveEndpointPolicy {

    const val DEFAULT_HOLD_MS = 850L
    const val INCOMPLETE_CLAUSE_HOLD_MS = 1450L
    const val REPAIR_MARKER_HOLD_MS = 1650L
    const val HARD_CEILING_MS = 2100L

    data class EndpointDecision(
        val shouldCommit: Boolean,
        val requiredSilenceMs: Long,
        val reason: String
    )

    /** Trailing connectors, dangling verbs, and particles indicating the user is not done speaking. */
    private val danglingSuffixes: List<String> = listOf(
        "帮我打开",
        "查一下",
        "点一杯",
        "发微信",
        "然后",
        "还有",
        "顺便",
        "帮我",
        "打开",
        "的",
        "把",
        "给",
        "在",
        "定",
        "去",
        "买"
    ).sortedByDescending { it.length }

    private val danglingEnglishSuffixes: List<String> = listOf(
        "open", "and", "then", "for", "the", "with", "to"
    )

    /** Active self-repair markers indicating the user may still be revising their utterance. */
    val repairMarkers: List<String> = listOf(
        "等一下",
        "不对",
        "不是",
        "换成",
        "改成",
        "重说",
        "错了",
        "算了",
        "还是"
    )

    private val pauseTailChars = charArrayOf(
        ' ', '\t', '\n', '\r', '，', ',', '、', '…', '；', ';'
    )

    fun evaluate(
        partialText: String,
        silenceDurationMs: Long,
        speechDurationMs: Long,
        isFinalFromServer: Boolean = false
    ): EndpointDecision {
        val text = partialText.trim()
        if (text.isEmpty()) {
            return EndpointDecision(
                shouldCommit = false,
                requiredSilenceMs = DEFAULT_HOLD_MS,
                reason = "empty_text"
            )
        }

        if (isFinalFromServer) {
            return EndpointDecision(
                shouldCommit = true,
                requiredSilenceMs = 0L,
                reason = "server_final"
            )
        }

        if (silenceDurationMs >= HARD_CEILING_MS) {
            return EndpointDecision(
                shouldCommit = true,
                requiredSilenceMs = HARD_CEILING_MS,
                reason = "hard_ceiling"
            )
        }

        val repairCue = findRepairMarker(text)
        if (repairCue != null) {
            val required = REPAIR_MARKER_HOLD_MS
            val commit = silenceDurationMs >= required
            return EndpointDecision(
                shouldCommit = commit,
                requiredSilenceMs = required,
                reason = "repair_marker:$repairCue"
            )
        }

        val dangling = findDanglingTail(text)
        if (dangling != null) {
            val required = INCOMPLETE_CLAUSE_HOLD_MS
            val commit = silenceDurationMs >= required
            return EndpointDecision(
                shouldCommit = commit,
                requiredSilenceMs = required,
                reason = "incomplete_clause:$dangling"
            )
        }

        // Complete short utterance / default hold
        val required = if (speechDurationMs in 1..199L) {
            DEFAULT_HOLD_MS + 100L
        } else {
            DEFAULT_HOLD_MS
        }.coerceAtMost(HARD_CEILING_MS)

        return EndpointDecision(
            shouldCommit = silenceDurationMs >= required,
            requiredSilenceMs = required,
            reason = "default_complete"
        )
    }

    /** Returns the matched trailing dangling connector/verb/particle, or null if the clause looks complete. */
    fun findDanglingTail(partialText: String): String? {
        var trimmed = partialText.trimEnd(*pauseTailChars)
        while (trimmed.endsWith("...")) {
            trimmed = trimmed.removeSuffix("...").trimEnd(*pauseTailChars)
        }
        if (trimmed.isEmpty()) return null

        for (suffix in danglingSuffixes) {
            if (trimmed.endsWith(suffix)) return suffix
        }

        val lower = trimmed.lowercase()
        for (eng in danglingEnglishSuffixes) {
            if (lower == eng || lower.endsWith(" $eng")) return eng
        }
        return null
    }

    /** Returns the matched active repair marker if present in [partialText], or null otherwise. */
    fun findRepairMarker(partialText: String): String? {
        val trimmed = partialText.trim()
        if (trimmed.isEmpty()) return null
        return repairMarkers.firstOrNull { trimmed.contains(it) }
    }
}
