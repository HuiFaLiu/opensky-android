package app.opensky.android

import app.opensky.core.ActionStep
import app.opensky.android.agent.StepDescriber
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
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

    @Test
    fun trailingUsageChunkAfterFinishReasonIsCapturedForKvCacheStats() {
        val asm = VisionAiClient.SseStreamAssembler()
        asm.feedLine(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_u\",\"function\":{\"name\":\"mobile_action\",\"arguments\":\"{\\\"steps\\\":[{\\\"action\\\":\\\"click\\\",\\\"x\\\":250,\\\"y\\\":500}]}\"}}]}}]}"
        )
        asm.feedLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
        // Provider sends trailing usage chunk after finish_reason and before [DONE]
        asm.feedLine("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1600,\"prompt_tokens_details\":{\"cached_tokens\":1200}}}")
        asm.feedLine("data: [DONE]")

        val result = asm.finish()
        assertEquals(1600, result.tokenUsage?.promptTokens)
        assertEquals(1200, result.tokenUsage?.cachedPromptTokens)
    }

    @Test
    fun stepDescriberNeverLeaksRawCoordinatesOrControlIds() {
        val controls = listOf(
            NormalizedControl(
                id = "1",
                name = "显示与亮度",
                role = "TextView",
                left = 40.0,
                top = 400.0,
                width = 920.0,
                height = 100.0,
                centerX = 500,
                centerY = 450
            )
        )
        val byControl = StepDescriber.describe(ActionStep(MobileAction.CLICK_NUMBER, number = 1), controls)
        assertEquals("点击「显示与亮度」", byControl)

        val fallbackRegion = StepDescriber.describe(ActionStep(MobileAction.TAP, x = 500, y = 159), emptyList())
        assertFalse("Must never expose raw coordinates", fallbackRegion.contains("500") || fallbackRegion.contains("159"))
        assertEquals("点击屏幕顶部", fallbackRegion)
    }

    @Test
    fun earlyArgumentsBeforeToolNameStillStreamStepPreview() {
        val previews = mutableListOf<ActionStep>()
        val asm = VisionAiClient.SseStreamAssembler(onStepPreview = { previews.add(it) })
        // Provider sends opening arguments fragment before function.name arrives
        asm.feedLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_early\",\"function\":{\"arguments\":\"{\\\"steps\\\":[{\\\"action\\\":\\\"click_number\\\",\\\"number\\\":3,\\\"abort_policy\\\":\\\"abort_on_pkg_change\\\"}\"}}]}}]}")
        asm.feedLine("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_early\",\"function\":{\"name\":\"mobile_action\",\"arguments\":\"]}\"}}]}}]}")
        asm.feedLine("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")
        asm.feedLine("data: [DONE]")

        val res = asm.finish()
        assertEquals(1, res.steps.size)
        assertEquals(1, previews.size)
        assertEquals(3, previews[0].number)
    }

    @Test
    fun `R-15 extractCachedPromptTokens falls back cleanly when prompt_tokens_details cached_tokens is zero`() {
        val fallbackDeepSeek = org.json.JSONObject(
            """{"prompt_tokens":1800,"completion_tokens":42,"prompt_tokens_details":{"cached_tokens":0},"prompt_cache_hit_tokens":1400}"""
        )
        assertEquals(1400, VisionAiClient.extractCachedPromptTokens(fallbackDeepSeek))

        val fallbackAnthropic = org.json.JSONObject(
            """{"prompt_tokens":1800,"prompt_tokens_details":{},"cache_read_input_tokens":950}"""
        )
        assertEquals(950, VisionAiClient.extractCachedPromptTokens(fallbackAnthropic))

        val fallbackDashScopeTopLevel = org.json.JSONObject(
            """{"prompt_tokens":1800,"cached_tokens":1280}"""
        )
        assertEquals(1280, VisionAiClient.extractCachedPromptTokens(fallbackDashScopeTopLevel))

        val asm = VisionAiClient.SseStreamAssembler()
        asm.feedLine("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
        asm.feedLine("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":2000,\"completion_tokens\":30,\"prompt_tokens_details\":{\"cached_tokens\":0},\"prompt_cache_hit_tokens\":1536}}")
        asm.feedLine("data: [DONE]")
        val res = asm.finish()
        assertEquals(1536, res.tokenUsage?.cachedPromptTokens)
        assertTrue(asm.hasTerminalDoneOrUsage())
    }

    @Test
    fun `R-17 TurnObservationManager computeSomSignature detects layout or label changes with identical control count`() {
        val c1 = app.opensky.core.NormalizedControl(
            id = "a", role = "button", name = "确定",
            left = 100.0, top = 200.0, width = 120.0, height = 60.0,
            centerX = 160, centerY = 230, clickable = true, enabled = true, className = "android.widget.Button"
        )
        val c2Moved = c1.copy(left = 400.0, centerX = 460)
        val c3Renamed = c1.copy(name = "取消")

        val sig1 = app.opensky.android.agent.TurnObservationManager.computeSomSignature(listOf(c1))
        val sig2 = app.opensky.android.agent.TurnObservationManager.computeSomSignature(listOf(c2Moved))
        val sig3 = app.opensky.android.agent.TurnObservationManager.computeSomSignature(listOf(c3Renamed))

        assertTrue(sig1 != 0L)
        assertTrue(sig1 != sig2)
        assertTrue(sig1 != sig3)
        assertEquals(0L, app.opensky.android.agent.TurnObservationManager.computeSomSignature(emptyList()))
    }
}
