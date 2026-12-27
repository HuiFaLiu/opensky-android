package app.opensky.android

import android.util.Base64
import app.opensky.core.ActionStep
import app.opensky.core.CompactActionDsl
import app.opensky.core.ControlNormalizer
import app.opensky.core.ConversationTurn
import app.opensky.core.DecodeProtocolMode
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionProfile
import app.opensky.core.PerceptionTier
import app.opensky.core.PiiScrubber
import app.opensky.core.StreamingDslParser
import app.opensky.core.SystemPromptComposer
import app.opensky.android.net.AdaptiveHttpTransport
import app.opensky.android.net.ProviderCacheAdapter
import app.opensky.core.ZoomMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AiPlanResult(
    val spokenReply: String,
    val steps: List<ActionStep>,
    val isDone: Boolean = false,
    val doneEvidence: String = "",
    val note: String = "",
    val planStatus: String = "",
    val truncatedToolJson: Boolean = false,
    val tokenUsage: app.opensky.core.ProviderTokenUsage? = null,
    val ttftMs: Long = 0L,
    val decodeMs: Long = 0L,
    val cacheHitTokens: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val parseFallback: Boolean = false,
    val decodeModeUsed: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
)

object ModelDialectAdapter {
    enum class Dialect { QWEN_VL, UI_TARS, GUI_OWL, AUTOGLM, GEMINI, OPENAI }

    fun detect(modelName: String, baseUrl: String): Dialect {
        val m = modelName.lowercase()
        val u = baseUrl.lowercase()
        return when {
            u.contains("generativelanguage.googleapis.com") || m.contains("gemini") -> Dialect.GEMINI
            m.contains("ui-tars") || m.contains("uitars") -> Dialect.UI_TARS
            m.contains("gui-owl") || m.contains("guiowl") -> Dialect.GUI_OWL
            m.contains("autoglm") || m.contains("glm-4v") -> Dialect.AUTOGLM
            m.contains("qwen") || u.contains("dashscope") -> Dialect.QWEN_VL
            else -> Dialect.OPENAI
        }
    }

    fun applyStreamingOptions(payload: JSONObject, dialect: Dialect) {
        if (dialect != Dialect.GEMINI) {
            payload.put("stream_options", JSONObject().put("include_usage", true))
        }
    }
}

data class ConnectionTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String
)

class VisionAiClient(private val prefs: PrefsStore) {
    private val defaultClientSessionId: String = java.util.UUID.randomUUID().toString()
    private val strippedParamModels = ConcurrentHashMap.newKeySet<String>()
    private val nextAttemptId = AtomicLong(0L)

    private data class AttemptCall(
        val call: Call,
        val response: Response,
        val attemptId: Long
    )

    private val http = AdaptiveHttpTransport.createOkHttpClient(
        connectTimeoutSec = 10L,
        readTimeoutSec = 38L,
        writeTimeoutSec = 30L
    )

    fun warmupConnection(endpointUrl: String) {
        AdaptiveHttpTransport.warmupEndpoint(http, endpointUrl)
    }

    fun shutdown() {
        runCatching { http.dispatcher.cancelAll() }
        runCatching { http.connectionPool.evictAll() }
        runCatching { http.dispatcher.executorService.shutdown() }
    }

