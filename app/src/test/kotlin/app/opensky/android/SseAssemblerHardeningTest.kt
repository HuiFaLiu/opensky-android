package app.opensky.android

import app.opensky.core.ActionStep
import app.opensky.core.MobileAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SseAssemblerHardeningTest {

    @Test
    fun whatwgMultiLineDataFramingAndBomParseCleanly() {
        val previews = mutableListOf<ActionStep>()
        val asm = VisionAiClient.SseStreamAssembler(
            onStepPreview = { previews.add(it) }
        )

        // UTF-8 BOM + SSE comment keep-alive + JSON split across multiple `data:` lines
        assertFalse(asm.feedLine("\uFEFF: keep-alive"))
        assertFalse(asm.feedLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"))
        assertFalse(asm.feedLine("data: \"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"mobile_action\",\"arguments\":\"{\\\"steps\\\":[{\\\"action\\\":\\\"click\\\",\\\"x\\\":320,\\\"y\\\":640,\\\"reason\\\":\\\"点击搜索\\\"}]}\"}}]}}]}"))
        assertFalse(asm.feedLine("")) // blank line flushes event
        assertTrue(asm.feedLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}"))
        assertTrue(asm.feedLine("data: [DONE]"))

        val result = asm.finish()
        assertFalse(result.truncatedToolJson)
        assertEquals(1, result.steps.size)
        assertEquals(MobileAction.TAP, result.steps[0].action)
        assertEquals(320, result.steps[0].x)
        assertEquals(640, result.steps[0].y)
        assertEquals(1, previews.size)
    }

    @Test
    fun idKeyedToolCallDedupPreventsIndexZeroCorruption() {
        val asm = VisionAiClient.SseStreamAssembler()

        // Provider emits two sequential tool calls both claiming index=0, distinguished by id
        asm.feedLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_first\",\"function\":{\"name\":\"mobile_action\",\"arguments\":\"{\\\"steps\\\":[{\\\"action\\\":\\\"click\\\",\\\"x\\\":100,\\\"y\\\":200}]}\"}}]}}]}"
        )
        asm.feedLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_second\",\"function\":{\"name\":\"mobile_action\",\"arguments\":\"{\\\"steps\\\":[{\\\"action\\\":\\\"type\\\",\\\"text\\\":\\\"Sora\\\"}]}\"}}]}}]}"
        )
        asm.feedLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
        asm.feedLine("data: [DONE]")

        val result = asm.finish()
        assertFalse(result.truncatedToolJson)
        assertEquals(2, result.steps.size)
        assertEquals(MobileAction.TAP, result.steps[0].action)
        assertEquals(MobileAction.TYPE, result.steps[1].action)
        assertEquals("Sora", result.steps[1].text)
    }

    @Test
    fun truncatedFinishReasonLengthDropsPartialSteps() {
        val asm = VisionAiClient.SseStreamAssembler()
        asm.feedLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_trunc\",\"function\":{\"name\":\"mobile_action\",\"arguments\":\"{\\\"steps\\\":[{\\\"action\\\":\\\"click\\\",\\\"x\\\":500\"}}]}}]}"
        )
        assertTrue(asm.feedLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}"))
        val result = asm.finish()
        assertTrue(result.truncatedToolJson)
        assertTrue(result.steps.isEmpty())
    }
}
