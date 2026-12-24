package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnterFailureAndStaleGuardV520Test {

    @Test
    fun `first failed enter with unchanged screen immediately emits anti-enter-loop directive`() {
        val guard = ActionGuard()
        val enterStep = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter"))

        val v1 = guard.evaluate(
            steps = enterStep,
            beforeHash = 1001L,
            afterHash = 1001L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.STAGNANT_LOOP, v1.kind)
        assertEquals(GuardSeverity.WARNING, v1.severity)
        assertTrue(v1.message.orEmpty().contains("ENTER/SUBMIT FAILED"))
        assertTrue(v1.message.orEmpty().contains("Do NOT call system_action(\"enter\") again"))
    }

    @Test
    fun `repeated failed enter escalates to CRITICAL even when frame hash changes`() {
        val guard = ActionGuard()
        val enterStep = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter"))

        val v1 = guard.evaluate(
            steps = enterStep,
            beforeHash = 2001L,
            afterHash = 2002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme",
            stepFailed = true
        )
        assertEquals(GuardKind.NONE, v1.kind)

        val v2 = guard.evaluate(
            steps = enterStep,
            beforeHash = 2002L,
            afterHash = 2003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme",
            stepFailed = true
        )
        assertEquals(GuardKind.STAGNANT_LOOP, v2.kind)
        assertEquals(GuardSeverity.CRITICAL, v2.severity)
        assertTrue(v2.message.orEmpty().contains("ENTER/SUBMIT FAILED"))
    }

    @Test
    fun `successful enter with screen change resets failed enter counter`() {
        val guard = ActionGuard()
        val enterStep = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "submit"))

        val v1 = guard.evaluate(
            steps = enterStep,
            beforeHash = 3001L,
            afterHash = 3002L,
            stepFailed = true
        )
        assertEquals(GuardKind.NONE, v1.kind)

        val v2 = guard.evaluate(
            steps = enterStep,
            beforeHash = 3002L,
            afterHash = 3003L,
            stepFailed = false
        )
        assertEquals(GuardKind.NONE, v2.kind)

        // Next isolated failed enter starts fresh at count=1 (no CRITICAL escalation)
        val v3 = guard.evaluate(
            steps = enterStep,
            beforeHash = 3003L,
            afterHash = 3004L,
            stepFailed = true
        )
        assertEquals(GuardKind.NONE, v3.kind)
    }

    @Test
    fun `StaleFrameGuard ignores transient SystemUI and IME packages`() {
        val tapStep = listOf(ActionStep(action = MobileAction.TAP, x = 540, y = 300))

        val systemUiVerdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 100L,
            livePkg = "com.android.systemui",
            liveUiFp = 100L,
            steps = tapStep
        )
        assertFalse(systemUiVerdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, systemUiVerdict.status)

        val miuiSystemUiVerdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 100L,
            livePkg = "com.miui.systemui.overlay",
            liveUiFp = 100L,
            lastExecuted = ActionStep(action = MobileAction.OPEN_APP, text = "抖音"),
            nextStep = ActionStep(action = MobileAction.TAP, x = 540, y = 300)
        )
        assertFalse(miuiSystemUiVerdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, miuiSystemUiVerdict.status)

        val imeVerdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 100L,
            livePkg = "com.sohu.inputmethod.sogou.xiaomi",
            liveUiFp = 100L,
            steps = tapStep
        )
        assertFalse(imeVerdict.isStale)
        assertEquals(StaleFrameStatus.FRESH, imeVerdict.status)
    }

    @Test
    fun `StaleFrameGuard still aborts on genuine foreground app switch`() {
        val tapStep = listOf(ActionStep(action = MobileAction.TAP, x = 540, y = 300))

        val verdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 100L,
            livePkg = "com.tencent.mm",
            liveUiFp = 100L,
            steps = tapStep
        )
        assertTrue(verdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, verdict.status)

        val midBatchVerdict = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 100L,
            livePkg = "com.tencent.mm",
            liveUiFp = 100L,
            lastExecuted = ActionStep(action = MobileAction.TAP, x = 200, y = 200),
            nextStep = ActionStep(action = MobileAction.CLICK_NUMBER, number = 5)
        )
        assertTrue(midBatchVerdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, midBatchVerdict.status)
    }
}
