package app.opensky.android

import app.opensky.core.MobileAction
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchAndBatchPromptV530Test {

    @Test
    fun `parseStepsFromArgs parses pinch step with scale and duration_ms`() {
        val args = JSONObject().put(
            "steps",
            JSONArray().put(
                JSONObject()
                    .put("action", "pinch")
                    .put("x", 500)
                    .put("y", 500)
                    .put("scale", 1.8)
                    .put("duration_ms", 400)
            )
        )

        val steps = VisionAiClient.parseStepsFromArgs(args)
        assertEquals(1, steps.size)
        val step = steps[0]
        assertEquals(MobileAction.PINCH, step.action)
        assertEquals(500, step.x)
        assertEquals(500, step.y)
        assertEquals(1.8f, step.scale ?: Float.NaN, 0.0001f)
        assertEquals(400, step.durationMs)
    }

    @Test
    fun `parseStepsFromArgs parses 3-step semantic chain click_number type click_control`() {
        val args = JSONObject().put(
            "steps",
            JSONArray()
                .put(JSONObject().put("action", "click_number").put("number", 3))
                .put(JSONObject().put("action", "type").put("text", "Sora").put("submit", false))
                .put(JSONObject().put("action", "click_control").put("text", "搜索"))
        )

        val steps = VisionAiClient.parseStepsFromArgs(args)
        assertEquals(3, steps.size)
        assertEquals(MobileAction.CLICK_NUMBER, steps[0].action)
        assertEquals(3, steps[0].number)
        assertEquals(MobileAction.TYPE, steps[1].action)
        assertEquals("Sora", steps[1].text)
        assertEquals(false, steps[1].submit)
        assertEquals(MobileAction.CLICK_CONTROL, steps[2].action)
        assertEquals("搜索", steps[2].text)
    }

    @Test
    fun `buildSystemPromptText includes click_control chaining and pinch zoom guidance`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("click_control"))
        assertTrue(prompt.contains("Semantic Multi-Step Chaining", ignoreCase = true))
        assertTrue(prompt.contains("live accessibility tree", ignoreCase = true))
        assertTrue(prompt.contains("pinch(x, y, scale)"))
        assertTrue(prompt.contains("scale > 1.0"))
        assertTrue(prompt.contains("scale < 1.0"))
    }
}
