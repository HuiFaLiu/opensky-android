package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealDeviceRegressionTest {

    @Test
    fun `touchYieldEnabled false suppresses outside touch, gesture cancel, a11y interaction, and app escape`() {
        val arbiter = HumanPriorityArbiter().apply {
            touchYieldEnabled = false
        }
        arbiter.beginAgentTurn(foregroundPkg = "com.microsoft.emmx", nowMs = 1_000L)

        assertFalse(arbiter.onOutsideTouchDetected(downTimeMs = 1_200L, nowMs = 2_000L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertFalse(arbiter.onGestureCancelledBySystem(nowMs = 2_100L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertFalse(arbiter.onAccessibilityUserEvent(eventType = 0x01, pkg = "com.microsoft.emmx", nowMs = 2_200L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertFalse(
            arbiter.onWindowChanged(
                newPkg = "com.miui.home",
                isSystemLauncherOrUi = true,
                isPrivacyDenylisted = false,
                nowMs = 2_300L
            )
        )
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        // Security / privacy barrier MUST still trigger even when touchYieldEnabled is false
        assertTrue(
            arbiter.onWindowChanged(
                newPkg = "com.eg.android.AlipayGphone",
                isPrivacyDenylisted = true,
                nowMs = 2_400L
            )
        )
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertEquals(TakeoverReason.SECURITY_OR_PRIVACY_BARRIER, arbiter.lastSnapshot?.reason)
    }

    @Test
    fun `resume button own-overlay touch suppresses HyperOS zero-downTime ACTION_OUTSIDE race`() {
        val arbiter = HumanPriorityArbiter().apply {
            touchYieldEnabled = true
        }
        arbiter.beginAgentTurn(foregroundPkg = "com.microsoft.emmx", nowMs = 10_000L)
        // User taps Resume (▶) on L2B thumb capsule
        arbiter.onOwnOverlayTouchDown(downTimeMs = 99_123L, nowMs = 10_100L)

        // 24ms later, L2A receives ACTION_OUTSIDE with mismatched/zero downTime on HyperOS
        val yielded = arbiter.onOutsideTouchDetected(downTimeMs = 0L, nowMs = 10_124L)
        assertFalse("Own-overlay touch within 350ms must suppress cross-window ACTION_OUTSIDE", yielded)
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        // Genuine user touch 600ms later MUST still yield
        val genuineYield = arbiter.onOutsideTouchDetected(downTimeMs = 99_800L, nowMs = 10_700L)
        assertTrue(genuineYield)
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
    }

    @Test
    fun `StaleFrameGuard allows TYPE on same-package UI mutation but aborts on package switch`() {
        val typeSteps = listOf(ActionStep(MobileAction.TYPE, text = "扫雷游戏"))
        val samePkg = StaleFrameGuard.check(
            plannedPkg = "com.microsoft.emmx",
            plannedUiFp = 111L,
            livePkg = "com.microsoft.emmx",
            liveUiFp = 222L,
            steps = typeSteps
        )
        assertFalse("TYPE on same package should not be blocked by background UI churn", samePkg.isStale)

        val switchedPkg = StaleFrameGuard.check(
            plannedPkg = "com.microsoft.emmx",
            plannedUiFp = 111L,
            livePkg = "com.tencent.mm",
            liveUiFp = 222L,
            steps = typeSteps
        )
        assertTrue(switchedPkg.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, switchedPkg.status)
    }

    @Test
    fun `TaskSessionState retains stepHistory and lastTurnIndex across recovery reset`() {
        val state = TaskSessionState(goal = "打开Edge搜索扫雷游戏", maxTurns = 60)
        state.lastTurnIndex = 3
        state.stepHistory.add("Turn 1: 打开 Edge -> ok")
        state.stepHistory.add("Turn 2: 点击搜索框 -> ok")
        state.resetRecoverySignals()

        assertEquals(3, state.lastTurnIndex)
        assertEquals(2, state.stepHistory.size)
        assertEquals("Turn 1: 打开 Edge -> ok", state.stepHistory.first())
    }

    @Test
    fun `Sora wake word works across WakeWordMatcher and BargeInController`() {
        val hit = WakeWordMatcher.match("Sora，打开设置")
        assertTrue(hit.matched)
        assertEquals("打开设置", hit.command)

        val steer = BargeInController.classifyInterrupt("Sora，帮我改搜旧金山天气", activeGoal = "搜扫雷")
        assertEquals(BargeInController.Action.STEER_IN_PLACE, steer.action)
    }
}
