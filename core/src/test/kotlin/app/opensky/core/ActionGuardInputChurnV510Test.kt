package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionGuardInputChurnV510Test {

    @Test
    fun `same text typed twice in a row in Douyin triggers INPUT-SUBMIT CHURN`() {
        val guard = ActionGuard()
        val type666 = listOf(ActionStep(action = MobileAction.TYPE, text = "666"))

        val v1 = guard.evaluate(
            steps = type666,
            beforeHash = 1001L,
            afterHash = 1002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.NONE, v1.kind)

        val v2 = guard.evaluate(
            steps = type666,
            beforeHash = 1002L,
            afterHash = 1003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.STAGNANT_LOOP, v2.kind)
        assertEquals(GuardSeverity.CRITICAL, v2.severity)
        assertTrue(v2.message.orEmpty().contains("INPUT-SUBMIT CHURN"))
    }

    @Test
    fun `switching typed text from 666 to 雷军 resets counter and does not trigger INPUT-SUBMIT CHURN`() {
        val guard = ActionGuard()
        val type666 = listOf(ActionStep(action = MobileAction.TYPE, text = "666"))
        val clearAndTypeLeiJun = listOf(
            ActionStep(action = MobileAction.CLICK_CONTROL, text = "清空"),
            ActionStep(action = MobileAction.TYPE, text = "雷军")
        )

        val v1 = guard.evaluate(
            steps = type666,
            beforeHash = 2001L,
            afterHash = 2002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.NONE, v1.kind)

        val v2 = guard.evaluate(
            steps = clearAndTypeLeiJun,
            beforeHash = 2002L,
            afterHash = 2003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.NONE, v2.kind)
        assertFalse(v2.message.orEmpty().contains("INPUT-SUBMIT CHURN"))
    }

    @Test
    fun `subsequent TAP-only turn resets counter and never triggers INPUT-SUBMIT CHURN`() {
        val guard = ActionGuard()
        val type666 = listOf(ActionStep(action = MobileAction.TYPE, text = "666"))
        val tapOnly = listOf(ActionStep(action = MobileAction.TAP, x = 540, y = 1200))

        // First two turns trigger churn
        guard.evaluate(
            steps = type666,
            beforeHash = 3001L,
            afterHash = 3002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        val v2 = guard.evaluate(
            steps = type666,
            beforeHash = 3002L,
            afterHash = 3003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertTrue(v2.message.orEmpty().contains("INPUT-SUBMIT CHURN"))

        // T11: TAP-only turn (no TYPE) must reset and never report INPUT-SUBMIT CHURN
        val v3 = guard.evaluate(
            steps = tapOnly,
            beforeHash = 3003L,
            afterHash = 3003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertFalse(v3.message.orEmpty().contains("INPUT-SUBMIT CHURN"))
        assertEquals(GuardKind.CLICK_NO_EFFECT, v3.kind)

        // Following single TYPE("666") starts fresh at count=1 (no churn)
        val v4 = guard.evaluate(
            steps = type666,
            beforeHash = 3003L,
            afterHash = 3004L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.NONE, v4.kind)
    }

    @Test
    fun `TYPE plus submit click on 发送 with screen change resets counter cleanly`() {
        val guard = ActionGuard()
        val typeWithSend = listOf(
            ActionStep(action = MobileAction.TYPE, text = "你好"),
            ActionStep(action = MobileAction.CLICK_NUMBER, number = 12, text = "发送")
        )
        val typeAgain = listOf(ActionStep(action = MobileAction.TYPE, text = "你好"))

        val v1 = guard.evaluate(
            steps = typeWithSend,
            beforeHash = 4001L,
            afterHash = 4002L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.NONE, v1.kind)

        // Because the previous turn submitted and changed the screen, repeating the same text starts at 1
        val v2 = guard.evaluate(
            steps = typeAgain,
            beforeHash = 4002L,
            afterHash = 4003L,
            beforePkg = "com.ss.android.ugc.aweme",
            afterPkg = "com.ss.android.ugc.aweme"
        )
        assertEquals(GuardKind.NONE, v2.kind)
        assertFalse(v2.message.orEmpty().contains("INPUT-SUBMIT CHURN"))
    }
}
