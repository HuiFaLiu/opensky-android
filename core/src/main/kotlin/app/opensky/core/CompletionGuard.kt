package app.opensky.core

/**
 * Two-stage Task Completion Verification Gate ("Completion Guard / Reflector"),
 * grounded in AndroidReality (2026), StepReflect (2026), MobileUse (NeurIPS 2025),
 * and UI-Venus-1.5 (2026) failure taxonomies for premature termination.
 *
 * Intercepts high-risk premature `done` emissions (e.g., Turn-1 unacted done on an
 * action goal, done right after dismissing a popup/ad, done after a silent no-op /
 * failed step, done after only 1 action on a multi-step goal, unfinished `plan_status`
 * checkpoint, or generic done lacking visible screen evidence) and forces a bounded
 * re-verification pass on a fresh screenshot before allowing termination.
 */
enum class PrematureDoneReason(val labelZh: String) {
    TURN_1_UNACTED("尚未执行任何操作就宣告完成"),
    POST_DISTRACTION_DONE("刚关闭弹窗/广告就误判原任务完成"),
    STAGNANT_BEFORE_DONE("上一步失败或界面无变化却宣告完成"),
    MULTI_STEP_TOO_EARLY("多步复合任务仅执行了初步操作"),
    UNFINISHED_PLAN_STATUS("进度检查点仍显示有未完成子目标"),
    MISSING_EVIDENCE("未提供当前屏幕可见的完成证据")
}

sealed interface CompletionDecision {
    object Accept : CompletionDecision
    data class RejectAndVerify(
        val reason: PrematureDoneReason,
        val verificationPrompt: String
    ) : CompletionDecision
}

data class CompletionCheckInput(
    val goal: String,
    val executedActionsCount: Int,
    val lastActionSummary: String = "",
    val lastTurnFailed: Boolean = false,
    val stagnantStreak: Int = 0,
    val unexpectedAppExit: Boolean = false,
    val loopDetected: Boolean = false,
    val planStatus: String = "",
    val spokenReply: String = "",
    val evidence: String = "",
    val currentPkg: String = "",
    val currentUiFp: Long = 0L
)

