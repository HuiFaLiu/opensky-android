package app.opensky.android.voice

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class AsrPartialEvent(
    val sessionEpoch: Long,
    val stableText: String,
    val tentativeText: String,
    val isFinal: Boolean,
    val ttftMs: Long? = null,
    val providerId: String
) {
    val combinedText: String get() = stableText + tentativeText
}

interface StreamingAsrEngine {
    val providerId: String
    fun openSession(
        sessionEpoch: Long,
        hotwords: List<String> = emptyList(),
        onEvent: (AsrPartialEvent) -> Unit,
        onFailure: (reason: String) -> Unit = {}
    ): Boolean
    fun pushPcm16(pcmBytes: ByteArray)
    fun finishUtterance()
    fun abortSession()
}

/**
 * Pure OkHttp WebSocket Streaming ASR Client (v3.0 H-02 hardened, +0 MB APK).
 *
 * Fixes all 5 H-02 protocol & lifecycle bugs:
 *  1. DashScope waits for `header.event == "task-started"` before sending binary PCM16 frames,
 *     buffering up to 500ms (16,000B) of pre-open PCM16 in a bounded ring buffer (zero clipped first syllable).
 *  2. OpenAI Realtime accumulates `delta` chunks into `tentativeBuilder` (never overwrites per token).
 *  3. EVERY `WebSocketListener` callback checks `if (ws !== this@StreamingAsrClient.webSocket) return`.
 *  4. Propagates `onFailure(reason)` exactly once on WS error / `task-failed` / `error` so caller
 *     falls back immediately to single-shot HTTP WAV.
 *  5. DashScope `task-finished` flushes any uncommitted `tentativeBuilder` text into the final event.
 */
