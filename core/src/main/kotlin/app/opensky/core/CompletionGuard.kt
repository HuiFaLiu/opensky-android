package app.opensky.core

/**
 * Two-stage Task Completion Verification Gate ("Completion Guard / Reflector"),
 * grounded in AndroidReality (2026), StepReflect (2026), MobileUse (NeurIPS 2025),
 * MiniSkydive (2026), and Qwen-UI-Agent (2026) failure taxonomies for premature termination.
 *
 * Intercepts high-risk premature `done` emissions (e.g., Turn-1 unacted done on an
 * action/query goal, done right after dismissing a popup/ad, done after a silent no-op /
 * failed step, done after only 1 action on a multi-step goal, missing target app in a
 * cross-app goal, unsubmitted post-TYPE done, unfinished `plan_status` checkpoint,
 * missing answer value on query/calc goals, or generic done lacking visible screen evidence)
 * and forces a bounded re-verification pass on a fresh screenshot before allowing termination.
 */
enum class PrematureDoneReason(val labelZh: String) {
    TURN_1_UNACTED("尚未执行任何操作就宣告完成"),
    POST_DISTRACTION_DONE("刚关闭弹窗/广告就误判原任务完成"),
    STAGNANT_BEFORE_DONE("上一步失败或界面无变化却宣告完成"),
    MULTI_STEP_TOO_EARLY("多步复合任务仅执行了初步操作"),
    MISSING_TARGET_APP("目标应用尚未打开或未进入"),
    POST_TYPE_UNSUBMITTED("仅输入文本尚未发送或保存"),
    UNFINISHED_PLAN_STATUS("进度检查点仍显示有未完成子目标"),
    MISSING_EVIDENCE("未提供当前屏幕可见的完成证据"),
    MISSING_ANSWER_ENTITY("查询/计算任务未报出具体数值或结论"),
    MISSING_SCREENSHOT("任务要求截图，但尚未执行截屏操作")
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
    val currentUiFp: Long = 0L,
    val visiblePageText: String = "",
    val visitedPackages: Set<String> = emptySet(),
    val memoryNotes: List<String> = emptyList(),
    val lastExecutedAction: MobileAction? = null,
    val screenshotTaken: Boolean = false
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
        val screenKey = "${input.currentPkg}|${input.currentUiFp}"
        val missingTargetApp = findMissingTargetAppLabel(input) != null
        val postTypeUnsubmitted = isPostTypeUnsubmitted(input)
        val missingScreenshot = isMissingRequiredScreenshot(input)
        val hasHardStructuralGap = missingTargetApp || postTypeUnsubmitted || missingScreenshot
        // Hard anti-loop ceiling: soft checks stop at maxChallenges, while hard structural gaps get up to 4 checks
        val effectiveLimit = if (hasHardStructuralGap) maxOf(maxChallenges, 4) else maxChallenges
        if (challengeCount >= effectiveLimit) return CompletionDecision.Accept

