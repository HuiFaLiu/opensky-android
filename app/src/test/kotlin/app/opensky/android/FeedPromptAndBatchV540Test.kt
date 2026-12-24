package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedPromptAndBatchV540Test {

    @Test
    fun `buildSystemPromptText guides visual cues logos and English titles for feed screening`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("visual cues", ignoreCase = true))
        assertTrue(prompt.contains("logos", ignoreCase = true))
        assertTrue(prompt.contains("English", ignoreCase = true))
        assertTrue(prompt.contains("HUD/UI", ignoreCase = true))
        assertTrue(prompt.contains("hashtags", ignoreCase = true))
    }

    @Test
    fun `buildSystemPromptText skips livestream previews without feed like button`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("直播中"))
        assertTrue(prompt.contains("点击进入直播间"))
        assertTrue(prompt.contains("no feed like button", ignoreCase = true))
    }

    @Test
    fun `buildSystemPromptText encourages 1-turn click_number and swipe batching`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("[click_number(like_btn), swipe(500, 750 -> 500, 250)]"))
        assertTrue(prompt.contains("ONE turn", ignoreCase = true))
        assertTrue(prompt.contains("mid-batch", ignoreCase = true))
    }

    @Test
    fun `buildSystemPromptText honors live counting progress counter`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertTrue(prompt.contains("计数进度"))
        assertTrue(prompt.contains("X >= N"))
        assertTrue(prompt.contains("done"))
    }

    @Test
    fun `buildSystemPromptText remains app-agnostic without hardcoded game or app names`() {
        val prompt = VisionAiClient.buildSystemPromptText()
        assertFalse(prompt.contains("Valorant", ignoreCase = true))
        assertFalse(prompt.contains("Douyin", ignoreCase = true))
        assertFalse(prompt.contains("抖音"))
        assertFalse(prompt.contains("无畏契约"))
    }
}
