package app.opensky.android

import app.opensky.android.agent.TaskTraceRecorder
import app.opensky.android.agent.TaskTraceRedactor
import app.opensky.android.agent.TaskTraceSession
import app.opensky.android.agent.TaskTraceStore
import app.opensky.android.agent.TraceAnomalyKind
import app.opensky.core.MobileAction
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskTraceAndParserV42Test {

    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun `TaskTraceRedactor scrubs tokens, passwords, OTPs, and cards while keeping UI labels`() {
        val raw = "点击忘记密码后输入 api_key=sk-1234567890abcdef1234 验证码: 849201 卡号 6222021234567890123"
        val clean = TaskTraceRedactor.redact(raw)
        assertTrue(clean.contains("忘记密码"))
        assertFalse(clean.contains("sk-1234567890abcdef1234"))
        assertFalse(clean.contains("849201"))
        assertFalse(clean.contains("6222021234567890123"))
        assertTrue(clean.contains("[REDACTED_OTP]"))
        assertTrue(clean.contains("[REDACTED_CARD]"))
    }

    @Test
    fun `TaskTraceStore enforces ring-buffer maxSessions and persists JSON round-trip`() {
        val store = TaskTraceStore(tmpDir.newFolder("traces"), maxSessions = 3, maxTotalBytes = 1024L * 1024L)
        for (i in 1..5) {
            val s = TaskTraceSession(
                sessionId = "sess_$i",
                startedAtMs = 1_000_000L + i * 1000L,
                endedAtMs = 1_000_500L + i * 1000L,
                goal = "测试任务 $i",
                outcome = "COMPLETED"
            )
            store.saveSession(s)
            // Ensure distinct mtime ordering on fast filesystems
            Thread.sleep(15L)
        }
        val recent = store.loadRecentSessions()
        assertEquals(3, recent.size)
        assertEquals("sess_5", recent.first().sessionId)
    }

    @Test
    fun `TaskTraceRecorder records turns, steps, anomalies, and renders Markdown summary`() {
        val store = TaskTraceStore(tmpDir.newFolder("rec_traces"))
        TaskTraceRecorder.initForTest(store)
        TaskTraceRecorder.startSession("在备忘录写入测试", modelName = "qwen-vl", backend = "A11y")
        TaskTraceRecorder.beginTurn(
            turn = 1,
            tier = "FAST",
            tierReason = "",
            pkgBefore = "com.miui.notes",
            controlCount = 12,
            treeHealthScore = 0.85f,
            captureChannel = "WINDOW_API34_ZERO_FLICKER",
            keyboardVisible = true,
            uiFpBefore = 111L,
            frameHashBefore = 222L
        )
        TaskTraceRecorder.recordVlmResult(420L, "steps=1, done=false")
        TaskTraceRecorder.recordStep("TYPE", target = "正文", durationMs = 180L, ok = true, note = "ime_submit_failed")
        TaskTraceRecorder.recordAnomaly(TraceAnomalyKind.IME_SUBMIT_FAILED, "回车提交失败", severity = "WARNING")
        TaskTraceRecorder.endTurn("com.miui.notes", 111L, 222L, guardKind = "STAGNANT_LOOP", guardSeverity = "CRITICAL", stagnantStreak = 2)
        TaskTraceRecorder.finishSession("FAILED", "测试结束")

        val md = TaskTraceRecorder.formatLatestMarkdown()
        assertTrue(md.contains("在备忘录写入测试"))
        assertTrue(md.contains("IME_SUBMIT_FAILED"))
        assertTrue(md.contains("STAGNANT_LOOP"))
        assertEquals(1, TaskTraceRecorder.stats.value.sessionCount)
        assertEquals(1, TaskTraceRecorder.stats.value.totalAnomalies)
    }

    @Test
    fun `GeminiLiveClient parseStepsArray handles system aliases, fallback keys, and 0-1 float coords`() {
        val arr = JSONArray()
            .put(JSONObject().put("action", "take_screenshot"))
            .put(JSONObject().put("action", "back"))
            .put(JSONObject().put("action", "tap").put("x", 0.5).put("y", 0.25))
            .put(JSONObject().put("action", "open_app").put("app_name", "设置"))
            .put(JSONObject().put("action", "click_number").put("element_id", 7))

        val steps = GeminiLiveClient.parseStepsArray(arr)
        assertEquals(5, steps.size)
        assertEquals(MobileAction.SYSTEM_ACTION, steps[0].action)
        assertEquals("take_screenshot", steps[0].text)
        assertEquals(MobileAction.SYSTEM_ACTION, steps[1].action)
        assertEquals("back", steps[1].text)
        assertEquals(MobileAction.TAP, steps[2].action)
        assertEquals(500, steps[2].x)
        assertEquals(250, steps[2].y)
        assertEquals(MobileAction.OPEN_APP, steps[3].action)
        assertEquals("设置", steps[3].text)
        assertEquals(MobileAction.CLICK_NUMBER, steps[4].action)
        assertEquals(7, steps[4].number)
    }

    @Test
    fun `SseStreamAssembler preserves valid tool steps when proxy omits finish_reason and uses namespaced tool name`() {
        val asm = VisionAiClient.SseStreamAssembler()
        asm.feedLine(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"default_api:mobile_action","arguments":"{\"steps\":[{\"action\":\"tap\",\"x\":500,\"y\":600}]}"}}]}}]}"""
        )
        // Proxy closes stream without finish_reason or [DONE]
        val plan = asm.finish()
        assertFalse("Valid parsed steps must not be wiped when finish_reason is omitted", plan.truncatedToolJson)
        assertEquals(1, plan.steps.size)
        assertEquals(MobileAction.TAP, plan.steps[0].action)
        assertEquals(500, plan.steps[0].x)
        assertEquals(600, plan.steps[0].y)
    }
}
