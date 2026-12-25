package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptV560Test {

    @Test
    fun `buildSystemPromptText preserves v530 v540 and v550 rules and stays app-agnostic`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        // v5.3.0
        assertTrue(prompt.contains("click_control"))
        assertTrue(prompt.contains("Semantic Multi-Step Chaining", ignoreCase = true))
        assertTrue(prompt.contains("live accessibility tree", ignoreCase = true))
        assertTrue(prompt.contains("pinch(x, y, scale)"))
        assertTrue(prompt.contains("scale > 1.0"))
        assertTrue(prompt.contains("scale < 1.0"))
        // v5.4.0
        assertTrue(prompt.contains("计数进度"))
        assertTrue(prompt.contains("X >= N"))
        assertTrue(prompt.contains("直播中"))
        assertTrue(prompt.contains("点击进入直播间"))
        assertTrue(prompt.contains("no feed like button", ignoreCase = true))
        assertTrue(prompt.contains("[click_number(like_btn), swipe(500, 750 -> 500, 250)]"))
        // v5.5.0
        assertTrue(prompt.contains("NEVER append `wait` after `swipe` or `scroll`"))
        assertTrue(prompt.contains("NO trailing `wait`"))
        assertTrue(prompt.contains("actual map/photo/PDF canvas is visibly rendered on screen"))
        assertTrue(prompt.contains("NOT on a search-results list"))
        assertTrue(prompt.contains("click the POI result row first"))
        assertTrue(prompt.contains("ONLY describe elements actually visible in the latest screenshot"))
        assertTrue(prompt.contains("never fabricate unseen map or page details"))
        assertTrue(prompt.contains("未点赞"))
        assertTrue(prompt.contains("喜欢"))
        assertTrue(prompt.contains("heart icon, NOT the comment bubble below it"))
        assertTrue(prompt.contains("do NOT press `system_action(\"home\")`"))
        assertTrue(prompt.contains("首页"))
        assertTrue(prompt.contains("Every `system_action` MUST include a non-empty `text`"))
        assertTrue(prompt.contains("every `click_number` MUST include a valid integer `number`"))
        // App-agnostic check
        assertFalse(prompt.contains("Valorant", ignoreCase = true))
        assertFalse(prompt.contains("Douyin", ignoreCase = true))
        assertFalse(prompt.contains("抖音"))
        assertFalse(prompt.contains("无畏契约"))
        assertFalse(prompt.contains("高德"))
        assertFalse(prompt.contains("哔哩哔哩"))
        assertFalse(prompt.contains("bilibili", ignoreCase = true))
    }

    @Test
    fun `buildSystemPromptText forbids clicking unresponsive control a 3rd time`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("NEVER click that same control number a 3rd time"))
        assertTrue(prompt.contains("\"搜索\" button"))
        assertTrue(prompt.contains("tap(x, y)"))
        assertTrue(prompt.contains("ask_user"))
    }

    @Test
    fun `buildSystemPromptText forbids trailing back after launching an app`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("NEVER append `system_action(\"back\")` after tapping an app icon or `open_app`"))
        assertTrue(prompt.contains("wait for the new app to render on the next turn first"))
    }

    @Test
    fun `buildSystemPromptText warns against repeating failed open_app alias`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("exact app name from the installed-apps list"))
        assertTrue(prompt.contains("if `open_app` fails once"))
        assertTrue(prompt.contains("instead of repeating the failed alias"))
    }
}
