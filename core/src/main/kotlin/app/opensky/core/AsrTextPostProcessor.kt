package app.opensky.core

/**
 * Result of post-processing a raw ASR transcript from SenseVoice / edge audio models.
 */
data class AsrProcessedResult(
    val cleanText: String,
    val shouldDrop: Boolean,
    val dropReason: String = "",
    val detectedAedTags: List<String> = emptyList(),
    val homophoneApplied: Boolean = false,
)

/**
 * Edge ASR transcript post-processor absorbing QwenDive's `client/edge_audio.py` pipeline:
 * 1. Parse and strip SenseVoice `<|TAG|>` metadata / AED tokens.
 * 2. Drop short non-speech AED utterances (`BGM`, `Laughter`, `Cough`, etc.).
 * 3. Strip stray Japanese (Hiragana/Katakana) and Korean (Hangul) hallucination characters.
 * 4. Drop known exact ASR hallucination phrases (e.g. "谢谢观看", "thank you for watching").
 * 5. Normalize common Chinese-English tech homophones.
 */
object AsrTextPostProcessor {
    val NON_SPEECH_AED_TAGS: Set<String> = setOf(
        "BGM",
        "Laughter",
        "Cough",
        "Applause",
        "Sneeze",
        "Cry",
    )

    val HALLUCINATION_EXACT: Set<String> = setOf(
        "谢谢观看",
        "感谢观看",
        "请订阅",
        "字幕由",
        "谢谢大家",
        "thankyouforwatching",
        "thanksforwatching",
    )

    private const val MIN_SPEECH_CHARS_WITH_AED = 3

    private val NON_SPEECH_AED_TAGS_BY_LOWER: Map<String, String> =
        NON_SPEECH_AED_TAGS.associateBy { it.lowercase() }

    private val SENSE_VOICE_TAG_REGEX = Regex("<\\|([^|]+)\\|>")
    private val STRAY_KANA_HANGUL_REGEX = Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\uAC00-\\uD7AF]+")
    private val PUNCT_AND_SPACE_REGEX = Regex("[\\p{P}\\p{S}\\s]+")
    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")

    private val TECH_HOMOPHONE_RULES: List<Pair<Regex, String>> = listOf(
        Regex("索拉|搜拉|骚拉") to "Sora",
        Regex("(?i)ge他hub|给特哈布|基特哈布") to "GitHub",
        Regex("(?i)vs扣的|vs考的|v\\s*s\\s*code") to "VS Code",
        Regex("(?i)b站|哔哩") to "B站",
        Regex("(?i)chat\\s*gpt|查特\\s*gpt") to "ChatGPT",
        Regex("(?i)\\bgemini\\b|杰米尼|吉米尼") to "Gemini",
    )

    /**
     * Extracts `<|TAG|>` tokens from a raw SenseVoice transcript.
     *
     * @return Pair of (cleaned text without `<|...|>` tokens, canonical non-speech AED tags detected).
     */
    fun parseSenseVoiceTags(raw: String): Pair<String, List<String>> {
        val detected = LinkedHashSet<String>()
        for (match in SENSE_VOICE_TAG_REGEX.findAll(raw)) {
            val tag = match.groupValues[1].trim()
            val canonical = NON_SPEECH_AED_TAGS_BY_LOWER[tag.lowercase()]
            if (canonical != null) {
                detected.add(canonical)
            }
        }
        val cleaned = raw
            .replace(SENSE_VOICE_TAG_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        return cleaned to detected.toList()
    }

    /**
     * Removes stray Hiragana (`\u3040-\u309F`), Katakana (`\u30A0-\u30FF`), and
     * Hangul (`\uAC00-\uD7AF`) characters when operating in Zh/En mode.
     */
    fun stripStrayJapaneseKorean(text: String): String {
        return text
            .replace(STRAY_KANA_HANGUL_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    /**
     * Normalizes common Chinese-English tech homophones produced by edge ASR models.
     *
     * @return Pair of (normalized text, true if at least one replacement changed the text).
     */
    fun normalizeTechHomophones(text: String): Pair<String, Boolean> {
        var current = text
        var applied = false
        for ((pattern, replacement) in TECH_HOMOPHONE_RULES) {
            val updated = current.replace(pattern, replacement)
            if (updated != current) {
                current = updated
                applied = true
            }
        }
        return current to applied
    }

    /**
     * Runs the full edge ASR post-processing pipeline on [rawTranscript].
     */
    fun process(rawTranscript: String, stripKanaHangul: Boolean = true): AsrProcessedResult {
        val (afterTags, detectedAedTags) = parseSenseVoiceTags(rawTranscript)

        if (detectedAedTags.isNotEmpty() && afterTags.length < MIN_SPEECH_CHARS_WITH_AED) {
            return AsrProcessedResult(
                cleanText = "",
                shouldDrop = true,
                dropReason = "non_speech_aed",
                detectedAedTags = detectedAedTags,
                homophoneApplied = false,
            )
        }

        val afterStrip = if (stripKanaHangul) {
            stripStrayJapaneseKorean(afterTags)
        } else {
            afterTags
        }

        val normalizedForHallucination = afterStrip
            .lowercase()
            .replace(PUNCT_AND_SPACE_REGEX, "")

        if (normalizedForHallucination in HALLUCINATION_EXACT) {
            return AsrProcessedResult(
                cleanText = "",
                shouldDrop = true,
                dropReason = "asr_hallucination",
                detectedAedTags = detectedAedTags,
                homophoneApplied = false,
            )
        }

        val (normalizedText, homophoneApplied) = normalizeTechHomophones(afterStrip)
        val finalText = normalizedText.trim()

        if (finalText.isBlank()) {
            return AsrProcessedResult(
                cleanText = "",
                shouldDrop = true,
                dropReason = "empty",
                detectedAedTags = detectedAedTags,
                homophoneApplied = homophoneApplied,
            )
        }

        return AsrProcessedResult(
            cleanText = finalText,
            shouldDrop = false,
            dropReason = "",
            detectedAedTags = detectedAedTags,
            homophoneApplied = homophoneApplied,
        )
    }
}
