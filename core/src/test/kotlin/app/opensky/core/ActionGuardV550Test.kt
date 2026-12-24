package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionGuardV550Test {

    @Test
    fun `home action landing on launcher mid-task emits UNEXPECTED_APP_EXIT with intra-app navigation hint`() {
        val guard = ActionGuard()
        // Simulate an active mid-task session inside Douyin before pressing home.
        guard.evaluate(
            steps = listOf(ActionStep(action = MobileAction.CLICK_NUMBER, number = 1)),
            beforeHash = 900L,
            afterHash = 1001L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        val steps = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "home"))

        val verdict = guard.evaluate(
            steps = steps,
            beforeHash = 1001L,
            afterHash = 2002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.miui.home",
            isLauncherAfter = true
        )

        assertEquals(GuardKind.UNEXPECTED_APP_EXIT, verdict.kind)
        assertEquals(GuardSeverity.WARNING, verdict.severity)
        assertTrue(verdict.requiresRecovery)
        val msg = verdict.message.orEmpty()
        assertTrue(msg.contains("UNEXPECTED_APP_EXIT"))
        assertTrue(msg.contains("system_action(\"back\")"))
        assertTrue(msg.contains("首页"))
    }

    @Test
    fun `home action followed immediately by OPEN_APP does not emit UNEXPECTED_APP_EXIT`() {
        val guard = ActionGuard()
        val steps = listOf(
            ActionStep(action = MobileAction.SYSTEM_ACTION, text = "home"),
            ActionStep(action = MobileAction.OPEN_APP, text = "高德地图")
        )

        val verdict = guard.evaluate(
            steps = steps,
            beforeHash = 1001L,
            afterHash = 2002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.miui.home",
            isLauncherAfter = true
        )

        assertEquals(GuardKind.NONE, verdict.kind)
    }

    @Test
    fun `failed enter with unchanged UI emits tightened anti-enter-loop directive`() {
        val guard = ActionGuard()
        val enterStep = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter"))

        val verdict = guard.evaluate(
            steps = enterStep,
            beforeHash = 3001L,
            afterHash = 3001L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )

        assertEquals(GuardKind.STAGNANT_LOOP, verdict.kind)
        assertEquals(GuardSeverity.WARNING, verdict.severity)
        val msg = verdict.message.orEmpty()
        assertTrue(msg.contains("ENTER/SUBMIT FAILED"))
        assertTrue(msg.contains("Do NOT emit blank system_action() or repeat enter."))
        assertTrue(msg.contains("Do NOT call system_action(\"enter\") again"))
    }

    @Test
    fun `repeated failed enter escalates to CRITICAL with tightened directive`() {
        val guard = ActionGuard()
        val enterStep = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter"))

        guard.evaluate(
            steps = enterStep,
            beforeHash = 4001L,
            afterHash = 4002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme",
            stepFailed = true
        )
        val v2 = guard.evaluate(
            steps = enterStep,
            beforeHash = 4002L,
            afterHash = 4003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme",
            stepFailed = true
        )

        assertEquals(GuardKind.STAGNANT_LOOP, v2.kind)
        assertEquals(GuardSeverity.CRITICAL, v2.severity)
        assertTrue(v2.message.orEmpty().contains("Do NOT emit blank system_action() or repeat enter."))
    }
}
