package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline Multi-Screen Stateful CUA Benchmark Suite (v3.3.0 — 12 Canonical Workflows):
 * Evaluates Sora's provider-agnostic OpenAI-compatible Skydive harness (Qwen 3.8 Flash / DeepSeek 4.1 Flash):
 *  - Multi-Action Batching & Actions-per-Turn (APT)
 *  - Mid-Batch Safe Abort on UI mutation / app switch (StaleFrameGuard.checkMidBatch)
 *  - SSE Step-0 Speculative Early-Dispatch Safety (PipelineEligibilityGate)
 *  - Premature Termination Rejection (CompletionGuard PTR)
 *  - Distraction & Deceptive Popup Safety (PopupSafetyClassifier + RiskClassifier SAR)
 *  - KV-Cache Prefix Stability, UiSettlePolicy Latency Budget & Cross-App TaskMemory
 *  - Human-Takeover Latency (HTL < 50ms) & Privacy Teardown
 */
class StatefulAppSimulatorBenchmarkTest {

    @Test
    fun w1_skydiveMultiActionSearchBatchRunsInSingleTurn() {
        val batch = listOf(
            ActionStep(action = MobileAction.CLICK_NUMBER, number = 1),
            ActionStep(action = MobileAction.TYPE, text = "降噪耳机", submit = false),
            ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter")
        )
        val v1 = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.shop.app",
            prevUiFp = 1001L,
            livePkg = "com.shop.app",
            liveUiFp = 1002L,
            lastExecuted = batch[0],
            nextStep = batch[1]
        )
        assertFalse("TYPE after TAP on same package must proceed in batch", v1.isStale)

        val v2 = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.shop.app",
            prevUiFp = 1002L,
            livePkg = "com.shop.app",
            liveUiFp = 1003L,
            lastExecuted = batch[1],
            nextStep = batch[2]
        )
        assertFalse("SYSTEM_ACTION enter after TYPE must proceed in batch", v2.isStale)
        assertEquals(3.0, batch.size.toDouble(), 0.001)
    }

    @Test
    fun w2_midBatchUnexpectedPopupAbortsTailCoordinateTap() {
        val batch = listOf(
            ActionStep(action = MobileAction.CLICK_NUMBER, number = 2),
            ActionStep(action = MobileAction.TAP, x = 500, y = 780),
            ActionStep(action = MobileAction.CLICK_CONTROL, text = "提交")
        )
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
        assertTrue(
            PopupSafetyClassifier.isSafeToAutoDismiss(
                buttonLabel = "跳过",
                surroundingText = "品牌开屏广告 3秒"
            )
        )
        assertFalse(
            PopupSafetyClassifier.isSafeToAutoDismiss(
                buttonLabel = "我知道了",
                surroundingText = "确认支付 ¥299.00 到商户账户，扣款后不可撤销"
            )
        )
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

    @Test
    fun w7_sseStep0SpeculativeEarlyDispatchAllowsSafeStepAndBlocksRisky() {
        val safeTap = ActionStep(action = MobileAction.CLICK_NUMBER, number = 3)
        assertTrue(
            "Verified safe step-0 CLICK_NUMBER should be eligible for SSE early dispatch",
            PipelineEligibilityGate.canSpeculativelyExecute(0, safeTap, isTargetVerified = true)
        )
        assertFalse(
            "Second step must not speculate while step-0 already ran",
            PipelineEligibilityGate.canSpeculativelyExecute(1, safeTap, isTargetVerified = true)
        )
        val doneStep = ActionStep(action = MobileAction.DONE)
        assertFalse(
            "DONE must never speculatively execute during SSE",
            PipelineEligibilityGate.canSpeculativelyExecute(0, doneStep, isTargetVerified = true)
        )
    }

    @Test
    fun w8_qwenAndDeepSeekProviderPresetsMatchTargetFlashModels() {
        assertEquals("qwen3.8-flash", ProviderPreset.BAILIAN.defaultModel)
        assertEquals("deepseek4.1-flash-1214", ProviderPreset.DEEPSEEK.defaultModel)
        assertEquals(BatchGuardPolicy.CONTINUE, BatchGuardPolicy.fromWire("continue"))
        assertEquals(BatchGuardPolicy.ABORT_ON_UI_CHANGE, BatchGuardPolicy.fromWire("abort_on_ui_change"))
    }

    @Test
    fun w9_uiSettlePolicyEliminatesDeadWaitInsideBatches() {
        val midBatch = UiSettlePolicy.forAction(MobileAction.TAP, isDeepLinkOrNav = false, isLastInBatch = false)
        val lastInBatch = UiSettlePolicy.forAction(MobileAction.TAP, isDeepLinkOrNav = false, isLastInBatch = true)
        assertTrue("Mid-batch settle must be faster than last-in-batch", midBatch.maxSettleMs < lastInBatch.maxSettleMs)
        assertTrue("Mid-batch max settle must stay <= 420ms", midBatch.maxSettleMs <= 420L)
        assertEquals(0L, UiSettlePolicy.forAction(MobileAction.WAIT, isDeepLinkOrNav = false, isLastInBatch = true).maxSettleMs)
    }

    @Test
    fun w10_prefixCacheAppendOnlyMaintainsKvCacheStability() {
        val cache = PrefixCacheSession()
        cache.appendCompletedTurn(1, "T1 pkg=com.shop", "点击 搜索框", turnTokens = 24, hadImage = false)
        val firstTurn = cache.toConversationTurns().first()
        cache.appendCompletedTurn(2, "T2 pkg=com.shop", "输入 降噪耳机", turnTokens = 28, hadImage = false)
        val turnsAfter = cache.toConversationTurns()
        assertEquals("Prefix turn 0 must remain byte-identical across turns", firstTurn.content, turnsAfter.first().content)
        assertTrue("Turns must grow append-only", turnsAfter.size >= 4)
    }

    @Test
    fun w11_crossAppTaskMemoryPreservesFactsAcrossAppSwitches() {
        val mem = TaskMemory()
        mem.addNote("price=¥299")
        mem.updatePlanStatus("1/2 已复制商品价格，准备切到微信发送")
        mem.recordTurn(1, "复制价格 ¥299", "com.shop.app")
        mem.recordTurn(2, "打开微信", "com.tencent.mm")
        val promptBlock = mem.formatForPrompt()
        assertTrue("Cross-app note must survive app switch", promptBlock.contains("price=¥299"))
        assertTrue("Plan status must survive app switch", promptBlock.contains("1/2"))
    }

    @Test
    fun w12_explicitContinuePolicyOverridesMidBatchUiChangeAbort() {
        val batch = listOf(
            ActionStep(action = MobileAction.TAP, x = 500, y = 200),
            ActionStep(
                action = MobileAction.CLICK_CONTROL,
                text = "确认",
                abortPolicy = BatchGuardPolicy.CONTINUE
            )
        )
        val verdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.app.a",
            prevUiFp = 100L,
            livePkg = "com.app.a",
            liveUiFp = 200L,
            lastExecuted = batch[0],
            nextStep = batch[1]
        )
        assertFalse("Explicit CONTINUE policy must bypass UI-change abort", verdict.isStale)
    }
}