    fun isGeminiNative(key: String, baseUrl: String): Boolean =
        key.startsWith("AIza") || baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)

    fun isDashScopeOrQwen(baseUrl: String, model: String): Boolean =
        baseUrl.contains("dashscope", ignoreCase = true) ||
            baseUrl.contains("maas.aliyuncs.com", ignoreCase = true) ||
            model.contains("qwen", ignoreCase = true)

    private suspend fun executeCallWithTransientRetry(
        req: Request,
        onWaitStatus: ((String) -> Unit)? = null
    ): AttemptCall {
        var lastErr: Throwable? = null
        for (attempt in 0..2) {
            coroutineContext.ensureActive()
            val attemptId = nextAttemptId.incrementAndGet()
            try {
                val call = http.newCall(req)
                val resp = call.awaitResponse()
                if (attempt < 2 && isRetryableHttpCode(resp.code)) {
                    val retrySec = if (resp.code == 429) {
                        val header = resp.header("Retry-After")
                        val bodyPreview = runCatching { resp.peekBody(1024).string() }.getOrNull()
                        parseRetryAfterSeconds(header, bodyPreview) ?: 16
                    } else null
                    resp.close()
                    if (retrySec != null) {
                        val waitSec = retrySec.coerceIn(2, 65)
                        onWaitStatus?.invoke("接口限流，等待 ${waitSec}s 后自动继续...")
                        delay(waitSec * 1000L)
                    } else {
                        val jitterMs = ((attempt + 1) * 700L) + kotlin.random.Random.nextLong(120L, 420L)
                        delay(jitterMs)
                    }
                    continue
                }
                return AttemptCall(call, resp, attemptId)
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                lastErr = e
                if (attempt < 2) {
                    val jitterMs = ((attempt + 1) * 700L) + kotlin.random.Random.nextLong(120L, 420L)
                    delay(jitterMs)
                    continue
                }
                throw e
            }
        }
        throw lastErr ?: IOException("网络请求失败")
    }

    private suspend fun executeWithTransientRetry(
        req: Request,
        onWaitStatus: ((String) -> Unit)? = null
    ): Response = executeCallWithTransientRetry(req, onWaitStatus).response

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    /**
     * Same-key Cloud ASR for zero-GMS Chinese Android phones!
     * - DashScope / Bailian: POST /compatible-mode/v1/chat/completions with qwen3-asr-flash + input_audio (data:audio/wav;base64,...)
     * - Google Gemini: generateContent with inline_data audio/wav
     * - OpenAI / compatible: multipart POST /audio/transcriptions (whisper-1)
     */
    suspend fun transcribeAudioWav(wavBytes: ByteArray): String = withContext(Dispatchers.IO) {
        val key = prefs.apiKey.trim()
        val baseUrl = prefs.apiBaseUrl.trim().trimEnd('/')
        if (key.isEmpty()) error("未配置 API Key，无法使用云端语音识别")
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

        when {
            isGeminiNative(key, baseUrl) -> {
                val model = prefs.modelName.ifBlank { "gemini-2.5-flash" }.removePrefix("models/")
                val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
                val payload = JSONObject()
                    .put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put("role", "user").put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject().put(
                                            "inline_data",
                                            JSONObject().put("mime_type", "audio/wav").put("data", b64)
                                        )
                                    )
                                    .put(
                                        JSONObject().put(
                                            "text",
                                            "Transcribe the user's spoken command accurately in its original language (Chinese or English). Output ONLY the transcript text with no quotes or explanation."
                                        )
                                    )
                            )
                        )
                    )
                    .put(
                        "generationConfig",
                        JSONObject()
                            .put("temperature", 0.0)
                            .put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                    )
                val req = Request.Builder()
                    .url(endpoint)
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", key)
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                executeWithTransientRetry(req).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("Gemini 语音识别 HTTP ${resp.code}: ${raw.take(160)}")
                    parseGeminiResponse(raw).spokenReply.trim()
                }
            }
            isDashScopeOrQwen(baseUrl, prefs.modelName) -> {
                val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
                val primaryPayload = buildDashScopeAsrPayload(b64, model = "qwen3-asr-flash")
                val req1 = Request.Builder()
                    .url(endpoint)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $key")
                    .post(primaryPayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                executeWithTransientRetry(req1).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        return@withContext parseOpenAiResponse(raw).spokenReply.trim()
                    }
                    // Automatic fallback to qwen3.8-omni-flash if workspace hasn't enabled qwen3-asr-flash
                    if (resp.code in setOf(400, 403, 404)) {
                        val fallbackPayload = buildDashScopeOmniAsrPayload(b64)
                        val req2 = Request.Builder()
                            .url(endpoint)
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer $key")
                            .post(fallbackPayload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .build()
                        executeWithTransientRetry(req2).use { resp2 ->
                            val raw2 = resp2.body?.string().orEmpty()
                            if (!resp2.isSuccessful) error("百炼语音识别 HTTP ${resp2.code}: ${raw2.take(180)}")
                            return@withContext parseOpenAiResponse(raw2).spokenReply.trim()
                        }
                    }
                    error("百炼语音识别 HTTP ${resp.code}: ${raw.take(180)}")
                }
            }
            else -> {
                val endpoint = baseUrl.removeSuffix("/chat/completions") + "/audio/transcriptions"
                val multipart = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("model", "whisper-1")
                    .addFormDataPart("file", "voice.wav", wavBytes.toRequestBody("audio/wav".toMediaType()))
                    .build()
                val req = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $key")
                    .post(multipart)
                    .build()
                executeWithTransientRetry(req).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("语音识别 HTTP ${resp.code}: ${raw.take(160)}")
                    runCatching { JSONObject(raw).optString("text", "").trim() }.getOrDefault("")
                }
            }
        }
    }

    suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val key = prefs.apiKey.trim()
        val baseUrl = prefs.apiBaseUrl.trim().trimEnd('/')
        val isLocalOllama = baseUrl.contains("127.0.0.1") || baseUrl.contains("localhost")
        if (key.isEmpty() && !isLocalOllama) {
            return@withContext ConnectionTestResult(false, 0L, "请先填写 API Key")
        }
        val t0 = System.currentTimeMillis()
        return@withContext try {
            val res = if (isGeminiNative(key, baseUrl)) {
                val model = prefs.modelName.ifBlank { "gemini-2.5-flash" }.removePrefix("models/")
                val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
                val body = JSONObject()
                    .put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put("role", "user").put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", "OK"))
                            )
                        )
                    )
                    .put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0)))
                val req = Request.Builder()
                    .url(endpoint)
                    .header("x-goog-api-key", key)
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                http.newCall(req).awaitResponse()
            } else {
                val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
                val model = prefs.modelName.ifBlank { "qwen3.8-flash" }
                val body = JSONObject()
                    .put("model", model)
                    .put("max_tokens", 12)
                    .put(
                        "messages",
                        JSONArray().put(JSONObject().put("role", "user").put("content", "OK"))
                    )
                if (prefs.fastNoThinking && isDashScopeOrQwen(baseUrl, model)) {
                    body.put("enable_thinking", false)
                }
                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (key.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $key")
                http.newCall(reqBuilder.build()).awaitResponse()
            }
            val elapsed = System.currentTimeMillis() - t0
            res.use { r ->
                if (r.isSuccessful) {
                    ConnectionTestResult(true, elapsed, "连接正常 (${elapsed}ms) · 极速无思考${if (prefs.fastNoThinking) "✓" else "✕"} · 云端语音${if (prefs.cloudAsrEnabled) "✓" else "✕"}")
                } else {
                    val err = r.body?.string()?.take(160) ?: ""
                    ConnectionTestResult(false, elapsed, "HTTP ${r.code}: $err")
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ConnectionTestResult(false, System.currentTimeMillis() - t0, "连接失败：${t.message ?: "网络错误"}")
        }
    }

    suspend fun answerConversationOnly(
        userRequest: String,
        history: List<ConversationTurn>,
        recentTaskContext: String = ""
    ): String = withContext(Dispatchers.IO) {
        val key = prefs.apiKey.trim()
        val baseUrl = prefs.apiBaseUrl.trim().trimEnd('/')
        val isLocalOllama = baseUrl.contains("127.0.0.1") || baseUrl.contains("localhost")
        if (key.isEmpty() && !isLocalOllama) return@withContext "未配置 API Key，无法回答上下文追问。"

        val sysPrompt = buildString {
            append(buildGroundedChatSystemPrompt(recentTaskContext))
            val formattedPrefs = formatUserPreferencesForPrompt(prefs.userPreferences)
            if (formattedPrefs.isNotEmpty()) append("\nUser preferences: ").append(formattedPrefs)
        }

        if (isGeminiNative(key, baseUrl)) {
            val model = prefs.modelName.ifBlank { "gemini-2.5-flash" }.removePrefix("models/")
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val contents = JSONArray()
            history.takeLast(8).forEach { turn ->
                val role = if (turn.role == "assistant") "model" else "user"
                contents.put(
                    JSONObject().put("role", role).put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", turn.content))
                    )
                )
            }
            contents.put(
                JSONObject().put("role", "user").put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", userRequest))
                )
            )
            val payload = JSONObject()
                .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                .put("contents", contents)
                .put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0)))
            val req = Request.Builder()
                .url(endpoint)
                .header("x-goog-api-key", key)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            executeWithTransientRetry(req).use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Gemini HTTP ${resp.code}: ${raw.take(200)}")
                parseGeminiResponse(raw).spokenReply.ifBlank { "好的。" }
            }
        } else {
            val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
            val model = prefs.modelName.ifBlank { "qwen3.8-flash" }
            val messages = JSONArray().put(JSONObject().put("role", "system").put("content", sysPrompt))
            history.takeLast(8).forEach { turn ->
                messages.put(JSONObject().put("role", turn.role).put("content", turn.content))
            }
            messages.put(JSONObject().put("role", "user").put("content", userRequest))
            val payload = JSONObject()
                .put("model", model)
                .put("messages", messages)
            if (prefs.fastNoThinking && isDashScopeOrQwen(baseUrl, model)) {
                payload.put("enable_thinking", false)
            }
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (key.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $key")
            executeWithTransientRetry(reqBuilder.build()).use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("AI HTTP ${resp.code}: ${raw.take(200)}")
                parseOpenAiResponse(raw).spokenReply.ifBlank { "好的。" }
            }
        }
    }

    suspend fun planStep(
        userGoal: String,
        controls: List<NormalizedControl>,
        screenshotBase64: String?,
        stepHistory: List<String> = emptyList(),
        conversationHistory: List<ConversationTurn> = emptyList(),
        turnIndex: Int = 1,
        maxTurns: Int = 10,
        foregroundPackage: String = "",
        installedApps: List<String> = emptyList(),
        closeUpMode: Boolean = false,
        returnedFromZoom: Boolean = false,
        guardHint: String? = null,
        memoryContext: String = "",
        recalledMemoryTail: String = "",
        visiblePageText: String = "",
        softKeyboardVisible: Boolean = false,
        profile: PerceptionProfile = PerceptionProfile.FAST,
        forceActionRecovery: Boolean = false,
        textOnlyMode: Boolean = false,
        onStreamText: ((String) -> Unit)? = null,
        onStepPreview: ((ActionStep) -> Unit)? = null,
        previouslyDispatchedSteps: List<ActionStep> = emptyList(),
        sessionId: String? = null,
        executionTier: app.opensky.core.ExecutionTier = app.opensky.core.ExecutionTier.TIER_2_VISION,
        lockedEnableThinking: Boolean? = null,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ): AiPlanResult = withContext(Dispatchers.IO) {
        val key = prefs.apiKey.trim()
        val baseUrl = prefs.apiBaseUrl.trim().trimEnd('/')
        val isLocalOllama = baseUrl.contains("127.0.0.1") || baseUrl.contains("localhost")
        if (key.isEmpty() && !isLocalOllama) {
            return@withContext AiPlanResult(
                spokenReply = "未配置模型 API Key。请在 Sora 首页选择「阿里百炼 Qwen」或「Google Gemini」填入 Key 后即可自主执行任务。",
                steps = emptyList(),
                isDone = true,
                decodeModeUsed = decodeMode
            )
        }

        val controlSummary = if (prefs.shareControlHints) {
            controls.take(profile.maxControls.coerceIn(1, ControlNormalizer.MAX_HINTS_CEILING)).mapIndexed { idx, c ->
                val r = when (c.role) {
                    "button" -> "b"
                    "edittext" -> "e"
                    "textview" -> "t"
                    "imageview" -> "i"
                    "container" -> "c"
                    "switch" -> "s"
                    "checkbox" -> "k"
                    "radio" -> "r"
                    "tab" -> "tab"
                    "link" -> "l"
                    "menuitem" -> "m"
                    else -> c.role.take(2)
                }
                val flags = buildString {
                    if (c.role == "edittext") append("+in")
                    if (c.checked == true) append("+on")
                    if (c.checked == false) append("+off")
                    if (!c.enabled) append("+dis")
                    if (c.selected) append("+sel")
                }
                "${idx + 1}|$r$flags|${c.name}|${c.centerX},${c.centerY}"
            }.joinToString("\n")
        } else ""

        val effectiveScreenshot = if (shouldAttachScreenshot(textOnlyMode, screenshotBase64)) {
            screenshotBase64
        } else {
            null
        }
        val systemPrompt = buildSystemPrompt()
        val userPrompt = buildTurnPrompt(
            userGoal = userGoal,
            controlSummary = controlSummary,
            stepHistory = stepHistory,
            turnIndex = turnIndex,
            maxTurns = maxTurns,
            foregroundPackage = foregroundPackage,
            installedApps = installedApps,
            closeUpMode = closeUpMode,
            returnedFromZoom = returnedFromZoom,
            guardHint = guardHint,
            memoryContext = memoryContext,
            recalledMemoryTail = recalledMemoryTail,
            visiblePageText = visiblePageText,
            softKeyboardVisible = softKeyboardVisible,
            hasScreenshot = !effectiveScreenshot.isNullOrBlank(),
            forceActionRecovery = forceActionRecovery,
            textOnlyMode = textOnlyMode,
            decodeMode = decodeMode
        )

        val model = prefs.modelName.ifBlank {
            if (isGeminiNative(key, baseUrl)) "gemini-2.5-flash" else "qwen3.8-flash"
        }
        val effectiveSessionId = sessionId?.takeIf { it.isNotBlank() } ?: defaultClientSessionId
        val stableCacheKey = buildStableSessionCacheKey(effectiveSessionId, model, executionTier)
        val adaptiveThink = !forceActionRecovery && profile.enableThinking
        if (isGeminiNative(key, baseUrl)) {
            callGeminiNative(
                key = key,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                screenshotBase64 = effectiveScreenshot,
                conversationHistory = conversationHistory,
                adaptiveThink = adaptiveThink,
                profile = profile,
                forceActionRecovery = forceActionRecovery,
                executionTier = executionTier,
                lockedEnableThinking = lockedEnableThinking,
                decodeMode = decodeMode,
                onStreamText = onStreamText,
                onStepPreview = onStepPreview,
                previouslyDispatchedSteps = previouslyDispatchedSteps
            )
        } else {
            callOpenAiCompatibleStreaming(
                baseUrl = baseUrl,
                key = key,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                screenshotBase64 = effectiveScreenshot,
                conversationHistory = conversationHistory,
                adaptiveThink = adaptiveThink,
                profile = profile,
                forceActionRecovery = forceActionRecovery,
                sessionCacheKey = stableCacheKey,
                executionTier = executionTier,
                lockedEnableThinking = lockedEnableThinking,
                decodeMode = decodeMode,
                onStreamText = onStreamText,
                onStepPreview = onStepPreview,
                previouslyDispatchedSteps = previouslyDispatchedSteps
            )
        }
    }

    private fun buildSystemPrompt(): String = buildSystemPromptText()

    private fun buildTurnPrompt(
        userGoal: String,
        controlSummary: String,
        stepHistory: List<String>,
        turnIndex: Int,
        maxTurns: Int,
        foregroundPackage: String,
        installedApps: List<String>,
        closeUpMode: Boolean,
        returnedFromZoom: Boolean,
        guardHint: String?,
        memoryContext: String = "",
        recalledMemoryTail: String = "",
        visiblePageText: String = "",
        softKeyboardVisible: Boolean = false,
        hasScreenshot: Boolean = true,
        forceActionRecovery: Boolean = false,
        textOnlyMode: Boolean = false,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ): String = buildString {
        append("Goal: ").append(userGoal).append(" [T").append(turnIndex).append("/").append(maxTurns).append("]\n")
        if (foregroundPackage.isNotBlank()) append("Pkg: ").append(foregroundPackage).append("\n")
        if (softKeyboardVisible) append("IME: open (if query is already typed, tap send/search icon or use back to hide keyboard — do not re-type)\n")
        if (installedApps.isNotEmpty()) append("Apps: ").append(installedApps.joinToString(",")).append("\n")
        if (closeUpMode) append(ZoomMapper.DETAIL_PROMPT).append("\n")
        else if (returnedFromZoom) append(ZoomMapper.FULL_PROMPT).append("\n")
        if (!guardHint.isNullOrBlank()) append("Hint: ").append(guardHint).append("\n")
        if (memoryContext.isNotBlank()) {
            append(memoryContext).append("\n")
        }
        if (stepHistory.isNotEmpty()) {
            append("Recent: ").append(stepHistory.takeLast(6).joinToString(" -> ")).append("\n")
        }
        if (!closeUpMode && visiblePageText.isNotBlank()) {
            append("Text: ").append(visiblePageText).append("\n")
        }
        if (!hasScreenshot && !textOnlyMode) {
            append("Screen: NO_SCREENSHOT (tree-only; do NOT guess blind coordinates)\n")
        }
        if (!closeUpMode) {
            append("UI(N|role|label|x,y):\n")
            append(
                if (controlSummary.isBlank()) {
                    if (hasScreenshot) "(none; inspect attached screenshot or open_app)"
                    else "(none; screenshot unavailable — use open_app, back, or ask_user)"
                } else controlSummary
            )
        }
        val safeTail = recalledMemoryTail.trim().takeIf { it.isNotEmpty() }?.let { PiiScrubber.redactForPrompt(it) }
        if (!safeTail.isNullOrBlank()) {
            append("\n").append(safeTail)
        }
        val dynamicRuleTail = SystemPromptComposer.buildDynamicRuleTail(
            goal = userGoal,
            currentPackage = foregroundPackage.ifBlank { null }
        )
        if (dynamicRuleTail.isNotBlank()) {
            append("\n").append(dynamicRuleTail)
        }
        if (decodeMode != DecodeProtocolMode.FAST_JSON) {
            val decodeTail = SystemPromptComposer.buildDecodeModeTail(decodeMode)
            if (decodeTail.isNotBlank()) {
                append("\n").append(decodeTail)
            }
        }
        if (textOnlyMode) {
            append("\n[TIER1_TEXT_ONLY: Screenshot omitted because the A11y tree is healthy. Use numbered controls/click_control/type directly.]")
        }
        if (forceActionRecovery) {
            append("\n[EMPTY_PLAN_RECOVERY: Previous turn returned 0 actions. Emit exactly 1 concrete UI action now (click_number / tap / type / swipe / system_action / done).]")
        }
    }

    internal fun buildOpenAiPayload(
        baseUrl: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        conversationHistory: List<ConversationTurn>,
        stream: Boolean,
        adaptiveThink: Boolean = false,
        profile: PerceptionProfile = PerceptionProfile.FAST,
        forceActionRecovery: Boolean = false,
        sessionCacheKey: String = "",
        executionTier: app.opensky.core.ExecutionTier = app.opensky.core.ExecutionTier.TIER_2_VISION,
        lockedEnableThinking: Boolean? = null,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ): JSONObject {
        val cacheKey = "${baseUrl.trimEnd('/')}|$model"
        val useVendorExt = isDashScopeOrQwen(baseUrl, model) && cacheKey !in strippedParamModels
        val isRecoveryTurn = executionTier == app.opensky.core.ExecutionTier.TIER_3_RECOVERY
        // DashScope ignores max_pixels whenever vl_high_resolution_images=true (can explode to 16K tokens),
        // so reserve highRes strictly for RECOVERY or adaptiveThink turns.
        val highRes = adaptiveThink || profile.tier == PerceptionTier.RECOVERY || isRecoveryTurn
        val maxPx = if (adaptiveThink) maxOf(524_288, profile.qwenMaxPixels) else profile.qwenMaxPixels
        val maxTokensCap = when {
            adaptiveThink || profile.tier == PerceptionTier.RECOVERY || isRecoveryTurn -> 4096
            profile.tier == PerceptionTier.DETAILED -> 1280
            else -> 1024
        }
        val userContent = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", userPrompt))
            if (!screenshotBase64.isNullOrBlank()) {
                val imgObj = JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject()
                            .put("url", "data:image/jpeg;base64,$screenshotBase64")
                            .put("detail", if (highRes) "high" else profile.imageDetail)
                    )
                if (useVendorExt) {
                    imgObj.put("max_pixels", maxPx)
                }
                put(imgObj)
            }
        }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        conversationHistory.forEach { turn ->
            messages.put(JSONObject().put("role", turn.role).put("content", turn.content))
        }
        messages.put(JSONObject().put("role", "user").put("content", userContent))

        // Lock enable_thinking consistently within a session for non-recovery turns so the
        // cloud KV-cache prefix isn't invalidated by mid-session thinking mode toggles.
        val effectiveEnableThinking = if (isRecoveryTurn) {
            lockedEnableThinking ?: (!forceActionRecovery && (adaptiveThink || profile.enableThinking))
        } else {
            lockedEnableThinking ?: false
        }
        val thinkingDisabled = !useVendorExt || forceActionRecovery || !effectiveEnableThinking
        // DashScope Qwen3.x officially supports named object tool_choice ONLY when enable_thinking=false;
        // forcing mobile_action eliminates text-only steps=0 turns (e.g. T3/T5/T6 on qwen3.8-flash).
        val useNamedToolChoice = thinkingDisabled && "$cacheKey|named_tool_choice" !in strippedParamModels
        val toolChoiceValue: Any = if (useNamedToolChoice) {
            JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", "mobile_action"))
        } else {
            "auto"
        }

        val payload = JSONObject()
            .put("model", model)
            .put("temperature", if (forceActionRecovery) 0.25 else 0.1)
            .put("max_tokens", maxTokensCap)
            .put("stream", stream)
            .put("messages", messages)
        if (decodeMode == DecodeProtocolMode.COMPACT_DSL) {
            payload.put("tool_choice", "none")
        } else {
            val slimFastSchema = executionTier != app.opensky.core.ExecutionTier.TIER_3_RECOVERY
            payload
                .put("tools", JSONArray().put(buildOpenAiToolSchema(slimFastSchema = slimFastSchema)))
                .put("tool_choice", toolChoiceValue)
        }
        if (stream && "$cacheKey|stream_options" !in strippedParamModels) {
            payload.put("stream_options", JSONObject().put("include_usage", true))
        }

        if (useVendorExt) {
            payload.put("enable_thinking", !thinkingDisabled)
            payload.put("vl_high_resolution_images", highRes)
            payload.put("parallel_tool_calls", false)
        }
        if (sessionCacheKey.isNotBlank() && "$cacheKey|prompt_cache_key" !in strippedParamModels) {
            ProviderCacheAdapter.applyExplicitCacheFields(
                requestBody = payload,
                endpointUrl = baseUrl,
                model = model,
                cacheKey = sessionCacheKey
            )
        }
        return payload
    }

    private suspend fun callOpenAiCompatibleStreaming(
        baseUrl: String,
        key: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        conversationHistory: List<ConversationTurn>,
        adaptiveThink: Boolean = false,
        profile: PerceptionProfile = PerceptionProfile.FAST,
        forceActionRecovery: Boolean = false,
        sessionCacheKey: String = "",
        executionTier: app.opensky.core.ExecutionTier = app.opensky.core.ExecutionTier.TIER_2_VISION,
        lockedEnableThinking: Boolean? = null,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON,
        onStreamText: ((String) -> Unit)?,
        onStepPreview: ((ActionStep) -> Unit)? = null,
        previouslyDispatchedSteps: List<ActionStep> = emptyList()
    ): AiPlanResult {
        val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val model = prefs.modelName.ifBlank { "qwen3.8-flash" }
        val payload = buildOpenAiPayload(
            baseUrl = baseUrl,
            model = model,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            screenshotBase64 = screenshotBase64,
            conversationHistory = conversationHistory,
            stream = true,
            adaptiveThink = adaptiveThink,
            profile = profile,
            forceActionRecovery = forceActionRecovery,
            sessionCacheKey = sessionCacheKey,
            executionTier = executionTier,
            lockedEnableThinking = lockedEnableThinking,
            decodeMode = decodeMode
        )

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (key.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $key")

        val t0 = System.currentTimeMillis()
        val reqStartNs = System.nanoTime()
        val (call, resp, attemptId) = executeCallWithTransientRetry(reqBuilder.build())
        resp.use { r ->
            if (!r.isSuccessful) {
                val err = r.body?.string().orEmpty()
                val hasNamedToolChoice = payload.opt("tool_choice") is JSONObject
                val hasPromptCacheKey = payload.has("prompt_cache_key")
                val hasResponseFormat = payload.has("response_format")
                val hasVendorExt = hasNamedToolChoice || hasPromptCacheKey || hasResponseFormat || payload.has("enable_thinking") || payload.has("vl_high_resolution_images") || payload.has("parallel_tool_calls") || payload.has("stream_options")
                val lowerErr = err.lowercase()
                val isParamErr = listOf("tool_choice", "prompt_cache_key", "response_format", "cache_control", "enable_thinking", "vl_high_resolution_images", "parallel_tool_calls", "max_pixels", "stream_options", "unknown parameter", "unrecognized", "extra_forbidden", "unsupported parameter").any { lowerErr.contains(it) }
                if (r.code == 400 && hasVendorExt && isParamErr) {
                    val cacheKey = "${baseUrl.trimEnd('/')}|$model"
                    val stripToolChoice = hasNamedToolChoice && lowerErr.contains("tool_choice")
                    val stripStreamOpts = lowerErr.contains("stream_options") || lowerErr.contains("include_usage")
                    val stripPromptCacheKey = hasPromptCacheKey && lowerErr.contains("prompt_cache_key")
                    val stripResponseFormat = hasResponseFormat && lowerErr.contains("response_format")
                    when {
                        stripToolChoice -> strippedParamModels.add("$cacheKey|named_tool_choice")
                        stripStreamOpts -> strippedParamModels.add("$cacheKey|stream_options")
                        stripPromptCacheKey -> strippedParamModels.add("$cacheKey|prompt_cache_key")
                        stripResponseFormat -> strippedParamModels.add("$cacheKey|response_format")
                        else -> strippedParamModels.add(cacheKey)
                    }
                    val stripped = JSONObject(payload.toString()).apply {
                        if (stripToolChoice) {
                            put("tool_choice", "auto")
                        } else if (stripStreamOpts) {
                            remove("stream_options")
                        } else if (stripPromptCacheKey) {
                            remove("prompt_cache_key")
                        } else if (stripResponseFormat) {
                            remove("response_format")
                        } else {
                            remove("enable_thinking")
                            remove("vl_high_resolution_images")
                            remove("parallel_tool_calls")
                            remove("prompt_cache_key")
                            remove("response_format")
                            val msgs = optJSONArray("messages")
                            if (msgs != null) {
                                for (i in 0 until msgs.length()) {
                                    val contentArr = msgs.optJSONObject(i)?.optJSONArray("content") ?: continue
                                    for (j in 0 until contentArr.length()) {
                                        contentArr.optJSONObject(j)?.remove("max_pixels")
                                    }
                                }
                            }
                        }
                    }
                    val retryReq = Request.Builder()
                        .url(endpoint)
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .apply { if (key.isNotEmpty()) header("Authorization", "Bearer $key") }
                        .post(stripped.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    val (call2, resp2, attemptId2) = executeCallWithTransientRetry(retryReq)
                    resp2.use { r2 ->
                        if (!r2.isSuccessful) error("AI HTTP ${r2.code}: ${r2.body?.string()?.take(240)}")
                        val ct2 = r2.header("Content-Type").orEmpty().lowercase()
                        val res2 = if (!ct2.contains("text/event-stream")) {
                            val parsed2 = parseOpenAiResponse(r2.body?.string().orEmpty(), decodeMode = decodeMode)
                            val u2 = parsed2.tokenUsage
                            parsed2.copy(
                                ttftMs = ((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(0L),
                                decodeMs = 0L,
                                cacheHitTokens = u2?.cachedPromptTokens ?: 0,
                                promptTokens = u2?.promptTokens ?: 0,
                                completionTokens = u2?.completionTokens ?: 0,
                                decodeModeUsed = decodeMode
                            )
                        } else readSseStreamCancellable(
                            call = call2,
                            resp = r2,
                            onStreamText = onStreamText,
                            onStepPreview = onStepPreview,
                            reqStartNs = reqStartNs,
                            earlyReturnOnCompleteStep = profile.tier == PerceptionTier.FAST,
                            attemptId = attemptId2,
                            previouslyDispatchedSteps = previouslyDispatchedSteps,
                            decodeMode = decodeMode
                        )
                        app.opensky.android.agent.AgentTelemetryBus.recordVlmTurn(System.currentTimeMillis() - t0, res2.tokenUsage)
                        return res2
                    }
                }
                error("AI HTTP ${r.code}: ${err.take(240)}")
            }
            val ct = r.header("Content-Type").orEmpty().lowercase()
            val res = if (!ct.contains("text/event-stream")) {
                val parsed = parseOpenAiResponse(r.body?.string().orEmpty(), decodeMode = decodeMode)
                val u = parsed.tokenUsage
                parsed.copy(
                    ttftMs = ((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(0L),
                    decodeMs = 0L,
                    cacheHitTokens = u?.cachedPromptTokens ?: 0,
                    promptTokens = u?.promptTokens ?: 0,
                    completionTokens = u?.completionTokens ?: 0,
                    decodeModeUsed = decodeMode
                )
            } else {
                readSseStreamCancellable(
                    call = call,
                    resp = r,
                    onStreamText = onStreamText,
                    onStepPreview = onStepPreview,
                    reqStartNs = reqStartNs,
                    earlyReturnOnCompleteStep = profile.tier == PerceptionTier.FAST,
                    attemptId = attemptId,
                    previouslyDispatchedSteps = previouslyDispatchedSteps,
                    decodeMode = decodeMode
                )
            }
            app.opensky.android.agent.AgentTelemetryBus.recordVlmTurn(System.currentTimeMillis() - t0, res.tokenUsage)
            return res
        }
    }

    private suspend fun readSseStreamCancellable(
        call: Call,
        resp: Response,
        onStreamText: ((String) -> Unit)?,
        onStepPreview: ((ActionStep) -> Unit)? = null,
        reqStartNs: Long = System.nanoTime(),
        earlyReturnOnCompleteStep: Boolean = false,
        attemptId: Long = nextAttemptId.incrementAndGet(),
        previouslyDispatchedSteps: List<ActionStep> = emptyList(),
        drainTimeoutMs: Long = ssePostFinishDrainMs,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ): AiPlanResult {
        val bodyStream = resp.body?.byteStream() ?: error("Empty SSE stream")
        val reader = BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8))
        val assembler = SseStreamAssembler(
            onStreamText = onStreamText,
            onStepPreview = onStepPreview,
            attemptId = attemptId,
            previouslyDispatchedSteps = previouslyDispatchedSteps,
            onDivergenceAbort = { runCatching { call.cancel() } },
            decodeMode = decodeMode
        )
        val effectiveDrainMs = drainTimeoutMs.coerceAtLeast(0L)
        var firstChunkNs = 0L
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { call.cancel() }
        }
        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                coroutineContext.ensureActive()
                if (firstChunkNs == 0L && line!!.isNotBlank()) {
                    firstChunkNs = System.nanoTime()
                }
                val shouldStop = assembler.feedLine(line!!)
                if (assembler.hasDiverged()) {
                    runCatching { call.cancel() }
                    break
                }
                if (shouldStop) {
                    if (effectiveDrainMs <= 0L) {
                        if (earlyReturnOnCompleteStep && assembler.hasCompleteToolCallOrStep()) {
                            runCatching { call.cancel() }
                        }
                        break
                    }
                    // Drain trailing DashScope/OpenAI usage chunk (incl. cached_tokens) & [DONE]
                    // without relying on bodyStream.available(). Bounded to effectiveDrainMs total.
                    val drainDeadlineNs = System.nanoTime() + effectiveDrainMs * 1_000_000L
                    while (!assembler.hasTerminalDoneOrUsage()) {
                        val remainingMs = (drainDeadlineNs - System.nanoTime()) / 1_000_000L
                        if (remainingMs <= 0L) {
                            runCatching { call.cancel() }
                            break
                        }
                        coroutineContext.ensureActive()
                        runCatching { call.timeout().deadlineNanoTime(drainDeadlineNs) }
                        val tailLine = try {
                            reader.readLine()
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            break
                        } ?: break
                        assembler.feedLine(tailLine)
                        if (assembler.hasDiverged()) {
                            runCatching { call.cancel() }
                            break
                        }
                        if (tailLine.trim() == "data: [DONE]") break
                    }
                    break
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
        val rawResult = assembler.finish()
        val doneNs = System.nanoTime()
        val ttftMs = if (firstChunkNs > 0L) ((firstChunkNs - reqStartNs) / 1_000_000L).coerceAtLeast(0L)
            else ((doneNs - reqStartNs) / 1_000_000L).coerceAtLeast(0L)
        val decodeMs = if (firstChunkNs > 0L) ((doneNs - firstChunkNs) / 1_000_000L).coerceAtLeast(0L) else 0L
        val usage = rawResult.tokenUsage
        return rawResult.copy(
            ttftMs = ttftMs,
            decodeMs = decodeMs,
            cacheHitTokens = usage?.cachedPromptTokens ?: 0,
            promptTokens = usage?.promptTokens ?: 0,
            completionTokens = usage?.completionTokens ?: 0,
            decodeModeUsed = decodeMode
        )
    }

    private suspend fun callGeminiNative(
        key: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        conversationHistory: List<ConversationTurn>,
        adaptiveThink: Boolean = false,
        profile: PerceptionProfile = PerceptionProfile.FAST,
        forceActionRecovery: Boolean = false,
        executionTier: app.opensky.core.ExecutionTier = app.opensky.core.ExecutionTier.TIER_2_VISION,
        lockedEnableThinking: Boolean? = null,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON,
        onStreamText: ((String) -> Unit)? = null,
        onStepPreview: ((ActionStep) -> Unit)? = null,
        previouslyDispatchedSteps: List<ActionStep> = emptyList()
    ): AiPlanResult {
        val model = prefs.modelName.ifBlank { "gemini-2.5-flash" }.removePrefix("models/")
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse"

        val parts = JSONArray().apply {
            put(JSONObject().put("text", userPrompt))
            if (!screenshotBase64.isNullOrBlank()) {
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", screenshotBase64)
                    )
                )
            }
        }

        val contents = JSONArray()
        conversationHistory.forEach { turn ->
            val role = if (turn.role == "assistant") "model" else "user"
            contents.put(
                JSONObject().put("role", role).put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", turn.content))
                )
            )
        }
        contents.put(JSONObject().put("role", "user").put("parts", parts))

        val sessionLockedBudget = if (lockedEnableThinking == true) 1024 else 0
        val effectiveThinkBudget = ProviderCacheAdapter.resolveGeminiThinkingBudget(
            tier = executionTier,
            sessionLockedBudget = sessionLockedBudget
        )
        val geminiMaxTokens = when {
            adaptiveThink || profile.tier == PerceptionTier.RECOVERY || executionTier == app.opensky.core.ExecutionTier.TIER_3_RECOVERY -> 2048 + effectiveThinkBudget
            profile == PerceptionProfile.DETAILED -> 1280
            else -> 1024
        }
        val genCfg = JSONObject()
            .put("temperature", if (forceActionRecovery) 0.25 else 0.1)
            .put("maxOutputTokens", geminiMaxTokens)

        val payload = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put("generationConfig", genCfg)
        if (decodeMode != DecodeProtocolMode.COMPACT_DSL) {
            val slimFastSchema = executionTier != app.opensky.core.ExecutionTier.TIER_3_RECOVERY
            payload
                .put("tools", JSONArray().put(JSONObject().put("function_declarations", JSONArray().put(buildGeminiFunctionDeclaration(slimFastSchema = slimFastSchema)))))
                .put(
                    "tool_config",
                    JSONObject().put(
                        "function_calling_config",
                        JSONObject()
                            .put("mode", "ANY")
                            .put("allowed_function_names", JSONArray().put("mobile_action"))
                    )
                )
        }
        ProviderCacheAdapter.applyGeminiThinkingConfig(
            requestBody = payload,
            tier = executionTier,
            sessionLockedBudget = sessionLockedBudget
        )

        val req = Request.Builder()
            .url(endpoint)
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", key)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val t0 = System.currentTimeMillis()
        val reqStartNs = System.nanoTime()
        val (call, rawResp, attemptId) = executeCallWithTransientRetry(req)
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        try {
        rawResp.use { resp ->
            if (!resp.isSuccessful) {
                val raw = resp.body?.string().orEmpty()
                error("Gemini HTTP ${resp.code}: ${raw.take(240)}")
            }
            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if (ct.contains("text/event-stream")) {
                cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { call.cancel() }
                }
                val bodyStream = resp.body?.byteStream() ?: error("Empty Gemini SSE stream")
                val reader = BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8))
                val textAcc = StringBuilder()
                val stepsAcc = mutableListOf<ActionStep>()
                var noteOut = ""
                var planStatusOut = ""
                var truncated = false
                var sawFinishReason = false
                var firstChunkNs = 0L
                val streamGuard = app.opensky.core.StreamGuard(
                    attemptId = attemptId,
                    previouslyDispatchedSteps = previouslyDispatchedSteps,
                    onOrderedStep = { _, step -> onStepPreview?.invoke(step) },
                    onDivergenceAbort = { runCatching { call.cancel() } }
                )
                var latestUsage: app.opensky.core.ProviderTokenUsage? = null
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    coroutineContext.ensureActive()
                    val t = line!!.trim()
                    if (!t.startsWith("data:")) continue
                    val jsonStr = t.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue
                    if (firstChunkNs == 0L) {
                        firstChunkNs = System.nanoTime()
                    }
                    val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: continue
                    val usageObj = root.optJSONObject("usageMetadata")
                    if (usageObj != null) {
                        val stats = ProviderCacheAdapter.extractCachedTokens(usageObj)
                        val prev = latestUsage
                        latestUsage = app.opensky.core.ProviderTokenUsage(
                            promptTokens = maxOf(prev?.promptTokens ?: 0, stats.promptTokens),
                            completionTokens = maxOf(prev?.completionTokens ?: 0, usageObj.optInt("candidatesTokenCount", 0)),
                            cachedPromptTokens = maxOf(prev?.cachedPromptTokens ?: 0, stats.cachedTokens),
                            source = "gemini_metadata"
                        )
                    }
                    val candidates = root.optJSONArray("candidates") ?: continue
                    val cand0 = candidates.optJSONObject(0) ?: continue
                    val fr = cand0.optString("finishReason", "").trim()
                    if (fr.isNotEmpty() && !fr.equals("FINISH_REASON_UNSPECIFIED", ignoreCase = true)) {
                        sawFinishReason = true
                    }
                    if (fr.equals("MAX_TOKENS", ignoreCase = true)) {
                        truncated = true
                        streamGuard.onFinishReason("MAX_TOKENS")
                    }
                    val partsArr = cand0.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    for (i in 0 until partsArr.length()) {
                        val part = partsArr.optJSONObject(i) ?: continue
                        val txt = part.optString("text", "")
                        if (txt.isNotEmpty()) {
                            textAcc.append(txt)
                            onStreamText?.invoke(textAcc.toString())
                        }
                        val fc = part.optJSONObject("functionCall") ?: continue
                        val fcName = fc.optString("name", "")
                        if (!isMobileActionToolName(fcName)) continue
                        val args = fc.optJSONObject("args") ?: continue
                        args.optString("note", "").trim().takeIf { it.isNotEmpty() }?.let { noteOut = it }
                        args.optString("plan_status", "").trim().takeIf { it.isNotEmpty() }?.let { planStatusOut = it }
                        val parsedSteps = parseStepsFromArgs(args)
                        val baseOffset = stepsAcc.size
                        stepsAcc.addAll(parsedSteps)
                        if (onStepPreview != null && !truncated) {
                            parsedSteps.forEachIndexed { offset, step ->
                                if (!streamGuard.onChunk(baseOffset + offset, step, attemptId)) {
                                    return@forEachIndexed
                                }
                            }
                        }
                        if (streamGuard.diverged) break
                    }
                    if (streamGuard.diverged) break
                }
                if (!sawFinishReason && stepsAcc.isEmpty() && textAcc.isNotEmpty()) {
                    truncated = true
                }
                streamGuard.finish()
                val doneNs = System.nanoTime()
                val ttftMs = if (firstChunkNs > 0L) ((firstChunkNs - reqStartNs) / 1_000_000L).coerceAtLeast(0L)
                    else ((doneNs - reqStartNs) / 1_000_000L).coerceAtLeast(0L)
                val decodeMs = if (firstChunkNs > 0L) ((doneNs - firstChunkNs) / 1_000_000L).coerceAtLeast(0L) else 0L
                val finalSteps = if (truncated || streamGuard.diverged) emptyList() else stepsAcc
                val rawGeminiText = textAcc.toString().trim()
                var geminiParseFallback = false
                val effectiveSteps = if (!truncated && !streamGuard.diverged && finalSteps.isEmpty() && rawGeminiText.isNotEmpty() && decodeMode == DecodeProtocolMode.COMPACT_DSL) {
                    val (parsedDslOrJson, fellBack) = parseActionsWithDslFallbackWithMeta(rawGeminiText, decodeMode) { raw ->
                        if (raw.contains("\"steps\"") || raw.contains("\"action\"")) {
                            extractStepsFromTextFallback(raw)
                        } else {
                            emptyList()
                        }
                    }
                    geminiParseFallback = fellBack
                    parsedDslOrJson
                } else {
                    finalSteps
                }
                val result = finalizePlan(rawGeminiText, effectiveSteps, noteOut, planStatusOut, truncatedToolJson = truncated)
                    .copy(
                        tokenUsage = latestUsage,
                        ttftMs = ttftMs,
                        decodeMs = decodeMs,
                        cacheHitTokens = latestUsage?.cachedPromptTokens ?: 0,
                        promptTokens = latestUsage?.promptTokens ?: 0,
                        completionTokens = latestUsage?.completionTokens ?: 0,
                        parseFallback = geminiParseFallback,
                        decodeModeUsed = decodeMode
                    )
                app.opensky.android.agent.AgentTelemetryBus.recordVlmTurn(System.currentTimeMillis() - t0, latestUsage)
                return result
            }
            val raw = resp.body?.string().orEmpty()
            val parsed = parseGeminiResponse(raw, decodeMode = decodeMode)
            val u = parsed.tokenUsage
            val enriched = parsed.copy(
                ttftMs = ((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(0L),
                decodeMs = 0L,
                cacheHitTokens = u?.cachedPromptTokens ?: 0,
                promptTokens = u?.promptTokens ?: 0,
                completionTokens = u?.completionTokens ?: 0,
                decodeModeUsed = decodeMode
            )
            app.opensky.android.agent.AgentTelemetryBus.recordVlmTurn(System.currentTimeMillis() - t0, enriched.tokenUsage)
            return enriched
        }
        } finally {
            cancelHandle?.dispose()
        }
    }

    internal fun parseOpenAiResponse(
        rawJson: String,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ): AiPlanResult {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, decodeModeUsed = decodeMode)
        val choice = root.optJSONArray("choices")?.optJSONObject(0)
            ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, decodeModeUsed = decodeMode)
        var hadTruncatedToolJson = choice.optString("finish_reason", "").equals("length", ignoreCase = true)
        val message = choice.optJSONObject("message")
            ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, truncatedToolJson = hadTruncatedToolJson, decodeModeUsed = decodeMode)
        val content = message.optString("content", "").trim()
        val steps = mutableListOf<ActionStep>()
        var noteOut = ""
        var planStatusOut = ""
        var parseFallback = false
        val toolCalls = message.optJSONArray("tool_calls")
        if (toolCalls != null) {
            for (i in 0 until toolCalls.length()) {
                val fn = toolCalls.optJSONObject(i)?.optJSONObject("function") ?: continue
                val fnName = fn.optString("name", "")
                if (!isMobileActionToolName(fnName)) continue
                val argsStr = fn.optString("arguments", "{}")
                val args = runCatching { JSONObject(argsStr) }.getOrNull()
                if (args == null) {
                    hadTruncatedToolJson = true
                    continue
                }
                args.optString("note", "").trim().takeIf { it.isNotEmpty() }?.let { noteOut = it }
                args.optString("plan_status", "").trim().takeIf { it.isNotEmpty() }?.let { planStatusOut = it }
                steps.addAll(parseStepsFromArgs(args))
            }
        }
        if (!hadTruncatedToolJson && steps.isEmpty() && content.isNotEmpty()) {
            val (parsedContentSteps, fellBack) = parseActionsWithDslFallbackWithMeta(content, decodeMode) { raw ->
                if (raw.contains("\"steps\"") || raw.contains("\"action\"")) {
                    extractStepsFromTextFallback(raw)
                } else {
                    emptyList()
                }
            }
            steps.addAll(parsedContentSteps)
            parseFallback = fellBack
        }
        val finalSteps = if (hadTruncatedToolJson) emptyList() else steps
        val usageObj = root.optJSONObject("usage")
        val usage = if (usageObj != null) {
            val stats = ProviderCacheAdapter.extractCachedTokens(usageObj)
            app.opensky.core.ProviderTokenUsage(
                promptTokens = stats.promptTokens,
                completionTokens = usageObj.optInt("completion_tokens", 0),
                cachedPromptTokens = stats.cachedTokens,
                source = "openai_details"
            )
        } else null
        return finalizePlan(content, finalSteps, note = noteOut, planStatus = planStatusOut, truncatedToolJson = hadTruncatedToolJson)
            .copy(
                tokenUsage = usage,
                cacheHitTokens = usage?.cachedPromptTokens ?: 0,
                promptTokens = usage?.promptTokens ?: 0,
                completionTokens = usage?.completionTokens ?: 0,
                parseFallback = parseFallback,
                decodeModeUsed = decodeMode
            )
    }

    internal fun parseGeminiResponse(
        rawJson: String,
        decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ): AiPlanResult {
        val root = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, decodeModeUsed = decodeMode)
        val candidates = root.optJSONArray("candidates")
            ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, decodeModeUsed = decodeMode)
        val cand0 = candidates.optJSONObject(0)
            ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, decodeModeUsed = decodeMode)
        val truncated = cand0.optString("finishReason", "").equals("MAX_TOKENS", ignoreCase = true)
        val parts = cand0.optJSONObject("content")?.optJSONArray("parts")
            ?: return AiPlanResult(spokenReply = "", steps = emptyList(), isDone = false, truncatedToolJson = truncated, decodeModeUsed = decodeMode)
        val textParts = mutableListOf<String>()
        val steps = mutableListOf<ActionStep>()
        var noteOut = ""
        var planStatusOut = ""
        var parseFallback = false
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val t = part.optString("text", "").trim()
            if (t.isNotEmpty()) textParts.add(t)
            val fc = part.optJSONObject("functionCall")
            if (fc != null) {
                val fcName = fc.optString("name", "")
                if (!isMobileActionToolName(fcName)) continue
                val args = fc.optJSONObject("args") ?: continue
                args.optString("note", "").trim().takeIf { it.isNotEmpty() }?.let { noteOut = it }
                args.optString("plan_status", "").trim().takeIf { it.isNotEmpty() }?.let { planStatusOut = it }
                steps.addAll(parseStepsFromArgs(args))
            }
        }
        val joinedText = textParts.joinToString("\n")
        if (!truncated && steps.isEmpty() && joinedText.isNotEmpty() && decodeMode == DecodeProtocolMode.COMPACT_DSL) {
            val (parsedContentSteps, fellBack) = parseActionsWithDslFallbackWithMeta(joinedText, decodeMode) { raw ->
                if (raw.contains("\"steps\"") || raw.contains("\"action\"")) {
                    extractStepsFromTextFallback(raw)
                } else {
                    emptyList()
                }
            }
            steps.addAll(parsedContentSteps)
            parseFallback = fellBack
        }
        val finalSteps = if (truncated) emptyList() else steps
        val usageMeta = root.optJSONObject("usageMetadata")
        val usage = if (usageMeta != null) {
            val stats = ProviderCacheAdapter.extractCachedTokens(usageMeta)
            app.opensky.core.ProviderTokenUsage(
                promptTokens = stats.promptTokens,
                completionTokens = usageMeta.optInt("candidatesTokenCount", 0),
                cachedPromptTokens = stats.cachedTokens,
                source = "gemini_usage_metadata"
            )
        } else null
        return finalizePlan(joinedText, finalSteps, note = noteOut, planStatus = planStatusOut, truncatedToolJson = truncated)
            .copy(
                tokenUsage = usage,
                cacheHitTokens = usage?.cachedPromptTokens ?: 0,
                promptTokens = usage?.promptTokens ?: 0,
                completionTokens = usage?.completionTokens ?: 0,
                parseFallback = parseFallback,
                decodeModeUsed = decodeMode
            )
    }

    private fun buildOpenAiToolSchema(slimFastSchema: Boolean = false): JSONObject =
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "mobile_action")
                    .put("description", "Execute 1 to 8 deterministic next Android UI steps on the current screen toward the user's goal, zoom in to inspect details, or call done when finished.")
                    .put("parameters", buildParamsSchema(slimFastSchema = slimFastSchema))
            )

    private fun buildGeminiFunctionDeclaration(slimFastSchema: Boolean = false): JSONObject =
        JSONObject()
            .put("name", "mobile_action")
            .put("description", "Execute 1 to 8 deterministic next Android UI steps on the current screen toward the user's goal, zoom in to inspect details, or call done when finished.")
            .put("parameters", buildParamsSchema(slimFastSchema = slimFastSchema))

    class SseStreamAssembler(
        private val onStreamText: ((String) -> Unit)? = null,
        private val onStepPreview: ((ActionStep) -> Unit)? = null,
        private val attemptId: Long = 1L,
        previouslyDispatchedSteps: List<ActionStep> = emptyList(),
        private val onDivergenceAbort: ((String) -> Unit)? = null,
        private val decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON
    ) {
        private val textBuf = StringBuilder()
        private val pendingDataLines = mutableListOf<String>()
        private val toolArgBuffers = linkedMapOf<Int, StringBuilder>()
        private val toolNames = linkedMapOf<Int, String>()
        private val toolIdToSlot = linkedMapOf<String, Int>()
        private val indexToSlot = linkedMapOf<Int, Int>()
        private val slotToId = linkedMapOf<Int, String>()
        private var nextToolSlot = 0
        private val stepExtractors = linkedMapOf<Int, app.opensky.core.StreamingStepExtractor>()
        private val dslParser = StreamingDslParser()
        private var dslModeChecked = false
        private var dslModeActive = false
        private var finishedByLength = false
        private var sawTerminalSignal = false
        private var sawDoneMarker = false
        fun hasTerminalDoneOrUsage(): Boolean = sawDoneMarker || capturedUsage != null
        fun hasDiverged(): Boolean = streamGuard.diverged
        fun divergenceReason(): String = streamGuard.divergenceReason
        fun hasCompleteToolCallOrStep(): Boolean {
            if (finishedByLength || streamGuard.diverged) return false
            val nonEmptyToolArgs = toolArgBuffers.values.map { it.toString().trim() }.filter { it.isNotEmpty() }
            if (nonEmptyToolArgs.isNotEmpty()) {
                return nonEmptyToolArgs.all { rawArgs ->
                    isBalancedClosedJsonObject(rawArgs) && runCatching { JSONObject(rawArgs) }.isSuccess
                }
            }
            return dslModeActive && !dslParser.malformed && sawTerminalSignal && previewOffset > 0
        }
        private var malformedSseFrame = false
        private var previewOffset = 0
        private var capturedUsage: app.opensky.core.ProviderTokenUsage? = null
        private val streamGuard = app.opensky.core.StreamGuard(
            attemptId = attemptId,
            previouslyDispatchedSteps = previouslyDispatchedSteps,
            onOrderedStep = { _, step -> onStepPreview?.invoke(step) },
            onDivergenceAbort = { reason -> onDivergenceAbort?.invoke(reason) }
        )

        /**
         * WHATWG-compliant SSE line consumer with both multi-line `data:` event buffering AND
         * immediate single-line JSON dispatch (for providers that omit blank separators).
         * Returns true when stream can be closed early (finish_reason or [DONE]).
         */
        fun feedLine(rawLine: String): Boolean {
            val line = rawLine.removePrefix("﻿").trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                return flushPendingEvent()
            }
            if (trimmed.startsWith(":")) return false // SSE comment / keep-alive
            if (!trimmed.startsWith("data:")) return false
            val payload = trimmed.removePrefix("data:").trim()
            if (payload == "[DONE]") {
                flushPendingEvent()
                sawDoneMarker = true
                sawTerminalSignal = true
                return true
            }
            if (payload.isEmpty()) return false
            if (pendingDataLines.size >= 64) {
                pendingDataLines.clear()
                malformedSseFrame = true
                return false
            }
            pendingDataLines.add(payload)
            // Fast path: if accumulated lines already parse as a complete JSON object, process immediately
            val joined = if (pendingDataLines.size == 1) payload else pendingDataLines.joinToString("\n")
            val parsed = runCatching { JSONObject(joined) }.getOrNull()
            if (parsed != null) {
                pendingDataLines.clear()
                return processEventJson(parsed)
            }
            return false
        }

        private fun flushPendingEvent(): Boolean {
            if (pendingDataLines.isEmpty()) return false
            val joined = pendingDataLines.joinToString("\n").trim()
            pendingDataLines.clear()
            if (joined.isEmpty()) return false
            if (joined == "[DONE]") {
                sawDoneMarker = true
                sawTerminalSignal = true
                return true
            }
            val obj = runCatching { JSONObject(joined) }.getOrNull()
            if (obj == null) {
                malformedSseFrame = true
                return false
            }
            return processEventJson(obj)
        }

        private fun resolveToolSlot(rawIndex: Int, rawId: String): Int {
            if (rawId.isNotEmpty() && rawId != "null") {
                toolIdToSlot[rawId]?.let { existingSlot ->
                    indexToSlot[rawIndex] = existingSlot
                    return existingSlot
                }
                val slot = nextToolSlot++
                toolIdToSlot[rawId] = slot
                slotToId[slot] = rawId
                indexToSlot[rawIndex] = slot
                return slot
            }
            indexToSlot[rawIndex]?.let { return it }
            val slot = nextToolSlot++
            indexToSlot[rawIndex] = slot
            return slot
        }

        private fun processEventJson(obj: JSONObject): Boolean {
            val usageObj = obj.optJSONObject("usage")
            if (usageObj != null) {
                val stats = ProviderCacheAdapter.extractCachedTokens(usageObj)
                val prev = capturedUsage
                capturedUsage = app.opensky.core.ProviderTokenUsage(
                    promptTokens = maxOf(prev?.promptTokens ?: 0, stats.promptTokens),
                    completionTokens = maxOf(prev?.completionTokens ?: 0, usageObj.optInt("completion_tokens", 0)),
                    cachedPromptTokens = maxOf(prev?.cachedPromptTokens ?: 0, stats.cachedTokens),
                    source = "openai_details"
                )
            }
            val choices = obj.optJSONArray("choices") ?: return false
            if (choices.length() == 0) return false
            val choice = choices.optJSONObject(0) ?: return false
            val delta = choice.optJSONObject("delta")
            if (delta != null) {
                val c = delta.optString("content", "")
                if (c.isNotEmpty() && c != "null") {
                    textBuf.append(c)
                    onStreamText?.invoke(textBuf.toString())
                    if (onStepPreview != null && toolArgBuffers.isEmpty()) {
                        if (!dslModeChecked) {
                            val trimmed = textBuf.toString().trimStart()
                            if (trimmed.length >= 2) {
                                dslModeChecked = true
                                dslModeActive = !trimmed.startsWith("{") && !trimmed.startsWith("[") &&
                                    CompactActionDsl.isLikelyDsl(trimmed)
                                if (dslModeActive) {
                                    for (step in dslParser.feedDelta(textBuf.toString())) {
                                        streamGuard.onChunk(previewOffset++, step, attemptId)
                                    }
                                    if (dslParser.malformed) {
                                        dslModeActive = false
                                    }
                                }
                            }
                        } else if (dslModeActive && !dslParser.malformed) {
                            for (step in dslParser.feedDelta(c)) {
                                streamGuard.onChunk(previewOffset++, step, attemptId)
                            }
                            if (dslParser.malformed) {
                                dslModeActive = false
                            }
                        }
                    }
                }
                val tcs = delta.optJSONArray("tool_calls")
                if (tcs != null) {
                    for (i in 0 until tcs.length()) {
                        val tc = tcs.optJSONObject(i) ?: continue
                        val rawIdx = tc.optInt("index", 0)
                        val rawId = tc.optString("id", "").trim()
                        val slot = resolveToolSlot(rawIdx, rawId)
                        val fn = tc.optJSONObject("function") ?: continue
                        val fnName = fn.optString("name", "")
                        if (fnName.isNotEmpty() && fnName != "null") {
                            toolNames[slot] = fnName
                        }
                        val resolvedName = toolNames[slot]
                        if (resolvedName != null && !isMobileActionToolName(resolvedName)) {
                            toolArgBuffers.remove(slot)
                            stepExtractors.remove(slot)
                            continue
                        }
                        val frag = fn.optString("arguments", "")
                        if (frag.isNotEmpty() && frag != "null") {
                            toolArgBuffers.getOrPut(slot) { StringBuilder() }.append(frag)
                            if (onStepPreview != null && slot == 0 && (resolvedName == null || isMobileActionToolName(resolvedName))) {
                                val extractor = stepExtractors.getOrPut(slot) { app.opensky.core.StreamingStepExtractor() }
                                for (stepJson in extractor.feedDelta(frag)) {
                                    val so = runCatching { JSONObject(stepJson) }.getOrNull() ?: continue
                                    val previewStep = parseStepsArrayWithAliases(JSONArray().put(so)).firstOrNull() ?: continue
                                    if (resolvedName == null || isMobileActionToolName(resolvedName)) {
                                        streamGuard.onChunk(previewOffset++, previewStep, attemptId)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!choice.isNull("finish_reason")) {
                val fr = choice.optString("finish_reason", "")
                if (fr == "length") {
                    finishedByLength = true
                    sawTerminalSignal = true
                    streamGuard.onFinishReason(fr)
                    return true
                }
                if (fr == "tool_calls" || fr == "stop") {
                    sawTerminalSignal = true
                    return true
                }
            }
            return false
        }

        fun finish(): AiPlanResult {
            flushPendingEvent()
            val steps = mutableListOf<ActionStep>()
            var noteOut = ""
            var planStatusOut = ""
            var jsonParseFailed = false
            if (!finishedByLength) {
                for ((_, sb) in toolArgBuffers.entries.sortedBy { it.key }) {
                    val rawArgs = sb.toString().trim()
                    if (rawArgs.isEmpty()) continue
                    val args = runCatching { JSONObject(rawArgs) }.getOrNull()
                    if (args == null) {
                        jsonParseFailed = true
                        continue
                    }
                    args.optString("note", "").trim().takeIf { it.isNotEmpty() }?.let { noteOut = it }
                    args.optString("plan_status", "").trim().takeIf { it.isNotEmpty() }?.let { planStatusOut = it }
                    steps.addAll(parseStepsFromArgs(args))
                }
            }
            if (dslModeActive && !dslParser.malformed && !finishedByLength) {
                for (step in dslParser.flush()) {
                    streamGuard.onChunk(previewOffset++, step, attemptId)
                }
            }
            val content = textBuf.toString().trim()
            var parseFallback = false
            if (!finishedByLength && !jsonParseFailed && steps.isEmpty() && content.isNotEmpty()) {
                val (parsedContentSteps, fellBack) = parseActionsWithDslFallbackWithMeta(content, decodeMode) { raw ->
                    if (raw.contains("\"steps\"") || raw.contains("\"action\"")) {
                        extractStepsFromTextFallback(raw)
                    } else {
                        emptyList()
                    }
                }
                steps.addAll(parsedContentSteps)
                parseFallback = fellBack
            }
            // Only flag truncation if finish_reason==length, tool JSON failed to parse, OR stream ended without terminal signal AND yielded zero valid steps
            val hadTruncatedToolJson = finishedByLength ||
                jsonParseFailed ||
                (!sawTerminalSignal && steps.isEmpty() && (toolArgBuffers.isNotEmpty() || textBuf.isNotEmpty() || malformedSseFrame))
            val finalSteps = if (hadTruncatedToolJson || streamGuard.diverged) emptyList() else steps
            streamGuard.finish()
            return finalizePlan(
                content = content,
                steps = finalSteps,
                note = noteOut,
                planStatus = planStatusOut,
                truncatedToolJson = hadTruncatedToolJson
            ).copy(
                tokenUsage = capturedUsage,
                cacheHitTokens = capturedUsage?.cachedPromptTokens ?: 0,
                promptTokens = capturedUsage?.promptTokens ?: 0,
                completionTokens = capturedUsage?.completionTokens ?: 0,
                parseFallback = parseFallback,
                decodeModeUsed = decodeMode
            )
        }
    }

    companion object {
        internal const val SSE_POST_FINISH_DRAIN_MS = 60L

        /**
         * Configurable SSE post-finish drain window (e.g. `0L`, `60L`, `180L`) used to capture
         * trailing `usage` chunks (including `cached_tokens`) and `[DONE]` after `finish_reason`.
         */
        @Volatile
        var ssePostFinishDrainMs: Long = SSE_POST_FINISH_DRAIN_MS

        /**
         * Builds an immutable prompt-cache routing key scoped to a session and model.
         * Never hashes mutable/per-goal text. Recovery turns get an isolated `:recovery` bucket.
         */
        fun buildStableSessionCacheKey(
            sessionId: String?,
            model: String,
            tier: app.opensky.core.ExecutionTier = app.opensky.core.ExecutionTier.TIER_2_VISION
        ): String {
            val safeSession = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: "default"
            val safeModel = model.trim().ifEmpty { "default" }
                .lowercase()
                .replace(Regex("[^a-z0-9._-]"), "_")
            val base = "sora_${safeSession}_${safeModel}"
            return if (tier == app.opensky.core.ExecutionTier.TIER_3_RECOVERY) {
                "${base}:recovery"
            } else {
                base
            }
        }

        internal fun isBalancedClosedJsonObject(raw: String): Boolean {
            val s = raw.trim()
            if (s.length < 2 || !s.startsWith('{') || !s.endsWith('}')) return false
            var braceDepth = 0
            var bracketDepth = 0
            var inString = false
            var escaped = false
            for (i in s.indices) {
                val ch = s[i]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> braceDepth++
                        '}' -> {
                            braceDepth--
                            if (braceDepth < 0) return false
                            if (braceDepth == 0 && bracketDepth == 0 && i != s.lastIndex) return false
                        }
                        '[' -> bracketDepth++
                        ']' -> {
                            bracketDepth--
                            if (bracketDepth < 0) return false
                        }
                    }
                }
            }
            return !inString && !escaped && braceDepth == 0 && bracketDepth == 0
        }

        fun shouldAttachScreenshot(textOnlyMode: Boolean, screenshotBase64: String?): Boolean =
            !textOnlyMode && !screenshotBase64.isNullOrBlank()

        internal fun parseActionsWithDslFallbackWithMeta(
            rawContent: String,
            decodeMode: DecodeProtocolMode = DecodeProtocolMode.FAST_JSON,
            jsonFallback: (String) -> List<ActionStep>
        ): Pair<List<ActionStep>, Boolean> {
            val trimmed = rawContent.trim()
            if (CompactActionDsl.isLikelyDsl(trimmed)) {
                val dslSteps = CompactActionDsl.parseLine(trimmed)
                if (!dslSteps.isNullOrEmpty()) {
                    return dslSteps to false
                }
            }
            val fallbackSteps = jsonFallback(rawContent)
            val fellBack = decodeMode == DecodeProtocolMode.COMPACT_DSL
            return fallbackSteps to fellBack
        }

        internal fun parseActionsWithDslFallback(
            rawContent: String,
            jsonFallback: (String) -> List<ActionStep>
        ): List<ActionStep> = parseActionsWithDslFallbackWithMeta(rawContent, DecodeProtocolMode.FAST_JSON, jsonFallback).first

        internal fun isMobileActionToolName(rawName: String): Boolean {
            val norm = rawName.trim().lowercase()
                .substringAfterLast('.')
                .substringAfterLast(':')
            return norm.isEmpty() || norm == "mobile_action"
        }

        private val SYSTEM_ACTION_TEXT_ALIASES = listOf(
            "name", "action_name", "command", "key", "target", "text", "action"
        )

        internal fun normalizeSystemActionName(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return when (trimmed.lowercase()) {
                "press_back", "go_back", "back_key", "key_back" -> "back"
                "press_home", "go_home", "home_key", "key_home" -> "home"
                "press_enter", "key_enter", "ime_enter", "enter_key" -> "enter"
                else -> trimmed
            }
        }

        private fun extractSystemActionText(obj: JSONObject): String? {
            for (k in SYSTEM_ACTION_TEXT_ALIASES) {
                if (!obj.has(k) || obj.isNull(k)) continue
                val v = obj.optString(k, "").trim()
                if (v.isEmpty()) continue
                if (k == "action" && v.equals("system_action", ignoreCase = true)) continue
                return normalizeSystemActionName(v)
            }
            return null
        }

        private fun extractPinchScale(obj: JSONObject): Float? {
            for (k in listOf("scale", "scale_factor")) {
                if (!obj.has(k) || obj.isNull(k)) continue
                val v = obj.optDouble(k, Double.NaN)
                if (!v.isNaN() && v.isFinite()) return v.toFloat()
            }
            return null
        }

        internal fun parseStepsArrayWithAliases(arr: JSONArray): List<ActionStep> {
            val parsed = GeminiLiveClient.parseStepsArray(arr)
            if (parsed.none { it.action == MobileAction.SYSTEM_ACTION || it.action == MobileAction.PINCH }) return parsed
            val srcObjects = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (GeminiLiveClient.parseStepsArray(JSONArray().put(obj)).isNotEmpty()) {
                    srcObjects.add(obj)
                }
            }
            return parsed.mapIndexed { idx, step ->
                val src = srcObjects.getOrNull(idx)
                when (step.action) {
                    MobileAction.SYSTEM_ACTION -> {
                        val aliasText = src?.let { extractSystemActionText(it) }.orEmpty()
                        val currentNorm = normalizeSystemActionName(step.text.orEmpty())
                        val resolved = when {
                            aliasText.isNotEmpty() -> aliasText
                            currentNorm.isNotEmpty() && !currentNorm.equals("system_action", ignoreCase = true) -> currentNorm
                            else -> ""
                        }
                        step.copy(text = resolved.ifBlank { null })
                    }
                    MobileAction.PINCH -> {
                        val parsedScale = src?.let { extractPinchScale(it) } ?: step.scale
                        step.copy(scale = parsedScale)
                    }
                    else -> step
                }
            }
        }

        internal fun parseStepsFromArgs(args: JSONObject): List<ActionStep> {
            val arr = args.optJSONArray("steps")
            if (arr != null) return parseStepsArrayWithAliases(arr)
            if (args.has("action")) {
                return parseStepsArrayWithAliases(JSONArray().put(args))
            }
            return emptyList()
        }

        internal fun extractCachedPromptTokens(usageObj: JSONObject): Int =
            ProviderCacheAdapter.extractCachedTokens(usageObj).cachedTokens

        fun isRetryableHttpCode(code: Int): Boolean = code in setOf(408, 429, 500, 502, 503, 504, 520, 522, 524, 529)

        fun parseRetryAfterSeconds(headerVal: String?, errorBody: String?): Int? {
            headerVal?.trim()?.toDoubleOrNull()?.let {
                val sec = kotlin.math.ceil(it).toInt()
                if (sec > 0) return sec.coerceIn(1, 65)
            }
            if (!errorBody.isNullOrBlank()) {
                val m = Regex("""(?:retry\s+in\s+|请\s*)(\d{1,3}(?:\.\d+)?)\s*(?:second|秒)""", RegexOption.IGNORE_CASE).find(errorBody)
                m?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                    val sec = kotlin.math.ceil(it).toInt()
                    if (sec > 0) return (sec + 1).coerceIn(2, 65)
                }
            }
            return null
        }

        fun buildDashScopeOmniAsrPayload(base64Wav: String): JSONObject =
            JSONObject()
                .put("model", "qwen3.8-omni-flash")
                .put("reasoning_effort", "none")
                .put("stream", false)
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject().put("role", "user").put(
                            "content",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("type", "input_audio")
                                        .put("input_audio", JSONObject().put("data", "data:audio/wav;base64,$base64Wav"))
                                )
                                .put(
                                    JSONObject()
                                        .put("type", "text")
                                        .put("text", "仅输出这段语音的准确文字转写，不要解释。")
                                )
                        )
                    )
                )

        fun buildDashScopeAsrPayload(base64Wav: String, model: String = "qwen3-asr-flash"): JSONObject =
            JSONObject()
                .put("model", model)
                .put("stream", false)
                .put(
                    "asr_options",
                    JSONObject().put("enable_itn", true)
                )
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "content",
                                JSONArray().put(
                                    JSONObject()
                                        .put("type", "input_audio")
                                        .put("input_audio", JSONObject().put("data", "data:audio/wav;base64,$base64Wav"))
                                )
                            )
                    )
                )

        fun extractStepsFromTextFallback(rawContent: String): List<ActionStep> {
            val content = rawContent
                .replace(Regex("(?is)<think>.*?</think>"), "")
                .replace(Regex("(?im)^```[a-zA-Z0-9_-]*\\s*$"), "")
                .replace("```", "")
            var i = 0
            while (i < content.length) {
                val start = content.indexOf('{', i)
                if (start < 0) break
                var depth = 0
                var inStr = false
                var escaped = false
                var end = -1
                for (j in start until content.length) {
                    val ch = content[j]
                    if (inStr) {
                        when {
                            escaped -> escaped = false
                            ch == '\\' -> escaped = true
                            ch == '"' -> inStr = false
                        }
                    } else {
                        when (ch) {
                            '"' -> inStr = true
                            '{' -> depth++
                            '}' -> {
                                depth--
                                if (depth == 0) {
                                    end = j
                                    break
                                }
                            }
                        }
                    }
                }
                if (end > start) {
                    val obj = runCatching { JSONObject(content.substring(start, end + 1)) }.getOrNull()
                    if (obj != null) {
                        val candidate = when {
                            obj.has("steps") || obj.has("action") -> obj
                            obj.optJSONObject("arguments") != null -> obj.optJSONObject("arguments")
                            obj.has("arguments") -> runCatching { JSONObject(obj.optString("arguments")) }.getOrNull()
                            else -> null
                        }
                        if (candidate != null && (candidate.has("steps") || candidate.has("action"))) {
                            val parsed = parseStepsFromArgs(candidate)
                            if (parsed.isNotEmpty()) return parsed
                        }
                    }
                    i = end + 1
                } else {
                    break
                }
            }
            return emptyList()
        }

        fun finalizePlan(
            content: String,
            steps: List<ActionStep>,
            note: String = "",
            planStatus: String = "",
            truncatedToolJson: Boolean = false
        ): AiPlanResult {
            val doneStep = steps.firstOrNull { it.action == MobileAction.DONE }
            val executableSteps = steps.filter { it.action != MobileAction.DONE }
            val rawReply = doneStep?.text?.takeIf { it.isNotBlank() } ?: content
            val ev = doneStep?.evidence.orEmpty().trim()
            val reply = if (rawReply.isBlank() && ev.isNotBlank()) ev else rawReply
            val isDone = doneStep != null && executableSteps.isEmpty()
            return AiPlanResult(
                spokenReply = reply,
                steps = executableSteps,
                isDone = isDone,
                doneEvidence = doneStep?.evidence.orEmpty(),
                note = note,
                planStatus = planStatus,
                truncatedToolJson = truncatedToolJson
            )
        }

        internal fun buildSystemPromptText(): String = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT

        fun buildParamsSchema(slimFastSchema: Boolean = false): JSONObject {
            val stepProperties = JSONObject()
                .put(
                    "action",
                    JSONObject()
                        .put("type", "string")
                        .put(
                            "enum",
                            JSONArray(
                                listOf(
                                    "tap", "long_press", "swipe", "scroll",
                                    "type", "open_app", "system_action",
                                    "click_number", "click_control",
                                    "zoom", "pinch", "wait", "ask_user", "recall_screen", "done"
                                )
                            )
                        )
                )
                .put("x", JSONObject().put("type", "integer").put("description", "Normalized x coordinate in 0..1000"))
                .put("y", JSONObject().put("type", "integer").put("description", "Normalized y coordinate in 0..1000"))
                .put("x2", JSONObject().put("type", "integer").put("description", "Normalized end x coordinate in 0..1000"))
                .put("y2", JSONObject().put("type", "integer").put("description", "Normalized end y coordinate in 0..1000"))
                .put("w", JSONObject().put("type", "integer").put("description", "Normalized width in 0..1000"))
                .put("h", JSONObject().put("type", "integer").put("description", "Normalized height in 0..1000"))
                .put("dy", JSONObject().put("type", "integer").put("description", "Scroll delta in normalized 0..1000 units (positive scrolls down, negative scrolls up)"))
                .put("scale", JSONObject().put("type", "number").put("description", "Pinch scale factor for action='pinch': >1.0 zooms in (e.g. 1.8), <1.0 zooms out (e.g. 0.5)."))
                .put("text", JSONObject().put("type", "string").put("description", "For action=type: text to enter. For action=done: concise user-facing final answer; for query/calculation goals MUST state the exact observed number/unit/status read from screen."))
                .put(
                    "options",
                    JSONObject()
                        .put("type", "array")
                        .put("description", "Optional 2-4 concise quick-reply choices for ask_user")
                        .put("items", JSONObject().put("type", "string"))
                )
                .put("number", JSONObject().put("type", "integer"))
                .put("submit", JSONObject().put("type", "boolean"))
                .put("durationMs", JSONObject().put("type", "integer"))
                .put(
                    "abort_policy",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray(listOf("abort_on_ui_change", "abort_on_pkg_change", "continue")))
                        .put("description", "Use abort_on_pkg_change for same-screen keypad/calculator/toggle batches where display text updates in place.")
                )
                .put(
                    "effect",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray(listOf("none", "agree", "move", "record", "send", "run", "delete", "pay")))
                )
            if (!slimFastSchema) {
                stepProperties
                    .put("reason", JSONObject().put("type", "string"))
                    .put("evidence", JSONObject().put("type", "string").put("description", "Required for action=done: quote the exact visible text or UI state on the CURRENT screenshot proving EVERY part of Goal is complete"))
            }

            val rootProperties = JSONObject()
            if (!slimFastSchema) {
                rootProperties
                    .put("note", JSONObject().put("type", "string").put("description", "Save extracted facts/summaries needed in later cross-app steps"))
                    .put("plan_status", JSONObject().put("type", "string").put("description", "Brief progress checkpoint e.g. 1/3 done -> next subgoal"))
            }
            rootProperties.put(
                "steps",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", stepProperties)
                            .put("required", JSONArray().put("action"))
                    )
            )
            return JSONObject()
                .put("type", "object")
                .put("properties", rootProperties)
                .put("required", JSONArray().put("steps"))
        }

        fun buildStrictJsonResponseFormat(slimFastSchema: Boolean = false): JSONObject {
            val paramsSchema = buildParamsSchema(slimFastSchema = slimFastSchema)
            paramsSchema.put("additionalProperties", false)
            return JSONObject()
                .put("type", "json_schema")
                .put(
                    "json_schema",
                    JSONObject()
                        .put("name", "sora_step")
                        .put("strict", true)
                        .put("schema", paramsSchema)
                )
        }
    }
}

