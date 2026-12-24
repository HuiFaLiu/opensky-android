package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v5.1.0 regression test replaying the real-device Douyin (com.ss.android.ugc.aweme)
 * T8–T11 trace sequence against [ActionGuard].
 */
class DouyinTraceRegressionV510Test {

    @Test
    fun douyinTrace_t8ToT11_churnTriggersOnlyOnConsecutiveIdenticalTypeAndResetsOnNewTextOrNonType() {
        val guard = ActionGuard()
        val pkg = "com.ss.android.ugc.aweme"

        // T8: TYPE("666") + TAP -> clean (first type of "666", no churn)
        val t8Verdict = guard.evaluate(
            steps = listOf(
                ActionStep(action = MobileAction.TYPE, text = "666"),
                ActionStep(action = MobileAction.TAP, x = 500, y = 800)
            ),
            beforeHash = 0x1001_0000_0000_0001L,
            afterHash = 0x1002_0000_0000_0002L,
            beforeUiFp = 1001L,
            afterUiFp = 1002L,
            beforePkg = pkg,
            afterPkg = pkg
        )
        assertEquals(GuardKind.NONE, t8Verdict.kind)
        assertFalse(
            "T8 must not trigger INPUT-SUBMIT CHURN",
            t8Verdict.message?.contains("INPUT-SUBMIT CHURN") == true
        )

        // T9: CLICK_NUMBER("发条评论") + TYPE("666") + SWIPE -> 2nd consecutive identical "666" type triggers churn
        val t9Verdict = guard.evaluate(
            steps = listOf(
                ActionStep(action = MobileAction.CLICK_NUMBER, number = 1, text = "发条评论"),
                ActionStep(action = MobileAction.TYPE, text = "666"),
                ActionStep(action = MobileAction.SWIPE, x = 500, y = 700, x2 = 500, y2 = 300)
            ),
            beforeHash = 0x1002_0000_0000_0002L,
            afterHash = 0x1003_0000_0000_0003L,
            beforeUiFp = 1002L,
            afterUiFp = 1003L,
            beforePkg = pkg,
            afterPkg = pkg
        )
        assertEquals(GuardKind.STAGNANT_LOOP, t9Verdict.kind)
        assertEquals(GuardSeverity.CRITICAL, t9Verdict.severity)
        assertTrue(
            "T9 must trigger INPUT-SUBMIT CHURN on 2nd consecutive identical TYPE(\"666\"), got: ${t9Verdict.message}",
            t9Verdict.message?.contains("INPUT-SUBMIT CHURN") == true
        )

        // T10: CLICK_NUMBER("清空") + TYPE("雷军") -> different text resets churn counter -> NO churn
        val t10Verdict = guard.evaluate(
            steps = listOf(
                ActionStep(action = MobileAction.CLICK_NUMBER, number = 2, text = "清空"),
                ActionStep(action = MobileAction.TYPE, text = "雷军")
            ),
            beforeHash = 0x1003_0000_0000_0003L,
            afterHash = 0x1004_0000_0000_0004L,
            beforeUiFp = 1003L,
            afterUiFp = 1004L,
            beforePkg = pkg,
            afterPkg = pkg
        )
        assertNotEquals(GuardKind.STAGNANT_LOOP, t10Verdict.kind)
        assertFalse(
            "T10 with different text \"雷军\" must reset churn counter and NOT trigger INPUT-SUBMIT CHURN, got: ${t10Verdict.message}",
            t10Verdict.message?.contains("INPUT-SUBMIT CHURN") == true
        )

        // T11: TAP(875, 77) (no TYPE step) -> resets churn counter -> NO churn
        val t11Verdict = guard.evaluate(
            steps = listOf(
                ActionStep(action = MobileAction.TAP, x = 875, y = 77)
            ),
            beforeHash = 0x1004_0000_0000_0004L,
            afterHash = 0x1005_0000_0000_0005L,
            beforeUiFp = 1004L,
            afterUiFp = 1005L,
            beforePkg = pkg,
            afterPkg = pkg
        )
        assertNotEquals(GuardKind.STAGNANT_LOOP, t11Verdict.kind)
        assertFalse(
            "T11 with no TYPE step must reset churn counter and NOT trigger INPUT-SUBMIT CHURN, got: ${t11Verdict.message}",
            t11Verdict.message?.contains("INPUT-SUBMIT CHURN") == true
        )
    }
}
