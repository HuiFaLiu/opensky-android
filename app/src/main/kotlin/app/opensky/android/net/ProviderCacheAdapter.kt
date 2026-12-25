package app.opensky.android.net

import app.opensky.core.ExecutionTier
import org.json.JSONArray
import org.json.JSONObject

enum class CacheProviderKind {
    OPENAI,
    DASHSCOPE,
    DEEPSEEK,
    DOUBAO_ARK,
    GEMINI,
    ANTHROPIC_OPENROUTER,
    GENERIC_COMPAT
}

data class CachedTokenStats(
    val promptTokens: Int,
    val cachedTokens: Int,
    val cacheHitRatio: Double
)

object ProviderCacheAdapter {
    fun detectProvider(endpointUrl: String, model: String = ""): CacheProviderKind {
        val url = endpointUrl.lowercase()
        val m = model.lowercase()
        return when {
            url.contains("dashscope.aliyuncs.com") -> CacheProviderKind.DASHSCOPE
            url.contains("api.openai.com") -> CacheProviderKind.OPENAI
            url.contains("api.deepseek.com") -> CacheProviderKind.DEEPSEEK
            url.contains("volces.com") || url.contains("ark.") || m.contains("doubao") || url.contains("doubao") -> CacheProviderKind.DOUBAO_ARK
            url.contains("generativelanguage.googleapis.com") || m.contains("gemini") || url.contains("gemini") -> CacheProviderKind.GEMINI
            url.contains("openrouter.ai") || url.contains("anthropic.com") || m.contains("claude") -> CacheProviderKind.ANTHROPIC_OPENROUTER
            else -> CacheProviderKind.GENERIC_COMPAT
        }
    }

    fun resolveGeminiThinkingBudget(
        tier: ExecutionTier,
        sessionLockedBudget: Int? = null
    ): Int {
        return if (tier == ExecutionTier.TIER_3_RECOVERY) {
            1024
        } else {
            sessionLockedBudget ?: 0
        }
    }

    fun resolveGeminiCacheBucket(
        sessionCacheKey: String,
        tier: ExecutionTier
    ): String {
        return if (tier == ExecutionTier.TIER_3_RECOVERY) {
            "${sessionCacheKey}:recovery"
        } else {
            sessionCacheKey
        }
    }

    fun applyGeminiThinkingConfig(
        requestBody: JSONObject,
        tier: ExecutionTier,
        sessionLockedBudget: Int? = null
    ): Int {
        val budget = resolveGeminiThinkingBudget(tier, sessionLockedBudget)
        val generationConfig = requestBody.optJSONObject("generationConfig") ?: JSONObject().also {
            requestBody.put("generationConfig", it)
        }
        val thinkingConfig = generationConfig.optJSONObject("thinkingConfig") ?: JSONObject().also {
            generationConfig.put("thinkingConfig", it)
        }
        thinkingConfig.put("thinkingBudget", budget)
        return budget
    }

    fun applyExplicitCacheFields(
        requestBody: JSONObject,
        endpointUrl: String,
        model: String,
        cacheKey: String
    ): CacheProviderKind {
        val kind = detectProvider(endpointUrl, model)
        if (cacheKey.isBlank()) return kind

        when (kind) {
            CacheProviderKind.OPENAI -> {
                if (!requestBody.has("prompt_cache_key")) {
                    requestBody.put("prompt_cache_key", cacheKey.take(64))
                }
            }
            CacheProviderKind.ANTHROPIC_OPENROUTER,
            CacheProviderKind.DASHSCOPE -> {
                val messages = requestBody.optJSONArray("messages")
                if (messages != null) {
                    for (i in 0 until messages.length()) {
                        val msg = messages.optJSONObject(i) ?: continue
                        if (msg.optString("role") == "system") {
                            when (val content = msg.opt("content")) {
                                is String -> {
                                    val block = JSONObject()
                                        .put("type", "text")
                                        .put("text", content)
                                        .put("cache_control", JSONObject().put("type", "ephemeral"))
                                    msg.put("content", JSONArray().put(block))
                                }
                                is JSONArray -> {
                                    if (content.length() > 0) {
                                        val lastBlock = content.optJSONObject(content.length() - 1)
                                        if (lastBlock != null && !lastBlock.has("cache_control")) {
                                            lastBlock.put("cache_control", JSONObject().put("type", "ephemeral"))
                                        }
                                    }
                                }
                            }
                            break
                        }
                    }
                }
            }
            CacheProviderKind.DEEPSEEK,
            CacheProviderKind.DOUBAO_ARK,
            CacheProviderKind.GEMINI,
            CacheProviderKind.GENERIC_COMPAT -> {
                // Preserve strict OpenAI-compatible schema; automatic prefix caching
                // operates via the byte-stable system prompt prefix.
            }
        }
        return kind
    }

    fun extractCachedTokens(usageObj: JSONObject?): CachedTokenStats {
        if (usageObj == null) {
            return CachedTokenStats(promptTokens = 0, cachedTokens = 0, cacheHitRatio = 0.0)
        }
        val effectiveUsage = usageObj.optJSONObject("usageMetadata") ?: usageObj
        val promptTokens = (
            effectiveUsage.optInt("prompt_tokens", -1).takeIf { it >= 0 }
                ?: effectiveUsage.optInt("input_tokens", -1).takeIf { it >= 0 }
                ?: effectiveUsage.optInt("promptTokenCount", -1).takeIf { it >= 0 }
                ?: 0
            ).coerceAtLeast(0)
        val cachedTokens = effectiveUsage.optJSONObject("prompt_tokens_details")
            ?.optInt("cached_tokens", -1)
            ?.takeIf { it > 0 }
            ?: effectiveUsage.optInt("prompt_cache_hit_tokens", -1).takeIf { it > 0 }
            ?: effectiveUsage.optInt("cache_read_input_tokens", -1).takeIf { it > 0 }
            ?: effectiveUsage.optInt("cachedContentTokenCount", -1).takeIf { it > 0 }
            ?: effectiveUsage.optInt("cached_tokens", 0).coerceAtLeast(0)
        val cacheHitRatio = if (promptTokens > 0) {
            (cachedTokens.toDouble() / promptTokens).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        return CachedTokenStats(
            promptTokens = promptTokens,
            cachedTokens = cachedTokens,
            cacheHitRatio = cacheHitRatio
        )
    }
}