        // If we already challenged this exact screen state and the model re-inspected & still insists done
        // with non-empty evidence or concrete reply, accept cleanly — EXCEPT when a hard structural
        // requirement (missing target app, unsubmitted type, or missing query answer entity) is still unmet.
        val answerMissing = isQueryOrCalcGoal(input.goal) &&
            !hasSufficientAnswerForGoal(input.goal, input.spokenReply, input.evidence)
        if (lastChallengedScreenKey == screenKey &&
            (input.evidence.isNotBlank() || !isGenericReply(input.spokenReply)) &&
            !missingTargetApp &&
            !postTypeUnsubmitted &&
            !missingScreenshot &&
            !answerMissing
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

        // 6. Goal explicitly asks for a screenshot but no screenshot= memory note exists yet
        if (isMissingRequiredScreenshot(input)) {
            return PrematureDoneReason.MISSING_SCREENSHOT
        }

        // 6b. Cross-app / named-app goal finished without ever visiting the required target app
        if (findMissingTargetAppLabel(input) != null) {
            return PrematureDoneReason.MISSING_TARGET_APP
        }

        // 7. Last action was TYPE without submit/send/save on a goal requiring submission
        if (isPostTypeUnsubmitted(input)) {
            return PrematureDoneReason.POST_TYPE_UNSUBMITTED
        }

        // 8. Query/calculation goal must state concrete observed value/status (and cover multi-entity asks)
        if (isQueryOrCalcGoal(input.goal) && !hasSufficientAnswerForGoal(input.goal, input.spokenReply, input.evidence)) {
            return PrematureDoneReason.MISSING_ANSWER_ENTITY
        }

        // 9. Generic done with no concrete visible screen evidence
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
                PrematureDoneReason.MISSING_TARGET_APP -> {
                    val missing = findMissingTargetAppLabel(input) ?: "target app"
                    append("The goal requires operating「").append(missing)
                        .append("」, but neither visitedPackages nor currentPkg (").append(input.currentPkg.ifBlank { "unknown" })
                        .append(") matches it yet. Open「").append(missing).append("」and complete the remaining steps.")
                }
                PrematureDoneReason.POST_TYPE_UNSUBMITTED ->
                    append("Your last step only typed text (").append(input.lastActionSummary.take(40))
                        .append(") without clicking Send/Search/Save/Confirm. Verify whether you still need to submit or save.")
                PrematureDoneReason.UNFINISHED_PLAN_STATUS ->
                    append("Your own plan_status (").append(input.planStatus.take(60))
                        .append(") still lists unfinished subgoals. Finish them before calling done.")
                PrematureDoneReason.MISSING_EVIDENCE ->
                    append("If the goal is truly 100% complete on this screen, call done again AND fill `evidence` quoting the exact visible text/state on screen proving completion; otherwise execute the next step.")
                PrematureDoneReason.MISSING_SCREENSHOT ->
                    append("The goal explicitly asks to take a screenshot, but no screenshot has been saved yet. Call system_action(\"take_screenshot\") on the target result screen first, then complete any remaining steps (such as inserting into Notes) before calling done.")
                PrematureDoneReason.MISSING_ANSWER_ENTITY ->
                    append("This is a query/calculation goal, but your reply (\"").append(input.spokenReply.take(40))
                        .append("\") omits the actual result value. Read the CURRENT screenshot and call done with `text` directly stating the exact observed number, unit, or status value (e.g., \"60 Hz\" or \"4,608\").")
            }
        }

    companion object {

        private val SCREENSHOT_INTENT_REGEX = Regex("(截图|截屏|screenshot|screen\\s*capture)", RegexOption.IGNORE_CASE)
        private val SCREENSHOT_NEGATION_REGEX = Regex("(不用|不要|无需|不需要|别)(截图|截屏)", RegexOption.IGNORE_CASE)

        fun isMissingRequiredScreenshot(input: CompletionCheckInput): Boolean {
            if (!SCREENSHOT_INTENT_REGEX.containsMatchIn(input.goal)) return false
            if (SCREENSHOT_NEGATION_REGEX.containsMatchIn(input.goal)) return false
            if (input.screenshotTaken) return false
            return input.memoryNotes.none { it.startsWith("screenshot=", ignoreCase = true) }
        }
        private val PURE_READ_CUES = listOf(
            "看看屏幕上", "屏幕上是", "屏幕上写", "当前页面", "这页写", "帮我看一下", "帮我看看",
            "读一下", "总结当前", "识别屏幕", "what is on", "read the screen", "summarize this screen"
        )
        private val ACTION_INTENT_CUES = listOf(
            "打开", "进入", "启动", "搜索", "搜一下", "查一下", "查下", "查看", "查询", "查找",
            "算一下", "算出", "计算", "写入", "记到", "粘贴", "保存", "发消息", "发给", "发送",
            "点击", "开启", "关闭", "切换", "设置", "修改", "改成", "调成", "下单", "购买", "买",
            "点外卖", "预约", "播放", "放一首", "下载", "删除", "清空", "创建", "新建", "添加",
            "收藏", "点赞", "评论", "转发", "分享", "关注", "取消关注", "登录", "退出", "导航", "打车",
            "open ", "search ", "check ", "calculate", "compute", "send ", "click ", "tap ",
            "turn on", "turn off", "enable ", "disable ", "buy ", "order ", "play ", "create ",
            "delete ", "set ", "navigate "
        )
        private val COMPOUND_CUES = listOf(
            "然后", "并且", "接着", "再去", "并把", "并点", "并选", "并搜", "并发送", "并按",
            "写入", "记到", "粘贴到", "存到", "并写入", "并保存",
            "搜索", "搜一下", "发给", "发送给", "下单", "购买", "预约", "改成", "设置成", "调成",
            "导航到", "打车去", "买一张", "订一个", "点一份",
            " and then ", " then ", " search for ", " send to ", " order ", " sort by "
        )
        private val DISTRACTION_CUES = listOf(
            "跳过", "我知道了", "知道了", "暂不更新", "以后再说", "稍后再说", "下次再说",
            "不再提示", "关闭广告", "仅在使用中允许", "始终允许", "同意并继续",
            "skip", "dismiss", "close ad", "not now", "got it"
        )
        private val GENERIC_REPLIES = setOf(
            "", "已完成", "完成", "好的", "好了", "搞定", "已搞定", "任务完成", "已经完成",
            "done", "completed", "ok", "finished", "all done", "task completed"
        )
        private val PROGRESS_FRACTION_REGEX = Regex("""(?<!\d{2,4}[-/])\b(\d{1,2})\s*/\s*(\d{1,2})\b""")
        private val PROGRESS_CONTEXT_CUES = listOf("done", "step", "task", "步", "完成", "项", "进度")
        private val UNFINISHED_STATUS_CUES = listOf("-> next", "下一步", "待完成", "还差", "remaining", "pending", "todo")

        private data class TargetAppSpec(
            val label: String,
            val goalCues: List<String>,
            val pkgSubstrings: List<String>
        )

        private val TARGET_APP_SPECS = listOf(
            TargetAppSpec("备忘录/笔记", listOf("备忘录", "小米笔记", "便签", "记事本", "笔记", "notes", "memo"), listOf("notes", ".note.", "notepad", "memo", "keep", "evernote", "notion")),
            TargetAppSpec("计算器", listOf("计算器", "calculator"), listOf("calc")),
            TargetAppSpec("微信", listOf("微信", "wechat"), listOf("tencent.mm")),
            TargetAppSpec("设置", listOf("打开设置", "系统设置", "进设置", "去设置", "open settings"), listOf("settings")),
            TargetAppSpec("浏览器", listOf("浏览器", "edge", "chrome"), listOf("browser", "emmx", "chrome", "firefox", "quark", "ucmobile")),
            TargetAppSpec("时钟/闹钟", listOf("闹钟", "时钟", "clock"), listOf("clock")),
            TargetAppSpec("短信", listOf("短信", "messages"), listOf("mms", "messaging")),
            TargetAppSpec("相册", listOf("相册", "图库", "gallery", "photos"), listOf("gallery", "photos", "album")),
            TargetAppSpec("京东", listOf("京东", "jd"), listOf("jingdong", ".jd.")),
            TargetAppSpec("淘宝", listOf("淘宝", "taobao"), listOf("taobao")),
            TargetAppSpec("拼多多", listOf("拼多多", "pinduoduo"), listOf("xunmeng.pinduoduo")),
            TargetAppSpec("美团", listOf("美团", "meituan"), listOf("sankuai.meituan")),
            TargetAppSpec("抖音", listOf("抖音", "douyin"), listOf("ss.android.ugc.aweme")),
            TargetAppSpec("B站", listOf("b站", "哔哩哔哩", "bilibili"), listOf("bilibili", "tv.danmaku.bili", "danmaku.bili"))
        )

        private val COMMIT_VERBS = listOf(
            "发送", "发给", "发消息", "搜索", "搜一下", "保存", "发布", "评论", "提交", "下单", "确认",
            "send ", "search ", "save ", "submit", "post "
        )
        private val DRAFT_NEGATION_CUES = listOf(
            "不要发送", "别发送", "暂不发送", "只输入", "草稿", "don't send", "do not send", "draft only"
        )
        private val SUBMITTED_SUMMARY_CUES = listOf(
            "提交", "回车", "enter", "submit", "发送", "搜索", "保存"
        )

        internal fun findMissingTargetAppLabel(input: CompletionCheckInput): String? {
            if (input.executedActionsCount <= 0) return null
            val seenPkgs = buildSet {
                input.visitedPackages.forEach { if (it.isNotBlank()) add(it.lowercase()) }
                if (input.currentPkg.isNotBlank()) add(input.currentPkg.lowercase())
            }
            if (seenPkgs.isEmpty()) return null
            val g = input.goal.lowercase().trim()
            for (spec in TARGET_APP_SPECS) {
                if (spec.goalCues.any { g.contains(it) }) {
                    val matched = seenPkgs.any { pkg -> spec.pkgSubstrings.any { pkg.contains(it) } }
                    if (!matched) return spec.label
                }
            }
            return null
        }

        internal fun isPostTypeUnsubmitted(input: CompletionCheckInput): Boolean {
            if (input.lastExecutedAction != MobileAction.TYPE) return false
            val g = input.goal.lowercase().trim()
            if (DRAFT_NEGATION_CUES.any { g.contains(it) }) return false
            if (!COMMIT_VERBS.any { g.contains(it) }) return false
            val summary = input.lastActionSummary.lowercase()
            if (SUBMITTED_SUMMARY_CUES.any { summary.contains(it) }) return false
            return true
        }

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
                val looksLikeCalendarDate = cur in 1..12 && total in 13..31 &&
                    PROGRESS_CONTEXT_CUES.none { p.contains(it) }
                if (!looksLikeCalendarDate && total > 1 && cur < total) return true
            }
            return UNFINISHED_STATUS_CUES.any { p.contains(it) }
        }

        private val QUERY_VERB_CUES = listOf(
            "查看", "告诉我", "多少", "是什么", "几个", "几号", "几点", "算出", "算一下", "计算",
            "乘以", "除以", "加上", "减去", "查询", "查一下", "查下", "确认一下", "对比", "比较",
            "how much", "what is", "calculate", "compute", "tell me", "check ", "compare "
        )
        private val QUERY_METRIC_NOUNS = listOf(
            "结果", "剩余", "可用", "存储", "内存", "系统版本", "刷新率", "电量", "价格", "余额", "版本号", "型号"
        )
        private val PURE_MUTATION_VERBS = listOf(
            "清理", "清除", "释放", "排序", "调高", "调低", "修改", "更改", "关闭", "开启", "打开"
        )
        private val ANSWER_VALUE_REGEX = Regex(
            """(?:[¥￥$]\s*)?\d+(?:[.,:/]\d+)*(?:\s*(?:hz|ghz|mhz|fps|tb|gb|mb|kb|%|ms|s|px|dpi|nit|nits|db|mbps|gbps|km|cm|kg|min|hr|秒|分钟|分|小时|天|条|个|次|页|万|亿|元|块|°c|℃|度|mah|w|v|赫兹|毫安时))?|[零一二三四五六七八九十百千万亿两半]+\s*(?:元|块|点|小时|分钟|条|个|次|赫兹|度)""",
            RegexOption.IGNORE_CASE
        )
        private val STATUS_VALUE_CUES = listOf(
            "已开启", "已关闭", "开启", "关闭", "未连接", "已连接", "支持", "不支持",
            "没有", "暂无", "未发现", "无未读", "已是最新", "无更新", "已静音", "已断开",
            "未安装", "正常", "充足", "免费",
            "enabled", "disabled", "connected", "disconnected", "no unread", "none",
            "up to date", "muted"
        )
        private val SHORT_ASCII_STATUS_REGEX = Regex("""\b(on|off|yes|no)\b""", RegexOption.IGNORE_CASE)

        private fun hasStatusValueCue(lower: String): Boolean =
            STATUS_VALUE_CUES.any { lower == it || lower.contains(it) } ||
                SHORT_ASCII_STATUS_REGEX.containsMatchIn(lower)
        private val VAGUE_LOCATION_ONLY_REGEX = Regex("""(?:已找到|已打开|已进入|已完成|在.+页面|找到.+信息)""")
        private val MULTI_ENTITY_CONJUNCTION_REGEX = Regex("""(?:和|与|以及|、|对比|比较|\band\b|\bcompare\b)""", RegexOption.IGNORE_CASE)
        private val DISTINCT_METRIC_SLOTS = listOf(
            listOf("型号", "model"),
            listOf("内存", "ram"),
            listOf("存储", "容量", "storage"),
            listOf("电量", "电池", "battery"),
            listOf("刷新率", "hz", "赫兹"),
            listOf("系统版本", "版本号", "android", "hyperos", "os"),
            listOf("京东", "jd"),
            listOf("淘宝", "taobao"),
            listOf("拼多多", "pinduoduo"),
            listOf("美团", "meituan")
        )

        internal fun isQueryOrCalcGoal(goal: String): Boolean {
            val g = goal.lowercase().trim()
            if (QUERY_VERB_CUES.any { g.contains(it) }) return true
            if (QUERY_METRIC_NOUNS.any { g.contains(it) }) {
                if (PURE_MUTATION_VERBS.any { g.contains(it) } && !g.contains("?") && !g.contains("？")) {
                    return false
                }
                return true
            }
            return false
        }

        internal fun countRequestedDistinctSlots(goal: String): Int {
            val g = goal.lowercase()
            if (!MULTI_ENTITY_CONJUNCTION_REGEX.containsMatchIn(g)) return 1
            val matchedSlots = DISTINCT_METRIC_SLOTS.count { aliases -> aliases.any { g.contains(it) } }
            return matchedSlots.coerceAtLeast(1)
        }

        internal fun hasConcreteAnswerEntity(reply: String): Boolean {
            val r = reply.trim()
            if (r.isEmpty()) return false
            val lower = r.lowercase()
            if (ANSWER_VALUE_REGEX.containsMatchIn(lower)) return true
            if (hasStatusValueCue(lower) && !VAGUE_LOCATION_ONLY_REGEX.matches(r)) {
                return true
            }
            return false
        }

        internal fun hasSufficientAnswerForGoal(goal: String, reply: String, evidence: String = ""): Boolean {
            val primary = reply.trim()
            val combined = if (evidence.isNotBlank()) "$primary $evidence".trim() else primary
            if (!hasConcreteAnswerEntity(primary) && !hasConcreteAnswerEntity(evidence)) return false
            val neededSlots = countRequestedDistinctSlots(goal)
            if (neededSlots >= 2) {
                val lowerGoal = goal.lowercase()
                val lowerPrimary = primary.lowercase()
                val lowerCombined = combined.lowercase()
                val requestedSlotGroups = DISTINCT_METRIC_SLOTS.filter { aliases ->
                    aliases.any { lowerGoal.contains(it) }
                }
                val valueMatches = ANSWER_VALUE_REGEX.findAll(lowerCombined).map { it.value.trim() }.distinct().count()
                if (requestedSlotGroups.size >= 2) {
                    var groundedSlots = 0
                    for (aliases in requestedSlotGroups) {
                        val hitAlias = aliases.firstOrNull { lowerCombined.contains(it) }
                        if (hitAlias != null) {
                            val idx = lowerCombined.indexOf(hitAlias)
                            val winStart = (idx - 16).coerceAtLeast(0)
                            val winEnd = (idx + hitAlias.length + 28).coerceAtMost(lowerCombined.length)
                            val window = lowerCombined.substring(winStart, winEnd)
                            val hasNearbyValue = ANSWER_VALUE_REGEX.containsMatchIn(window) || hasStatusValueCue(window)
                            if (hasNearbyValue && !VAGUE_LOCATION_ONLY_REGEX.containsMatchIn(window)) {
                                groundedSlots++
                            }
                        }
                    }
                    // Accept if every requested slot has a grounded nearby value, OR if valueMatches >= neededSlots
                    // and at least neededSlots - 1 requested slots are explicitly grounded (handles model name without keyword)
                    val primaryValues = ANSWER_VALUE_REGEX.findAll(lowerPrimary).map { it.value.trim() }.distinct().count()
                    if (groundedSlots < neededSlots && !(groundedSlots >= neededSlots - 1 && maxOf(primaryValues, valueMatches) >= neededSlots)) {
                        return false
                    }
                } else if (valueMatches < neededSlots) {
                    return false
                }
            }
            return true
        }

        internal fun isGenericReply(reply: String): Boolean {
            val norm = reply.trim().lowercase().trimEnd('。', '.', '!', '！', '~')
            if (norm in GENERIC_REPLIES) return true
            if (norm.any { it.isDigit() }) return false
            if (hasStatusValueCue(norm)) return false
            return norm.length <= 4
        }
    }
}
