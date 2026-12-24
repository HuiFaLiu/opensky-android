package app.opensky.core

/**
 * Concise visual + spoken delta feedback emitted after a mid-task voice goal patch.
 */
data class DeltaFeedback(
    val islandBadgeText: String,
    val shortSpokenEcho: String,
    val shouldSpeak: Boolean
)

/**
 * Formats [GoalPatchKind] updates into ultra-brief Super Island badges and < 1.5s spoken echoes,
 * while suppressing pure backchannels (acknowledgments that do not change the task goal).
 */
object DeltaFeedbackFormatter {

    private const val MAX_SPOKEN_ECHO_CHARS = 12
    private const val ADD_ECHO_PREFIX = "已加上"
    private const val ADD_BADGE_PREFIX = "已补充："
    private const val MODIFY_ECHO_PREFIX = "已改成"
    private const val MODIFY_BADGE_PREFIX = "已改为："

    private val BACKCHANNELS = setOf(
        "嗯",
        "嗯嗯",
        "好",
        "好的",
        "行",
        "明白",
        "知道了",
        "ok",
        "okay",
        "got it",
        "yeah"
    )

    private val MODIFY_PREFIXES = listOf(
        "换成",
        "改成",
        "改到",
        "换为"
    )

    private val ADD_PREFIXES = listOf(
        "顺便帮我把",
        "顺便帮我",
        "顺便把",
        "顺便",
        "再加个",
        "再加",
        "加上",
        "补充"
    )

    private val TRIM_PUNCTUATION = Regex("""^[\s，。！？、,.!?~～；;：:"'“”‘’]+|[\s，。！？、,.!?~～；;：:"'“”‘’]+$""")

    fun isBackchannel(text: String): Boolean {
        val normalized = text
            .trim()
            .replace(TRIM_PUNCTUATION, "")
            .lowercase()
            .replace(Regex("""\s+"""), " ")
        return normalized.isNotEmpty() && normalized in BACKCHANNELS
    }

    fun format(patchKind: GoalPatchKind, cleanedText: String): DeltaFeedback {
        val trimmed = cleanedText.trim().replace(TRIM_PUNCTUATION, "")
        if (patchKind == GoalPatchKind.NONE || trimmed.isBlank() || isBackchannel(trimmed)) {
            return DeltaFeedback(
                islandBadgeText = "",
                shortSpokenEcho = "",
                shouldSpeak = false
            )
        }

        return when (patchKind) {
            GoalPatchKind.NONE -> DeltaFeedback("", "", shouldSpeak = false)
            GoalPatchKind.CANCEL -> DeltaFeedback(
                islandBadgeText = "已取消",
                shortSpokenEcho = "好的，已取消",
                shouldSpeak = true
            )
            GoalPatchKind.PAUSE -> DeltaFeedback(
                islandBadgeText = "已暂停",
                shortSpokenEcho = "已暂停",
                shouldSpeak = true
            )
            GoalPatchKind.ADD_CONSTRAINT -> {
                val stripped = stripFirstPrefix(trimmed, ADD_PREFIXES)
                if (stripped.isBlank()) {
                    DeltaFeedback("", "", shouldSpeak = false)
                } else {
                    val short = capForPrefix(stripped, ADD_ECHO_PREFIX)
                    DeltaFeedback(
                        islandBadgeText = "$ADD_BADGE_PREFIX$short",
                        shortSpokenEcho = "$ADD_ECHO_PREFIX$short",
                        shouldSpeak = true
                    )
                }
            }
            GoalPatchKind.MODIFY_PARAM,
            GoalPatchKind.REPLACE_TARGET -> {
                val stripped = stripFirstPrefix(trimmed, MODIFY_PREFIXES)
                if (stripped.isBlank()) {
                    DeltaFeedback("", "", shouldSpeak = false)
                } else {
                    val short = capForPrefix(stripped, MODIFY_ECHO_PREFIX)
                    DeltaFeedback(
                        islandBadgeText = "$MODIFY_BADGE_PREFIX$short",
                        shortSpokenEcho = "$MODIFY_ECHO_PREFIX$short",
                        shouldSpeak = true
                    )
                }
            }
        }
    }

    private fun stripFirstPrefix(text: String, prefixes: List<String>): String {
        for (prefix in prefixes) {
            if (text.startsWith(prefix)) {
                return text.removePrefix(prefix).trim().replace(TRIM_PUNCTUATION, "")
            }
        }
        return text
    }

    private fun capForPrefix(body: String, echoPrefix: String): String {
        val maxBody = (MAX_SPOKEN_ECHO_CHARS - echoPrefix.length).coerceAtLeast(1)
        return if (body.length <= maxBody) body else body.take(maxBody)
    }
}
