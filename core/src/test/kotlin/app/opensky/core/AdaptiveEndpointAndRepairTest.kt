package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveEndpointAndRepairTest {

    // -------------------------------------------------------------------------
    // AdaptiveEndpointPolicy
    // -------------------------------------------------------------------------

    @Test
    fun `complete short command commits in 750 to 1050 ms window`() {
        val commands = listOf("今天天气怎么样", "打开微信", "打开小红书")
        for (cmd in commands) {
            val tooEarly = AdaptiveEndpointPolicy.evaluate(cmd, silenceDurationMs = 700L, speechDurationMs = 900L)
            assertFalse("Should not commit '$cmd' at 700ms", tooEarly.shouldCommit)
            assertTrue(
                "Required silence for '$cmd' should be in [750, 1050], got ${tooEarly.requiredSilenceMs}",
                tooEarly.requiredSilenceMs in 750L..1050L
            )

            val ready = AdaptiveEndpointPolicy.evaluate(cmd, silenceDurationMs = 850L, speechDurationMs = 900L)
            assertTrue("Should commit '$cmd' at 850ms", ready.shouldCommit)
            assertEquals("default_complete", ready.reason)
        }
    }

    @Test
    fun `dangling connectors and verbs extend hold to 1350-1550 ms`() {
        val incomplete = listOf(
            "帮我打开",
            "帮我打开美团然后",
            "帮我查一下明天去北京的",
            "帮我点一杯",
            "发微信",
            "还有",
            "顺便",
            "给我把",
            "定",
            "去",
            "买",
            "open the"
        )
        for (text in incomplete) {
            val decisionAt900 = AdaptiveEndpointPolicy.evaluate(text, silenceDurationMs = 900L, speechDurationMs = 1200L)
            assertFalse("Should NOT prematurely commit '$text' at 900ms", decisionAt900.shouldCommit)
            assertTrue(
                "Required silence for '$text' should be in [1350, 1550], got ${decisionAt900.requiredSilenceMs}",
                decisionAt900.requiredSilenceMs in 1350L..1550L
            )

            val decisionAt1200 = AdaptiveEndpointPolicy.evaluate(text, silenceDurationMs = 1200L, speechDurationMs = 1200L)
            assertFalse("Should NOT prematurely commit '$text' at 1200ms", decisionAt1200.shouldCommit)

            val decisionAt1500 = AdaptiveEndpointPolicy.evaluate(text, silenceDurationMs = 1500L, speechDurationMs = 1200L)
            assertTrue("Should commit '$text' at 1500ms", decisionAt1500.shouldCommit)
        }
    }

    @Test
    fun `active repair markers extend hold to 1550-1700 ms`() {
        val repairing = listOf(
            "打开抖音不对",
            "帮我点热拿铁不是",
            "换成",
            "定明天7点改成",
            "重说",
            "错了",
            "算了",
            "还是",
            "等一下"
        )
        for (text in repairing) {
            val at1200 = AdaptiveEndpointPolicy.evaluate(text, silenceDurationMs = 1200L, speechDurationMs = 1500L)
            assertFalse("Should NOT commit '$text' at 1200ms during repair", at1200.shouldCommit)
            assertTrue(
                "Required silence for '$text' should be in [1550, 1700], got ${at1200.requiredSilenceMs}",
                at1200.requiredSilenceMs in 1550L..1700L
            )
            assertTrue(at1200.reason.startsWith("repair_marker:"))

            val at1700 = AdaptiveEndpointPolicy.evaluate(text, silenceDurationMs = 1700L, speechDurationMs = 1500L)
            assertTrue("Should commit '$text' at 1700ms", at1700.shouldCommit)
        }
    }

    @Test
    fun `hard ceiling commits at 2100 ms regardless of incomplete clause or repair marker`() {
        val at2099 = AdaptiveEndpointPolicy.evaluate("帮我查一下明天去北京的", silenceDurationMs = 2099L, speechDurationMs = 1500L)
        assertTrue(at2099.shouldCommit) // above incomplete hold

        val repairAtCeiling = AdaptiveEndpointPolicy.evaluate("打开抖音不对", silenceDurationMs = 2100L, speechDurationMs = 1000L)
        assertTrue(repairAtCeiling.shouldCommit)
        assertEquals("hard_ceiling", repairAtCeiling.reason)
        assertEquals(2100L, repairAtCeiling.requiredSilenceMs)
    }

    @Test
    fun `server final commits immediately and empty text never commits`() {
        val empty = AdaptiveEndpointPolicy.evaluate("   ", silenceDurationMs = 5000L, speechDurationMs = 0L)
        assertFalse(empty.shouldCommit)
        assertEquals("empty_text", empty.reason)

        val finalDec = AdaptiveEndpointPolicy.evaluate("打开微信", silenceDurationMs = 0L, speechDurationMs = 600L, isFinalFromServer = true)
        assertTrue(finalDec.shouldCommit)
        assertEquals("server_final", finalDec.reason)
    }

    @Test
    fun `findDanglingTail handles trailing punctuation and ellipsis`() {
        assertEquals("的", AdaptiveEndpointPolicy.findDanglingTail("帮我查一下明天去北京的..."))
        assertEquals("然后", AdaptiveEndpointPolicy.findDanglingTail("帮我打开美团，然后，"))
        assertEquals("帮我打开", AdaptiveEndpointPolicy.findDanglingTail("帮我打开"))
        assertNull(AdaptiveEndpointPolicy.findDanglingTail("帮我打开高德地图然后查路线"))
    }

    // -------------------------------------------------------------------------
    // SelfRepairBuffer
    // -------------------------------------------------------------------------

    @Test
    fun `resolves full clause replacement with and without punctuation`() {
        val r1 = SelfRepairBuffer.resolve("打开抖音不对打开小红书")
        assertEquals("打开小红书", r1.resolvedText)
        assertTrue(r1.repairApplied)
        assertFalse(r1.requiresConfirmation)

        val r2 = SelfRepairBuffer.resolve("打开抖音，不对，打开小红书")
        assertEquals("打开小红书", r2.resolvedText)
        assertTrue(r2.repairApplied)
    }

    @Test
    fun `preserves action prefix when repair replaces only object slot`() {
        val r = SelfRepairBuffer.resolve("帮我点热拿铁不对换成冰美式")
        assertEquals("帮我点冰美式", r.resolvedText)
        assertTrue(r.repairApplied)
        assertFalse(r.requiresConfirmation)
    }

    @Test
    fun `resolves chained time slot self repair cleanly`() {
        val r = SelfRepairBuffer.resolve("定明天7点，不对8点，还是7点半吧")
        assertEquals("定明天7点半", r.resolvedText)
        assertTrue(r.repairApplied)
        assertFalse(r.requiresConfirmation)
    }

    @Test
    fun `detects destructive verbs and sets requiresConfirmation`() {
        val destructive = listOf(
            "帮我删除所有照片",
            "清空购物车",
            "支付订单",
            "转账给张三",
            "马上付款",
            "发送消息给老板",
            "确认下单"
        )
        for (text in destructive) {
            val r = SelfRepairBuffer.resolve(text)
            assertTrue("Expected requiresConfirmation=true for '$text'", r.requiresConfirmation)
            assertTrue(r.detectedDestructiveVerbs.isNotEmpty())
        }
    }

    @Test
    fun `stateful buffer accumulates chunks and clears cleanly`() {
        val buf = SelfRepairBuffer()
        buf.append("打开抖音")
        buf.append("，不对，")
        buf.append("打开小红书")
        val result = buf.resolve()
        assertEquals("打开小红书", result.resolvedText)
        assertTrue(result.repairApplied)

        buf.clear()
        assertEquals("", buf.raw())
        assertFalse(buf.resolve().repairApplied)
    }

    // -------------------------------------------------------------------------
    // StreamingIntentGate & StreamingPartialStabilizer
    // -------------------------------------------------------------------------

    @Test
    fun `StreamingIntentGate blocks all expanded repair and negation cues`() {
        val cues = listOf(
            "打开抖音不对",
            "打开淘宝不是京东",
            "打开微信换成小红书",
            "打开高德改成百度",
            "重说打开微信",
            "打开抖音错了",
            "还是打开小红书",
            "打开淘宝算了",
            "先别打开微信",
            "不用打开微信"
        )
        for (text in cues) {
            val d = StreamingIntentGate.evaluatePartial(text, speechDurationMs = 500L, openAppOnly = true)
            assertTrue("Expected Blocked for '$text', got $d", d is StreamingIntentGate.Decision.Blocked)
        }
    }

    @Test
    fun `StreamingIntentGate suppresses speculative pre-launch on dangling connectors`() {
        val incomplete = listOf(
            "帮我打开",
            "帮我打开高德地图然后",
            "帮我打开美团查一下",
            "帮我打开京东的"
        )
        for (text in incomplete) {
            val d = StreamingIntentGate.evaluatePartial(text, speechDurationMs = 600L, openAppOnly = true)
            assertEquals("Expected WaitMore for dangling '$text', got $d", StreamingIntentGate.Decision.WaitMore, d)
        }
    }

    @Test
    fun `StreamingPartialStabilizer conservative mode prevents 300ms premature launch`() {
        val conservative = StreamingPartialStabilizer.conservative()
        // At 350-500ms even with continuation clause, conservative mode waits
        val early = conservative.onPartial("帮我打开高德地图查路线", speechDurationMs = 500L)
        assertEquals(StreamingIntentGate.Decision.WaitMore, early)

        // Dangling tail always waits and resets consecutive counter
        val dangling = conservative.onPartial("帮我打开高德地图然后", speechDurationMs = 900L)
        assertEquals(StreamingIntentGate.Decision.WaitMore, dangling)

        // Once speech duration meets hold threshold on a complete continuation clause, it dispatches
        val ready = conservative.onPartial("帮我打开高德地图查路线", speechDurationMs = 900L)
        assertTrue(ready is StreamingIntentGate.Decision.Dispatch)
        assertEquals("高德地图", (ready as StreamingIntentGate.Decision.Dispatch).step.text)
    }

    @Test
    fun `StreamingPartialStabilizer default constructor remains backward compatible`() {
        val stab = StreamingPartialStabilizer()
        assertEquals(StreamingIntentGate.Decision.WaitMore, stab.onPartial("帮我打开微信", 310L))
        assertEquals(StreamingIntentGate.Decision.WaitMore, stab.onPartial("帮我打开高德地图", 340L))
        val d = stab.onPartial("帮我打开高德地图查路线", 420L)
        assertTrue(d is StreamingIntentGate.Decision.Dispatch)
        assertEquals("高德地图", (d as StreamingIntentGate.Decision.Dispatch).step.text)
        assertNotNull(stab.formatHint())
    }
}
