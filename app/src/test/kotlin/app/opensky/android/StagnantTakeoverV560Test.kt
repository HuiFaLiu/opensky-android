package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Sora v5.6.0 stagnation auto-escalation takeover prompt helper
 * in [AgentOrchestrator].
 */
class StagnantTakeoverV560Test {

    @Test
    fun buildStagnantTakeoverMessageIncludesTurnsAndTargetHint() {
        val message = AgentOrchestrator.buildStagnantTakeoverMessage(5, "北京南站")
        assertTrue("Expected stagnant turn count '5' in: $message", message.contains("5"))
        assertTrue("Expected target hint '北京南站' in: $message", message.contains("北京南站"))
        assertTrue(
            "Expected manual tap guidance in: $message",
            message.contains("手动点击") || message.contains("下一步操作")
        )
    }

    @Test
    fun buildStagnantTakeoverMessageOmitsNullWhenTargetHintIsAbsent() {
        val message = AgentOrchestrator.buildStagnantTakeoverMessage(5, null)
        assertTrue("Expected stagnant turn count '5' in: $message", message.contains("5"))
        assertFalse("Expected no literal 'null' in: $message", message.contains("null"))
        assertTrue(
            "Expected manual tap guidance in: $message",
            message.contains("手动点击") || message.contains("下一步操作")
        )
    }
}
