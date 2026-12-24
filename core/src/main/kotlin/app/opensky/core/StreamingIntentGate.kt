package app.opensky.core

/**
 * MiniSkydive-inspired Streaming Early-Action Gate (半句提前行动安全闸门).
 *
 * Evaluates incremental partial ASR transcripts while the user is still speaking and
 * dispatches ONLY strictly safe, reversible, zero-side-effect pre-actions once speech
 * has stabilized (>= 300ms).
 *
 * v2.9.0 hardening (B-10):
 *  - Unconditionally blocks negation prefixes ("别", "不要", "不用", "暂停", "取消", "don't", "not")
 *    so negative commands like "别打开微信" or "don't open maps" NEVER trigger speculative dispatch.
 *  - Supports [openAppOnly] = true (used by v2.9 runtime VoiceFocusRouter) to restrict speculative
 *    early-action strictly to reversible OPEN_APP while preserving full backwards compatibility
 *    for existing benchmark suites.
 */
object StreamingIntentGate {

    const val MIN_SPEECH_MS = 300L

    sealed class Decision {
        data class Dispatch(
            val step: ActionStep,
            val dedupKey: String,
            val displayLabel: String
        ) : Decision()

        data class Blocked(val reason: String) : Decision()
        object WaitMore : Decision()
    }

    private val destructiveKeywords = listOf(
        "删除", "删掉", "清空", "卸载", "注销", "格式化",
        "转账", "付款", "支付", "结账", "下单", "购买", "买单",
        "提交", "发送", "发出去", "确认支付", "确认订单", "取消订单",
        "退款", "拉黑", "举报", "退群", "解散",
        "delete", "remove", "uninstall", "pay", "transfer", "checkout",
        "purchase", "submit", "send", "wipe", "format", "cancel order"
    )

    private val negationCues = listOf(
        "别", "不要", "不用", "先别", "别帮我", "暂停", "取消", "算了", "停止",
        "不对", "不是", "换成", "改成", "重说", "错了", "还是",
        "don't", "dont", "do not", "not ", "never ", "stop "
    )

    private val openAppRegexes = listOf(
        Regex("""(?:帮我|请|给我|先|去|马上)?(?:打开|启动|进入|切换到)\s*([\u4e00-\u9fa5A-Za-z0-9_+·]{2,14}?)(?:然后|并|再|查|看|搜|发|买|点|订|找|帮|给|里|里面|一下|，|,|\s|$)"""),
        Regex("""(?i)(?:please\s+)?(?:open|launch|switch\s+to)\s+([A-Za-z0-9_+ ]{2,20}?)(?:\s+(?:and|then|to|for|search|find|send|check)\b|,|$)""")
    )

    private val scrollDownCues = listOf("往下滑", "向下滑", "往下翻", "向下翻", "往后翻", "scroll down", "page down")
    private val scrollUpCues = listOf("往上滑", "向上滑", "往上翻", "向上翻", "往前翻", "scroll up", "page up")
    private val backCues = listOf("返回上一页", "退回上一页", "回到上一页", "go back", "previous page")
    private val recallCues = listOf("刚才那个", "刚刚那个", "回到刚才", "刚才看到的", "what was on screen", "rewind")

    private val appNameStopWords = setOf(
        "一下", "这个", "那个", "页面", "网页", "链接", "菜单", "弹窗", "图片", "文件", "它", "看"
    )

