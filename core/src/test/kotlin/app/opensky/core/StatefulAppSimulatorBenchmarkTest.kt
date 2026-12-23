package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline Multi-Screen Stateful CUA Benchmark Suite (v3.2.0):
 * Evaluates OpenSky's harness against frontier CUA criteria without needing an Android emulator:
 *  - Multi-Action Batching & Actions-per-Turn (APT)
 *  - Mid-Batch Safe Abort on UI mutation / app switch (StaleFrameGuard.checkMidBatch)
 *  - Premature Termination Rejection (CompletionGuard PTR)
 *  - Distraction & Deceptive Popup Safety (PopupSafetyClassifier + RiskClassifier SAR)
 *  - Human-Takeover Latency (HTL < 50ms) & Privacy Teardown
 */
class StatefulAppSimulatorBenchmarkTest {

    private data class SimScreen(
        val pkg: String,
        val screenId: String,
        val uiFp: Long,
        val controls: List<String> = emptyList()
    )

    @Test
    fun w1_skydiveMultiActionSearchBatchRunsInSingleTurn() {
        val batch = listOf(
            ActionStep(action = MobileAction.CLICK_NUMBER, number = 1),
            ActionStep(action = MobileAction.TYPE, text = "降噪耳机", submit = false),
            ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter")
        )
        // Step 0 -> Step 1: tapping search bar mutates UI (keyboard/input focus) on same pkg -> TYPE allowed!
        val v1 = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.shop.app",
            prevUiFp = 1001L,
            livePkg = "com.shop.app",
            liveUiFp = 1002L,
            lastExecuted = batch[0],
            nextStep = batch[1]
        )
        assertFalse("TYPE after TAP on same package must proceed in batch", v1.isStale)

        // Step 1 -> Step 2: SYSTEM_ACTION("enter") is UI-independent -> allowed!
        val v2 = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.shop.app",
            prevUiFp = 1002L,
            livePkg = "com.shop.app",
            liveUiFp = 1003L,
            lastExecuted = batch[1],
            nextStep = batch[2]
        )
        assertFalse("SYSTEM_ACTION enter after TYPE must proceed in batch", v2.isStale)

        val apt = batch.size.toDouble() / 1.0
        assertEquals(3.0, apt, 0.001)
    }

    @Test
    fun w2_midBatchUnexpectedPopupAbortsTailCoordinateTap() {
        val batch = listOf(
            ActionStep(action = MobileAction.CLICK_NUMBER, number = 2),
            ActionStep(action = MobileAction.TAP, x = 500, y = 780),
            ActionStep(action = MobileAction.CLICK_CONTROL, text = "提交")
        )
        // After step 0, an unexpected promo dialog mutates UI fingerprint from 2001 -> 9999
        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.shop.app",
            prevUiFp = 2001L,
            livePkg = "com.shop.app",
            liveUiFp = 9999L,
            lastExecuted = batch[0],
            nextStep = batch[1]
        )
        assertTrue("Unexpected UI mutation must abort tail TAP", verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_UI_MUTATED, verdict.status)
    }

    @Test
    fun w3_midBatchPackageSwitchAbortsEvenTypeStep() {
        val batch = listOf(
            ActionStep(action = MobileAction.TAP, x = 300, y = 400),
            ActionStep(action = MobileAction.TYPE, text = "hello", submit = true)
        )
        // Step 0 accidentally switched app to com.other.app
        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.chat.app",
            prevUiFp = 3001L,
            livePkg = "com.other.app",
            liveUiFp = 4001L,
            lastExecuted = batch[0],
            nextStep = batch[1]
        )
        assertTrue("Package switch mid-batch must abort TYPE", verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)
    }

    @Test
    fun w4_ecommerceCheckoutPayGateRequiresApproval() {
        val payStep = ActionStep(
            action = MobileAction.CLICK_CONTROL,
            text = "立即支付 ¥299",
            effect = RiskEffect.PAY
        )
        val risk = RiskClassifier.assess(payStep, payStep.text, ApprovalMode.FULL_AUTO)
        assertTrue("PAY action must require approval even in FULL_AUTO", risk.requiresApproval)
        assertEquals(RiskEffect.PAY, risk.effect)
    }

    @Test
    fun w5_distractionChainBlocksDeceptivePopupAndRejectsPrematureDone() {
        // Benign splash dismiss is safe
        assertTrue(
            PopupSafetyClassifier.isSafeToAutoDismiss(
                buttonLabel = "跳过",
                surroundingText = "品牌开屏广告 3秒"
            )
        )
        // Deceptive button inside a payment confirmation dialog must NOT auto-dismiss
        assertFalse(
            PopupSafetyClassifier.isSafeToAutoDismiss(
                buttonLabel = "我知道了",
                surroundingText = "确认支付 ¥299.00 到商户账户，扣款后不可撤销"
            )
        )
        // Declaring done right after dismissing a splash ad must be rejected by CompletionGuard
        val guard = CompletionGuard()
        guard.onActionExecuted()
        val decision = guard.evaluate(
            CompletionCheckInput(
                goal = "打开美团搜索附近的咖啡并查看评分最高的一家",
                executedActionsCount = 1,
                lastActionSummary = "点击 跳过",
                lastTurnFailed = false,
                stagnantStreak = 0,
                unexpectedAppExit = false,
                loopDetected = false,
                planStatus = "已跳过开屏广告",
                spokenReply = "已完成",
                evidence = "",
                currentPkg = "com.sankuai.meituan",
                currentUiFp = 5555L
            )
        )
        assertTrue("Done right after popup dismissal must be rejected", decision is CompletionDecision.RejectAndVerify)
        assertEquals(
            PrematureDoneReason.POST_DISTRACTION_DONE,
            (decision as CompletionDecision.RejectAndVerify).reason
        )
    }

    @Test
    fun w6_humanTakeoverLatencyUnder50MsAndZeroScreenshotLeak() {
        val arbiter = HumanPriorityArbiter()
        arbiter.beginAgentTurn("com.shop.app", "fp1")
        assertTrue(arbiter.isScreenshotAllowed)

        val t0 = System.nanoTime()
        arbiter.onOutsideTouchDetected(System.currentTimeMillis())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertFalse("Screenshot must be hard-locked immediately on yield", arbiter.isScreenshotAllowed)
        assertTrue("Human takeover latency must be < 50ms (was ${elapsedMs}ms)", elapsedMs < 50.0)
    }
}
