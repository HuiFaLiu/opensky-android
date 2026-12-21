package app.opensky.core

/**
 * Lightweight wake-word extractor for low-token Always-Ready voice mode.
 * Matches Chinese/English wake phrases ("浮光", "小浮光", "opensky", "hey opensky")
 * so ambient background speech never triggers LLM agent turns.
 */
object WakeWordMatcher {
    private val DEFAULT_ALIASES = listOf(
        "浮光", "小浮光", "嘿浮光", "你好浮光", "付光", "福光", "扶光",
        "opensky", "open sky", "hey opensky", "hi opensky", "ok opensky"
    )

    data class WakeResult(
        val matched: Boolean,
        val command: String
    )

    fun match(transcript: String, customWakeWord: String = "浮光", allowWithoutWakeWord: Boolean = false): WakeResult {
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
            if (idx in 0..4) {
                val after = clean.substring(idx + alias.length)
                    .trimStart(' ', ',', '，', '。', '!', '！', '?', '？', ':', '：', '、')
                    .trim()
                return WakeResult(matched = true, command = after)
            }
        }

        return if (allowWithoutWakeWord) {
            WakeResult(matched = true, command = clean)
        } else {
            WakeResult(matched = false, command = "")
        }
    }
}
