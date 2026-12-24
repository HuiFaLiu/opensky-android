package app.opensky.android

import app.opensky.core.MobileAction
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VisionAiPlanParsingV510Test {

    @Test
    fun `normalizeSystemActionName maps synonyms and preserves standard values`() {
        assertEquals("back", VisionAiClient.normalizeSystemActionName("press_back"))
        assertEquals("back", VisionAiClient.normalizeSystemActionName("go_back"))
        assertEquals("back", VisionAiClient.normalizeSystemActionName("  PRESS_BACK  "))
        assertEquals("home", VisionAiClient.normalizeSystemActionName("go_home"))
        assertEquals("home", VisionAiClient.normalizeSystemActionName("press_home"))
        assertEquals("enter", VisionAiClient.normalizeSystemActionName("ime_enter"))
        assertEquals("enter", VisionAiClient.normalizeSystemActionName("press_enter"))
        assertEquals("enter", VisionAiClient.normalizeSystemActionName("key_enter"))
        assertEquals("enter", VisionAiClient.normalizeSystemActionName("enter"))
        assertEquals("search", VisionAiClient.normalizeSystemActionName("search"))
        assertEquals("web_search:Sora AI", VisionAiClient.normalizeSystemActionName("web_search:Sora AI"))
        assertEquals("", VisionAiClient.normalizeSystemActionName(""))
        assertEquals("", VisionAiClient.normalizeSystemActionName("   "))
    }

    @Test
    fun `parseStepsFromArgs supports name, action_name, key, command, target, text, and action aliases for system_action`() {
        val args = JSONObject().put(
            "steps",
            JSONArray()
                .put(JSONObject().put("action", "system_action").put("name", "press_back"))
                .put(JSONObject().put("action", "system_action").put("action_name", "go_home"))
                .put(JSONObject().put("action", "system_action").put("key", "ime_enter"))
                .put(JSONObject().put("action", "system_action").put("command", "key_enter"))
                .put(JSONObject().put("action", "system_action").put("target", "search"))
                .put(JSONObject().put("action", "system_action").put("text", "go_back"))
                .put(JSONObject().put("action", "press_home"))
        )

        val steps = VisionAiClient.parseStepsFromArgs(args)
        assertEquals(7, steps.size)
        steps.forEach { assertEquals(MobileAction.SYSTEM_ACTION, it.action) }
        assertEquals("back", steps[0].text)
        assertEquals("home", steps[1].text)
        assertEquals("enter", steps[2].text)
        assertEquals("enter", steps[3].text)
        assertEquals("search", steps[4].text)
        assertEquals("back", steps[5].text)
        assertEquals("home", steps[6].text)
    }

    @Test
    fun `parseStepsFromArgs skips blank aliases and avoids echoing system_action as target`() {
        val args = JSONObject().put(
            "steps",
            JSONArray()
                .put(
                    JSONObject()
                        .put("action", "system_action")
                        .put("name", "   ")
                        .put("command", "")
                        .put("key", "go_home")
                )
                .put(JSONObject().put("action", "system_action"))
                .put(JSONObject().put("action", "tap").put("x", 100).put("y", 200))
        )

        val steps = VisionAiClient.parseStepsFromArgs(args)
        assertEquals(3, steps.size)
        assertEquals(MobileAction.SYSTEM_ACTION, steps[0].action)
        assertEquals("home", steps[0].text)
        assertEquals(MobileAction.SYSTEM_ACTION, steps[1].action)
        assertNull(steps[1].text)
        assertEquals(MobileAction.TAP, steps[2].action)
        assertEquals(100, steps[2].x)
        assertEquals(200, steps[2].y)
    }
}
