package app.opensky.android

import app.opensky.android.agent.TurnObservationManager
import app.opensky.android.net.CacheProviderKind
import app.opensky.android.net.ProviderCacheAdapter
import app.opensky.core.ExecutionTier
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V700ProviderCacheAndBuildTest {

    @Test
    fun dashscopeUsesEphemeralCacheControlInsteadOfPromptCacheKey() {
        val dashScopeBody = JSONObject().put(
            "messages",
            JSONArray().put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "You are Sora, an autonomous Android GUI agent.")
            )
        )
        val dashScopeKind = ProviderCacheAdapter.applyExplicitCacheFields(
            requestBody = dashScopeBody,
            endpointUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            model = "qwen3-vl-plus",
            cacheKey = "sora-session-dashscope-v7"
        )
        assertEquals(CacheProviderKind.DASHSCOPE, dashScopeKind)
        assertFalse(
            "DashScope request must NOT set prompt_cache_key",
            dashScopeBody.has("prompt_cache_key")
        )
        val sysContent = dashScopeBody
            .getJSONArray("messages")
            .getJSONObject(0)
            .optJSONArray("content")
        assertNotNull("DashScope system message content must be wrapped as JSONArray", sysContent)
        val cacheControl = sysContent!!.getJSONObject(0).optJSONObject("cache_control")
        assertNotNull("DashScope system block must carry cache_control", cacheControl)
        assertEquals("ephemeral", cacheControl!!.optString("type"))

        val openAiBody = JSONObject().put(
            "messages",
            JSONArray().put(
                JSONObject()
                    .put("role", "system")
                    .put("content", "You are Sora, an autonomous Android GUI agent.")
            )
        )
        val openAiKind = ProviderCacheAdapter.applyExplicitCacheFields(
            requestBody = openAiBody,
            endpointUrl = "https://api.openai.com/v1/chat/completions",
            model = "gpt-4.1",
            cacheKey = "sora-session-openai-v7"
        )
        assertEquals(CacheProviderKind.OPENAI, openAiKind)
        assertEquals("sora-session-openai-v7", openAiBody.optString("prompt_cache_key"))
    }

    @Test
    fun extractCachedTokensParsesDashScopeAndGeminiUsageMetadata() {
        val dashScopeUsage = JSONObject(
            """{"prompt_tokens": 2048, "prompt_tokens_details": {"cached_tokens": 1536}}"""
        )
        val dashStats = ProviderCacheAdapter.extractCachedTokens(dashScopeUsage)
        assertEquals(2048, dashStats.promptTokens)
        assertEquals(1536, dashStats.cachedTokens)
        assertEquals(0.75, dashStats.cacheHitRatio, 1e-6)

        val geminiFlatUsage = JSONObject(
            """{"promptTokenCount": 2000, "cachedContentTokenCount": 1600}"""
        )
        val geminiFlatStats = ProviderCacheAdapter.extractCachedTokens(geminiFlatUsage)
        assertEquals(2000, geminiFlatStats.promptTokens)
        assertEquals(1600, geminiFlatStats.cachedTokens)
        assertEquals(0.80, geminiFlatStats.cacheHitRatio, 1e-6)

        val geminiWrappedUsage = JSONObject(
            """{"usageMetadata": {"promptTokenCount": 1600, "cachedContentTokenCount": 1200}}"""
        )
        val geminiWrappedStats = ProviderCacheAdapter.extractCachedTokens(geminiWrappedUsage)
        assertEquals(1600, geminiWrappedStats.promptTokens)
        assertEquals(1200, geminiWrappedStats.cachedTokens)
        assertEquals(0.75, geminiWrappedStats.cacheHitRatio, 1e-6)
    }

    @Test
    fun geminiThinkingBudgetLocksPerSessionAndIsolatesRecoveryBucket() {
        assertEquals(0, ProviderCacheAdapter.resolveGeminiThinkingBudget(ExecutionTier.TIER_2_VISION))
        assertEquals(
            256,
            ProviderCacheAdapter.resolveGeminiThinkingBudget(
                tier = ExecutionTier.TIER_2_VISION,
                sessionLockedBudget = 256
            )
        )
        assertEquals(
            1024,
            ProviderCacheAdapter.resolveGeminiThinkingBudget(
                tier = ExecutionTier.TIER_3_RECOVERY,
                sessionLockedBudget = 256
            )
        )

        assertEquals(
            "sess-1",
            ProviderCacheAdapter.resolveGeminiCacheBucket("sess-1", ExecutionTier.TIER_2_VISION)
        )
        assertEquals(
            "sess-1:recovery",
            ProviderCacheAdapter.resolveGeminiCacheBucket("sess-1", ExecutionTier.TIER_3_RECOVERY)
        )

        val normalBody = JSONObject()
        val normalBudget = ProviderCacheAdapter.applyGeminiThinkingConfig(
            requestBody = normalBody,
            tier = ExecutionTier.TIER_2_VISION,
            sessionLockedBudget = 128
        )
        assertEquals(128, normalBudget)
        assertEquals(
            128,
            normalBody.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getInt("thinkingBudget")
        )

        val recoveryBody = JSONObject()
        val recoveryBudget = ProviderCacheAdapter.applyGeminiThinkingConfig(
            requestBody = recoveryBody,
            tier = ExecutionTier.TIER_3_RECOVERY,
            sessionLockedBudget = 128
        )
        assertEquals(1024, recoveryBudget)
        assertEquals(
            1024,
            recoveryBody.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getInt("thinkingBudget")
        )
    }

    @Test
    fun stableSessionCacheKeyUsesSessionIdWithoutGoalHashCollision() {
        val key1a = VisionAiClient.buildStableSessionCacheKey("task-uuid-1", "qwen3-vl-plus")
        val key1b = VisionAiClient.buildStableSessionCacheKey("task-uuid-1", "qwen3-vl-plus")
        val key2 = VisionAiClient.buildStableSessionCacheKey("task-uuid-2", "qwen3-vl-plus")
        val key1Recovery = VisionAiClient.buildStableSessionCacheKey(
            sessionId = "task-uuid-1",
            model = "qwen3-vl-plus",
            tier = ExecutionTier.TIER_3_RECOVERY
        )

        assertEquals("Cache key must be deterministic for same session/model/tier", key1a, key1b)
        assertNotEquals("Distinct sessionIds must yield distinct cache keys", key1a, key2)
        assertTrue(
            "Recovery tier cache key must append :recovery",
            key1Recovery.endsWith(":recovery")
        )
        assertNotEquals(key1a, key1Recovery)
    }

    @Test
    fun qwen3Vl32x32ResolutionAlignmentGuaranteesDivisibleBy32() {
        val rawInputs = listOf(0, 31, 32, 50, 64, 100, 639, 640, 700, 895, 1080, 2400)
        for (px in rawInputs) {
            val aligned = TurnObservationManager.alignTo32(px)
            assertEquals("alignTo32($px) = $aligned must be divisible by 32", 0, aligned % 32)
            assertTrue("alignTo32($px) = $aligned must be >= 64", aligned >= 64)
        }

        val maxEdges = listOf(640, 896, 1024)
        for (maxEdge in maxEdges) {
            val dims = TurnObservationManager.computeAlignedDimensions(1080, 2400, maxEdge)
            assertEquals(
                "width=${dims.width} for maxEdge=$maxEdge must be divisible by 32",
                0,
                dims.width % 32
            )
            assertEquals(
                "height=${dims.height} for maxEdge=$maxEdge must be divisible by 32",
                0,
                dims.height % 32
            )
            assertTrue(
                "max(${dims.width}, ${dims.height}) must be <= $maxEdge",
                maxOf(dims.width, dims.height) <= maxEdge
            )
            assertTrue(
                "Aligned dimensions must respect minimum 64x64",
                dims.width >= 64 && dims.height >= 64
            )
        }
    }
}
