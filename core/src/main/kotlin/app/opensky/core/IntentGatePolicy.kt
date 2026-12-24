package app.opensky.core

/**
 * High-level voice session state used by [IntentGatePolicy].
 */
enum class SessionMode {
    IDLE,
    ARMED,
    ACTIVE_TASK,
    AGENT_SPEAKING
}

/**
 * Routing classification returned by [IntentGatePolicy.evaluate].
 *
 * - [GUI_TASK]: Actionable device/app task safe to route to local execution or Vision agent.
 * - [CHITCHAT_QA]: Conversational small-talk or factual QA that does NOT need GUI / Vision.
 * - [AMBIENT_IGNORE]: Empty, filler, media-trap, or bystander speech to drop locally.
 * - [BARGE_IN_CONTROL]: Emergency stop or mid-task steering directive while agent/TTS is active.
 * - [CONFIRM_IMPLICIT_TASK]: Indirect complaint/desire that likely maps to an action; ask user first.
 * - [WAIT_MORE]: Unstable partial transcript (`!ctx.isFinal`); do not drop or escalate yet.
 */
enum class IntentGateClass {
    GUI_TASK,
    CHITCHAT_QA,
    AMBIENT_IGNORE,
    BARGE_IN_CONTROL,
    CONFIRM_IMPLICIT_TASK,
    WAIT_MORE
}

/**
 * Runtime signals supplied to [IntentGatePolicy.evaluate].
 */
data class IntentGateContext(
    val mode: SessionMode,
    val foregroundPackage: String? = null,
    val isAgentRunning: Boolean = false,
    val musicPlaybackActive: Boolean = false,
    val ttsSpeaking: Boolean = false,
    val snrDb: Float = 15f,
    val isFinal: Boolean = true,
    val speechDurationMs: Long = 0L,
    val hasWakeWord: Boolean = false,
    val stablePartialHits: Int = 0
)

/**
 * Structured intent-gating outcome.
 */
data class IntentGateDecision(
    val intent: IntentGateClass,
    val confidence: Float,
    val reason: String,
    val suggestedPrompt: String? = null,
    val shouldConsumeLocally: Boolean = false
)

/**
 * Lightweight, zero-Android-dependency intent gate for always-ready voice mode.
 *
 * Prevents casual chatter, filler utterances, short-video/media imperative traps,
 * and bystander commentary from being blindly escalated to Vision / GUI agents.
 *
 * All regexes are precompiled for sub-millisecond evaluation.
 */
object IntentGatePolicy {

    const val EMERGENCY_STOP_MIN_SNR_DB = 6f
    const val SOFT_STEER_MIN_SNR_DB = 10f
    const val MIN_STABLE_PARTIAL_HITS = 2

    private val localRouter = LocalCommandRouter()

    private val TRIM_PUNCTUATION = charArrayOf(
        ' ', '\t', '\n', '\r',
        '，', '。', '！', '？', '、', '；', '：', '…', '—', '～', '~',
        ',', '.', '!', '?', ';', ':'
    )

    // 1. Filler-only utterances (after trimming punctuation)
    private val FILLER_ONLY_REGEX = Regex(
        """^(?:嗯+|啊+|哦+|呃+|哼+|哈+|呵+|哎呀+|噢+|唉+|唔+|额+|嘿+|哇+|呀+|嘛+|啦+|呢+|吧+|那个|就是|uh+|um+|er+|ah+|hmm+|oh+|haha+|hehe+|[，。！？、；：…—～~,.!?;:\s])+$""",
        RegexOption.IGNORE_CASE
    )

    // 2. Mid-task emergency hard stops (aligned with BargeInController.hardStopExact)
    private val EMERGENCY_HARD_STOP_EXACT = setOf(
        "停", "停下", "停止", "别动", "算了", "取消", "取消任务", "不要了", "中止", "退出",
        "stop", "cancel", "abort", "halt", "quit", "never mind", "nevermind"
    )

