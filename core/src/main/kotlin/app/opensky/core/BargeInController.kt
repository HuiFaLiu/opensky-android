package app.opensky.core

/**
 * Full-Duplex Barge-In Controller (全双工语音打断与无缝转向控制器).
 *
 * Classifies mid-execution voice utterances so the user can either:
 *  - HARD_STOP: immediately halt the running agent ("停", "取消", "别动", "stop")
 *  - STEER_IN_PLACE: cancel only the in-flight VLM call / pending click and inject a
 *    high-priority steering directive into the active PrefixCacheSession & TaskMemory
 *    without losing prior task state ("等等，别点提交，返回上一页看价格")
 *  - IGNORE: ambient noise / very short filler
 */
object BargeInController {

    enum class Action {
        IGNORE,
        HARD_STOP,
        STEER_IN_PLACE
    }

    data class Decision(
        val action: Action,
        val cleanedDirective: String = "",
        val promptInjection: String = ""
    )

    private val hardStopExact = setOf(
        "停", "停下", "停止", "别动", "算了", "取消", "取消任务", "不要了", "中止", "退出",
        "stop", "cancel", "abort", "halt", "quit", "never mind", "nevermind"
    )

    private val steerLeadPrefixes = listOf(
        "停一下", "等一下", "等等", "别点那个", "不要点那个", "别点了", "不对",
        "wait", "hold on", "actually", "instead"
    )

    fun classifyInterrupt(utterance: String, activeGoal: String = ""): Decision {
        val raw = utterance.trim()
            .trim('，', '。', '！', '？', ',', '.', '!', '?')
            .trim()
        if (raw.isEmpty()) return IGNORE_DECISION

        val lower = raw.lowercase()
        if (lower in hardStopExact) {
            return Decision(
                action = Action.HARD_STOP,
                cleanedDirective = raw,
                promptInjection = ""
            )
        }

        // Pure single-character filler noise (e.g. "嗯", "啊") should not interrupt execution
        if (raw.length < 2) return IGNORE_DECISION

        val hasExplicitSteerCue = steerLeadPrefixes.any { lower.startsWith(it) } ||
            lower.contains("改成") || lower.contains("换成") || lower.contains("别点") ||
            lower.contains("不要点") || lower.contains("往下") || lower.contains("往上") ||
            lower.contains("返回") || lower.contains("换个") || lower.contains("instead") ||
            lower.contains("don't click") || lower.contains("scroll")

        // Any substantive utterance (>= 3 chars or containing an explicit steering cue) steers in place
        if (hasExplicitSteerCue || raw.length >= 3) {
            val goalSuffix = if (activeGoal.isNotBlank()) " (previous goal: ${activeGoal.take(60)})" else ""
            val injection = "[USER_BARGE_IN_STEER: User interrupted mid-execution and said: \"$raw\"$goalSuffix. " +
                "Immediately abort any previous pending click/plan and follow this new instruction on the current screen.]"
            return Decision(
                action = Action.STEER_IN_PLACE,
                cleanedDirective = raw,
                promptInjection = injection
            )
        }

        return IGNORE_DECISION
    }

    private val IGNORE_DECISION = Decision(Action.IGNORE)
}
