package app.opensky.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperIslandProgressV520Test {

    @Test
    fun `buildShortCriticalText prefers real click action over bare step ratio`() {
        val chip = HyperIslandNotifier.buildShortCriticalText(4, 60, "正在点击「搜索」")
        assertTrue("Expected chip to contain 点击: $chip", chip.contains("点击"))
        assertTrue("Expected chip to contain 搜索: $chip", chip.contains("搜索"))
        assertNotEquals("4/60", chip)
        assertTrue("Expected chip length <= 7: $chip (${chip.length})", chip.length <= 7)
    }

    @Test
    fun `buildShortCriticalText prefers real input action within 7 chars`() {
        val chip = HyperIslandNotifier.buildShortCriticalText(8, 60, "正在输入「无脑」")
        assertTrue("Expected chip to contain 输入: $chip", chip.contains("输入"))
        assertNotEquals("8/60", chip)
        assertTrue("Expected chip length <= 7: $chip (${chip.length})", chip.length <= 7)
    }

    @Test
    fun `buildShortCriticalText falls back to step ratio when status is blank or generic`() {
        assertEquals("1/60", HyperIslandNotifier.buildShortCriticalText(1, 60, ""))
        assertEquals("1/60", HyperIslandNotifier.buildShortCriticalText(1, 60, "   "))
        assertEquals("1/60", HyperIslandNotifier.buildShortCriticalText(1, 60, "Sora"))
    }

    @Test
    fun `buildShortCriticalText strips step and Sora boilerplate prefixes`() {
        val fromStep = HyperIslandNotifier.buildShortCriticalText(4, 60, "第4步 · 正在点击搜索")
        assertTrue("Expected chip to contain 点击搜索: $fromStep", fromStep.contains("点击搜索"))
        assertTrue("Expected chip length <= 7: $fromStep", fromStep.length <= 7)

        val fromSora = HyperIslandNotifier.buildShortCriticalText(9, 60, "Sora · 正在发送消息")
        assertTrue("Expected chip to contain 发送消息: $fromSora", fromSora.contains("发送消息"))
        assertTrue("Expected chip length <= 7: $fromSora", fromSora.length <= 7)
    }

    @Test
    fun `buildFocusParamJson surfaces real action text and stays within 3072 bytes`() {
        val json = HyperIslandNotifier.buildFocusParamJson(
            title = "点击搜索 · 4/60",
            content = "正在点击「搜索」",
            step = 4,
            totalSteps = 60,
            isCompleted = false,
            cancel = false,
            enableFloat = false,
            protocolVersion = 3
        )
        assertTrue(
            "Expected focus param <= 3072 bytes, got ${json.toByteArray(Charsets.UTF_8).size}",
            json.toByteArray(Charsets.UTF_8).size <= HyperIslandNotifier.MAX_FOCUS_PARAM_BYTES
        )
        val paramV2 = JSONObject(json).getJSONObject("param_v2")
        val bigIsland = paramV2.getJSONObject("param_island").getJSONObject("bigIslandArea")
        val leftTitle = bigIsland.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").getString("title")
        val rightTitle = bigIsland.getJSONObject("imageTextInfoRight").getJSONObject("textInfo").getString("title")

        assertTrue("Expected left island title to contain 点击搜索: $leftTitle", leftTitle.contains("点击搜索"))
        assertEquals("4/60", rightTitle)
    }
}