    // 3. Mid-task soft steer / correction cues
    private val SOFT_STEER_REGEX = Regex(
        """(?:停一下|等一下|等等|不对|点上面那个|点下面那个|点左边那个|点右边那个|别点了|别点那个|不要点那个|别点|不要点|返回|退回去|改成|换成|换个|换一个|换一下|往下|往上|\bstop\b|wait|hold on|actually|instead|don't click|go back|scroll)""",
        RegexOption.IGNORE_CASE
    )

    // 4. Third-person bystander commentary during active execution
    private val BYSTANDER_COMMENTARY_REGEX = Regex(
        """(?:你看|它自己|这手机|好神奇|笑死|居然|挺厉害|真牛|太厉害了|自己在点|自己动|真聪明|好快啊|哇塞|AI都这么强|点得还挺准|tapping by itself)""",
        RegexOption.IGNORE_CASE
    )

    // 5. Media / Douyin / short-video imperative traps when playback is active without wake word
    private val MEDIA_TRAP_REGEX = Regex(
        """(?:家人们|买它|点个关注|点赞关注|关注一下|点赞收藏|转发走一波|一键三连|双击屏幕|双击点赞|快点关门|链接在下方|下方链接|小黄车|上车|宝宝们|老铁们|直播间|抢购|秒杀|三二一上链接|点点红心|点个赞|扣1领福利|subscribe and hit the bell)""",
        RegexOption.IGNORE_CASE
    )

    // 6. Ambiguous implicit complaints/desires -> CONFIRM_IMPLICIT_TASK
    private data class ImplicitRule(val pattern: Regex, val suggestedPrompt: String, val reason: String)

    private val IMPLICIT_TASK_RULES = listOf(
        ImplicitRule(
            pattern = Regex("""(?:屏幕太暗了|屏幕太暗|太暗了|看不清屏幕|光线太暗|好暗啊)"""),
            suggestedPrompt = "要我帮你调亮屏幕吗？",
            reason = "implicit_screen_too_dark"
        ),
        ImplicitRule(
            pattern = Regex("""(?:屏幕太亮了|屏幕太亮|太亮了|太刺眼了|屏幕刺眼)"""),
            suggestedPrompt = "要我帮你调暗屏幕吗？",
            reason = "implicit_screen_too_bright"
        ),
        ImplicitRule(
            pattern = Regex("""(?:声音小点|小声点|调小声音|声音太大|好吵|太吵了|有点吵|吵死了|太大声了)"""),
            suggestedPrompt = "要我帮你调小音量吗？",
            reason = "implicit_volume_down"
        ),
        ImplicitRule(
            pattern = Regex("""(?:听不见|听不清|太小声了|有点小声|声音太小了|声音太小|can't hear)""", RegexOption.IGNORE_CASE),
            suggestedPrompt = "要我帮你调大音量吗？",
            reason = "implicit_too_quiet"
        ),
        ImplicitRule(
            pattern = Regex("""(?:好热啊|太热了|有点热|热死了)"""),
            suggestedPrompt = "要我帮你打开空调或查看温度设置吗？",
            reason = "implicit_too_hot"
        ),
        ImplicitRule(
            pattern = Regex("""(?:好冷啊|太冷了|有点冷|冷死了)"""),
            suggestedPrompt = "要我帮你调高温度或查看天气吗？",
            reason = "implicit_too_cold"
        ),
        ImplicitRule(
            pattern = Regex("""(?:快没电了|电量好低|要没电了|没电了)"""),
            suggestedPrompt = "要我帮你开启省电模式吗？",
            reason = "implicit_low_battery"
        ),
        ImplicitRule(
            pattern = Regex("""(?:字体太小|字太小|看不清字)"""),
            suggestedPrompt = "要我帮你把系统字体调大吗？",
            reason = "implicit_font_too_small"
        ),
        ImplicitRule(
            pattern = Regex("""(?:想吃火锅)"""),
            suggestedPrompt = "要我帮你搜索附近的火锅店吗？",
            reason = "implicit_food_hotpot"
        ),
        ImplicitRule(
            pattern = Regex("""(?:想吃|想喝|好饿|饿了|点外卖|吃什么好)"""),
            suggestedPrompt = "要我帮你搜索附近的餐厅或外卖吗？",
            reason = "implicit_food_intent"
        ),
        ImplicitRule(
            pattern = Regex("""(?:微信有人找我吗|有人发消息吗|有新消息吗|谁给我发消息|谁找我)"""),
            suggestedPrompt = "要我帮你打开微信查看最新消息吗？",
            reason = "implicit_check_wechat_messages"
        ),
        ImplicitRule(
            pattern = Regex("""(?:帮我看看刚才那个|刚才那个|刚才看到的)"""),
            suggestedPrompt = "要我帮你回看刚才的屏幕内容吗？",
            reason = "implicit_recall_previous_screen"
        )
    )

