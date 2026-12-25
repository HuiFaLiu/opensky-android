package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSpeedV570Test {

    @Test
    fun `buildSystemPromptText preserves v530 through v560 rules and stays app-agnostic`() {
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
        // v5.6.0
        assertTrue(prompt.contains("NEVER click that same control number a 3rd time"))
        assertTrue(prompt.contains("\"搜索\" button"))
        assertTrue(prompt.contains("tap(x, y)"))
        assertTrue(prompt.contains("ask_user"))
        assertTrue(prompt.contains("NEVER append `system_action(\"back\")` after tapping an app icon or `open_app`"))
        assertTrue(prompt.contains("wait for the new app to render on the next turn first"))
        assertTrue(prompt.contains("exact app name from the installed-apps list"))
        assertTrue(prompt.contains("if `open_app` fails once"))
        assertTrue(prompt.contains("instead of repeating the failed alias"))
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
    fun `buildSystemPromptText includes v570 high-value 2-step chaining examples`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("[click_number(search_bar), type(query)]"))
        assertTrue(prompt.contains("[click_number(like_btn), system_action(\"back\")]"))
        assertTrue(prompt.contains("[click_number(like_btn), swipe(500, 750 -> 500, 250)]"))
    }

    @Test
    fun `buildSystemPromptText guides closing filter overlays via backdrop or collapse instead of back`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("sort/filter option", ignoreCase = true))
        assertTrue(prompt.contains("dimmed backdrop or collapse button", ignoreCase = true))
        assertTrue(prompt.contains("do NOT press `system_action(\"back\")`"))
    }

    @Test
    fun `buildSystemPromptText keeps pinch away from floating bubbles and cards`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("empty/open canvas center", ignoreCase = true))
        assertTrue(prompt.contains("floating cards or clickable promo bubbles", ignoreCase = true))
        assertTrue(prompt.contains("accidental tap", ignoreCase = true))
    }

    @Test
    fun `buildSystemPromptText enforces concise direct done replies`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("concise and direct", ignoreCase = true))
        assertTrue(prompt.contains("without verbose filler", ignoreCase = true))
        assertTrue(prompt.contains("minimize latency", ignoreCase = true))
    }
}
