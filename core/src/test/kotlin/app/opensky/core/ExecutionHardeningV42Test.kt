package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionHardeningV42Test {

    @Test
    fun `ActionGuard treats Hamming distance at most 2 frame hash as unchanged for blinking cursors`() {
        val k1 = StateKey("com.example.chat", uiFingerprint = 0L, frameHash = 0x5A5A_1234_5678_9A00L)
        val k2 = StateKey("com.example.chat", uiFingerprint = 0L, frameHash = 0x5A5A_1234_5678_9A03L) // 2-bit diff
        val k3 = StateKey("com.example.chat", uiFingerprint = 0L, frameHash = 0x5A5A_1234_5678_9A07L) // 3-bit diff
        assertTrue(k1.matches(k2))
        assertFalse(k1.matches(k3))

        val guard = ActionGuard()
        val tap = listOf(ActionStep(action = MobileAction.TAP, x = 500, y = 500))
        val v1 = guard.evaluate(tap, beforeHash = 0x75A5_1234_5678_9F00L, afterHash = 0x75A5_1234_5678_9F01L, beforePkg = "com.app", afterPkg = "com.app")
        assertEquals(GuardKind.CLICK_NO_EFFECT, v1.kind)
        assertEquals(1, guard.stagnantStreak)
    }

    @Test
    fun `ActionGuard detects consecutive TYPE-without-submit churn in same app`() {
        val guard = ActionGuard()
        val type1 = listOf(ActionStep(action = MobileAction.TYPE, text = "hello", submit = true))
        val type2 = listOf(ActionStep(action = MobileAction.TYPE, text = "hello world", submit = true))

        val v1 = guard.evaluate(type1, beforeHash = 100L, afterHash = 200L, beforePkg = "com.browser", afterPkg = "com.browser")
        assertEquals(GuardKind.NONE, v1.kind)

        val v2 = guard.evaluate(type2, beforeHash = 200L, afterHash = 300L, beforePkg = "com.browser", afterPkg = "com.browser")
        assertEquals(GuardKind.STAGNANT_LOOP, v2.kind)
        assertEquals(GuardSeverity.CRITICAL, v2.severity)
        assertTrue(v2.message.orEmpty().contains("INPUT-SUBMIT CHURN"))
    }

    @Test
    fun `ControlNormalizer snapTapTarget does not hijack right-edge tap on wide composer bar container`() {
        val wideBar = NormalizedControl(
            id = "bar_1",
            role = "container",
            name = "输入消息",
            left = 40.0,
            top = 860.0,
            width = 920.0,
            height = 90.0,
            centerX = 500,
            centerY = 905,
            clickable = true
        )
        // Right-edge tap aimed at send icon at x=910 (> 40 + 920*0.72 = 702.4)
        val rightEdgeSnap = ControlNormalizer.snapTapTarget(listOf(wideBar), x = 910, y = 905)
        assertNull("Right-edge tap on wide horizontal bar should NOT snap to bar center", rightEdgeSnap)

        // Center tap on the bar still snaps cleanly
        val centerSnap = ControlNormalizer.snapTapTarget(listOf(wideBar), x = 480, y = 905)
        assertNotNull(centerSnap)
        assertEquals("bar_1", centerSnap?.id)
    }

    @Test
    fun `TaskMemory screenshotTaken flag survives note FIFO eviction`() {
        val mem = TaskMemory(maxLedgerSize = 4, maxNotes = 2)
        mem.addNote("screenshot=saved")
        assertTrue(mem.screenshotTaken)
        // Flood with protected & normal notes
        mem.addNote("result=1")
        mem.addNote("calc=2")
        mem.addNote("answer=3")
        mem.addNote("user_reply=4")
        assertTrue("screenshotTaken must remain true even after notes rotate", mem.screenshotTaken)

        val guard = CompletionGuard(maxChallenges = 2)
        val decision = guard.evaluate(
            CompletionCheckInput(
                goal = "查一下版本并截图保存",
                executedActionsCount = 3,
                spokenReply = "版本 15.0，已截图",
                evidence = "版本 15.0",
                memoryNotes = emptyList(),
                screenshotTaken = mem.screenshotTaken
            )
        )
        assertTrue(decision is CompletionDecision.Accept)
    }
}
