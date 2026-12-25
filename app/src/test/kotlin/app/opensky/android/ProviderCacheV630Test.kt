package app.opensky.android

import app.opensky.android.net.CacheProviderKind
import app.opensky.android.net.ProviderCacheAdapter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderCacheV630Test {

    @Test
    fun systemPromptTextLengthIsWithinSlimmedV630Budget() {
        val length = VisionAiClient.buildSystemPromptText().length
        assertTrue(
            "Expected VisionAiClient.buildSystemPromptText().length ($length) in 1600..3600",
            length in 1600..3600
        )
    }

    @Test
    fun applyExplicitCacheFieldsInjectsPromptCacheKeyForOpenAiAndDashScope() {
        val openAiUrl = "https://api.openai.com/v1/chat/completions"
        val openAiBody = JSONObject().put(
            "messages",
            JSONArray().put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "You are a UI automation assistant.")
            )
        )
        val openAiKind = ProviderCacheAdapter.applyExplicitCacheFields(
            requestBody = openAiBody,
            endpointUrl = openAiUrl,
            model = "gpt-4.1",
            cacheKey = "sora-session-openai-1"
        )
        assertEquals(CacheProviderKind.OPENAI, openAiKind)
        assertEquals("sora-session-openai-1", openAiBody.optString("prompt_cache_key"))

        val dashScopeUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
        val dashScopeBody = JSONObject().put(
            "messages",
            JSONArray().put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "You are a UI automation assistant.")
            )
        )
        val dashScopeKind = ProviderCacheAdapter.applyExplicitCacheFields(
            requestBody = dashScopeBody,
            endpointUrl = dashScopeUrl,
            model = "qwen-vl-max",
            cacheKey = "sora-session-dashscope-1"
        )
        assertEquals(CacheProviderKind.DASHSCOPE, dashScopeKind)
        assertFalse(dashScopeBody.has("prompt_cache_key"))
        val dsSysContent = dashScopeBody.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("ephemeral", dsSysContent.getJSONObject(0).getJSONObject("cache_control").getString("type"))
    }

    @Test
    fun applyExplicitCacheFieldsWrapsSystemMessageWithEphemeralCacheControlForOpenRouterAnthropic() {
        val openRouterUrl = "https://openrouter.ai/api/v1/chat/completions"
        val body = JSONObject().put(
            "messages",
            JSONArray().put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "Static core system prompt.")
            )
        )

        val kind = ProviderCacheAdapter.applyExplicitCacheFields(
            requestBody = body,
            endpointUrl = openRouterUrl,
            model = "anthropic/claude-sonnet-4",
            cacheKey = "sora-session-openrouter-1"
        )
        assertEquals(CacheProviderKind.ANTHROPIC_OPENROUTER, kind)

        val systemMessage = body.getJSONArray("messages").getJSONObject(0)
        val contentArray = systemMessage.optJSONArray("content")
        assertNotNull("System message content should be wrapped as JSONArray", contentArray)
        assertTrue("Content array must contain at least one block", contentArray!!.length() > 0)

        val block = contentArray.getJSONObject(0)
        val cacheControl = block.optJSONObject("cache_control")
        assertNotNull("System message block must include cache_control object", cacheControl)
        assertEquals("ephemeral", cacheControl!!.optString("type"))
    }

    @Test
    fun extractCachedTokensParsesOpenAiDashScopeDeepSeekAndAnthropicFormats() {
        val openAiUsage = JSONObject(
            """{"prompt_tokens": 1000, "prompt_tokens_details": {"cached_tokens": 850}}"""
        )
        val openAiStats = ProviderCacheAdapter.extractCachedTokens(openAiUsage)
        assertEquals(1000, openAiStats.promptTokens)
        assertEquals(850, openAiStats.cachedTokens)
        assertEquals(0.85, openAiStats.cacheHitRatio, 1e-6)

        val deepSeekUsage = JSONObject(
            """{"prompt_tokens": 1000, "prompt_cache_hit_tokens": 900}"""
        )
        val deepSeekStats = ProviderCacheAdapter.extractCachedTokens(deepSeekUsage)
        assertEquals(1000, deepSeekStats.promptTokens)
        assertEquals(900, deepSeekStats.cachedTokens)

        val anthropicUsage = JSONObject(
            """{"input_tokens": 1000, "cache_read_input_tokens": 800}"""
        )
        val anthropicStats = ProviderCacheAdapter.extractCachedTokens(anthropicUsage)
        assertEquals(1000, anthropicStats.promptTokens)
        assertEquals(800, anthropicStats.cachedTokens)
    }
}
