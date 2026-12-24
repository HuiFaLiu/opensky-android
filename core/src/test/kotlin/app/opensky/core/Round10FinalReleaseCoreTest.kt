package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 10 (v4.0.0) final closed-loop adversarial regression suite:
 * - R10-01: 3-slot multi-entity query verification + hub-and-spoke navigation without false OSCILLATION_LOOP
 * - R10-02: Cross-app fact retention under eviction pressure (protected calc + LRU refresh + >4 facts in prompt)
 * - R10-03: HumanPriorityArbiter active-lease touch does NOT poison lastOutsideTouchAtMs
 * - R10-04: StreamingStepExtractor ignores <think> inside JSON string literal without swallowing steps
 */
class Round10FinalReleaseCoreTest {

    @Test
    fun `R10-01 3-slot multi-entity query rejects partial or vague answers and hub-and-spoke avoids false loop`() {
        val guard = CompletionGuard()
        val goal = "查一下本机型号、内存和存储空间"

        // Arbitrary number + bare slot name without storage value -> MUST REJECT
        val fakeTwo = guard.evaluate(
            CompletionCheckInput(
                goal = goal,
                executedActionsCount = 3,
                lastActionSummary = "打开关于手机",
                spokenReply = "2026年 内存 16GB，存储页面已打开",
                evidence = "当前在存储页面",
                currentPkg = "com.android.settings",
                currentUiFp = 101L
            )
        )
        assertTrue("Arbitrary number + vague location must be rejected, got $fakeTwo", fakeTwo is CompletionDecision.RejectAndVerify)

        // Only 2 of 3 slots -> MUST REJECT
        val guard2 = CompletionGuard()
        val onlyTwoOfThree = guard2.evaluate(
            CompletionCheckInput(
                goal = goal,
                executedActionsCount = 4,
                lastActionSummary = "查看内存和存储",
                spokenReply = "内存 16GB，存储 512GB",
                evidence = "16GB / 512GB",
                currentPkg = "com.android.settings",
                currentUiFp = 102L
            )
        )
        assertTrue("Only 2 of 3 requested slots must be rejected, got $onlyTwoOfThree", onlyTwoOfThree is CompletionDecision.RejectAndVerify)

        // All 3 slots grounded -> MUST ACCEPT
        val guard3 = CompletionGuard()
        val fullThree = guard3.evaluate(
            CompletionCheckInput(
                goal = goal,
                executedActionsCount = 6,
                lastActionSummary = "查看全部三项信息",
                spokenReply = "本机型号 Xiaomi 15 Pro，内存 16GB，存储 512GB。",
                evidence = "型号 Xiaomi 15 Pro，内存 16GB，存储 512GB",
                currentPkg = "com.android.settings",
                currentUiFp = 103L
            )
        )
        assertTrue("All 3 slots grounded must be accepted, got $fullThree", fullThree is CompletionDecision.Accept)

        // Hub-and-spoke navigation: Settings(1) -> About(2) -> Settings(1) -> RAM(3) -> Settings(1) -> Storage(4)
        val ag = ActionGuard()
        val tap = listOf(ActionStep(MobileAction.TAP, x = 500, y = 500))
        val back = listOf(ActionStep(MobileAction.SYSTEM_ACTION, text = "back"))
        val transitions = listOf(
            Triple(tap, 1L, 2L),
            Triple(back, 2L, 1L),
            Triple(tap, 1L, 3L),
            Triple(back, 3L, 1L),
            Triple(tap, 1L, 4L)
        )
        transitions.forEachIndexed { idx, (steps, beforeFp, afterFp) ->
            val v = ag.evaluate(
                steps = steps,
                beforeHash = beforeFp,
                afterHash = afterFp,
                beforeUiFp = beforeFp,
                afterUiFp = afterFp,
                beforePkg = "com.android.settings",
                afterPkg = "com.android.settings"
            )
            assertFalse(
                "Hub-and-spoke step $idx must not emit false OSCILLATION_LOOP, got $v",
                v.kind == GuardKind.OSCILLATION_LOOP
            )
        }
    }

