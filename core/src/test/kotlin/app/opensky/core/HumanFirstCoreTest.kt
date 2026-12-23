package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class HumanFirstCoreTest {

    @Test
    fun `B-10 StreamingIntentGate blocks negation prefixes and restricts openAppOnly to OPEN_APP`() {
        val negated = listOf("别打开微信", "不要打开高德地图", "不要点支付", "don't open chrome", "不用往下滑", "取消打开淘宝")
        for (utterance in negated) {
            val d = StreamingIntentGate.evaluatePartial(utterance, speechDurationMs = 500L, openAppOnly = true)
            assertTrue("Expected Blocked for '$utterance', got $d", d is StreamingIntentGate.Decision.Blocked)
        }

        // openAppOnly = true must NOT speculatively dispatch SCROLL / BACK / RECALL_SCREEN
        val nonOpen = listOf("往下滑看表格", "返回上一页", "刚才那个页面")
        for (utterance in nonOpen) {
            val d = StreamingIntentGate.evaluatePartial(utterance, speechDurationMs = 500L, openAppOnly = true)
            assertFalse("Expected non-Dispatch for '$utterance' in openAppOnly mode, got $d", d is StreamingIntentGate.Decision.Dispatch)
        }

        // Reversible OPEN_APP still dispatches
        val ok = StreamingIntentGate.evaluatePartial("帮我打开高德地图然后查路线", speechDurationMs = 500L, openAppOnly = true)
        assertTrue(ok is StreamingIntentGate.Decision.Dispatch)
        assertEquals(MobileAction.OPEN_APP, (ok as StreamingIntentGate.Decision.Dispatch).step.action)
    }

    @Test
    fun `B-10 BargeInController rejects casual 3-char chatter and accepts explicit cues or wake prefix`() {
        val chatter = listOf("吃饭了", "对对对", "真的吗", "你好呀", "今天天气不错")
        for (text in chatter) {
            val d = BargeInController.classifyInterrupt(text, activeGoal = "打开设置")
            assertEquals("Chatter '$text' must be ignored", BargeInController.Action.IGNORE, d.action)
        }

        // Explicit hard stop
        assertEquals(BargeInController.Action.HARD_STOP, BargeInController.classifyInterrupt("停下").action)
        assertEquals(BargeInController.Action.HARD_STOP, BargeInController.classifyInterrupt("cancel").action)
        // Low SNR hard stop rejected
        assertEquals(BargeInController.Action.IGNORE, BargeInController.classifyInterrupt("停", snrDb = 4f).action)

        // Explicit steer cue & wake prefix
        val steer = BargeInController.classifyInterrupt("等等，换成第二个", activeGoal = "买咖啡")
        assertEquals(BargeInController.Action.STEER_IN_PLACE, steer.action)
        assertTrue(steer.promptInjection.contains("USER_BARGE_IN_STEER"))

        val wakeSteer = BargeInController.classifyInterrupt("Sora，帮我搜瑞幸咖啡", activeGoal = "打开美团")
        assertEquals(BargeInController.Action.STEER_IN_PLACE, wakeSteer.action)
        assertEquals("帮我搜瑞幸咖啡", wakeSteer.cleanedDirective)
    }

    @Test
    fun `HumanPriorityArbiter enforces sub-50ms takeover, anti-self-trigger, epoch invalidation, and 0ms privacy teardown`() {
        val teardownFired = AtomicBoolean(false)
        val lastSnap = AtomicReference<PreYieldSnapshot?>()
        val arbiter = HumanPriorityArbiter(
            listener = object : HumanYieldListener {
                override fun onYielded(snapshot: PreYieldSnapshot, removeAllOverlays: Boolean) {
                    lastSnap.set(snapshot)
                    teardownFired.set(removeAllOverlays)
                }
            }
        )

        // 1. Anti-self-trigger: own overlay tap downTimeMs must be ignored
        val e1 = arbiter.beginAgentTurn(foregroundPkg = "com.tencent.mm", treeHash = "hashA")
        assertTrue(arbiter.isEpochCurrent(e1))
        assertTrue(arbiter.isScreenshotAllowed)
        arbiter.onOwnOverlayTouchDown(downTimeMs = 10_000L)
        assertFalse(arbiter.onOutsideTouchDetected(downTimeMs = 10_000L, nowMs = 10_016L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        // 2. Real outside touch triggers <50ms yield & invalidates epoch + screenshot gate
        val t0 = System.nanoTime()
        assertTrue(arbiter.onOutsideTouchDetected(downTimeMs = 10_500L, nowMs = 10_516L))
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Takeover must be <50ms, was ${elapsedMs}ms", elapsedMs < 50L)
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertFalse(arbiter.isEpochCurrent(e1))
        assertFalse(arbiter.isScreenshotAllowed)
        assertFalse(teardownFired.get())

        // 3. Resume generates [HUMAN_INTERVENED_RESUME] header and restores AGENT_ACTIVE
        val resumeHeader = arbiter.resumeFromYield(
            afterPkg = "com.tencent.mm",
            afterTreeHash = "hashB",
            userNote = "已输入验证码"
        )
        assertTrue(resumeHeader.startsWith("[HUMAN_INTERVENED_RESUME"))
        assertTrue(resumeHeader.contains("tree_changed=true"))
        assertTrue(resumeHeader.contains("已输入验证码"))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        // 4. Signal 2 (Gesture cancelled), Signal 3 (A11y user click outside lease), Signal 4 (Hardware stop)
        assertTrue(arbiter.onGestureCancelledBySystem(nowMs = 20_000L))
        assertEquals(TakeoverReason.GESTURE_CANCELLED_BY_HUMAN, lastSnap.get()?.reason)

        arbiter.beginAgentTurn(foregroundPkg = "com.taobao.taobao")
        assertTrue(arbiter.onAccessibilityUserEvent(eventType = 0x01, pkg = "com.taobao.taobao", nowMs = 25_000L))
        assertEquals(TakeoverReason.UNEXPECTED_A11Y_INTERACTION, lastSnap.get()?.reason)

        arbiter.beginAgentTurn(foregroundPkg = "com.taobao.taobao")
        assertTrue(arbiter.onHardwareStopKey(nowMs = 26_000L))
        assertEquals(TakeoverReason.HARDWARE_KEY_STOP, lastSnap.get()?.reason)

        // 5. Security/privacy barrier triggers synchronous 0ms full overlay teardown
        arbiter.beginAgentTurn(foregroundPkg = "com.eg.android.AlipayGphone")
        assertTrue(arbiter.onSecurityBarrierDetected("ERROR_TAKE_SCREENSHOT_SECURE_WINDOW", nowMs = 30_000L))
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertFalse(arbiter.isScreenshotAllowed)
        assertTrue("Security barrier MUST request 0ms full overlay removal", teardownFired.get())
    }

    @Test
    fun `RiskDegradationPolicy detects FLAG_SECURE, password focus, opaque sensitive screen, and 2x no-op taps`() {
        assertTrue(RiskDegradationPolicy.evaluate() is RiskDegradationPolicy.DegradationDecision.Proceed)

        val d1 = RiskDegradationPolicy.evaluate(secureWindowError = true)
        assertTrue(d1 is RiskDegradationPolicy.DegradationDecision.YieldToHuman && d1.clearAllOverlays)

        val d2 = RiskDegradationPolicy.evaluate(isPasswordFocused = true)
        assertTrue(d2 is RiskDegradationPolicy.DegradationDecision.YieldToHuman && d2.clearAllOverlays)

        val d3 = RiskDegradationPolicy.evaluate(lowEntropyBlackFrame = true, sparseSensitiveTree = true)
        assertTrue(d3 is RiskDegradationPolicy.DegradationDecision.YieldToHuman && d3.clearAllOverlays)

        val d4 = RiskDegradationPolicy.evaluate(consecutiveNoOpTaps = 2)
        assertTrue(d4 is RiskDegradationPolicy.DegradationDecision.YieldToHuman && d4.clearAllOverlays)
    }

    @Test
    fun `B-01 TaskSessionState and PlanOutcome distinguish double barge-in from empty completion`() {
        val state = TaskSessionState(goal = "帮我订一杯拿铁", maxTurns = 12)
        // Simulate 2 consecutive mid-think barge-ins
        repeat(2) { idx ->
            state.pendingBargeInHint = "[USER_BARGE_IN_STEER: 改成冰美式 #$idx]"
            val outcome: PlanOutcome<String> = PlanOutcome.InterruptedByBargeIn(state.pendingBargeInHint!!)
            assertTrue(outcome is PlanOutcome.InterruptedByBargeIn)
            val consumed = state.consumeBargeInHint()
            assertTrue(!consumed.isNullOrBlank())
            state.resetRecoverySignals(keepGuardHint = consumed)
            assertEquals(0, state.consecutiveEmptyPlans)
            assertFalse(state.completedNormally)
        }
    }
}
