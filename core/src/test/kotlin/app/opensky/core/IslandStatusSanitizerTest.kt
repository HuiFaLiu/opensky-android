package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IslandStatusSanitizerTest {

    @Test
    fun stripsGoalPrefixAndMapsBrowserOpen() {
        assertEquals(
            "正在打开浏览器",
            IslandStatusSanitizer.sanitize("Goal: 打开浏览器搜索明天上海宝山的天气")
        )
    }

    @Test
    fun mapsEnglishRecallThoughtToChineseCopy() {
        assertEquals(
            "回顾上一步",
            IslandStatusSanitizer.sanitize("recall previous screen to check search tab")
        )
    }

    @Test
    fun stripsTurnTokenAndMapsBacktrack() {
        assertEquals(
            "回顾上一步",
            IslandStatusSanitizer.sanitize("回溯 T9 查看 AI 搜索页是否有结果")
        )
    }

    @Test
    fun stripsQuotesAndEnglishTabToken() {
        val out = IslandStatusSanitizer.sanitize("""点击"AI搜索"tab查看是否有历史记录""")
        assertFalse(out.contains("\""))
        assertFalse(out.lowercase().contains("tab"))
        assertTrue(out.length <= IslandStatusSanitizer.DEFAULT_MAX_CHARS)
    }

    @Test
    fun stripsBatchPrefix() {
        assertEquals(
            "输入搜索内容",
            IslandStatusSanitizer.sanitize("批量 2/2 · 在搜索框输入「明天上海宝山天气」")
        )
    }

    @Test
    fun dropsPureEnglishInternalThought() {
        assertEquals(
            "思考中…",
            IslandStatusSanitizer.sanitize("Checking current hierarchy before tapping", isWorking = true)
        )
        assertEquals(
            "Sora",
            IslandStatusSanitizer.sanitize("Checking current hierarchy", isWorking = false)
        )
    }

    @Test
    fun clampsLongChineseTextWithinLimit() {
        val out = IslandStatusSanitizer.sanitize("正在整理天气信息并准备写入新建笔记", maxChars = 10)
        assertTrue(out.length <= 10)
        assertTrue(out.endsWith("…"))
    }
}
