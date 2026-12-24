package app.opensky.core

/**
 * Lightweight wake-word extractor for low-token Always-Ready voice mode.
 * Matches Chinese/English wake phrases ("Sora", "hey sora", "opensky", "hey opensky")
 * so ambient background speech never triggers LLM agent turns.
 */
object WakeWordMatcher {
    private val DEFAULT_ALIASES = listOf(
        "sora", "hey sora", "hi sora", "你好sora", "嘿sora", "索拉",
        "opensky", "open sky", "hey opensky", "hi opensky", "ok opensky"
    )

    data class WakeResult(
        val matched: Boolean,
        val command: String
    )

    fun match(transcript: String, customWakeWord: String = "Sora", allowWithoutWakeWord: Boolean = false): WakeResult {
        val clean = transcript.trim()
        if (clean.isEmpty()) return WakeResult(false, "")

        val aliases = buildList {
            val custom = customWakeWord.trim()
            if (custom.isNotEmpty()) add(custom)
            addAll(DEFAULT_ALIASES)
        }.distinctBy { it.lowercase() }.sortedByDescending { it.length }

        val lower = clean.lowercase()
        for (alias in aliases) {
            val aLow = alias.lowercase()
            val idx = lower.indexOf(aLow)
            // Accept wake word at start or after short filler (<= 4 chars like "喂，"/"那个")
            // Enforce ASCII word boundary on Latin aliases so words like "soraia" never false-trigger
            if (idx in 0..4) {
                val endIdx = idx + alias.length
                val isAsciiWord = aLow.last().code < 128 && aLow.last().isLetterOrDigit()
                val boundaryOk = !isAsciiWord || endIdx >= lower.length ||
                    !(lower[endIdx].code < 128 && lower[endIdx].isLetterOrDigit())
                if (boundaryOk) {
                    val after = clean.substring(endIdx)
                        .trimStart(' ', ',', '，', '。', '!', '！', '?', '？', ':', '：', '、')
                        .trim()
                    return WakeResult(matched = true, command = after)
                }
            }
        }

        return if (allowWithoutWakeWord) {
            WakeResult(matched = true, command = clean)
        } else {
            WakeResult(matched = false, command = "")
        }
    }
}