internal fun buildGroundedChatSystemPrompt(recentTaskContext: String = ""): String = buildString {
    append("你是 Sora，运行在用户 Android 手机上的真实手机操作智能体，具备无障碍屏幕控制与视觉理解能力。")
    append("绝不要声称你无法操作手机 App、没有屏幕权限或无法查看屏幕内容。")
    append("如果用户质疑刚刚的任务结果或要求补充操作，请基于近期任务上下文诚实回应，或直接引导/确认重新在屏幕上核查。\n")
    append("Answer briefly from the conversation history in the user's language. ")
    append("Use the user's latest correction to resolve references.")
    val trimmedContext = recentTaskContext.trim()
    if (trimmedContext.isNotEmpty()) {
        append("\n近期任务上下文：\n").append(trimmedContext)
    }
}

internal fun formatUserPreferencesForPrompt(raw: String, maxChars: Int = 480): String {
    if (raw.isBlank() || maxChars <= 0) return ""
    val normalized = PiiScrubber.redactForLog(raw)
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
    if (normalized.length <= maxChars) return normalized

    val candidate = normalized.substring(0, maxChars)
    val lastNewline = candidate.lastIndexOf('\n')
    val lastSentence = maxOf(
        candidate.lastIndexOf('。'),
        candidate.lastIndexOf('！'),
        candidate.lastIndexOf('？'),
        candidate.lastIndexOf(';'),
        candidate.lastIndexOf('；'),
        candidate.lastIndexOf('.'),
        candidate.lastIndexOf('!'),
        candidate.lastIndexOf('?')
    )
    val minKeep = (maxChars * 0.45).toInt()
    val cut = when {
        lastNewline >= minKeep -> lastNewline
        lastSentence >= minKeep -> lastSentence + 1
        else -> {
            val lastSpace = candidate.lastIndexOf(' ')
            if (lastSpace >= minKeep) lastSpace else maxChars
        }
    }
    return candidate.substring(0, cut).trimEnd()
}
