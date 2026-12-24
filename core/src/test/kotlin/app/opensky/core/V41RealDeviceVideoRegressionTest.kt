package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V41RealDeviceVideoRegressionTest {

    @Test
    fun `LastTaskContext preserves failed task within 15-min TTL and rejects expired or completed`() {
        val now = 1_700_000_000_000L
        val failedCtx = LastTaskContext(
            originalGoal = "打开浏览器，搜索一下明天上海宝山的天气，截图，把截图和你总结的结果放入新建笔记里",
            terminationReason = TaskTerminationReason.FAILED,
            lastSummary = "模型连续未输出有效操作",
            completedSteps = listOf("打开浏览器", "输入「明天上海宝山天气」"),
            visitedPackages = setOf("com.android.browser"),
            memoryNotes = listOf("target_city=上海宝山"),
            lastPackage = "com.android.browser",
            lastTurnIndex = 4,
            timestampMs = now
        )
        assertTrue(failedCtx.isResumable(now + 5 * 60_000L))
        assertFalse(failedCtx.isResumable(now + 16 * 60_000L))

        val hint = failedCtx.formatResumeHint("请继续")
        assertTrue(hint.contains("打开浏览器，搜索一下明天上海宝山的天气"))
        assertTrue(hint.contains("继续完成原目标剩余所有子步骤"))

        val completedCtx = failedCtx.copy(terminationReason = TaskTerminationReason.COMPLETED)
        assertFalse(completedCtx.isResumable(now + 1_000L))
    }

    @Test
    fun `CompletionGuard blocks premature done when screenshot is requested but missing, and accepts once both screenshot and note app are present`() {
        val guard = CompletionGuard()
        val goal = "打开浏览器，搜索一下明天上海宝山的天气，截图，把截图和你总结的结果放入新建笔记里"

        val firstDecision = guard.evaluate(
            CompletionCheckInput(
                goal = goal,
                executedActionsCount = 5,
                lastActionSummary = "点击发送按钮",
                lastTurnFailed = false,
                stagnantStreak = 0,
                unexpectedAppExit = false,
                loopDetected = false,
                planStatus = "[x] 搜索天气",
                spokenReply = "明天上海宝山区阴转多云，6~11℃",
                evidence = "浏览器已显示明天上海宝山天气",
                currentPkg = "com.android.browser",
                currentUiFp = 1001L,
                visiblePageText = "上海宝山 明天 阴 6-11℃",
                visitedPackages = setOf("com.android.browser"),
                memoryNotes = emptyList(),
                lastExecutedAction = MobileAction.TAP
            )
        )
        assertTrue(firstDecision is CompletionDecision.RejectAndVerify)
        assertEquals(
            PrematureDoneReason.MISSING_SCREENSHOT,
            (firstDecision as CompletionDecision.RejectAndVerify).reason
        )

        // Same-screen retry must NOT bypass MISSING_SCREENSHOT
        val secondDecision = guard.evaluate(
            CompletionCheckInput(
                goal = goal,
                executedActionsCount = 5,
                lastActionSummary = "点击发送按钮",
                lastTurnFailed = false,
                stagnantStreak = 0,
                unexpectedAppExit = false,
                loopDetected = false,
                planStatus = "[x] 搜索天气",
                spokenReply = "明天上海宝山区阴转多云，6~11℃",
                evidence = "浏览器已显示明天上海宝山天气",
                currentPkg = "com.android.browser",
                currentUiFp = 1001L,
                visiblePageText = "上海宝山 明天 阴 6-11℃",
                visitedPackages = setOf("com.android.browser"),
                memoryNotes = emptyList(),
                lastExecutedAction = MobileAction.TAP
            )
        )
        assertTrue(secondDecision is CompletionDecision.RejectAndVerify)

        val finalDecision = guard.evaluate(
            CompletionCheckInput(
                goal = goal,
                executedActionsCount = 9,
                lastActionSummary = "保存新建笔记",
                lastTurnFailed = false,
                stagnantStreak = 0,
                unexpectedAppExit = false,
                loopDetected = false,
                planStatus = "[x] 搜索天气 [x] 截图 [x] 新建笔记并插入截图与总结",
                spokenReply = "已搜索明天上海宝山天气并截图，结果和截图均已保存到新建笔记。",
                evidence = "小米笔记新建页面已包含天气总结与截图",
                currentPkg = "com.miui.notes",
                currentUiFp = 2002L,
                visiblePageText = "明天上海宝山天气：阴转多云 6-11℃",
                visitedPackages = setOf("com.android.browser", "com.miui.notes"),
                memoryNotes = listOf("screenshot=saved_at_browser"),
                lastExecutedAction = MobileAction.TAP
            )
        )
        assertEquals(CompletionDecision.Accept, finalDecision)
    }

    @Test
    fun `TaskMemory protects screenshot notes from FIFO eviction`() {
        val mem = TaskMemory()
        mem.addNote("screenshot=saved_weather_page")
        for (i in 1..25) {
            mem.addNote("step_note_$i=filler_value_$i")
        }
        assertTrue(mem.allNotes().any { it.startsWith("screenshot=") })
    }

    @Test
    fun `ControlNormalizer snapTapTarget does not hijack right-edge send button tap into EditText center`() {
        val editBox = NormalizedControl(
            id = "e1",
            role = "edittext",
            name = "明天上海宝山天气",
            centerX = 480,
            centerY = 820,
            left = 60.0,
            top = 770.0,
            width = 840.0,
            height = 100.0,
            clickable = true
        )
        // Raw tap at x=870 (inside right 20% of edittext where embedded send icon sits) -> must NOT snap to x=480
        val rightEdgeSnap = ControlNormalizer.snapTapTarget(listOf(editBox), x = 870, y = 820)
        assertNull(rightEdgeSnap)

        // Raw tap just outside right edge at x=925 (standalone unlabeled send button) -> must NOT nearSnap into edittext
        val nearOutsideSnap = ControlNormalizer.snapTapTarget(listOf(editBox), x = 925, y = 820)
        assertNull(nearOutsideSnap)

        // Raw tap near center of edittext (x=450) still snaps normally
        val centerSnap = ControlNormalizer.snapTapTarget(listOf(editBox), x = 450, y = 820)
        assertEquals("e1", centerSnap?.id)
    }
}
