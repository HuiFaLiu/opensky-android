package app.opensky.android

import app.opensky.android.agent.TaskTraceRecorder
import app.opensky.android.agent.TraceAnomalyKind
import app.opensky.android.agent.TurnObservationManager
import app.opensky.core.MobileAction
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V430IterationRegressionTest {

    @Test
    fun hyperIslandDetectsAllMajorOemsAndBuildsCompactShortChip() {
        assertEquals(HyperIslandNotifier.IslandVendor.XIAOMI_HYPEROS, HyperIslandNotifier.detectVendor("Xiaomi", "Redmi"))
        assertEquals(HyperIslandNotifier.IslandVendor.OPPO_COLOROS, HyperIslandNotifier.detectVendor("OPPO", "OnePlus"))
        assertEquals(HyperIslandNotifier.IslandVendor.VIVO_ORIGINOS, HyperIslandNotifier.detectVendor("vivo", "iQOO"))
        assertEquals(HyperIslandNotifier.IslandVendor.HONOR_MAGIC, HyperIslandNotifier.detectVendor("HONOR", "HONOR"))
        assertEquals(HyperIslandNotifier.IslandVendor.SAMSUNG_ONEUI, HyperIslandNotifier.detectVendor("samsung", "samsung"))
        assertEquals(HyperIslandNotifier.IslandVendor.AOSP_PIXEL, HyperIslandNotifier.detectVendor("Google", "google"))

        val chipStep = HyperIslandNotifier.buildShortCriticalText(2, 5, isCompleted = false)
        val chipRun = HyperIslandNotifier.buildShortCriticalText(0, 0, isCompleted = false)
        val chipDone = HyperIslandNotifier.buildShortCriticalText(0, 0, isCompleted = true)
        assertTrue("Android 16 status chip should stay < 7 chars: $chipStep", chipStep.length < 7)
        assertTrue("Android 16 status chip should stay < 7 chars: $chipRun", chipRun.length < 7)
        assertTrue("Android 16 status chip should stay < 7 chars: $chipDone", chipDone.length < 7)
    }

    @Test
    fun hyperIslandFocusParamRespectsProtocolAnd3072ByteCap() {
        val raw = HyperIslandNotifier.buildFocusParamJson(
            title = "Sora · 2/5",
            content = "正在打开雷军官方账号主页并定位最新视频",
            step = 2,
            totalSteps = 5,
            isCompleted = false,
            protocolVersion = 3
        )
        assertTrue(raw.toByteArray(Charsets.UTF_8).size <= HyperIslandNotifier.MAX_FOCUS_PARAM_BYTES)
        val paramV2 = JSONObject(raw).getJSONObject("param_v2")
        assertEquals(3, paramV2.getInt("protocol"))
        val bigIsland = paramV2.getJSONObject("param_island").getJSONObject("bigIslandArea")
        assertTrue(bigIsland.has("imageTextInfoLeft"))
        assertTrue(bigIsland.has("imageTextInfoRight"))
        assertEquals("2/5", bigIsland.getJSONObject("imageTextInfoRight").getJSONObject("textInfo").getString("title"))
    }

    @Test
    fun visualMediaPackagesNeverRunBlind() {
        assertTrue(TurnObservationManager.isVisualMediaPackage("com.ss.android.ugc.aweme"))
        assertTrue(TurnObservationManager.isVisualMediaPackage("tv.danmaku.bili"))
        assertTrue(TurnObservationManager.isVisualMediaPackage("com.xingin.xhs"))
        assertTrue(TurnObservationManager.isVisualMediaPackage("com.smile.gifmaker"))
        assertTrue(TurnObservationManager.isVisualMediaPackage("com.taobao.taobao"))
        assertFalse(TurnObservationManager.isVisualMediaPackage("com.android.settings"))
    }

    @Test
    fun visionClientUnwrapsQwenToolCallXmlFallback() {
        val leaked = """
            <tool_call>
            {"name": "mobile_action", "arguments": {"steps": [{"action": "click_number", "number": 4}]}}
            </tool_call>
        """.trimIndent()
        val steps = VisionAiClient.extractStepsFromTextFallback(leaked)
        assertEquals(1, steps.size)
        assertEquals(MobileAction.CLICK_NUMBER, steps[0].action)
        assertEquals(4, steps[0].number)
    }

    @Test
    fun closedLoopDouyinTraceReplayLogsAllStepsImagesAnomaliesAndNoUnknownTotals() {
        val goal = "打开抖音，搜索雷军，给他的最新视频点个赞，评论666"
        val session = app.opensky.android.agent.TaskTraceSession(
            sessionId = "replay_douyin_v430",
            startedAtMs = 1_000L,
            endedAtMs = 12_000L,
            goal = goal,
            modelName = "qwen3.8-flash",
            backend = "NativeA11yBackend",
            outcome = "COMPLETED",
            outcomeDetail = "已给@雷军最新视频点赞并评论666"
        )
        // T0: 0-token local prelaunch
        val t0 = app.opensky.android.agent.TraceTurnRecord(
            turn = 0,
            startedAtMs = 1_000L,
            endedAtMs = 1_420L,
            tier = "LOCAL_PRELAUNCH",
            tierReason = "leading_app",
            pkgBefore = "com.android.systemui",
            pkgAfter = "com.ss.android.ugc.aweme",
            controlCount = 0,
            treeHealthScore = 1f,
            hasScreenshot = false,
            screenshotKb = 0,
            vlmLatencyMs = 0L,
            vlmStepsCount = 0
        )
        t0.steps += app.opensky.android.agent.TraceStepRecord(
            index = 1,
            action = "OPEN_APP",
            target = "抖音",
            durationMs = 420L,
            ok = true,
            note = "switched_to:com.ss.android.ugc.aweme"
        )
        // T1: Visually grounded Douyin turn
        val t1 = app.opensky.android.agent.TraceTurnRecord(
            turn = 1,
            startedAtMs = 1_450L,
            endedAtMs = 3_600L,
            tier = "FAST",
            pkgBefore = "com.ss.android.ugc.aweme",
            pkgAfter = "com.ss.android.ugc.aweme",
            controlCount = 18,
            treeHealthScore = 0.85f,
            hasScreenshot = true,
            screenshotKb = 46,
            vlmLatencyMs = 1_850L,
            vlmStepsCount = 2,
            vlmRawSummary = "steps=2, done=false, trunc=false, reply=点击搜索并输入雷军"
        )
        t1.steps += app.opensky.android.agent.TraceStepRecord(
            index = 1,
            action = "CLICK_NUMBER",
            target = "搜索",
            durationMs = 120L,
            ok = true,
            note = "batch_mid"
        )
        t1.steps += app.opensky.android.agent.TraceStepRecord(
            index = 2,
            action = "TYPE",
            target = "雷军",
            durationMs = 160L,
            ok = true
        )
        session.turns += t0
        session.turns += t1
        session.anomalies += app.opensky.android.agent.TraceAnomalyRecord(
            turn = 1,
            timestampMs = 2_000L,
            kind = TraceAnomalyKind.EMPTY_PLAN,
            severity = "WARNING",
            detail = "steps=0 test check"
        )
        session.anomalies += app.opensky.android.agent.TraceAnomalyRecord(
            turn = 1,
            timestampMs = 2_500L,
            kind = TraceAnomalyKind.CLICK_NO_EFFECT,
            severity = "HINT",
            detail = "click no effect test check"
        )

        val md = TaskTraceRecorder.formatSessionMarkdown(session)
        assertFalse("No turn should render total=?", md.contains("total=?"))
        assertTrue(md.contains("img=NONE"))
        assertTrue(md.contains("img=46KB"))
        assertTrue(md.contains("vlmSteps=2"))
        assertTrue(md.contains("Step 1: `OPEN_APP`"))
        assertTrue(md.contains("Step 1: `CLICK_NUMBER`"))
        assertTrue(md.contains("Step 2: `TYPE`"))
        assertTrue(md.contains("[EMPTY_PLAN]"))
        assertTrue(md.contains("[CLICK_NO_EFFECT]"))
    }
}