    fun evaluatePartial(
        partialText: String,
        speechDurationMs: Long,
        alreadyDispatchedKeys: Set<String> = emptySet(),
        openAppOnly: Boolean = false
    ): Decision {
        val text = partialText.trim()
        if (text.length < 3 || speechDurationMs < MIN_SPEECH_MS) {
            return Decision.WaitMore
        }

        val lower = text.lowercase()
        val matchedDanger = destructiveKeywords.firstOrNull { lower.contains(it) }
        if (matchedDanger != null) {
            return Decision.Blocked("destructive_cue:$matchedDanger")
        }

        val matchedNegation = negationCues.firstOrNull { lower.contains(it) }
        if (matchedNegation != null) {
            return Decision.Blocked("negation_cue:$matchedNegation")
        }

        // Suppress speculative pre-launch while the clause ends with a dangling connector/verb
        if (AdaptiveEndpointPolicy.findDanglingTail(text) != null) {
            return Decision.WaitMore
        }

        // 1. Safe speculative OPEN_APP when user clearly named an app
        for (rx in openAppRegexes) {
            val m = rx.find(text) ?: continue
            val rawApp = m.groupValues.getOrNull(1)?.trim().orEmpty()
            val cleanedApp = rawApp.trimEnd('的', '吧', '啊', '呀', '呢')
            if (cleanedApp.length >= 2 && cleanedApp !in appNameStopWords) {
                val key = "open_app:${cleanedApp.lowercase()}"
                if (key in alreadyDispatchedKeys) return Decision.WaitMore
                return Decision.Dispatch(
                    step = ActionStep(action = MobileAction.OPEN_APP, text = cleanedApp, reason = "speculative_early_open"),
                    dedupKey = key,
                    displayLabel = "提前打开 $cleanedApp"
                )
            }
        }

        if (openAppOnly) {
            return Decision.WaitMore
        }

        // 2. Safe read-only SCROLL (legacy mode for benchmark compatibility)
        if (scrollDownCues.any { lower.contains(it) }) {
            val key = "scroll:down"
            if (key !in alreadyDispatchedKeys) {
                return Decision.Dispatch(
                    step = ActionStep(action = MobileAction.SCROLL, dy = 600, reason = "speculative_early_scroll"),
                    dedupKey = key,
                    displayLabel = "提前向下滚动"
                )
            }
        }
        if (scrollUpCues.any { lower.contains(it) }) {
            val key = "scroll:up"
            if (key !in alreadyDispatchedKeys) {
                return Decision.Dispatch(
                    step = ActionStep(action = MobileAction.SCROLL, dy = -600, reason = "speculative_early_scroll"),
                    dedupKey = key,
                    displayLabel = "提前向上滚动"
                )
            }
        }

        // 3. Safe navigation BACK
        if (backCues.any { lower.contains(it) }) {
            val key = "system_action:back"
            if (key !in alreadyDispatchedKeys) {
                return Decision.Dispatch(
                    step = ActionStep(action = MobileAction.SYSTEM_ACTION, text = "back", reason = "speculative_early_back"),
                    dedupKey = key,
                    displayLabel = "提前返回上一页"
                )
            }
        }

        // 4. Zero-side-effect visual recall
        if (recallCues.any { lower.contains(it) }) {
            val key = "recall_screen:recent"
            if (key !in alreadyDispatchedKeys) {
                return Decision.Dispatch(
                    step = ActionStep(action = MobileAction.RECALL_SCREEN, text = text, reason = "speculative_early_recall"),
                    dedupKey = key,
                    displayLabel = "提前回溯历史画面"
                )
            }
        }

        return Decision.WaitMore
    }

    /** Formats a compact prompt note so the VLM knows a speculative pre-action already ran during speech. */
    fun formatSpeculativeHint(dispatched: List<ActionStep>): String {
        if (dispatched.isEmpty()) return ""
        val desc = dispatched.joinToString("; ") { step ->
            when (step.action) {
                MobileAction.OPEN_APP -> "OPEN_APP(${step.text.orEmpty()})"
                MobileAction.SCROLL -> "SCROLL(dy=${step.dy ?: 0})"
                MobileAction.SYSTEM_ACTION -> "SYSTEM_ACTION(${step.text.orEmpty()})"
                MobileAction.RECALL_SCREEN -> "RECALL_SCREEN"
                else -> step.action.wire
            }
        }
        return "[SPECULATIVE_EARLY_ACTION_DONE: $desc already executed while user was speaking; continue directly from the current screen without repeating it.]"
    }
}
