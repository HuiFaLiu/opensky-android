package app.opensky.core

/**
 * Full-Duplex Barge-In Controller (全双工语音打断与无缝转向控制器).
 *
 * v2.9.0 hardening (B-10):
 *  - Removed unconditional `raw.length >= 3` steering that caused ambient 3-character chatter
 *    ("吃饭了", "对对对", TV background speech) to cancel in-flight VLM calls.
 *  - Requires either:
 *      1) Hard-stop command with sufficient SNR (default >= 10 dB), OR
 *      2) Explicit wake prefix ("Sora...") OR strong steering control cue ("等等/停一下/改成/换成/别点/返回/scroll/instead...")
 *         with sufficient SNR.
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

    private val steerContainsCues = listOf(
        "改成", "换成", "换个", "换一个", "换一下", "别点", "不要点", "往下", "往上", "返回",
        "instead", "don't click", "scroll", "go back"
    )

    fun classifyInterrupt(
        utterance: String,
        activeGoal: String = "",
        snrDb: Float = 15f,
        wakePrefix: String = "Sora",
        minControlSnrDb: Float = 10f
    ): Decision {
        val raw = utterance.trim()
            .trim('，', '。', '！', '？', ',', '.', '!', '?')
            .trim()
        if (raw.isEmpty()) return IGNORE_DECISION

        val lower = raw.lowercase()
        if (lower in hardStopExact) {
            if (snrDb < minControlSnrDb) return IGNORE_DECISION
            return Decision(
                action = Action.HARD_STOP,
                cleanedDirective = raw,
                promptInjection = ""
            )
        }

        if (raw.length < 2) return IGNORE_DECISION

        val wakeLower = wakePrefix.trim().lowercase()
        val hasWakePrefix = wakeLower.isNotEmpty() && lower.startsWith(wakeLower)
        val hasExplicitSteerCue = steerLeadPrefixes.any { lower.startsWith(it) } ||
            steerContainsCues.any { lower.contains(it) }

        if (hasWakePrefix || (hasExplicitSteerCue && snrDb >= minControlSnrDb)) {
            val cleaned = if (hasWakePrefix) {
                raw.drop(wakePrefix.trim().length).trimStart('，', ',', ' ', '：', ':', '。')
            } else {
                raw
            }
            if (cleaned.length < 2) return IGNORE_DECISION
            val goalSuffix = if (activeGoal.isNotBlank()) " (previous goal: ${activeGoal.take(60)})" else ""
            val injection = "[USER_BARGE_IN_STEER: User interrupted mid-execution and said: \"$cleaned\"$goalSuffix. " +
                "Immediately abort any previous pending click/plan and follow this new instruction on the current screen.]"
            return Decision(
                action = Action.STEER_IN_PLACE,
                cleanedDirective = cleaned,
                promptInjection = injection
            )
        }

        return IGNORE_DECISION
    }

    private val IGNORE_DECISION = Decision(Action.IGNORE)
}
