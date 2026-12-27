package app.opensky.core

/**
 * Verdict emitted by [AntiFakeExplainGuard] before accepting a `done` reply
 * for explain/summarize/describe user goals.
 */
data class ExplainGuardVerdict(
    val shouldRejectDone: Boolean,
    val reason: String = "",
    val promptBlock: String = "",
)

/**
 * Anti-Fake-Explain Guard (inspired by QwenDive `server/gateway.py:869`).
 *
 * Prevents Sora from prematurely finishing an explain/summarize/describe task
 * with hollow boilerplate like "已为你讲解" / "已完成" / "done" instead of
 * grounding the summary in actual visible screen content.
 */
object AntiFakeExplainGuard {
    const val MIN_REAL_EXPLANATION_CHARS = 30
    const val MAX_EXPLAIN_RETRIES = 1

    private val EXPLAIN_INTENT_KEYWORDS = listOf(
        "讲解",
        "总结",
        "解释",
        "介绍",
        "概括",
        "说了什么",
        "写了什么",
        "什么意思",
        "explain",
        "summarize",
        "summary",
        "describe",
    )

    private val HOLLOW_BOILERPLATE_PHRASES = listOf(
        "已为你讲解",
        "已讲解",
        "已完成",
        "已总结",
        "好的",
        "done",
        "explained",
    )

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val PUNCT_REGEX = Regex("[\\p{P}\\p{S}\\s]+")

    private val RETRY_PROMPT_BLOCK =
        "[ANTI_FAKE_EXPLAIN_REQUIRED] Previous reply was too short or hollow boilerplate without real screen details. " +
            "Read the actual visible content on the current screen and write a substantive 60-180 char summary " +
            "covering the key facts before setting done."

    fun isExplainRequest(userGoal: String): Boolean {
        val normalized = userGoal.trim().lowercase()
        if (normalized.isEmpty()) return false
        return EXPLAIN_INTENT_KEYWORDS.any { normalized.contains(it) }
    }

    fun isHollowExplanation(replyText: String): Boolean {
        val cleaned = replyText.trim().replace(WHITESPACE_REGEX, " ")
        if (cleaned.length < MIN_REAL_EXPLANATION_CHARS) return true

        val lower = cleaned.lowercase()
        val matchedBoilerplate = HOLLOW_BOILERPLATE_PHRASES.any { phrase ->
            lower.contains(phrase)
        }
        if (matchedBoilerplate) {
            var stripped = lower
            for (phrase in HOLLOW_BOILERPLATE_PHRASES) {
                stripped = stripped.replace(phrase, " ")
            }
            val substantiveChars = stripped.replace(PUNCT_REGEX, "").length
            if (substantiveChars < MIN_REAL_EXPLANATION_CHARS) {
                return true
            }
        }
        return false
    }

    fun evaluate(
        userGoal: String,
        replyText: String,
        retryCountAlreadyUsed: Int = 0,
    ): ExplainGuardVerdict {
        if (!isExplainRequest(userGoal)) {
            return ExplainGuardVerdict(shouldRejectDone = false)
        }
        if (retryCountAlreadyUsed >= MAX_EXPLAIN_RETRIES) {
            return ExplainGuardVerdict(shouldRejectDone = false)
        }
        if (!isHollowExplanation(replyText)) {
            return ExplainGuardVerdict(shouldRejectDone = false)
        }
        return ExplainGuardVerdict(
            shouldRejectDone = true,
            reason = "hollow_explain_reply",
            promptBlock = RETRY_PROMPT_BLOCK,
        )
    }
}
