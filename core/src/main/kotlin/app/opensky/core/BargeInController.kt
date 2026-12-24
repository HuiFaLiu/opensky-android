package app.opensky.core

enum class GoalPatchKind {
    ADD_CONSTRAINT,
    MODIFY_PARAM,
    REPLACE_TARGET,
    CANCEL,
    PAUSE,
    NONE
}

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
 *
 * v4.6.0 steering & goal patching:
 *  - Expanded steering cues for mid-task constraint additions and parameter edits
 *    ("顺便", "备注", "加上", "改到", "去公司", etc.).
 *  - Added self-repair clause stripping ("热拿铁……不对换成冰美式" -> "换成冰美式",
 *    "7点，不是，改到7点半" -> "改到7点半").
 *  - Added `GoalPatchKind` and `cleanedText` to `Decision` with backward-compatible defaults.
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
        val promptInjection: String = "",
        val patchKind: GoalPatchKind = GoalPatchKind.NONE,
        val cleanedText: String = ""
    )

    private val hardStopExact = setOf(
        "停", "停下", "停止", "别动", "算了", "取消", "取消任务", "不要了", "中止", "退出",
        "stop", "cancel", "abort", "halt", "quit", "never mind", "nevermind"
    )

    private val steerLeadPrefixes = listOf(
        "停一下", "等一下", "等等", "别点那个", "不要点那个", "别点了", "不对",
        "顺便", "备注", "加上", "再加", "改到", "改为", "改成", "换成", "去公司", "去家里",
        "wait", "hold on", "actually", "instead"
    )

    private val steerContainsCues = listOf(
        "改成", "改到", "改为", "换成", "换个", "换一个", "换一下", "别点", "不要点",
        "往下", "往上", "返回",
        "顺便", "备注", "加上", "再加", "少冰", "去冰", "半糖", "无糖", "不要葱", "不要辣",
        "去公司", "去家里", "送到",
        "instead", "don't click", "scroll", "go back"
    )

    private val pausePrefixes = listOf(
        "停一下", "等一下", "等等", "暂停", "先别动",
        "wait", "hold on", "pause"
    )

    private val replaceTargetCues = listOf(
        "换成", "换个", "换一个", "换一下", "改搜", "搜别的", "不要这个",
        "replace with", "switch to", "instead"
    )

    private val modifyParamCues = listOf(
        "改成", "改到", "改为", "调到", "设置成", "设为", "去公司", "去家里", "送到", "发到",
        "改地址", "改时间", "change to", "move to"
    )

    private val addConstraintCues = listOf(
        "顺便", "备注", "不要葱", "不要辣", "少冰", "去冰", "半糖", "无糖",
        "多加", "加上", "再加上", "还要", "再加", "多点", "记得", "别放", "不放", "不要放",
        "别点", "不要点", "也加", "另外", "顺手",
        "add ", "also ", "no ice", "less sugar", "note"
    )

    // Strong unambiguous self-repair markers: allow direct concatenation after marker (e.g., "热拿铁……不对换成冰美式").
    private val strongRepairRegex = Regex(
        """(?:^|[，,。！!？?…\.、\s]+)(?:不对|说错了|我是说|重说|准确说|no wait|scratch that|i mean)(?:[，,。！!？?…\.、\s]*)""",
        RegexOption.IGNORE_CASE
    )

    // Ambiguous marker "不是": require punctuation/ellipsis/whitespace after it so words like "是不是" aren't split.
    private val delimitedNotRepairRegex = Regex(
        """(?:^|[，,。！!？?…\.、\s]+)不是[，,。！!？?…\.、\s]+"""
    )

    private val leadingPunctuation = charArrayOf('，', ',', ' ', '：', ':', '。', '…', '.', '、', '！', '!', '？', '?')

    /**
     * Strips negated pre-repair clauses from utterances such as:
     * - "热拿铁……不对换成冰美式" -> "换成冰美式"
     * - "7点，不是，改到7点半" -> "改到7点半"
     */
    fun stripSelfRepairClause(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""

        var bestEnd = -1
        for (regex in listOf(strongRepairRegex, delimitedNotRepairRegex)) {
            regex.findAll(trimmed).forEach { match ->
                if (match.range.first >= 0 && match.range.last + 1 > bestEnd) {
                    val candidate = trimmed.substring(match.range.last + 1).trimStart(*leadingPunctuation).trim()
                    if (candidate.isNotEmpty()) {
                        bestEnd = match.range.last + 1
                    }
                }
            }
        }
        return if (bestEnd > 0) {
            trimmed.substring(bestEnd).trimStart(*leadingPunctuation).trim()
        } else {
            trimmed
        }
    }

    private fun inferPatchKind(cleaned: String): GoalPatchKind {
        val lower = cleaned.lowercase()
        val matchedPausePrefix = pausePrefixes.firstOrNull { lower.startsWith(it) }
        val remainder = if (matchedPausePrefix != null) {
            cleaned.drop(matchedPausePrefix.length).trimStart(*leadingPunctuation).trim()
        } else {
            cleaned
        }
        if (matchedPausePrefix != null && remainder.length < 2) {
            return GoalPatchKind.PAUSE
        }

        val check = remainder.lowercase()
        if (replaceTargetCues.any { check.contains(it) }) return GoalPatchKind.REPLACE_TARGET
        if (modifyParamCues.any { check.contains(it) }) return GoalPatchKind.MODIFY_PARAM
        if (addConstraintCues.any { check.contains(it) }) return GoalPatchKind.ADD_CONSTRAINT
        if (listOf("搜", "打开", "买", "订", "找").any { check.contains(it) }) {
            return GoalPatchKind.REPLACE_TARGET
        }
        return GoalPatchKind.MODIFY_PARAM
    }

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
                promptInjection = "",
                patchKind = GoalPatchKind.CANCEL,
                cleanedText = raw
            )
        }

        if (raw.length < 2) return IGNORE_DECISION

        val wakeLower = wakePrefix.trim().lowercase()
        val hasWakePrefix = wakeLower.isNotEmpty() && lower.startsWith(wakeLower)
        val hasExplicitSteerCue = steerLeadPrefixes.any { lower.startsWith(it) } ||
            steerContainsCues.any { lower.contains(it) }

        if (hasWakePrefix || (hasExplicitSteerCue && snrDb >= minControlSnrDb)) {
            val withoutWake = if (hasWakePrefix) {
                raw.drop(wakePrefix.trim().length).trimStart(*leadingPunctuation)
            } else {
                raw
            }
            val cleaned = stripSelfRepairClause(withoutWake)
            if (cleaned.length < 2) return IGNORE_DECISION
            val patchKind = inferPatchKind(cleaned)
            val goalSuffix = if (activeGoal.isNotBlank()) " (previous goal: ${activeGoal.take(60)})" else ""
            val injection = "[USER_BARGE_IN_STEER: User interrupted mid-execution and said: \"$cleaned\"$goalSuffix. " +
                "Immediately abort any previous pending click/plan and follow this new instruction on the current screen.]"
            return Decision(
                action = Action.STEER_IN_PLACE,
                cleanedDirective = cleaned,
                promptInjection = injection,
                patchKind = patchKind,
                cleanedText = cleaned
            )
        }

        return IGNORE_DECISION
    }

    private val IGNORE_DECISION = Decision(Action.IGNORE)
}