class CompletionGuard(
    private val maxChallenges: Int = 2
) {
    private var challengeCount: Int = 0
    private var lastChallengedScreenKey: String? = null

    fun reset() {
        challengeCount = 0
        lastChallengedScreenKey = null
    }

    /** Clears same-screen confirmation memo once the agent executes a new action. */
    fun onActionExecuted() {
        lastChallengedScreenKey = null
    }

    fun evaluate(input: CompletionCheckInput): CompletionDecision {
        // Hard anti-loop ceiling: never trap a task in endless done-rejection loops
        if (challengeCount >= maxChallenges) return CompletionDecision.Accept

        val screenKey = "${input.currentPkg}|${input.currentUiFp}"
        // If we already challenged this exact screen state and the model re-inspected & still insists done
        // with non-empty evidence or concrete reply, accept cleanly.
        if (lastChallengedScreenKey == screenKey &&
            (input.evidence.isNotBlank() || !isGenericReply(input.spokenReply))
        ) {
            return CompletionDecision.Accept
        }

        val reason = detectPrematureReason(input) ?: return CompletionDecision.Accept

        challengeCount++
        lastChallengedScreenKey = screenKey
        val prompt = buildVerificationPrompt(reason, input)
        return CompletionDecision.RejectAndVerify(reason, prompt)
    }

    private fun detectPrematureReason(input: CompletionCheckInput): PrematureDoneReason? {
        // 1. Silent action failure / stagnant screen / crash / loop before done
        if (input.lastTurnFailed || input.stagnantStreak >= 1 || input.unexpectedAppExit || input.loopDetected) {
            return PrematureDoneReason.STAGNANT_BEFORE_DONE
        }

        // 2. Just dismissed a popup/ad/permission sheet (AndroidReality Mode 3)
        if (input.executedActionsCount > 0 && isDistractionDismissal(input.lastActionSummary)) {
            return PrematureDoneReason.POST_DISTRACTION_DONE
        }

        // 3. Plan status explicitly indicates remaining subgoals (e.g. "1/3 done -> next")
        if (hasUnfinishedPlanStatus(input.planStatus)) {
            return PrematureDoneReason.UNFINISHED_PLAN_STATUS
        }

        // 4. Turn-1 unacted done on a goal that clearly requires operating the device
        if (input.executedActionsCount == 0 && !isPureReadScreenGoal(input.goal) && hasActionIntent(input.goal)) {
            return PrematureDoneReason.TURN_1_UNACTED
        }

        // 5. Multi-step compound goal finished after <= 1 action (e.g. only opened app or typed without submitting)
        if (input.executedActionsCount <= 1 && isCompoundMultiStepGoal(input.goal)) {
            return PrematureDoneReason.MULTI_STEP_TOO_EARLY
        }

        // 6. Generic done with no concrete visible screen evidence
        if (input.evidence.isBlank() && isGenericReply(input.spokenReply)) {
            return PrematureDoneReason.MISSING_EVIDENCE
        }

        return null
    }

    private fun buildVerificationPrompt(reason: PrematureDoneReason, input: CompletionCheckInput): String =
        buildString {
            append("COMPLETION CHECK INTERCEPTED (").append(reason.name).append(": ").append(reason.labelZh).append("). ")
            append("Do NOT assume the task is done. Re-examine the CURRENT screenshot against EVERY requirement in Goal=\"")
            append(input.goal.take(120)).append("\". ")
            when (reason) {
                PrematureDoneReason.TURN_1_UNACTED ->
                    append("You have executed 0 actions so far. Execute the first UI action now unless the exact requested final result is already visibly displayed on screen.")
                PrematureDoneReason.POST_DISTRACTION_DONE ->
                    append("Your last step only dismissed a popup/ad/dialog (").append(input.lastActionSummary.take(40))
                        .append("). Continue executing the original user goal now.")
                PrematureDoneReason.STAGNANT_BEFORE_DONE ->
                    append("Your previous step failed or left the screen unchanged. Verify whether the action actually took effect; if not, retry with a different control or coordinate.")
                PrematureDoneReason.MULTI_STEP_TOO_EARLY ->
                    append("This is a multi-step goal and only ").append(input.executedActionsCount)
                        .append(" action(s) have run. Check if you still need to search, submit, select, or confirm.")
                PrematureDoneReason.UNFINISHED_PLAN_STATUS ->
                    append("Your own plan_status (").append(input.planStatus.take(60))
                        .append(") still lists unfinished subgoals. Finish them before calling done.")
                PrematureDoneReason.MISSING_EVIDENCE ->
                    append("If the goal is truly 100% complete on this screen, call done again AND fill `evidence` quoting the exact visible text/state on screen proving completion; otherwise execute the next step.")
            }
        }

    companion object {
        private val PURE_READ_CUES = listOf(
            "看看屏幕上", "屏幕上是", "屏幕上写", "当前页面", "这页写", "帮我看一下", "帮我看看",
            "读一下", "总结当前", "识别屏幕", "what is on", "read the screen", "summarize this screen"
        )
        private val ACTION_INTENT_CUES = listOf(
            "打开", "进入", "启动", "搜索", "搜一下", "查一下", "查找", "发消息", "发给", "发送",
            "点击", "开启", "关闭", "切换", "设置", "修改", "改成", "调成", "下单", "购买", "买",
            "点外卖", "预约", "播放", "放一首", "下载", "删除", "清空", "创建", "新建", "添加",
            "收藏", "点赞", "评论", "转发", "分享", "关注", "取消关注", "登录", "退出", "导航", "打车",
            "open ", "search ", "send ", "click ", "tap ", "turn on", "turn off", "enable ", "disable ",
            "buy ", "order ", "play ", "create ", "delete ", "set ", "navigate "
        )
        private val COMPOUND_CUES = listOf(
            "然后", "并且", "接着", "再去", "并把", "并点", "并选", "并搜", "并发送", "并按",
            "搜索", "搜一下", "发给", "发送给", "下单", "购买", "预约", "改成", "设置成", "调成",
            "导航到", "打车去", "买一张", "订一个", "点一份",
            " and then ", " then ", " search for ", " send to ", " order ", " sort by "
        )
        private val DISTRACTION_CUES = listOf(
            "跳过", "我知道了", "知道了", "暂不更新", "以后再说", "稍后再说", "下次再说",
            "不再提示", "关闭广告", "仅在使用中允许", "始终允许", "允许", "拒绝", "同意并继续",
            "skip", "dismiss", "close ad", "not now", "later", "allow", "got it"
        )
        private val GENERIC_REPLIES = setOf(
            "", "已完成", "完成", "好的", "好了", "搞定", "已搞定", "任务完成", "已经完成",
            "done", "completed", "ok", "finished", "all done", "task completed"
        )
        private val PROGRESS_FRACTION_REGEX = Regex("""\b(\d+)\s*/\s*(\d+)\b""")
        private val UNFINISHED_STATUS_CUES = listOf("-> next", "下一步", "待完成", "还差", "remaining", "pending", "todo")

        internal fun isPureReadScreenGoal(goal: String): Boolean {
            val g = goal.lowercase().trim()
            return PURE_READ_CUES.any { g.contains(it) } && !COMPOUND_CUES.any { g.contains(it) }
        }

        internal fun hasActionIntent(goal: String): Boolean {
            val g = goal.lowercase().trim()
            return ACTION_INTENT_CUES.any { g.contains(it) }
        }

        internal fun isCompoundMultiStepGoal(goal: String): Boolean {
            val g = goal.lowercase().trim()
            if (COMPOUND_CUES.any { g.contains(it) }) return true
            val clauseCount = g.split('，', ',', '、', '；', ';', '。').count { it.trim().length >= 3 }
            return clauseCount >= 2 && g.length >= 12
        }

        internal fun isDistractionDismissal(lastActionSummary: String): Boolean {
            val s = lastActionSummary.lowercase().trim()
            if (s.isEmpty()) return false
            return DISTRACTION_CUES.any { s.contains(it) }
        }

        internal fun hasUnfinishedPlanStatus(planStatus: String): Boolean {
            val p = planStatus.lowercase().trim()
            if (p.isEmpty()) return false
            val m = PROGRESS_FRACTION_REGEX.find(p)
            if (m != null) {
                val cur = m.groupValues[1].toIntOrNull() ?: 0
                val total = m.groupValues[2].toIntOrNull() ?: 0
                if (total > 1 && cur < total) return true
            }
            return UNFINISHED_STATUS_CUES.any { p.contains(it) }
        }

        internal fun isGenericReply(reply: String): Boolean {
            val norm = reply.trim().lowercase().trimEnd('。', '.', '!', '！', '~')
            return norm in GENERIC_REPLIES || norm.length <= 4
        }
    }
}
