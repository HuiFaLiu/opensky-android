package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptPrecisionV550Test {

    @Test
    fun `buildSystemPromptText preserves v530 and v540 contract assertions`() {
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
        // App-agnostic check
        assertFalse(prompt.contains("Valorant", ignoreCase = true))
        assertFalse(prompt.contains("Douyin", ignoreCase = true))
        assertFalse(prompt.contains("抖音"))
        assertFalse(prompt.contains("无畏契约"))
    }

    @Test
    fun `buildSystemPromptText forbids trailing wait after swipe or scroll`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("NEVER append `wait` after `swipe` or `scroll`"))
        assertTrue(prompt.contains("NO trailing `wait`"))
    }

    @Test
    fun `buildSystemPromptText requires visible map photo or PDF canvas before pinch`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("actual map/photo/PDF canvas is visibly rendered on screen"))
        assertTrue(prompt.contains("NOT on a search-results list"))
        assertTrue(prompt.contains("click the POI result row first"))
    }

    @Test
    fun `buildSystemPromptText requires anti hallucination evidence on done`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("ONLY describe elements actually visible in the latest screenshot"))
        assertTrue(prompt.contains("never fabricate unseen map or page details"))
    }

    @Test
    fun `buildSystemPromptText verifies heart icon label and forbids home for returning to feed`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("未点赞"))
        assertTrue(prompt.contains("喜欢"))
        assertTrue(prompt.contains("heart icon, NOT the comment bubble below it"))
        assertTrue(prompt.contains("do NOT press `system_action(\"home\")`"))
        assertTrue(prompt.contains("首页"))
    }

    @Test
    fun `buildSystemPromptText requires non-empty system_action text and valid click_number integer`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("Every `system_action` MUST include a non-empty `text`"))
        assertTrue(prompt.contains("every `click_number` MUST include a valid integer `number`"))
    }
}
