package app.opensky.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import app.opensky.core.LocalCommandRouter
import app.opensky.core.WakeWordMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Dual-engine voice input manager designed for 100% reliability on Chinese Android ROMs (HyperOS/HarmonyOS/ColorOS/OriginOS):
 * - Engine A (Zero-GMS Universal): AudioRecord 16kHz PCM16 mono + RMS Energy VAD -> 44-byte WAV -> Same-Key Cloud ASR
 *   (DashScope qwen3-asr-flash / Gemini audio/wav / OpenAI Whisper). Works on EVERY Android phone without GMS!
 * - Engine B (Native SpeechRecognizer): Used when offline (no API key) or cloud ASR disabled, with zh-CN extras,
 *   full Chinese error diagnostics, and automatic failover to Engine A if native SR fails with service/network error.
 */
class VoiceInputManager(
    private val context: Context,
    private val router: LocalCommandRouter,
    private val prefs: PrefsStore? = null,
    private val aiClient: VisionAiClient? = null,
    private val onPartial: (String) -> Unit,
    private val onFinalCommand: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onAmplitude: ((Float) -> Unit)? = null,
    private val isTtsSpeaking: () -> Boolean = { false }
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var recognizer: SpeechRecognizer? = null
    private val listening = AtomicBoolean(false)
    @Volatile private var destroyed = false
    @Volatile
    private var usingCloudRecorder = false
    @Volatile private var recordJob: Job? = null
    @Volatile private var standbyJob: Job? = null
    private val standbyActive = AtomicBoolean(false)
    @Volatile
    private var followUpUntilMs: Long = 0L
    private val manualStopRequested = AtomicBoolean(false)
    private var nativeBrokenInSession = false

    fun isListening(): Boolean = listening.get()
    fun isStandbyActive(): Boolean = standbyActive.get()

    /** Opens a 10-second hands-free follow-up window right after a task finishes (no wake word needed). */
    fun openPostTaskFollowUpWindow(durationMs: Long = 10_000L) {
        followUpUntilMs = System.currentTimeMillis() + durationMs
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start() {
        stopAlwaysReadyStandby()
        if (!hasMicPermission()) {
            onStatus("错误：请先在首页授予麦克风权限后再使用语音")
            return
        }
        val canUseCloudAsr = (prefs?.cloudAsrEnabled != false) &&
            !prefs?.apiKey.isNullOrBlank() &&
            aiClient != null

        // On Chinese ROMs, prefer Zero-GMS AudioRecord + Cloud ASR when API key is configured,
        // or when native SpeechRecognizer is unavailable or already failed in this session.
        val nativeAvailable = !nativeBrokenInSession &&
            runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

        if (canUseCloudAsr) {
            startCloudAudioRecord()
        } else if (nativeAvailable) {
            startNativeRecognizer()
        } else {
            onStatus("错误：当前系统无内置语音引擎，请在首页配置百炼或 Gemini API Key 开启免 GMS 云端语音")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCloudAudioRecord() {
        if (listening.getAndSet(true)) return
        usingCloudRecorder = true
        manualStopRequested.set(false)
        mainHandler.post {
            onStatus("正在录音（说完自动识别，再点麦克风立即发送）...")
            onPartial("正在聆听...")
        }

        recordJob?.cancel()
        recordJob = ioScope.launch {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val bufSize = maxOf(minBuf * 2, 6400)

            var rec: AudioRecord? = null
            try {
                rec = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                    ?: AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )

                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    finishRecordingWithError("错误：无法打开麦克风（可能被其他应用占用）")
                    return@launch
                }

                rec.startRecording()
                val pcmOut = ByteArrayOutputStream()
                val preRing = ArrayDeque<ByteArray>() // 14 x 20ms = 280ms pre-speech ring buffer (matches opensky/app/speech.js)
                val frameBytes = ByteArray(640) // 20ms at 16kHz PCM16 mono
                var noiseFloor = 180.0
                var calibrationFrames = 0
                var speechStarted = false
                var speechFrames = 0
                var silenceFramesAfterSpeech = 0
                var totalFrames = 0
                val maxFrames = 900 // 18 seconds max
                val silenceStopFrames = 38 // ~760ms trailing silence after speech

                while (isActive && listening.get() && !manualStopRequested.get() && totalFrames < maxFrames) {
                    val read = rec.read(frameBytes, 0, frameBytes.size)
                    if (read <= 0) {
                        if (read < 0) break
                        continue
                    }
                    val copy = frameBytes.copyOf(read)
                    totalFrames++

                    val rms = computeRmsPcm16(copy, read)
                    val normAmp = ((rms - noiseFloor).coerceAtLeast(0.0) / 2800.0).toFloat().coerceIn(0.05f, 1f)
                    if (totalFrames % 2 == 0) {
                        mainHandler.post { onAmplitude?.invoke(normAmp) }
                    }

                    if (!speechStarted) {
                        preRing.addLast(copy)
                        while (preRing.size > 14) preRing.removeFirst()
                    } else {
                        pcmOut.write(copy)
                    }

                    if (calibrationFrames < 8) {
                        noiseFloor = (noiseFloor * 0.7) + (rms * 0.3)
                        calibrationFrames++
                    } else {
                        val threshold = maxOf(noiseFloor * 2.1, 300.0)
                        if (rms > threshold) {
                            if (!speechStarted) {
                                speechStarted = true
                                // Flush 280ms pre-speech ring buffer so first syllable is never clipped!
                                preRing.forEach { pcmOut.write(it) }
                                preRing.clear()
                                mainHandler.post { onPartial("正在说话...") }
                            }
                            speechFrames++
                            silenceFramesAfterSpeech = 0
                        } else if (speechStarted) {
                            silenceFramesAfterSpeech++
                            if (silenceFramesAfterSpeech >= silenceStopFrames) {
                                break
                            }
                        } else if (totalFrames > 250) {
                            break
                        }
                    }
                }

                // If user manually stopped before VAD triggered, still flush ring buffer
                if (!speechStarted && manualStopRequested.get()) {
                    preRing.forEach { pcmOut.write(it) }
                }

                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                rec = null
                listening.set(false)
                usingCloudRecorder = false

                // Trim excess trailing silence (keep 200ms = 6400 bytes tail) to slash WAV upload size & ASR latency!
                val fullPcm = pcmOut.toByteArray()
                val trimBytes = if (silenceFramesAfterSpeech > 10) ((silenceFramesAfterSpeech - 10) * 640).coerceAtMost(fullPcm.size / 2) else 0
                val rawPcm = if (trimBytes > 0) fullPcm.copyOf(fullPcm.size - trimBytes) else fullPcm
                // Need at least ~280ms of audio and either detected speech or manual stop
                if (rawPcm.size < 9000 || (!speechStarted && !manualStopRequested.get())) {
                    mainHandler.post {
                        onPartial("")
                        onStatus("未检测到清晰语音，请靠近麦克风重试")
                    }
                    return@launch
                }

                mainHandler.post {
                    onStatus("正在识别语音...")
                    onPartial("正在转写...")
                }

                val client = aiClient ?: return@launch
                val wavBytes = encodePcm16ToWav(rawPcm, sampleRate)
                val transcript = client.transcribeAudioWav(wavBytes).trim()
                withContext(Dispatchers.Main) {
                    if (destroyed) return@withContext
                    if (transcript.isNotEmpty()) {
                        onPartial(transcript)
                        onStatus("识别成功")
                        onFinalCommand(transcript)
                    } else {
                        onPartial("")
                        onStatus("未听清内容，请重试")
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                finishRecordingWithError("错误：语音识别失败（${t.message ?: "请检查网络或 API Key"}）")
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                rec = null
                listening.set(false)
                usingCloudRecorder = false
            }
        }
    }

    private fun finishRecordingWithError(msg: String) {
        listening.set(false)
        usingCloudRecorder = false
        mainHandler.post {
            onPartial("")
            onStatus(msg)
        }
    }

    private fun startNativeRecognizer() {
        mainHandler.post {
            if (destroyed || !listening.compareAndSet(false, true)) return@post
            usingCloudRecorder = false
            if (recognizer == null) {
                recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
                if (recognizer == null) {
                    listening.set(false)
                    nativeBrokenInSession = true
                    if (prefs?.cloudAsrEnabled == true && !prefs.apiKey.isBlank() && aiClient != null) {
                        startCloudAudioRecord()
                    } else {
                        onStatus("错误：系统语音识别服务初始化失败")
                    }
                    return@post
                }
                recognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = onStatus("正在聆听（系统语音）...")
                    override fun onBeginningOfSpeech() = onStatus("正在说话...")
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() = onStatus("正在识别...")

                    override fun onError(error: Int) {
                        listening.set(false)
                        val fatal = error in setOf(
                            SpeechRecognizer.ERROR_CLIENT,
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_SERVER,
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        )
                        if (fatal) {
                            nativeBrokenInSession = true
                            runCatching { recognizer?.destroy() }
                            recognizer = null
                            // Auto-failover to Zero-GMS Cloud ASR when enabled and API Key is configured
                            if (prefs?.cloudAsrEnabled == true && !prefs.apiKey.isBlank() && aiClient != null) {
                                startCloudAudioRecord()
                                return
                            }
                        }
                        onStatus("错误：${mapSpeechError(error)}")
                    }

                    override fun onResults(results: Bundle?) {
                        listening.set(false)
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            onPartial(text)
                            onFinalCommand(text)
                        } else {
                            onStatus("未听清内容，请重试")
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            onPartial(text)
                            if (router.route(text) != null) {
                                listening.set(false)
                                stop(cancel = true)
                                onFinalCommand(text)
                            }
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
            }
            runCatching {
                recognizer?.startListening(intent)
            }.onFailure {
                listening.set(false)
                nativeBrokenInSession = true
                if (prefs?.cloudAsrEnabled == true && !prefs.apiKey.isBlank() && aiClient != null) {
                    startCloudAudioRecord()
                } else {
                    onStatus("错误：系统语音启动受限（${it.message ?: "请开启云端语音"}）")
                }
            }
        }
    }

    /**
     * When [cancel] is false: stops recording and immediately transcribes what was captured.
     * When [cancel] is true: discards audio / cancels recognition without firing a command.
     */
    fun stop(cancel: Boolean = false) {
        if (usingCloudRecorder) {
            if (cancel) {
                listening.set(false)
                recordJob?.cancel()
                usingCloudRecorder = false
            } else {
                // Signal loop to exit cleanly and transcribe recorded audio immediately!
                manualStopRequested.set(true)
            }
            return
        }
        mainHandler.post {
            listening.set(false)
            if (cancel) {
                runCatching { recognizer?.cancel() }
            } else {
                runCatching { recognizer?.stopListening() }
            }
        }
    }

    /**
     * Low-Token Always-Ready Mode (Opensky / Skydive hands-free philosophy):
     * Runs a local 16kHz RMS Energy VAD loop consuming ZERO cloud tokens while silent.
     * Only when sustained human speech is detected does it transcribe the short clip and
     * check for the wake word ("浮光" / "Opensky") — or accept directly during the 10s post-task follow-up window.
     */
    @SuppressLint("MissingPermission")
    fun startAlwaysReadyStandby() {
        if (destroyed) return
        if (!hasMicPermission()) return
        if (prefs?.alwaysReadyVoice != true) return
        if (listening.get() || standbyActive.getAndSet(true)) return
        val canUseCloud = (prefs.cloudAsrEnabled) && prefs.apiKey.isNotBlank() && aiClient != null
        if (!canUseCloud) {
            standbyActive.set(false)
            return
        }

        standbyJob?.cancel()
        standbyJob = ioScope.launch {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val bufSize = maxOf(minBuf * 2, 6400)

            var rec: AudioRecord? = null
            try {
                rec = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                    ?: AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )

                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    standbyActive.set(false)
                    return@launch
                }

                rec.startRecording()
                val frameBytes = ByteArray(640) // 20ms
                var noiseFloor = 220.0
                var cal = 0

                while (isActive && standbyActive.get() && !listening.get()) {
                    val preRing = ArrayDeque<ByteArray>()
                    val pcmOut = ByteArrayOutputStream()
                    var speechStarted = false
                    var speechFrames = 0
                    var silenceFrames = 0
                    var burstFrames = 0

                    while (isActive && standbyActive.get() && !listening.get() && burstFrames < 320) {
                        val read = rec?.read(frameBytes, 0, frameBytes.size) ?: -1
                        if (read <= 0) {
                            if (read < 0) break
                            continue
                        }
                        if (isTtsSpeaking()) {
                            speechStarted = false
                            speechFrames = 0
                            silenceFrames = 0
                            preRing.clear()
                            pcmOut.reset()
                            continue
                        }
                        val copy = frameBytes.copyOf(read)
                        val rms = computeRmsPcm16(copy, read)

                        if (cal < 12) {
                            noiseFloor = (noiseFloor * 0.75) + (rms * 0.25)
                            cal++
                            continue
                        }

                        val threshold = maxOf(noiseFloor * 2.5, 420.0)
                        if (!speechStarted) {
                            preRing.addLast(copy)
                            while (preRing.size > 14) preRing.removeFirst()
                            if (rms > threshold) {
                                speechFrames++
                                if (speechFrames >= 5) { // 100ms sustained energy
                                    speechStarted = true
                                    preRing.forEach { pcmOut.write(it) }
                                    preRing.clear()
                                    burstFrames = speechFrames
                                }
                            } else {
                                speechFrames = 0
                                // Slowly adapt ambient noise floor while idle
                                noiseFloor = (noiseFloor * 0.985) + (rms * 0.015)
                            }
                        } else {
                            pcmOut.write(copy)
                            burstFrames++
                            if (rms > threshold * 0.85) {
                                speechFrames++
                                silenceFrames = 0
                            } else {
                                silenceFrames++
                                if (silenceFrames >= 32) break // ~640ms trailing silence
                            }
                        }
                    }

                    if (!speechStarted || !standbyActive.get() || listening.get()) continue
                    val rawPcm = pcmOut.toByteArray()
                    if (rawPcm.size < 11_000 || speechFrames < 10) continue

                    val inFollowUp = System.currentTimeMillis() <= followUpUntilMs
                    val wav = encodePcm16ToWav(rawPcm, sampleRate)
                    val transcript = runCatching { aiClient?.transcribeAudioWav(wav)?.trim().orEmpty() }.getOrDefault("")
                    if (destroyed || !isActive || !standbyActive.get() || listening.get()) continue
                    if (transcript.isEmpty()) continue

                    val wake = WakeWordMatcher.match(
                        transcript = transcript,
                        customWakeWord = prefs.wakeWord,
                        allowWithoutWakeWord = inFollowUp
                    )
                    if (wake.matched) {
                        if (wake.command.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                onPartial(wake.command)
                                onFinalCommand(wake.command)
                            }
                        } else {
                            // User only called wake word ("浮光") -> switch into active listening for command!
                            standbyActive.set(false)
                            runCatching { rec?.stop() }; runCatching { rec?.release() }
                            rec = null
                            withContext(Dispatchers.Main) {
                                onStatus("我在听，请说指令...")
                                start()
                            }
                            return@launch
                        }
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // normal cancel
            } catch (_: Throwable) {
                // silently recover without annoying toasts in standby
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                standbyActive.set(false)
            }
        }
    }

    fun stopAlwaysReadyStandby() {
        standbyActive.set(false)
        standbyJob?.cancel()
        standbyJob = null
    }

    suspend fun stopAndAwaitRelease(cancel: Boolean = true) {
        val pendingStandby = standbyJob
        stopAlwaysReadyStandby()
        pendingStandby?.join()

        val pendingRecord = recordJob
        if (usingCloudRecorder) {
            if (cancel) {
                listening.set(false)
                pendingRecord?.cancel()
                usingCloudRecorder = false
            } else {
                manualStopRequested.set(true)
            }
            pendingRecord?.join()
            return
        }
        withContext(Dispatchers.Main) {
            listening.set(false)
            if (cancel) {
                runCatching { recognizer?.cancel() }
            } else {
                runCatching { recognizer?.stopListening() }
            }
        }
        pendingRecord?.join()
    }

    fun destroy() {
        destroyed = true
        stopAlwaysReadyStandby()
        listening.set(false)
        recordJob?.cancel()
        ioScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    companion object {
        fun mapSpeechError(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "请先授予麦克风权限"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "系统语音网络不可达（建议开启云端语音）"
            SpeechRecognizer.ERROR_NO_MATCH -> "未听清内容，请重试"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "说话超时，未检测到语音"
            SpeechRecognizer.ERROR_AUDIO -> "麦克风录音失败"
            SpeechRecognizer.ERROR_CLIENT -> "国产系统语音服务不兼容，请在首页填入 Key 使用云端语音"
            SpeechRecognizer.ERROR_SERVER -> "系统语音服务异常"
            else -> "语音识别失败（错误码 $error）"
        }

        fun computeRmsPcm16(bytes: ByteArray, length: Int): Double {
            if (length < 2) return 0.0
            var sumSq = 0.0
            val samples = length / 2
            var i = 0
            while (i + 1 < length) {
                val lo = bytes[i].toInt() and 0xFF
                val hi = bytes[i + 1].toInt()
                val sample = (hi shl 8) or lo
                sumSq += sample.toDouble() * sample.toDouble()
                i += 2
            }
            return sqrt(sumSq / samples)
        }

        fun encodePcm16ToWav(pcmData: ByteArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray {
            val byteRate = sampleRate * channels * 2
            val totalDataLen = pcmData.size + 36
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(totalDataLen)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // Subchunk1Size for PCM
            header.putShort(1) // AudioFormat = 1 (PCM)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate)
            header.putShort((channels * 2).toShort()) // BlockAlign
            header.putShort(16) // BitsPerSample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(pcmData.size)
            val out = ByteArray(44 + pcmData.size)
            System.arraycopy(header.array(), 0, out, 0, 44)
            System.arraycopy(pcmData, 0, out, 44, pcmData.size)
            return out
        }
    }
}
