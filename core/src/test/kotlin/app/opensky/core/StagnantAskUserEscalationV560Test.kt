package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StagnantAskUserEscalationV560Test {

    private val tapSuggestion = listOf(ActionStep(action = MobileAction.TAP, x = 540, y = 420))

    @Test
    fun `turns 1 and 2 unchanged do not escalate to ask_user`() {
        val guard = ActionGuard()

        val v1 = guard.evaluate(
            steps = tapSuggestion,
            beforeHash = 1001L,
            afterHash = 1001L,
            beforePkg = "com.autonavi.minimap",
            afterPkg = "com.autonavi.minimap"
        )
        assertFalse(v1.shouldAskUser)
        assertNull(v1.askUserPrompt)

        val v2 = guard.evaluate(
            steps = tapSuggestion,
            beforeHash = 1001L,
            afterHash = 1001L,
            beforePkg = "com.autonavi.minimap",
            afterPkg = "com.autonavi.minimap"
        )
        assertFalse(v2.shouldAskUser)
        assertNull(v2.askUserPrompt)
        assertEquals(2, guard.stagnantStreak)
    }

    @Test
    fun `turns 3 and 4 unchanged return CRITICAL STAGNANT_LOOP without asking user yet`() {
        val guard = ActionGuard()

        repeat(2) {
            guard.evaluate(
                steps = tapSuggestion,
                beforeHash = 2001L,
                afterHash = 2001L,
                beforePkg = "com.autonavi.minimap",
                afterPkg = "com.autonavi.minimap"
            )
        }

        val v3 = guard.evaluate(
            steps = tapSuggestion,
            beforeHash = 2001L,
            afterHash = 2001L,
            beforePkg = "com.autonavi.minimap",
            afterPkg = "com.autonavi.minimap"
        )
        assertEquals(GuardKind.STAGNANT_LOOP, v3.kind)
        assertEquals(GuardSeverity.CRITICAL, v3.severity)
        assertFalse(v3.shouldAskUser)
        assertNull(v3.askUserPrompt)
        assertTrue(v3.message.orEmpty().contains("ask_user"))
        assertEquals(3, guard.stagnantStreak)

        val v4 = guard.evaluate(
            steps = tapSuggestion,
            beforeHash = 2001L,
            afterHash = 2001L,
            beforePkg = "com.autonavi.minimap",
            afterPkg = "com.autonavi.minimap"
        )
        assertEquals(GuardKind.STAGNANT_LOOP, v4.kind)
        assertEquals(GuardSeverity.CRITICAL, v4.severity)
        assertFalse(v4.shouldAskUser)
        assertNull(v4.askUserPrompt)
        assertEquals(4, guard.stagnantStreak)
    }

    @Test
    fun `turn 5 unchanged escalates to CRITICAL STAGNANT_LOOP with shouldAskUser and prompt`() {
        val guard = ActionGuard()
        assertEquals(5, ActionGuard.ASK_USER_STAGNANT_THRESHOLD)

        repeat(4) {
            val v = guard.evaluate(
                steps = tapSuggestion,
                beforeHash = 3001L,
                afterHash = 3001L,
                beforePkg = "com.autonavi.minimap",
                afterPkg = "com.autonavi.minimap"
            )
            assertFalse(v.shouldAskUser)
        }

        val v5 = guard.evaluate(
            steps = tapSuggestion,
            beforeHash = 3001L,
            afterHash = 3001L,
            beforePkg = "com.autonavi.minimap",
            afterPkg = "com.autonavi.minimap"
        )
        assertEquals(GuardKind.STAGNANT_LOOP, v5.kind)
        assertEquals(GuardSeverity.CRITICAL, v5.severity)
        assertTrue(v5.shouldAskUser)
        assertTrue(!v5.askUserPrompt.isNullOrBlank())
        assertTrue(v5.message.orEmpty().contains("ask_user"))
        assertEquals(5, guard.stagnantStreak)
    }

    @Test
    fun `genuine screen change resets stagnant streak and clears shouldAskUser`() {
        val guard = ActionGuard()

        repeat(5) {
            guard.evaluate(
                steps = tapSuggestion,
                beforeHash = 4001L,
                afterHash = 4001L,
                beforePkg = "com.autonavi.minimap",
                afterPkg = "com.autonavi.minimap"
            )
        }
        assertEquals(5, guard.stagnantStreak)

        val recovered = guard.evaluate(
            steps = listOf(ActionStep(action = MobileAction.TAP, x = 960, y = 210)),
            beforeHash = 4001L,
            afterHash = 9999L,
            beforePkg = "com.autonavi.minimap",
            afterPkg = "com.autonavi.minimap"
        )
        assertEquals(0, guard.stagnantStreak)
        assertFalse(recovered.shouldAskUser)
        assertNull(recovered.askUserPrompt)
        assertEquals(GuardKind.NONE, recovered.kind)
    }
}