    // 7. Explicit actionable GUI / device control verbs
    private val EXPLICIT_GUI_ACTION_REGEX = Regex(
        """(?:打开|开启|关掉|关闭|关机|点击|点一下|按一下|发微信|发消息|发给|发送|搜一下|搜索|查找|查一下|找一下|跳转|调亮|调暗|调大|调小|调高|调低|调整|调到|调成|调至|设置|导航|定一个|定个|下单|购买|买个|买点|播放|暂停|继续播放|恢复播放|切歌|下一首|上一首|截图|截屏|截个屏|锁屏|熄屏|返回|回桌面|回到桌面|下滑|上滑|往下滑|往上滑|向下滑|向上滑|滚动|刷新|复制|粘贴|输入|手电筒|静音|取消静音|解除静音|最大音量|音量最大|声音大点|大声点|亮一点|暗一点|开(?:蓝牙|wifi|热点|灯|空调|闹钟|声音|勿扰|省电|飞行模式)|关(?:蓝牙|wifi|热点|灯|空调|闹钟|声音|勿扰|省电|飞行模式)|搜\S+|\b(?:open|launch|click|tap|scroll|swipe|type|search|navigate|mute|unmute|screenshot|lock screen|go back|go home|turn on|turn off)\b)""",
        RegexOption.IGNORE_CASE
    )

    // 8. Pure chitchat / small-talk
    private val CHITCHAT_REGEX = Regex(
        """(?:哈哈今天真累|今天真累|好累啊|太累了|累死了|你吃晚饭了吗|吃晚饭了吗|吃了吗|吃饭了吗|你真聪明|你真棒|好棒啊|陪我聊聊天|聊聊天|讲个笑话|说个笑话|我好无聊|好无聊|晚安|早安|早上好|下午好|晚上好|你好|嗨|在吗|在不在|谢谢|多谢|辛苦了|不客气|拜拜|再见|天气好像还行|天气真好|天气怎么样|今天天气不错|心情不好|好困|困了|我刚才说什么来着|穿什么颜色好看)""",
        RegexOption.IGNORE_CASE
    )

    // 9. Factual QA
    private val FACTUAL_QA_REGEX = Regex(
        """(?:多远|多少|为什么|凭什么|怎么理解|什么时候|是谁|哪里|哪儿|区别是什么|有什么区别|解释|翻译|总结|写一首|写一段|写个|推荐一下|算一下|等于多少|什么意思|啥意思|怎么读|怎么拼|怎么写|介绍一下|讲讲|科普|\bwhat is\b|\bwho is\b|\bhow far\b|\bwhy is\b)""",
        RegexOption.IGNORE_CASE
    )

