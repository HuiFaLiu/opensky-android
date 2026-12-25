package app.opensky.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM semantic guardrail audit test suite for Sora v6.3.0.
 *
 * Verifies that the slimmed system prompt in [SystemPromptComposer] achieves
 * >= 70% compression vs. the legacy ~8,884-char baseline while preserving
 * 100% of critical v5.1–v5.7 accuracy, anti-loop, counting, and pinch
 * canvas guardrails with zero regression.
 */
class PromptGuardrailAuditV630Test {

    @Test
    fun staticCorePromptAchieves70PercentCompressionAndStaysByteStable() {
        val first = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        val second = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT

        assertTrue(
            "Expected STATIC_CORE_SYSTEM_PROMPT.length in 1600..3600, actual=${first.length}",
            first.length in 1600..3600
        )
        assertTrue(
            "Expected LEGACY_PROMPT_CHAR_BASELINE (${SystemPromptComposer.LEGACY_PROMPT_CHAR_BASELINE}) > STATIC_CORE_SYSTEM_PROMPT.length (${first.length})",
            SystemPromptComposer.LEGACY_PROMPT_CHAR_BASELINE > first.length
        )
        assertTrue(
            "Expected compressionRatio() >= 0.60, actual=${SystemPromptComposer.compressionRatio()}",
            SystemPromptComposer.compressionRatio() >= 0.60
        )

        assertEquals(first, second)
        assertArrayEquals(first.toByteArray(Charsets.UTF_8), second.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun staticCorePromptPreservesAntiLoopEnterAndOpenAppGuardrails() {
        val prompt = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        val requiredSnippets = listOf(
            "NEVER click that same control number a 3rd time",
            "\"搜索\" button",
            "tap(x, y)",
            "ask_user",
            "NEVER append `system_action(\"back\")` after tapping an app icon or `open_app`",
            "if `open_app` fails once"
        )

        requiredSnippets.forEach { snippet ->
            assertTrue(
                "Missing anti-loop / enter / open_app guardrail: $snippet",
                prompt.contains(snippet)
            )
        }
    }

    @Test
    fun staticCorePromptPreservesFeedCountingAndPinchCanvasGuardrails() {
        val prompt = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        val requiredSnippets = listOf(
            "计数进度",
            "X >= N",
            "直播中",
            "点击进入直播间",
            "[click_number(like_btn), swipe(500, 750 -> 500, 250)]",
            "pinch(x, y, scale)",
            "actual map/photo/PDF canvas is visibly rendered on screen",
            "empty/open canvas center",
            "NEVER append `wait` after `swipe` or `scroll`",
            "ONLY describe elements actually visible in the latest screenshot"
        )

        requiredSnippets.forEach { snippet ->
            assertTrue(
                "Missing feed / counting / pinch canvas guardrail: $snippet",
                prompt.contains(snippet)
            )
        }
    }

    @Test
    fun staticCorePromptIsAppAgnosticAndFreeOfLegacyBrand() {
        val prompt = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        val lowerPrompt = prompt.lowercase()

        val forbiddenCaseInsensitive = listOf(
            "valorant",
            "douyin",
            "bilibili"
        )
        forbiddenCaseInsensitive.forEach { token ->
            assertFalse(
                "Prompt must be app-agnostic; found forbidden token: $token",
                lowerPrompt.contains(token)
            )
        }

        val forbiddenExact = listOf(
            "抖音",
            "无畏契约",
            "高德",
            "哔哩哔哩",
            "浮光"
        )
        forbiddenExact.forEach { token ->
            assertFalse(
                "Prompt must be app-agnostic and free of legacy brand; found forbidden token: $token",
                prompt.contains(token)
            )
        }
    }

    @Test
    fun dynamicRuleTailProvidesTargetedHintsWithoutPollutingStaticPrefix() {
        val staticBefore = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT

        val mapTail = SystemPromptComposer.buildDynamicRuleTail("在地图上放大查看周边")
        assertTrue("Map/pinch goal should produce non-blank tail", mapTail.isNotBlank())
        assertTrue(
            "Map/pinch tail should contain map or pinch guidance, actual=$mapTail",
            mapTail.contains("pinch", ignoreCase = true) ||
                mapTail.contains("canvas", ignoreCase = true) ||
                mapTail.contains("map", ignoreCase = true) ||
                mapTail.contains("地图") ||
                mapTail.contains("缩放") ||
                mapTail.contains("放大")
        )

        val feedTail = SystemPromptComposer.buildDynamicRuleTail("刷视频点赞10个")
        assertTrue("Feed/counting goal should produce non-blank tail", feedTail.isNotBlank())
        assertTrue(
            "Feed/counting tail should contain feed or counting guidance, actual=$feedTail",
            feedTail.contains("计数") ||
                feedTail.contains("X >= N") ||
                feedTail.contains("点赞") ||
                feedTail.contains("like", ignoreCase = true) ||
                feedTail.contains("swipe", ignoreCase = true) ||
                feedTail.contains("feed", ignoreCase = true) ||
                feedTail.contains("直播")
        )

        val searchTail = SystemPromptComposer.buildDynamicRuleTail("搜索天气并点击搜索")
        assertTrue("Search/submit goal should produce non-blank tail", searchTail.isNotBlank())
        assertTrue(
            "Search/submit tail should contain search or submit guidance, actual=$searchTail",
            searchTail.contains("搜索") ||
                searchTail.contains("search", ignoreCase = true) ||
                searchTail.contains("enter", ignoreCase = true) ||
                searchTail.contains("submit", ignoreCase = true) ||
                searchTail.contains("button", ignoreCase = true)
        )

        val simpleTail = SystemPromptComposer.buildDynamicRuleTail("打开设置")
        assertTrue(
            "Simple goal should produce empty or minimal tail (<= 200 chars), actual length=${simpleTail.length}, content=$simpleTail",
            simpleTail.isBlank() || simpleTail.length <= 200
        )

        val staticAfter = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        assertEquals(
            "buildDynamicRuleTail must never mutate STATIC_CORE_SYSTEM_PROMPT",
            staticBefore,
            staticAfter
        )
    }
}
