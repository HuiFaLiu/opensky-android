package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HtmlSanitizeAndAppSpecV560Test {

    @Test
    fun `sanitizeMarkupText strips Amap font tag with encoded quotes`() {
        val raw = "<font color=&apos;@Color_Text_Brand&apos;>北京南站</font>"
        assertEquals("北京南站", ControlNormalizer.sanitizeMarkupText(raw))
    }

    @Test
    fun `sanitizeMarkupText strips bold tag and decodes ampersand entity`() {
        val raw = "普通文本 <b>高亮</b> &amp; 测试"
        assertEquals("普通文本 高亮 & 测试", ControlNormalizer.sanitizeMarkupText(raw))
    }

    @Test
    fun `sanitizeMarkupText handles escaped tags and collapses whitespace`() {
        val raw = "  &lt;span&gt;北京&lt;/span&gt;&nbsp;  南站<br/>  "
        assertEquals("北京 南站", ControlNormalizer.sanitizeMarkupText(raw))
    }

    @Test
    fun `normalize strips font markup from RawControl name`() {
        val raw = RawControl(
            id = "amap_sug_1",
            role = "textview",
            name = "<font color=&apos;@Color_Text_Brand&apos;>北京南站</font>",
            left = 100,
            top = 200,
            right = 400,
            bottom = 260,
            clickable = true
        )
        val normalized = ControlNormalizer.normalize(listOf(raw), screenWidth = 1080, screenHeight = 2400)
        assertEquals(1, normalized.size)
        assertEquals("北京南站", normalized[0].name)
    }

    @Test
    fun `CompletionGuard recognizes tv danmaku bili as satisfying B站 goal`() {
        val input = CompletionCheckInput(
            goal = "打开B站告诉我刚才那个视频的标题",
            executedActionsCount = 2,
            currentPkg = "tv.danmaku.bili",
            visitedPackages = setOf("tv.danmaku.bili")
        )
        assertNull(CompletionGuard.findMissingTargetAppLabel(input))
    }
}