    fun evaluate(rawText: String, ctx: IntentGateContext): IntentGateDecision {
        val trimmed = rawText.trim()
        val normalized = trimmed.trim(*TRIM_PUNCTUATION)
        val lower = normalized.lowercase()
        val isMidTaskOrSpeaking = ctx.isAgentRunning ||
            ctx.mode == SessionMode.ACTIVE_TASK ||
            ctx.mode == SessionMode.AGENT_SPEAKING ||
            ctx.ttsSpeaking

        // Partial-transcript stability rule:
        // When !ctx.isFinal, NEVER return AMBIENT_IGNORE or CHITCHAT_QA.
        if (!ctx.isFinal) {
            if (normalized.isEmpty()) {
                return IntentGateDecision(
                    intent = IntentGateClass.WAIT_MORE,
                    confidence = 0.5f,
                    reason = "pending_partial_empty",
                    shouldConsumeLocally = false
                )
            }
            if (isMidTaskOrSpeaking) {
                if (lower in EMERGENCY_HARD_STOP_EXACT && ctx.snrDb >= EMERGENCY_STOP_MIN_SNR_DB) {
                    return IntentGateDecision(
                        intent = IntentGateClass.BARGE_IN_CONTROL,
                        confidence = 0.95f,
                        reason = "partial_emergency_hard_stop",
                        shouldConsumeLocally = true
                    )
                }
                if (ctx.stablePartialHits >= MIN_STABLE_PARTIAL_HITS &&
                    (ctx.snrDb >= SOFT_STEER_MIN_SNR_DB || ctx.hasWakeWord) &&
                    (lower in EMERGENCY_HARD_STOP_EXACT || SOFT_STEER_REGEX.containsMatchIn(normalized))
                ) {
                    return IntentGateDecision(
                        intent = IntentGateClass.BARGE_IN_CONTROL,
                        confidence = 0.85f,
                        reason = "partial_stable_barge_in",
                        shouldConsumeLocally = true
                    )
                }
            }
            return IntentGateDecision(
                intent = IntentGateClass.WAIT_MORE,
                confidence = 0.5f,
                reason = "pending_partial",
                shouldConsumeLocally = false
            )
        }

        // 1. Empty or filler-only drop (final transcripts only)
        if (normalized.isEmpty()) {
            return IntentGateDecision(
                intent = IntentGateClass.AMBIENT_IGNORE,
                confidence = 1.0f,
                reason = "empty_or_punctuation",
                shouldConsumeLocally = true
            )
        }
        if (FILLER_ONLY_REGEX.matches(normalized)) {
            return IntentGateDecision(
                intent = IntentGateClass.AMBIENT_IGNORE,
                confidence = 0.96f,
                reason = "filler_only",
                shouldConsumeLocally = true
            )
        }

        // 2. Mid-task / agent-speaking control & bystander commentary
        if (isMidTaskOrSpeaking) {
            if (lower in EMERGENCY_HARD_STOP_EXACT) {
                return if (ctx.snrDb >= EMERGENCY_STOP_MIN_SNR_DB) {
                    IntentGateDecision(
                        intent = IntentGateClass.BARGE_IN_CONTROL,
                        confidence = 0.97f,
                        reason = "mid_task_hard_stop",
                        shouldConsumeLocally = true
                    )
                } else {
                    IntentGateDecision(
                        intent = IntentGateClass.AMBIENT_IGNORE,
                        confidence = 0.6f,
                        reason = "mid_task_hard_stop_low_snr",
                        shouldConsumeLocally = true
                    )
                }
            }
            if (SOFT_STEER_REGEX.containsMatchIn(normalized)) {
                return if (ctx.snrDb >= SOFT_STEER_MIN_SNR_DB || ctx.hasWakeWord) {
                    IntentGateDecision(
                        intent = IntentGateClass.BARGE_IN_CONTROL,
                        confidence = 0.9f,
                        reason = "mid_task_steer",
                        shouldConsumeLocally = true
                    )
                } else {
                    IntentGateDecision(
                        intent = IntentGateClass.AMBIENT_IGNORE,
                        confidence = 0.62f,
                        reason = "mid_task_steer_low_snr",
                        shouldConsumeLocally = true
                    )
                }
            }
            if ((ctx.isAgentRunning || ctx.mode == SessionMode.ACTIVE_TASK) &&
                !ctx.hasWakeWord &&
                BYSTANDER_COMMENTARY_REGEX.containsMatchIn(normalized)
            ) {
                return IntentGateDecision(
                    intent = IntentGateClass.AMBIENT_IGNORE,
                    confidence = 0.92f,
                    reason = "mid_task_bystander_commentary",
                    shouldConsumeLocally = true
                )
            }
        }

        // 3. Media / Douyin / short-video imperative trap rejection
        if (ctx.musicPlaybackActive && !ctx.hasWakeWord && MEDIA_TRAP_REGEX.containsMatchIn(normalized)) {
            return IntentGateDecision(
                intent = IntentGateClass.AMBIENT_IGNORE,
                confidence = 0.94f,
                reason = "media_playback_imperative_trap",
                shouldConsumeLocally = true
            )
        }

        // 4. Implicit tasks that look like chitchat
        for (rule in IMPLICIT_TASK_RULES) {
            if (rule.pattern.containsMatchIn(normalized)) {
                return IntentGateDecision(
                    intent = IntentGateClass.CONFIRM_IMPLICIT_TASK,
                    confidence = 0.84f,
                    reason = rule.reason,
                    suggestedPrompt = rule.suggestedPrompt,
                    shouldConsumeLocally = false
                )
            }
        }

        // 5. Explicit actionable GUI tasks (LocalCommandRouter or explicit device/app cue)
        val localStep = localRouter.route(normalized)
        if (localStep != null) {
            return IntentGateDecision(
                intent = IntentGateClass.GUI_TASK,
                confidence = 0.93f,
                reason = "local_command_router_match:${localStep.action.wire}",
                shouldConsumeLocally = false
            )
        }
        if (EXPLICIT_GUI_ACTION_REGEX.containsMatchIn(normalized)) {
            return IntentGateDecision(
                intent = IntentGateClass.GUI_TASK,
                confidence = 0.86f,
                reason = "explicit_gui_action_cue",
                shouldConsumeLocally = false
            )
        }

        // 6. Pure chitchat / factual QA (guaranteed no explicit GUI action verb matched above)
        if (CHITCHAT_REGEX.containsMatchIn(normalized)) {
            return IntentGateDecision(
                intent = IntentGateClass.CHITCHAT_QA,
                confidence = 0.9f,
                reason = "pure_chitchat",
                shouldConsumeLocally = false
            )
        }
        if (FACTUAL_QA_REGEX.containsMatchIn(normalized)) {
            return IntentGateDecision(
                intent = IntentGateClass.CHITCHAT_QA,
                confidence = 0.88f,
                reason = "factual_qa_no_gui",
                shouldConsumeLocally = false
            )
        }

        // 7. Safe default fallback: NEVER blindly escalate unmatched casual chatter to Vision.
        return when {
            ctx.hasWakeWord -> IntentGateDecision(
                intent = IntentGateClass.CHITCHAT_QA,
                confidence = 0.55f,
                reason = "fallback_wake_word_chitchat",
                shouldConsumeLocally = false
            )
            ctx.isAgentRunning || ctx.mode == SessionMode.ACTIVE_TASK -> IntentGateDecision(
                intent = IntentGateClass.AMBIENT_IGNORE,
                confidence = 0.72f,
                reason = "fallback_active_task_ambient",
                shouldConsumeLocally = true
            )
            ctx.musicPlaybackActive -> IntentGateDecision(
                intent = IntentGateClass.AMBIENT_IGNORE,
                confidence = 0.78f,
                reason = "fallback_media_active_ambient",
                shouldConsumeLocally = true
            )
            ctx.mode == SessionMode.ARMED -> IntentGateDecision(
                intent = IntentGateClass.CHITCHAT_QA,
                confidence = 0.52f,
                reason = "fallback_armed_chitchat",
                shouldConsumeLocally = false
            )
            else -> IntentGateDecision(
                intent = IntentGateClass.AMBIENT_IGNORE,
                confidence = 0.65f,
                reason = "fallback_idle_ambient",
                shouldConsumeLocally = true
            )
        }
    }
}
