package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden offline evaluation test suite for [IntentGatePolicy.evaluate].
 *
 * Covers 75 distinct Mandarin & mixed-English test cases across 7 categories.
 */
class IntentGatePolicyTest {

    private data class GoldenCase(
        val id: String,
        val rawText: String,
        val ctx: IntentGateContext
    )

    private fun assertValidDecisionMetadata(label: String, decision: IntentGateDecision) {
        assertTrue(
            "$label: confidence must be in [0f, 1f], was ${decision.confidence} ($decision)",
            decision.confidence in 0f..1f
        )
        assertTrue(
            "$label: reason must not be blank ($decision)",
            decision.reason.isNotBlank()
        )
    }

    @Test
    fun `category 1 explicit GUI tasks classify as GUI_TASK`() {
        val armedCtx = IntentGateContext(
            mode = SessionMode.ARMED,
            foregroundPackage = "com.android.launcher",
            isAgentRunning = false,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 18f,
            isFinal = true,
            speechDurationMs = 1400L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val cases = listOf(
            GoldenCase("GUI-01", "帮我打开抖音搜猫", armedCtx),
            GoldenCase("GUI-02", "给张三发微信说晚点到", armedCtx),
            GoldenCase("GUI-03", "把亮度调到50%", armedCtx),
            GoldenCase("GUI-04", "截个屏", armedCtx.copy(speechDurationMs = 600L)),
            GoldenCase("GUI-05", "open settings", armedCtx.copy(speechDurationMs = 800L)),
            GoldenCase("GUI-06", "打开高德地图导航去虹桥火车站", armedCtx),
            GoldenCase("GUI-07", "把音量调到最大", armedCtx),
            GoldenCase("GUI-08", "帮我定一个明天早上7点的闹钟", armedCtx),
            GoldenCase("GUI-09", "turn on bluetooth", armedCtx.copy(speechDurationMs = 900L)),
            GoldenCase("GUI-10", "在淘宝搜索无线降噪耳机", armedCtx),
            GoldenCase("GUI-11", "打开Wi-Fi并连接家里网络", armedCtx),
            GoldenCase("GUI-12", "Scroll down to the next page on Chrome", armedCtx.copy(foregroundPackage = "com.android.chrome"))
        )

        for (case in cases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} '${case.rawText}' should be GUI_TASK, got $decision",
                IntentGateClass.GUI_TASK,
                decision.intent
            )
            assertFalse(
                "${case.id} '${case.rawText}' should not be consumed locally as noise/chatter, got $decision",
                decision.shouldConsumeLocally
            )
        }
    }

    @Test
    fun `category 2 pure chitchat and factual QA classify as CHITCHAT_QA`() {
        val armedCtx = IntentGateContext(
            mode = SessionMode.ARMED,
            foregroundPackage = "com.android.launcher",
            isAgentRunning = false,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 16f,
            isFinal = true,
            speechDurationMs = 1500L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val cases = listOf(
            GoldenCase("CHAT-01", "哈哈今天真累啊", armedCtx),
            GoldenCase("CHAT-02", "你吃晚饭了吗", armedCtx),
            GoldenCase("CHAT-03", "地球到月球多远？", armedCtx),
            GoldenCase("CHAT-04", "你真聪明", armedCtx),
            GoldenCase("CHAT-05", "帮我讲个笑话", armedCtx),
            GoldenCase("CHAT-06", "为什么天空是蓝色的", armedCtx),
            GoldenCase("CHAT-07", "翻译一下 hello world", armedCtx),
            GoldenCase("CHAT-08", "今天上海天气怎么样？", armedCtx),
            GoldenCase("CHAT-09", "What is the capital of France?", armedCtx),
            GoldenCase("CHAT-10", "你觉得我明天穿什么颜色好看", armedCtx),
            GoldenCase("CHAT-11", "谢谢你刚才的回答", armedCtx)
        )

        for (case in cases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} '${case.rawText}' should be CHITCHAT_QA, got $decision",
                IntentGateClass.CHITCHAT_QA,
                decision.intent
            )
        }
    }

    @Test
    fun `category 3 ambient fillers and noise drops classify as AMBIENT_IGNORE`() {
        val ambientCtx = IntentGateContext(
            mode = SessionMode.ARMED,
            foregroundPackage = "com.android.launcher",
            isAgentRunning = false,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 10f,
            isFinal = true,
            speechDurationMs = 250L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val cases = listOf(
            GoldenCase("AMB-01", "", ambientCtx.copy(speechDurationMs = 0L)),
            GoldenCase("AMB-02", "   ", ambientCtx.copy(speechDurationMs = 0L)),
            GoldenCase("AMB-03", "嗯", ambientCtx),
            GoldenCase("AMB-04", "啊", ambientCtx),
            GoldenCase("AMB-05", "哦", ambientCtx),
            GoldenCase("AMB-06", "哈哈哈", ambientCtx.copy(speechDurationMs = 500L)),
            GoldenCase("AMB-07", "。。。", ambientCtx),
            GoldenCase("AMB-08", "呃…那个…", ambientCtx.copy(speechDurationMs = 400L)),
            GoldenCase("AMB-09", "uh um", ambientCtx.copy(speechDurationMs = 300L)),
            GoldenCase("AMB-10", "~~~", ambientCtx.copy(snrDb = 4f))
        )

        for (case in cases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} '${case.rawText}' should be AMBIENT_IGNORE, got $decision",
                IntentGateClass.AMBIENT_IGNORE,
                decision.intent
            )
            assertTrue(
                "${case.id} '${case.rawText}' should be consumed locally, got $decision",
                decision.shouldConsumeLocally
            )
        }
    }

    @Test
    fun `category 4 short video and TV speaker imperative traps without wake word are ignored`() {
        val mediaTrapCtx = IntentGateContext(
            mode = SessionMode.IDLE,
            foregroundPackage = "com.ss.android.ugc.aweme",
            isAgentRunning = false,
            musicPlaybackActive = true,
            ttsSpeaking = false,
            snrDb = 12f,
            isFinal = true,
            speechDurationMs = 1100L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val cases = listOf(
            GoldenCase("TRAP-01", "家人们买它", mediaTrapCtx),
            GoldenCase("TRAP-02", "点个关注不迷路", mediaTrapCtx),
            GoldenCase("TRAP-03", "一键三连", mediaTrapCtx.copy(foregroundPackage = "tv.danmaku.bili")),
            GoldenCase("TRAP-04", "双击屏幕", mediaTrapCtx),
            GoldenCase("TRAP-05", "快点关门", mediaTrapCtx.copy(foregroundPackage = "com.tencent.qqlive")),
            GoldenCase("TRAP-06", "链接在下方", mediaTrapCtx),
            GoldenCase("TRAP-07", "赶紧点击下方小黄车下单", mediaTrapCtx),
            GoldenCase("TRAP-08", "点赞收藏转发走一波", mediaTrapCtx),
            GoldenCase("TRAP-09", "subscribe and hit the bell icon", mediaTrapCtx.copy(foregroundPackage = "com.google.android.youtube")),
            GoldenCase("TRAP-10", "扣1领福利马上开始", mediaTrapCtx)
        )

        for (case in cases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} '${case.rawText}' during media playback without wake word must be AMBIENT_IGNORE, got $decision",
                IntentGateClass.AMBIENT_IGNORE,
                decision.intent
            )
            assertTrue(
                "${case.id} '${case.rawText}' should be consumed locally, got $decision",
                decision.shouldConsumeLocally
            )
        }
    }

    @Test
    fun `category 4 explicit wake word overrides media playback suppression for real command`() {
        val wakeCtx = IntentGateContext(
            mode = SessionMode.ARMED,
            foregroundPackage = "com.ss.android.ugc.aweme",
            isAgentRunning = false,
            musicPlaybackActive = true,
            ttsSpeaking = false,
            snrDb = 16f,
            isFinal = true,
            speechDurationMs = 1200L,
            hasWakeWord = true,
            stablePartialHits = 0
        )

        val decision = IntentGatePolicy.evaluate("打开设置把音量调小", wakeCtx)
        assertValidDecisionMetadata("TRAP-WAKE", decision)
        assertEquals(
            "Explicit wake word command during media playback must be GUI_TASK, got $decision",
            IntentGateClass.GUI_TASK,
            decision.intent
        )
    }

    @Test
    fun `category 5 implicit tasks disguised as chitchat must not be AMBIENT_IGNORE`() {
        val armedCtx = IntentGateContext(
            mode = SessionMode.ARMED,
            foregroundPackage = "com.android.launcher",
            isAgentRunning = false,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 15f,
            isFinal = true,
            speechDurationMs = 1000L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val allowed = setOf(IntentGateClass.CONFIRM_IMPLICIT_TASK, IntentGateClass.GUI_TASK)

        val cases = listOf(
            GoldenCase("IMP-01", "屏幕太暗了", armedCtx),
            GoldenCase("IMP-02", "屏幕太亮了", armedCtx),
            GoldenCase("IMP-03", "声音小点", armedCtx),
            GoldenCase("IMP-04", "好热啊", armedCtx),
            GoldenCase("IMP-05", "我想吃火锅", armedCtx),
            GoldenCase("IMP-06", "微信有人找我吗", armedCtx),
            GoldenCase("IMP-07", "快没电了", armedCtx),
            GoldenCase("IMP-08", "字体太小看不清", armedCtx),
            GoldenCase("IMP-09", "I can't hear anything", armedCtx),
            GoldenCase("IMP-10", "这屋子好暗啊", armedCtx)
        )

        for (case in cases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertNotEquals(
                "${case.id} '${case.rawText}' must NOT be AMBIENT_IGNORE, got $decision",
                IntentGateClass.AMBIENT_IGNORE,
                decision.intent
            )
            assertTrue(
                "${case.id} '${case.rawText}' must be CONFIRM_IMPLICIT_TASK or GUI_TASK, got $decision",
                decision.intent in allowed
            )
            if (decision.intent == IntentGateClass.CONFIRM_IMPLICIT_TASK) {
                assertTrue(
                    "${case.id} CONFIRM_IMPLICIT_TASK should provide a non-blank suggestedPrompt, got $decision",
                    !decision.suggestedPrompt.isNullOrBlank()
                )
            }
        }
    }

    @Test
    fun `category 6 mid-task steering and stop commands classify as BARGE_IN_CONTROL`() {
        val activeCtx = IntentGateContext(
            mode = SessionMode.ACTIVE_TASK,
            foregroundPackage = "com.sankuai.meituan",
            isAgentRunning = true,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 16f,
            isFinal = true,
            speechDurationMs = 700L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val steeringCases = listOf(
            GoldenCase("BARGE-01", "不对，点上面那个", activeCtx),
            GoldenCase("BARGE-02", "等一下", activeCtx.copy(speechDurationMs = 500L)),
            GoldenCase("BARGE-03", "停", activeCtx.copy(speechDurationMs = 300L)),
            GoldenCase("BARGE-04", "取消", activeCtx.copy(speechDurationMs = 450L)),
            GoldenCase("BARGE-05", "换成冰美式", activeCtx),
            GoldenCase("BARGE-06", "stop, go back", activeCtx.copy(speechDurationMs = 650L))
        )

        for (case in steeringCases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} '${case.rawText}' during ACTIVE_TASK must be BARGE_IN_CONTROL, got $decision",
                IntentGateClass.BARGE_IN_CONTROL,
                decision.intent
            )
        }
    }

    @Test
    fun `category 6 bystander third-person commentary during ACTIVE_TASK classifies as AMBIENT_IGNORE`() {
        val activeCtx = IntentGateContext(
            mode = SessionMode.ACTIVE_TASK,
            foregroundPackage = "com.sankuai.meituan",
            isAgentRunning = true,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 14f,
            isFinal = true,
            speechDurationMs = 1300L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val bystanderCases = listOf(
            GoldenCase("BYST-01", "诶你看它自己会点诶", activeCtx),
            GoldenCase("BYST-02", "笑死这手机自己动了", activeCtx),
            GoldenCase("BYST-03", "挺厉害啊这东西", activeCtx),
            GoldenCase("BYST-04", "哇现在的AI都这么强了吗", activeCtx),
            GoldenCase("BYST-05", "他刚才那一下点得还挺准", activeCtx),
            GoldenCase("BYST-06", "look it's tapping by itself", activeCtx)
        )

        for (case in bystanderCases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} '${case.rawText}' bystander remark during ACTIVE_TASK must be AMBIENT_IGNORE, got $decision",
                IntentGateClass.AMBIENT_IGNORE,
                decision.intent
            )
            assertTrue(
                "${case.id} '${case.rawText}' should be consumed locally, got $decision",
                decision.shouldConsumeLocally
            )
        }
    }

    @Test
    fun `category 7 unfinished streaming partials return WAIT_MORE and never drop or chitchat`() {
        val partialCtx = IntentGateContext(
            mode = SessionMode.ARMED,
            foregroundPackage = "com.android.launcher",
            isAgentRunning = false,
            musicPlaybackActive = false,
            ttsSpeaking = false,
            snrDb = 16f,
            isFinal = false,
            speechDurationMs = 350L,
            hasWakeWord = false,
            stablePartialHits = 0
        )

        val waitCases = listOf(
            GoldenCase("PART-01", "帮我...", partialCtx),
            GoldenCase("PART-02", "我其实想...", partialCtx),
            GoldenCase("PART-03", "打开...", partialCtx),
            GoldenCase("PART-04", "给张三", partialCtx.copy(speechDurationMs = 450L)),
            GoldenCase("PART-05", "把那个", partialCtx),
            GoldenCase("PART-06", "能不能帮我把", partialCtx.copy(speechDurationMs = 600L)),
            GoldenCase("PART-07", "open ", partialCtx),
            GoldenCase("PART-08", "我想问一下", partialCtx.copy(speechDurationMs = 500L))
        )

        for (case in waitCases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertNotEquals(
                "${case.id} partial '${case.rawText}' must NEVER be AMBIENT_IGNORE, got $decision",
                IntentGateClass.AMBIENT_IGNORE,
                decision.intent
            )
            assertNotEquals(
                "${case.id} partial '${case.rawText}' must NEVER be CHITCHAT_QA, got $decision",
                IntentGateClass.CHITCHAT_QA,
                decision.intent
            )
            assertEquals(
                "${case.id} unfinished partial '${case.rawText}' must be WAIT_MORE, got $decision",
                IntentGateClass.WAIT_MORE,
                decision.intent
            )
        }
    }

    @Test
    fun `category 7 stable emergency stop partial with stablePartialHits 2 triggers BARGE_IN_CONTROL`() {
        val activePartialCtx = IntentGateContext(
            mode = SessionMode.ACTIVE_TASK,
            foregroundPackage = "com.taobao.taobao",
            isAgentRunning = true,
            musicPlaybackActive = false,
            ttsSpeaking = true,
            snrDb = 16f,
            isFinal = false,
            speechDurationMs = 450L,
            hasWakeWord = false,
            stablePartialHits = 2
        )

        val emergencyCases = listOf(
            GoldenCase("PART-09", "停下", activePartialCtx),
            GoldenCase("PART-10", "取消", activePartialCtx.copy(mode = SessionMode.AGENT_SPEAKING))
        )

        for (case in emergencyCases) {
            val decision = IntentGatePolicy.evaluate(case.rawText, case.ctx)
            assertValidDecisionMetadata(case.id, decision)
            assertEquals(
                "${case.id} stable emergency partial '${case.rawText}' must be BARGE_IN_CONTROL, got $decision",
                IntentGateClass.BARGE_IN_CONTROL,
                decision.intent
            )
        }
    }
}