    @Test
    fun `R10-02 TaskMemory protects calc under eviction pressure and surfaces more than 4 cross-app facts`() {
        val mem = TaskMemory(maxLedgerSize = 8, maxNotes = 8)
        mem.autoCaptureCalculatorResult("96 × 48 = 4,608", "com.miui.calculator", turn = 1)
        mem.autoCapturePackageTransition("com.jingdong.app", "小米15 Pro ¥5299", turn = 2)
        mem.autoCapturePackageTransition("com.taobao.app", "小米15 Pro ¥5199", turn = 3)
        mem.autoCapturePackageTransition("com.xunmeng.pinduoduo", "小米15 Pro ¥5099", turn = 4)
        mem.autoCapturePackageTransition("com.sankuai.meituan", "小米15 Pro ¥5250", turn = 5)
        mem.autoCapturePackageTransition("com.ss.android.ugc.aweme", "小米15 Pro ¥5150", turn = 6)
        // Push extra non-protected facts beyond maxNotes=8
        for (i in 1..6) {
            mem.captureFact("temp_$i", "noise_$i", "com.noise.app", turn = 6 + i)
        }

        val facts = mem.capturedFacts()
        assertTrue("Protected 'calc' fact must survive eviction pressure", facts.containsKey("calc"))
        assertEquals("4,608", facts["calc"]?.value)

        // Verify formatForPrompt surfaces >4 extra facts
        val mem2 = TaskMemory(maxLedgerSize = 8, maxNotes = 8)
        mem2.autoCapturePackageTransition("com.jingdong.app", "京东 ¥5299", turn = 1)
        mem2.autoCapturePackageTransition("com.taobao.app", "淘宝 ¥5199", turn = 2)
        mem2.autoCapturePackageTransition("com.xunmeng.pinduoduo", "拼多多 ¥5099", turn = 3)
        mem2.autoCapturePackageTransition("com.sankuai.meituan", "美团 ¥5250", turn = 4)
        mem2.autoCapturePackageTransition("com.ss.android.ugc.aweme", "抖音 ¥5150", turn = 5)
        val prompt = mem2.formatForPrompt()
        assertTrue("Earliest JD fact must not be truncated by old takeLast(4) cap: $prompt", prompt.contains("5299"))
        assertTrue("Latest Douyin fact must be present: $prompt", prompt.contains("5150"))
    }

    @Test
    fun `R10-03 active touch lease does not poison lastOutsideTouchAtMs`() {
        val arbiter = HumanPriorityArbiter()
        arbiter.beginAgentTurn(foregroundPkg = "com.android.settings", nowMs = 1_000L)
        arbiter.acquireActionLease(ActionLeaseKind.TAP, durationMs = 200L, nowMs = 1_100L)

        // Agent's own synthetic tap fires ACTION_OUTSIDE during active lease
        val yielded = arbiter.onOutsideTouchDetected(downTimeMs = 1_150L, nowMs = 1_150L)
        assertFalse("Touch inside active lease must not yield", yielded)
        assertFalse(
            "Lease-suppressed synthetic touch must NOT poison hasRecentOutsideTouch()",
            arbiter.hasRecentOutsideTouch(withinMs = 1_200L, nowMs = 1_500L)
        )
    }

    @Test
    fun `R10-04 StreamingStepExtractor ignores think tag inside JSON string literal`() {
        val extractor = StreamingStepExtractor()
        val payload = """{"note":"button label contains <think> tag","steps":[{"action":"tap","x":500,"y":600}]}"""
        val rawSteps = extractor.feedDelta(payload)
        assertEquals("Literal <think> inside JSON note must not swallow steps", 1, rawSteps.size)
        assertTrue(rawSteps[0].contains("\"tap\""))
        assertTrue(rawSteps[0].contains("500"))
        assertTrue(rawSteps[0].contains("600"))
    }

    @Test
    fun `R10-05 CompletionGuard short ASCII status word boundary prevents Done from matching on`() {
        assertFalse("English 'Done' must NOT match status cue 'on'", CompletionGuard.hasConcreteAnswerEntity("Done"))
        assertTrue("Explicit 'Bluetooth is on' must match status cue 'on'", CompletionGuard.hasConcreteAnswerEntity("Bluetooth is on"))
    }
}
