package app.opensky.android

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import app.opensky.core.ActionStep
import app.opensky.core.MobileAction
import app.opensky.core.RiskEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Real-time Gemini Live WebSocket client ported directly from opensky/app/gemini-wire.js:
 * - Bidirectional BidiGenerateContent WebSocket
 * - 16kHz PCM16 mono AudioRecord uplink + automaticActivityDetection (silenceDurationMs: 1100, prefixPaddingMs: 400, END_SENSITIVITY_LOW)
 * - 24kHz PCM16 mono AudioTrack downlink with instant barge-in flush on `interrupted`
 * - Live JPEG screen frame streaming + NON_BLOCKING `mobile_action` tool calling
 * - Session resumption handle support
 */
class GeminiLiveClient(
    private val prefs: PrefsStore,
    private val onStateChange: (active: Boolean, status: String) -> Unit,
    private val onTranscript: (role: String, text: String) -> Unit,
    private val onToolCall: suspend (callId: String, name: String, steps: List<ActionStep>) -> LiveToolResult
) {
    data class LiveToolResult(
        val summary: String,
        val updatedJpegBase64: String? = null,
        val finished: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val active = AtomicBoolean(false)
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var micJob: Job? = null
    @Volatile private var activeAudioRecord: AudioRecord? = null
    @Volatile private var videoJob: Job? = null
    @Volatile private var playbackJob: Job? = null
    @Volatile private var toolJob: Job? = null
    @Volatile private var toolQueue = Channel<Pair<WebSocket, JSONArray>>(Channel.UNLIMITED)
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var audioQueue: Channel<Pair<Long, ByteArray>>? = null
    private val playbackEpoch = AtomicLong(0L)
    @Volatile private var resumeHandle: String? = null
    @Volatile private var reconnectAttempts: Int = 0
    private val maxReconnectAttempts = 3

    fun isActive(): Boolean = active.get()

    fun start(captureFrame: suspend () -> ScreenshotResult?) {
        if (!active.compareAndSet(false, true)) return
        val key = prefs.apiKey.trim()
        if (key.isEmpty()) {
            active.set(false)
            onStateChange(false, "请先配置 Google Gemini API Key (AIza...)")
            return
        }
        reconnectAttempts = 0
        openSocket(key, captureFrame, isReconnect = false)
    }

    private fun openSocket(key: String, captureFrame: suspend () -> ScreenshotResult?, isReconnect: Boolean) {
        if (!active.get()) return
        val model = prefs.liveModelName.ifBlank { "gemini-2.5-flash-native-audio-preview-09-2025" }
        val url = buildEndpointUrl(key)
        onStateChange(
            true,
            if (isReconnect) "正在恢复 Gemini Live 会话（第 $reconnectAttempts/$maxReconnectAttempts 次）..."
            else "正在连接 Gemini Live 实时语音..."
        )
        val request = Request.Builder().url(url).build()
        webSocket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@GeminiLiveClient.webSocket) return
                webSocket.send(buildSetupJson(model, prefs.userPreferences, resumeHandle).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@GeminiLiveClient.webSocket) return
                handleServerMessage(webSocket, text, captureFrame)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@GeminiLiveClient.webSocket) return
                val code = response?.code
                val safeReason = redactSecrets(t.message ?: "网络异常")
                if (code in setOf(401, 403, 404)) {
                    resumeHandle = null
                    stop("Gemini Live 鉴权或配置错误 (HTTP $code)")
                    return
                }
                scheduleReconnectOrStop(key, captureFrame, safeReason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@GeminiLiveClient.webSocket) return
                val safeReason = redactSecrets(reason.ifBlank { "连接已断开($code)" })
                if (code == 1007 || code == 1008) {
                    resumeHandle = null
                    stop("Gemini Live 连接被拒绝：$safeReason")
                    return
                }
                if (active.get() && code != 1000) {
                    scheduleReconnectOrStop(key, captureFrame, safeReason)
                } else if (active.get()) {
                    stop("Gemini Live 已断开")
                }
            }
        })
    }

    private fun scheduleReconnectOrStop(
        key: String,
        captureFrame: suspend () -> ScreenshotResult?,
        reason: String
    ) {
        if (!active.get()) return
        tearDownMediaLoops()
        val safeReason = redactSecrets(reason)
        if (reconnectAttempts >= maxReconnectAttempts) {
            stop("Gemini Live 连接中断：$safeReason")
            return
        }
        reconnectAttempts++
        if (reconnectAttempts > 1) {
            resumeHandle = null
        }
        val waitMs = computeReconnectDelayMs(reconnectAttempts)
        onStateChange(true, "连接波动，${waitMs / 1000.0}s 后自动重连（$reconnectAttempts/$maxReconnectAttempts）...")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(waitMs)
            if (active.get()) openSocket(key, captureFrame, isReconnect = true)
        }
    }

    private fun safeSend(ws: WebSocket, payload: String): Boolean {
        if (!active.get() || ws !== this.webSocket) return false
        if (ws.queueSize() >= MAX_WS_QUEUE_BYTES) return false
        return runCatching { ws.send(payload) }.getOrDefault(false)
    }

    private fun tearDownMediaLoops() {
        playbackEpoch.incrementAndGet()
        runCatching { activeAudioRecord?.stop() }
        micJob?.cancel()
        videoJob?.cancel()
        playbackJob?.cancel()
        toolJob?.cancel()
        val oldQueue = toolQueue
        toolQueue = Channel(Channel.UNLIMITED)
        while (oldQueue.tryReceive().isSuccess) { /* drop stale calls from dead WebSocket */ }
        oldQueue.close()
        micJob = null
        videoJob = null
        playbackJob = null
        toolJob = null
        audioQueue?.close()
        audioQueue = null
    }

    fun sendTypedTurn(text: String, jpegBase64: String?) {
        val ws = webSocket ?: return
        if (!active.get()) return
        safeSend(ws, buildClientTextTurnJson(text, jpegBase64).toString())
    }

    fun stop(statusMessage: String = "Live 实时模式已关闭") {
        if (!active.getAndSet(false)) return
        reconnectJob?.cancel()
        reconnectJob = null
        resumeHandle = null
        tearDownMediaLoops()
        runCatching { webSocket?.close(1000, "user_stop") }
        webSocket = null
        onStateChange(false, statusMessage)
    }

    fun destroy() {
        stop()
        scope.cancel()
        runCatching { http.dispatcher.executorService.shutdown() }
        runCatching { http.connectionPool.evictAll() }
    }

    private fun handleServerMessage(
        ws: WebSocket,
        raw: String,
        captureFrame: suspend () -> ScreenshotResult?
    ) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        if (msg.has("setupComplete")) {
            reconnectAttempts = 0
            onStateChange(true, "Gemini Live 已就绪 · 随时直接说话")
            startAudioOutput()
            startMicLoop(ws)
            startScreenFrameLoop(ws, captureFrame)
            return
        }

        msg.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val h = upd.optString("newHandle", "")
            val resumable = upd.optBoolean("resumable", true)
            if (h.isNotEmpty() && resumable) resumeHandle = h
            else if (!resumable) resumeHandle = null
        }

        val serverContent = msg.optJSONObject("serverContent")
        if (serverContent != null) {
            if (serverContent.optBoolean("interrupted", false)) {
                // Barge-in: advance playback epoch & drain pending PCM queue; playback coroutine flushes AudioTrack safely
                playbackEpoch.incrementAndGet()
                while (audioQueue?.tryReceive()?.isSuccess == true) { /* drop stale chunks */ }
            }
            serverContent.optJSONObject("inputTranscription")?.optString("text", "")
                ?.takeIf { it.isNotBlank() }
                ?.let { onTranscript("user", it) }

            serverContent.optJSONObject("outputTranscription")?.optString("text", "")
                ?.takeIf { it.isNotBlank() }
                ?.let { onTranscript("assistant", it) }

            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    val mime = inline?.optString("mimeType", "") ?: ""
                    val data = inline?.optString("data", "") ?: ""
                    if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                        playPcmBase64(data)
                    }
                    val txt = part.optString("text", "")
                    if (txt.isNotBlank()) onTranscript("assistant", txt)
                }
            }
        }

        val toolCall = msg.optJSONObject("toolCall")
        if (toolCall != null) {
            val calls = toolCall.optJSONArray("functionCalls") ?: return
            ensureToolWorkerStarted()
            toolQueue.trySend(ws to calls)
        }
    }

    private fun ensureToolWorkerStarted() {
        if (toolJob?.isActive == true) return
        toolJob = scope.launch {
            for ((ws, calls) in toolQueue) {
                for (i in 0 until calls.length()) {
                    if (!isActive || !active.get() || ws !== this@GeminiLiveClient.webSocket) break
                    val call = calls.optJSONObject(i) ?: continue
                    val id = call.optString("id", "call_$i")
                    val name = call.optString("name", "mobile_action")
                    val args = call.optJSONObject("args") ?: JSONObject()
                    val steps = parseStepsArray(args.optJSONArray("steps"))
                    val result = onToolCall(id, name, steps)
                    if (isActive && active.get() && ws === this@GeminiLiveClient.webSocket) {
                        safeSend(
                            ws,
                            buildToolResponseJson(
                                callId = id,
                                name = name,
                                summary = result.summary,
                                jpegBase64 = result.updatedJpegBase64,
                                finished = result.finished
                            ).toString()
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicLoop(ws: WebSocket) {
        runCatching { activeAudioRecord?.stop() }
        micJob?.cancel()
        micJob = scope.launch {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull() ?: return@launch
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec.release() }
                return@launch
            }
            activeAudioRecord = rec
            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                } else null
            }.getOrNull()
            val ns = runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                } else null
            }.getOrNull()
            try {
                runCatching { rec.startRecording() }.onFailure { return@launch }
                val chunk = ByteArray(3200) // ~100ms of 16kHz 16-bit mono PCM
                while (isActive && active.get() && ws === this@GeminiLiveClient.webSocket) {
                    val read = rec.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP)
                        safeSend(ws, buildAudioChunkJson(b64).toString())
                    } else if (read < 0) {
                        delay(40L)
                    }
                }
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (activeAudioRecord === rec) {
                    activeAudioRecord = null
                }
            }
        }
    }

    private fun startAudioOutput() {
        audioQueue?.close()
        val ch = Channel<Pair<Long, ByteArray>>(capacity = 64)
        audioQueue = ch
        playbackJob?.cancel()
        playbackJob = scope.launch {
            val sampleRate = 24000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4800)
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return@launch
            var lastEpoch = playbackEpoch.get()
            try {
                runCatching { track.play() }
                for ((chunkEpoch, pcm) in ch) {
                    if (!isActive || !active.get()) break
                    val currentEpoch = playbackEpoch.get()
                    if (currentEpoch != lastEpoch) {
                        runCatching { track.pause(); track.flush(); track.play() }
                        lastEpoch = currentEpoch
                    }
                    if (chunkEpoch != currentEpoch) continue
                    runCatching { track.write(pcm, 0, pcm.size) }
                }
            } finally {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.release() }
            }
        }
    }

    private fun playPcmBase64(b64: String) {
        val ch = audioQueue ?: return
        val epoch = playbackEpoch.get()
        runCatching {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            ch.trySend(epoch to bytes)
        }
    }

    private fun startScreenFrameLoop(ws: WebSocket, captureFrame: suspend () -> ScreenshotResult?) {
        videoJob?.cancel()
        videoJob = scope.launch {
            var lastFrameHash = 0L
            var lastUiFp = Long.MIN_VALUE
            var lastCaptureAtMs = 0L
            while (isActive && active.get() && ws === this@GeminiLiveClient.webSocket) {
                val now = System.currentTimeMillis()
                val uiFp = OpenskyAccessibilityService.instance?.fastUiFingerprint()
                val uiChanged = (uiFp == null) || (uiFp != lastUiFp)
                val heartbeatDue = (now - lastCaptureAtMs) >= FRAME_HEARTBEAT_MS
                if (uiChanged || heartbeatDue) {
                    val shot = runCatching { captureFrame() }.getOrNull()
                    lastCaptureAtMs = System.currentTimeMillis()
                    if (uiFp != null) lastUiFp = uiFp
                    if (shot != null && !shot.isLikelySecureBlack && shot.frameHash != lastFrameHash) {
                        lastFrameHash = shot.frameHash
                        safeSend(ws, buildVideoFrameJson(shot.base64Jpeg).toString())
                    }
                }
                delay(1200L)
            }
        }
    }

    companion object {
        private val SECRET_REGEX = Regex(
            """(?i)(AIza[0-9A-Za-z\-_]{16,}|[?&]key=[^&\s]+|Bearer\s+\S+|sk-[0-9A-Za-z\-_]{12,})"""
        )

        internal fun redactSecrets(raw: String): String =
            SECRET_REGEX.replace(raw, "[REDACTED]").take(180)

        const val DEFAULT_SILENCE_DURATION_MS = 1100
        const val DEFAULT_PREFIX_PADDING_MS = 400
        const val DEFAULT_END_OF_SPEECH_SENSITIVITY = "END_SENSITIVITY_LOW"

        internal fun buildAutomaticActivityDetectionConfig(
            silenceDurationMs: Int = DEFAULT_SILENCE_DURATION_MS,
            prefixPaddingMs: Int = DEFAULT_PREFIX_PADDING_MS,
            endOfSpeechSensitivity: String = DEFAULT_END_OF_SPEECH_SENSITIVITY
        ): JSONObject = JSONObject()
            .put("silenceDurationMs", silenceDurationMs)
            .put("prefixPaddingMs", prefixPaddingMs)
            .put("endOfSpeechSensitivity", endOfSpeechSensitivity)

        private const val MAX_WS_QUEUE_BYTES = 512_000L
        private const val FRAME_HEARTBEAT_MS = 10_000L
        fun computeReconnectDelayMs(attempt: Int): Long {
            val clamped = attempt.coerceIn(1, 5)
            return (1200L shl (clamped - 1)).coerceAtMost(8000L)
        }

        fun buildEndpointUrl(apiKey: String = ""): String {
            val base = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
            val trimmed = apiKey.trim()
            return if (trimmed.isNotEmpty()) "$base?key=$trimmed" else base
        }

        fun buildSetupJson(
            model: String,
            preferences: String = "",
            resumeHandle: String? = null,
            silenceDurationMs: Int = DEFAULT_SILENCE_DURATION_MS,
            prefixPaddingMs: Int = DEFAULT_PREFIX_PADDING_MS,
            endOfSpeechSensitivity: String = DEFAULT_END_OF_SPEECH_SENSITIVITY
        ): JSONObject {
            val systemText = buildString {
                append("You are Sora on Android. You receive a live phone screen view. ")
                append("Wait for a spoken or typed request. Never act on a screen change alone. ")
                append("Call mobile_action immediately without narration. Wait for its result and the new screen before the next batch. ")
                append("Coordinates use 0..1000 normalized screen space. Prefer click_control or click_number when visible, open_app to launch apps, type with submit=false for search boxes then tap the search/enter button. ")
                append("After success reply with one short sentence in the user's language.")
                if (preferences.isNotBlank()) append("\nUser preferences: ").append(preferences)
            }
            val setup = JSONObject()
                .put("model", if (model.startsWith("models/")) model else "models/$model")
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText)))
                )
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        buildAutomaticActivityDetectionConfig(
                            silenceDurationMs = silenceDurationMs,
                            prefixPaddingMs = prefixPaddingMs,
                            endOfSpeechSensitivity = endOfSpeechSensitivity
                        )
                    )
                )
                .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
                .put(
                    "sessionResumption",
                    if (!resumeHandle.isNullOrBlank()) JSONObject().put("handle", resumeHandle) else JSONObject()
                )
                .put(
                    "tools",
                    JSONArray().put(
                        JSONObject().put(
                            "functionDeclarations",
                            JSONArray().put(
                                JSONObject()
                                    .put("name", "mobile_action")
                                    .put("description", "Execute Android UI actions in normalized 0..1000 coordinates.")
                                    .put("behavior", "NON_BLOCKING")
                                    .put("parameters", VisionAiClient.buildParamsSchema())
                            )
                        )
                    )
                )
            return JSONObject().put("setup", setup)
        }

        fun buildAudioChunkJson(base64Pcm16k: String): JSONObject =
            JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=16000")
                        .put("data", base64Pcm16k)
                )
            )

        fun buildVideoFrameJson(base64Jpeg: String): JSONObject =
            JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "video",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", base64Jpeg)
                )
            )

        fun buildClientTextTurnJson(text: String, jpegBase64: String?): JSONObject {
            val parts = JSONArray()
            if (!jpegBase64.isNullOrBlank()) {
                parts.put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject().put("mimeType", "image/jpeg").put("data", jpegBase64)
                    )
                )
            }
            parts.put(JSONObject().put("text", text))
            return JSONObject().put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                    .put("turnComplete", true)
            )
        }

        fun buildToolResponseJson(
            callId: String,
            name: String,
            summary: String,
            jpegBase64: String?,
            finished: Boolean
        ): JSONObject {
            val resp = JSONObject()
                .put("id", callId)
                .put("name", name)
                .put("response", JSONObject().put("result", summary))
            if (finished) {
                resp.put("scheduling", "WHEN_IDLE")
            } else {
                resp.put("scheduling", "SILENT")
                if (!jpegBase64.isNullOrBlank()) {
                    resp.put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject().put("mimeType", "image/jpeg").put("data", jpegBase64)
                            )
                        )
                    )
                }
            }
            return JSONObject().put(
                "toolResponse",
                JSONObject().put("functionResponses", JSONArray().put(resp))
            )
        }

        private fun parseIntOrNull(value: Any?): Int? = when (value) {
            null, JSONObject.NULL, is Boolean -> null
            is Number -> value.toDouble().takeIf { it.isFinite() }?.toInt()
            is String -> value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
            else -> null
        }

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) parseIntOrNull(opt(key)) else null

        private fun parseCoordValue(value: Any?): Int? {
            val d = when (value) {
                null, JSONObject.NULL, is Boolean -> return null
                is Number -> value.toDouble()
                is String -> value.trim().toDoubleOrNull() ?: return null
                else -> return null
            }
            if (!d.isFinite()) return null
            val scaled = if (d > 0.0 && d < 1.0) Math.round(d * 1000.0).toInt() else Math.round(d).toInt()
            return scaled.takeIf { it in 0..1000 }
        }

        private fun JSONObject.optCoordOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) parseCoordValue(opt(key)) else null

        private fun JSONArray.optCoordOrNull(index: Int): Int? =
            if (index in 0 until length() && !isNull(index)) parseCoordValue(opt(index)) else null

        fun parseStepsArray(arr: JSONArray?): List<ActionStep> {
            if (arr == null) return emptyList()
            val out = mutableListOf<ActionStep>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawAct = obj.optString("action", "").trim().lowercase()
                val num = obj.optIntOrNull("number")
                    ?: obj.optIntOrNull("index")
                    ?: obj.optIntOrNull("id")
                    ?: obj.optIntOrNull("element_id")
                val txt = listOf("text", "app", "app_name", "package", "command", "query", "content", "value", "answer")
                    .firstNotNullOfOrNull { k ->
                        if (obj.has(k) && !obj.isNull(k)) obj.optString(k, "").trim().takeIf { it.isNotEmpty() } else null
                    }

                // Tolerate array coordinates & bbox_2d emitted by MiniCPM-V / Qwen2.5-VL / Qwen3-VL
                var px: Int?
                var py: Int?
                var pw: Int? = obj.optIntOrNull("w")?.takeIf { it in 0..1000 }
                var ph: Int? = obj.optIntOrNull("h")?.takeIf { it in 0..1000 }
                val coordArr = obj.optJSONArray("x")
                    ?: obj.optJSONArray("coordinate")
                    ?: obj.optJSONArray("coordinates")
                    ?: obj.optJSONArray("point")
                val bboxArr = obj.optJSONArray("bbox_2d") ?: obj.optJSONArray("bbox")
                if (coordArr != null && coordArr.length() >= 2) {
                    px = coordArr.optCoordOrNull(0)
                    py = coordArr.optCoordOrNull(1)
                } else if (bboxArr != null && bboxArr.length() >= 4) {
                    val bx1 = bboxArr.optCoordOrNull(0)
                    val by1 = bboxArr.optCoordOrNull(1)
                    val bx2 = bboxArr.optCoordOrNull(2)
                    val by2 = bboxArr.optCoordOrNull(3)
                    if (bx1 != null && by1 != null && bx2 != null && by2 != null && bx2 >= bx1 && by2 >= by1) {
                        if (rawAct == "zoom") {
                            px = bx1
                            py = by1
                            pw = (bx2 - bx1).coerceIn(1, 1000)
                            ph = (by2 - by1).coerceIn(1, 1000)
                        } else {
                            px = (bx1 + bx2) / 2
                            py = (by1 + by2) / 2
                        }
                    } else {
                        px = obj.optCoordOrNull("x")
                        py = obj.optCoordOrNull("y")
                    }
                } else {
                    px = obj.optCoordOrNull("x")
                    py = obj.optCoordOrNull("y")
                }

                // Resolve action aliases and coerce tap(number=N) -> click_number(number=N) (Qwen4 quirk)
                var action = MobileAction.fromWire(rawAct) ?: when (rawAct) {
                    "click" -> when {
                        num != null -> MobileAction.CLICK_NUMBER
                        txt != null -> MobileAction.CLICK_CONTROL
                        else -> MobileAction.TAP
                    }
                    "input", "enter_text", "type_text" -> MobileAction.TYPE
                    "back", "press_back", "go_back",
                    "home", "press_home", "go_home",
                    "recents", "enter", "press_enter",
                    "take_screenshot", "screenshot", "capture_screen" -> MobileAction.SYSTEM_ACTION
                    else -> null
                } ?: continue

                if (action == MobileAction.TAP && px == null && py == null && num != null) {
                    action = MobileAction.CLICK_NUMBER
                }

                val resolvedText = when (rawAct) {
                    "back", "press_back", "go_back" -> "back"
                    "home", "press_home", "go_home" -> "home"
                    "recents" -> "recents"
                    "enter", "press_enter" -> "enter"
                    "take_screenshot", "screenshot", "capture_screen" -> "take_screenshot"
                    else -> txt
                }
                val optionsArr = obj.optJSONArray("options")
                val parsedOptions = if (optionsArr != null) {
                    (0 until optionsArr.length())
                        .mapNotNull { optionsArr.optString(it, "").trim().takeIf(String::isNotEmpty) }
                        .take(5)
                } else emptyList()
                out.add(
                    ActionStep(
                        action = action,
                        x = px,
                        y = py,
                        x2 = obj.optCoordOrNull("x2"),
                        y2 = obj.optCoordOrNull("y2"),
                        w = pw,
                        h = ph,
                        dy = obj.optIntOrNull("dy"),
                        text = resolvedText,
                        number = num,
                        submit = obj.optBoolean("submit", false),
                        durationMs = obj.optIntOrNull("durationMs") ?: obj.optIntOrNull("duration_ms"),
                        effect = RiskEffect.fromWire(obj.optString("effect", "none")),
                        reason = obj.optString("reason", "").takeIf { it.isNotEmpty() },
                        evidence = obj.optString("evidence", "").trim().takeIf { it.isNotEmpty() },
                        options = parsedOptions,
                        abortPolicy = app.opensky.core.BatchGuardPolicy.fromWire(obj.optString("abort_policy", ""))
                    )
                )
            }
            return out
        }
    }
}
