package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V750QwenDiveInspiredEnginesTest {

    // --- SelectiveExecutionFilter ---

    @Test
    fun selectiveExecutionFilterRejectsAmbientChatterOutsideFollowupWindow() {
        val nowMs = 100_000L
        val lastAddressedAtMs = nowMs - SelectiveExecutionFilter.FOLLOWUP_WINDOW_MS - 1_000L

        val laugh = SelectiveExecutionFilter.evaluate(
            rawText = "哈哈哈",
            nowMs = nowMs,
            lastAddressedAtMs = lastAddressedAtMs,
        )
        assertFalse(laugh.shouldProcess)

        val hum = SelectiveExecutionFilter.evaluate(
            rawText = "嗯",
            nowMs = nowMs,
            lastAddressedAtMs = lastAddressedAtMs,
        )
        assertFalse(hum.shouldProcess)
    }

    @Test
    fun selectiveExecutionFilterAcceptsExplicitCommandOutsideFollowupWindow() {
        val nowMs = 100_000L
        val result = SelectiveExecutionFilter.evaluate(
            rawText = "打开设置查一下电量",
            nowMs = nowMs,
            lastAddressedAtMs = 0L,
        )
        assertTrue(result.shouldProcess)
    }

    @Test
    fun selectiveExecutionFilterFollowupWindowAllowsConfirmationButRejectsLaugh() {
        val nowMs = 100_000L
        val lastAddressedAtMs = nowMs - 5_000L // within 15s follow-up window

        val confirmation = SelectiveExecutionFilter.evaluate(
            rawText = "好的",
            nowMs = nowMs,
            lastAddressedAtMs = lastAddressedAtMs,
        )
        assertTrue(confirmation.shouldProcess)

        val laughInWindow = SelectiveExecutionFilter.evaluate(
            rawText = "哈哈哈",
            nowMs = nowMs,
            lastAddressedAtMs = lastAddressedAtMs,
        )
        assertFalse(laughInWindow.shouldProcess)
    }

    @Test
    fun selectiveExecutionFilterForceAddressedAlwaysProcesses() {
        val laughForced = SelectiveExecutionFilter.evaluate(
            rawText = "哈哈哈",
            nowMs = 100_000L,
            lastAddressedAtMs = 0L,
            forceAddressed = true,
        )
        assertTrue(laughForced.shouldProcess)

        val humForced = SelectiveExecutionFilter.evaluate(
            rawText = "嗯",
            nowMs = 100_000L,
            lastAddressedAtMs = 0L,
            forceAddressed = true,
        )
        assertTrue(humForced.shouldProcess)
    }

    // --- FullDuplexVoiceRouter ---

    @Test
    fun fullDuplexVoiceRouterClassifiesBargeInStop() {
        val router = FullDuplexVoiceRouter()
        val decision = router.submitMidFlight("停下来")
        assertEquals(MidFlightRouteKind.BARGE_IN_STOP, decision.kind)
        assertTrue(router.drainLiveSteering().isEmpty())
        assertNull(router.pollNextChainedTask())
    }

    @Test
    fun fullDuplexVoiceRouterRoutesAndDrainsLiveSteering() {
        val router = FullDuplexVoiceRouter()
        val decision = router.submitMidFlight("不对，点下面那个按钮")
        assertEquals(MidFlightRouteKind.LIVE_STEERING, decision.kind)

        val drained = router.drainLiveSteering()
        assertEquals(listOf("不对，点下面那个按钮"), drained)
        assertTrue(router.drainLiveSteering().isEmpty())
    }

    @Test
    fun fullDuplexVoiceRouterQueuesChainedTaskWithConnectorStripped() {
        val router = FullDuplexVoiceRouter()
        val decision = router.submitMidFlight("然后帮我打开计算器")
        assertEquals(MidFlightRouteKind.CHAINED_QUEUE, decision.kind)
        assertEquals("帮我打开计算器", decision.cleanedText)
        assertEquals("帮我打开计算器", router.pollNextChainedTask())
        assertNull(router.pollNextChainedTask())
    }

    @Test
    fun fullDuplexVoiceRouterIgnoresAmbientWithoutEnqueueing() {
        val router = FullDuplexVoiceRouter()
        val decision = router.submitMidFlight("哈哈哈")
        assertEquals(MidFlightRouteKind.IGNORE_AMBIENT, decision.kind)
        assertTrue(router.drainLiveSteering().isEmpty())
        assertNull(router.pollNextChainedTask())
        assertEquals(0, router.queuedTaskCount())
    }

    // --- AntiFakeExplainGuard ---

    @Test
    fun antiFakeExplainGuardRejectsHollowReplyForExplainRequest() {
        val verdict = AntiFakeExplainGuard.evaluate(
            userGoal = "帮我总结一下当前页面",
            replyText = "已为你讲解",
        )
        assertTrue(verdict.shouldRejectDone)
        assertTrue(verdict.promptBlock.isNotBlank())
    }

    @Test
    fun antiFakeExplainGuardAcceptsSubstantiveGroundedSummary() {
        val summary = "当前页面显示系统设置中的电池信息：剩余电量为82%，当前处于省电模式关闭状态，预计还可正常使用约14小时30分钟，并列出后台耗电前三的应用。"
        assertTrue(summary.length >= 40)

        val verdict = AntiFakeExplainGuard.evaluate(
            userGoal = "帮我总结一下当前页面",
            replyText = summary,
        )
        assertFalse(verdict.shouldRejectDone)
    }

    @Test
    fun antiFakeExplainGuardAllowsDoneWhenRetryBudgetExhausted() {
        val verdict = AntiFakeExplainGuard.evaluate(
            userGoal = "帮我总结一下当前页面",
            replyText = "已为你讲解",
            retryCountAlreadyUsed = 1,
        )
        assertFalse(verdict.shouldRejectDone)
    }

    @Test
    fun antiFakeExplainGuardDoesNotRejectNonExplainActionRequest() {
        val verdict = AntiFakeExplainGuard.evaluate(
            userGoal = "打开微信",
            replyText = "已完成",
        )
        assertFalse(verdict.shouldRejectDone)
    }
}