class StreamingAsrClient(
    private val apiKey: String,
    private val baseUrl: String,
    private val httpClient: OkHttpClient = defaultWsClient(),
    private val customWsUrl: String? = null
) : StreamingAsrEngine {

    enum class TransportKind { DASHSCOPE_FUN_ASR, OPENAI_REALTIME, UNSUPPORTED }

    companion object {
        private const val CHUNK_BYTES_100MS = 3_200        // 16kHz * 2B * 0.1s
        private const val PRE_OPEN_BUFFER_MAX_BYTES = 16_000 // 500ms @ 16kHz PCM16 mono
        private const val MAX_WS_QUEUE_BYTES = 256_000L
        private const val BACKOFF_UNAVAILABLE_MS = 60_000L

        fun defaultWsClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        const val DASHSCOPE_MAX_SENTENCE_SILENCE_MS = 1300
        const val OPENAI_VAD_TYPE = "server_vad"
        const val OPENAI_VAD_THRESHOLD = 0.55
        const val OPENAI_VAD_PREFIX_PADDING_MS = 400
        const val OPENAI_VAD_SILENCE_DURATION_MS = 1100

        fun detectTransport(baseUrl: String): TransportKind {
            val lower = baseUrl.lowercase()
            return when {
                lower.contains("dashscope.aliyuncs.com") -> TransportKind.DASHSCOPE_FUN_ASR
                lower.contains("api.openai.com") -> TransportKind.OPENAI_REALTIME
                else -> TransportKind.UNSUPPORTED
            }
        }

        internal fun buildDashScopeRunTaskJson(
            tid: String,
            hotwords: List<String> = emptyList(),
            maxSentenceSilenceMs: Int = DASHSCOPE_MAX_SENTENCE_SILENCE_MS
        ): String {
            val params = JSONObject()
                .put("format", "pcm")
                .put("sample_rate", 16000)
                .put("semantic_punctuation_enabled", true)
                .put("disfluency_removal_enabled", true)
                .put("max_sentence_silence", maxSentenceSilenceMs)
            if (hotwords.isNotEmpty()) {
                params.put("vocabulary_hints", JSONArray(hotwords.take(20)))
            }
            return JSONObject()
                .put("header", JSONObject()
                    .put("action", "run-task")
                    .put("task_id", tid)
                    .put("streaming", "duplex"))
                .put("payload", JSONObject()
                    .put("task_group", "audio")
                    .put("task", "asr")
                    .put("function", "recognition")
                    .put("model", "fun-asr-realtime")
                    .put("parameters", params)
                    .put("input", JSONObject()))
                .toString()
        }

        internal fun buildOpenAiSessionUpdateJson(
            threshold: Double = OPENAI_VAD_THRESHOLD,
            prefixPaddingMs: Int = OPENAI_VAD_PREFIX_PADDING_MS,
            silenceDurationMs: Int = OPENAI_VAD_SILENCE_DURATION_MS
        ): String =
            JSONObject()
                .put("type", "transcription_session.update")
                .put("session", JSONObject()
                    .put("input_audio_format", "pcm16")
                    .put("input_audio_transcription", JSONObject().put("model", "gpt-4o-mini-transcribe"))
                    .put("turn_detection", JSONObject()
                        .put("type", OPENAI_VAD_TYPE)
                        .put("threshold", threshold)
                        .put("prefix_padding_ms", prefixPaddingMs)
                        .put("silence_duration_ms", silenceDurationMs)))
                .toString()
    }

    private val transport: TransportKind = detectTransport(baseUrl)
    override val providerId: String = when (transport) {
        TransportKind.DASHSCOPE_FUN_ASR -> "dashscope_fun_asr_ws"
        TransportKind.OPENAI_REALTIME -> "openai_realtime_ws"
        TransportKind.UNSUPPORTED -> "http_wav_fallback"
    }

    private val unavailableUntilMs = AtomicLong(0L)
    private val openFlag = AtomicBoolean(false)
    private val taskReadyFlag = AtomicBoolean(false)
    private val finishPending = AtomicBoolean(false)
    private val failureReported = AtomicBoolean(false)
    private val pcmAccumulator = ByteArrayOutputStream(CHUNK_BYTES_100MS * 2)
    private val preOpenRing = ArrayDeque<ByteArray>()
    private var preOpenBytes = 0
    private val lock = Any()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var taskId: String = ""
    @Volatile private var currentEpoch: Long = 0L
    @Volatile private var sessionStartMs: Long = 0L
    @Volatile private var firstTokenLogged: Boolean = false
    @Volatile private var stableBuilder: StringBuilder = StringBuilder()
    @Volatile private var tentativeBuilder: StringBuilder = StringBuilder()
    @Volatile private var listener: ((AsrPartialEvent) -> Unit)? = null
    @Volatile private var failureListener: ((String) -> Unit)? = null

    fun isWssAvailable(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (apiKey.isBlank() || transport == TransportKind.UNSUPPORTED) return false
        return nowMs >= unavailableUntilMs.get()
    }

    override fun openSession(
        sessionEpoch: Long,
        hotwords: List<String>,
        onEvent: (AsrPartialEvent) -> Unit,
        onFailure: (reason: String) -> Unit
    ): Boolean {
        if (!isWssAvailable()) return false
        abortSession()

        synchronized(lock) {
            preOpenRing.clear()
            preOpenBytes = 0
            pcmAccumulator.reset()
        }
        openFlag.set(false)
        taskReadyFlag.set(false)
        finishPending.set(false)
        failureReported.set(false)

        currentEpoch = sessionEpoch
        listener = onEvent
        failureListener = onFailure
        stableBuilder = StringBuilder()
        tentativeBuilder = StringBuilder()
        sessionStartMs = System.currentTimeMillis()
        firstTokenLogged = false
        taskId = UUID.randomUUID().toString().replace("-", "")

        val request = when (transport) {
            TransportKind.DASHSCOPE_FUN_ASR -> Request.Builder()
                .url(customWsUrl ?: "wss://dashscope.aliyuncs.com/api-ws/v1/inference/")
                .header("Authorization", "Bearer $apiKey")
                .build()
            TransportKind.OPENAI_REALTIME -> Request.Builder()
                .url(customWsUrl ?: "wss://api.openai.com/v1/realtime?intent=transcription")
                .header("Authorization", "Bearer $apiKey")
                .header("OpenAI-Beta", "realtime=v1")
                .build()
            TransportKind.UNSUPPORTED -> return false
        }

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== this@StreamingAsrClient.webSocket) return
                openFlag.set(true)
                when (transport) {
                    TransportKind.DASHSCOPE_FUN_ASR -> {
                        ws.send(buildDashScopeRunTaskJson(taskId, hotwords))
                        // Keep taskReadyFlag = false until header.event == "task-started"
                    }
                    TransportKind.OPENAI_REALTIME -> {
                        ws.send(buildOpenAiSessionUpdateJson())
                        taskReadyFlag.set(true)
                        synchronized(lock) { flushPreOpenBufferLocked(ws) }
                    }
                    TransportKind.UNSUPPORTED -> Unit
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== this@StreamingAsrClient.webSocket) return
                handleServerJson(ws, text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== this@StreamingAsrClient.webSocket) return
                openFlag.set(false)
                taskReadyFlag.set(false)
                unavailableUntilMs.set(System.currentTimeMillis() + BACKOFF_UNAVAILABLE_MS)
                notifyFailureOnce("ws_error:${t.message ?: response?.code ?: "unknown"}")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== this@StreamingAsrClient.webSocket) return
                openFlag.set(false)
                taskReadyFlag.set(false)
            }
        })
        return true
    }

    override fun pushPcm16(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        val ws = webSocket ?: return

        synchronized(lock) {
            if (!taskReadyFlag.get()) {
                // Buffer up to 500ms (~16,000B) of pre-open audio so first syllables are never lost
                preOpenRing.addLast(pcmBytes.copyOf())
                preOpenBytes += pcmBytes.size
                while (preOpenBytes > PRE_OPEN_BUFFER_MAX_BYTES && preOpenRing.isNotEmpty()) {
                    val dropped = preOpenRing.removeFirst()
                    preOpenBytes -= dropped.size
                }
                return
            }
            if (ws.queueSize() > MAX_WS_QUEUE_BYTES) return
            pcmAccumulator.write(pcmBytes)
            drainFullChunksLocked(ws)
        }
    }

    override fun finishUtterance() {
        val ws = webSocket ?: return
        synchronized(lock) {
            if (!taskReadyFlag.get()) {
                finishPending.set(true)
                return
            }
            sendFinishLocked(ws)
        }
    }

    override fun abortSession() {
        val staleWs = webSocket
        // Clear reference BEFORE closing so any synchronous onClosed/onFailure fails identity guard
        webSocket = null
        openFlag.set(false)
        taskReadyFlag.set(false)
        finishPending.set(false)
        listener = null
        failureListener = null
        synchronized(lock) {
            pcmAccumulator.reset()
            preOpenRing.clear()
            preOpenBytes = 0
        }
        runCatching { staleWs?.close(1000, "session_abort") }
    }

    private fun flushPreOpenBufferLocked(ws: WebSocket) {
        while (preOpenRing.isNotEmpty()) {
            val chunk = preOpenRing.removeFirst()
            preOpenBytes -= chunk.size
            pcmAccumulator.write(chunk)
        }
        preOpenBytes = 0
        drainFullChunksLocked(ws)
        if (finishPending.compareAndSet(true, false)) {
            sendFinishLocked(ws)
        }
    }

    private fun drainFullChunksLocked(ws: WebSocket) {
        if (pcmAccumulator.size() < CHUNK_BYTES_100MS) return
        val all = pcmAccumulator.toByteArray()
        pcmAccumulator.reset()
        var offset = 0
        while (offset + CHUNK_BYTES_100MS <= all.size) {
            sendPcmChunk(ws, all.copyOfRange(offset, offset + CHUNK_BYTES_100MS))
            offset += CHUNK_BYTES_100MS
        }
        if (offset < all.size) {
            pcmAccumulator.write(all, offset, all.size - offset)
        }
    }

    private fun sendFinishLocked(ws: WebSocket) {
        val tail = pcmAccumulator.toByteArray()
        pcmAccumulator.reset()
        if (tail.isNotEmpty()) {
            sendPcmChunk(ws, tail)
        }
        when (transport) {
            TransportKind.DASHSCOPE_FUN_ASR -> ws.send(buildDashScopeFinishTaskJson(taskId))
            TransportKind.OPENAI_REALTIME -> ws.send("""{"type":"input_audio_buffer.commit"}""")
            TransportKind.UNSUPPORTED -> Unit
        }
    }

    private fun sendPcmChunk(ws: WebSocket, chunk: ByteArray) {
        when (transport) {
            TransportKind.DASHSCOPE_FUN_ASR -> {
                ws.send(ByteString.of(*chunk))
            }
            TransportKind.OPENAI_REALTIME -> {
                val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
                val msg = JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", b64)
                    .toString()
                ws.send(msg)
            }
            TransportKind.UNSUPPORTED -> Unit
        }
    }

    internal fun attachTestWebSocket(ws: WebSocket, epochId: Long, onEvent: (AsrPartialEvent) -> Unit) {
        synchronized(lock) {
            webSocket = ws
            currentEpoch = epochId
            sessionStartMs = System.currentTimeMillis()
            listener = onEvent
            openFlag.set(true)
            taskReadyFlag.set(transport != TransportKind.DASHSCOPE_FUN_ASR)
            stableBuilder = StringBuilder()
            tentativeBuilder = StringBuilder()
        }
    }

    internal fun feedServerMessageForTest(ws: WebSocket, raw: String) = handleServerJson(ws, raw)

    private fun handleServerJson(ws: WebSocket, raw: String) {
        if (ws !== webSocket) return
        val cb = listener ?: return
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return

        when (transport) {
            TransportKind.DASHSCOPE_FUN_ASR -> {
                val header = root.optJSONObject("header")
                val event = header?.optString("event").orEmpty()
                when (event) {
                    "task-started" -> {
                        taskReadyFlag.set(true)
                        synchronized(lock) { flushPreOpenBufferLocked(ws) }
                    }
                    "result-generated" -> {
                        val sentence = root.optJSONObject("payload")
                            ?.optJSONObject("output")
                            ?.optJSONObject("sentence") ?: return
                        val text = sentence.optString("text", "")
                        val sentenceEnd = sentence.optBoolean("sentence_end", false)
                        val ttft = markTtftIfFirstNonEmpty(text)
                        if (sentenceEnd) {
                            stableBuilder.append(text)
                            tentativeBuilder.setLength(0)
                            cb(AsrPartialEvent(currentEpoch, stableBuilder.toString(), "", isFinal = false, ttftMs = ttft, providerId = providerId))
                        } else {
                            tentativeBuilder.setLength(0)
                            tentativeBuilder.append(text)
                            cb(AsrPartialEvent(currentEpoch, stableBuilder.toString(), text, isFinal = false, ttftMs = ttft, providerId = providerId))
                        }
                    }
                    "task-finished" -> {
                        if (tentativeBuilder.isNotEmpty()) {
                            stableBuilder.append(tentativeBuilder)
                            tentativeBuilder.setLength(0)
                        }
                        val finalText = stableBuilder.toString()
                        val ttft = markTtftIfFirstNonEmpty(finalText)
                        cb(AsrPartialEvent(currentEpoch, finalText, "", isFinal = true, ttftMs = ttft, providerId = providerId))
                    }
                    "task-failed" -> {
                        openFlag.set(false)
                        taskReadyFlag.set(false)
                        unavailableUntilMs.set(System.currentTimeMillis() + BACKOFF_UNAVAILABLE_MS)
                        notifyFailureOnce("dashscope_task_failed:${header?.optString("error_message").orEmpty()}")
                    }
                }
            }
            TransportKind.OPENAI_REALTIME -> {
                when (root.optString("type")) {
                    "conversation.item.input_audio_transcription.delta" -> {
                        val delta = root.optString("delta", "")
                        if (delta.isNotEmpty()) {
                            val ttft = markTtftIfFirstNonEmpty(delta)
                            tentativeBuilder.append(delta)
                            cb(AsrPartialEvent(currentEpoch, stableBuilder.toString(), tentativeBuilder.toString(), isFinal = false, ttftMs = ttft, providerId = providerId))
                        }
                    }
                    "conversation.item.input_audio_transcription.completed" -> {
                        val transcript = root.optString("transcript", "")
                        if (transcript.isNotEmpty()) {
                            stableBuilder.append(transcript)
                        } else if (tentativeBuilder.isNotEmpty()) {
                            stableBuilder.append(tentativeBuilder)
                        }
                        tentativeBuilder.setLength(0)
                        val finalText = stableBuilder.toString()
                        val ttft = markTtftIfFirstNonEmpty(finalText)
                        cb(AsrPartialEvent(currentEpoch, finalText, "", isFinal = true, ttftMs = ttft, providerId = providerId))
                    }
                    "error" -> {
                        openFlag.set(false)
                        taskReadyFlag.set(false)
                        notifyFailureOnce("openai_realtime_error:${root.optJSONObject("error")?.optString("message").orEmpty()}")
                    }
                }
            }
            TransportKind.UNSUPPORTED -> Unit
        }
    }

    private fun markTtftIfFirstNonEmpty(text: String): Long? {
        if (text.isEmpty() || firstTokenLogged) return null
        firstTokenLogged = true
        return (System.currentTimeMillis() - sessionStartMs).coerceAtLeast(1L)
    }

    private fun notifyFailureOnce(reason: String) {
        if (failureReported.compareAndSet(false, true)) {
            failureListener?.invoke(reason)
        }
    }

    private fun buildDashScopeFinishTaskJson(tid: String): String =
        JSONObject()
            .put("header", JSONObject()
                .put("action", "finish-task")
                .put("task_id", tid)
                .put("streaming", "duplex"))
            .put("payload", JSONObject().put("input", JSONObject()))
            .toString()
}
