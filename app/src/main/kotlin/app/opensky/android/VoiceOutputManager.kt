package app.opensky.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.opensky.android.voice.AudioRoutingProfile
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class VoiceFeedbackPolicy {
    SILENT,
    MILESTONES_ONLY,
    SUMMARY_ONLY,
    ALWAYS
}

enum class SpeechPriority {
    MILESTONE,
    FINAL
}

/**
 * Non-blocking, instantly preemptible TTS narration manager (v3.5.0).
 *
 * - Routes all TTS Binder IPC (`setAudioAttributes`, `language`, `speak`, `stop`, `shutdown`)
 *   onto a dedicated single-threaded daemon executor so callers (including UI & AudioCaptureHub
 *   pumpJob threads) never block.
 * - Uses monotonic `speechGeneration` so `stop(clearCooldownForBargeIn = true)` cuts off active
 *   and queued milestone narration in <5ms without tearing down AgentOrchestrator task state.
 * - `warmUp()` initializes the engine silently without firing a spurious `speaking = true` event.
 */
class VoiceOutputManager(
    context: Context,
    @Volatile var feedbackPolicy: VoiceFeedbackPolicy = VoiceFeedbackPolicy.MILESTONES_ONLY,
    @Volatile var routingProfile: AudioRoutingProfile = AudioRoutingProfile.MEDIA_SAFE,
    @Volatile var onSpeakingStateChanged: ((Boolean) -> Unit)? = null,
    private val clockMs: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
    }
) {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? by lazy {
        runCatching { appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
    }
    private var activeFocusRequest: AudioFocusRequest? = null
    @Volatile
    private var hasAudioFocus = false
    private val mainHandler: Handler? = runCatching { Looper.getMainLooper() }.getOrNull()?.let { Handler(it) }
    private val ttsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sora-tts-exec").apply { isDaemon = true }
    }

    private var tts: TextToSpeech? = null
    private var appliedProfile: AudioRoutingProfile? = null
    private val utteranceSeq = AtomicLong(0L)
    private val speechGeneration = AtomicLong(0L)

    @Volatile
    private var ready = false
    @Volatile
    private var initializing = false
    @Volatile
    private var shutDown = false
    @Volatile
    private var speaking = false
    @Volatile
    private var activePriority: SpeechPriority = SpeechPriority.MILESTONE
    @Volatile
    private var activeUtteranceId: String? = null
    @Volatile
    private var lastSpeechEndMs = 0L
    @Volatile
    private var pendingText: String? = null
    @Volatile
    private var pendingPriority: SpeechPriority = SpeechPriority.FINAL

    private fun notifySpeakingState(isSpeaking: Boolean) {
        val cb = onSpeakingStateChanged ?: return
        val h = mainHandler
        if (h != null && Looper.myLooper() != h.looper) {
            h.post { cb(isSpeaking) }
        } else {
            cb(isSpeaking)
        }
    }

    companion object {
        const val POST_SPEECH_COOLDOWN_MS = 260L
        const val STOP_RESIDUAL_COOLDOWN_MS = 90L
    }

    fun isSpeakingOrCoolingDown(cooldownMs: Long = POST_SPEECH_COOLDOWN_MS): Boolean {
        if (speaking) return true
        val elapsed = clockMs() - lastSpeechEndMs
        return lastSpeechEndMs > 0L && elapsed in 0L..cooldownMs
    }

    internal fun currentActiveUtteranceId(): String? = activeUtteranceId

    internal fun beginUtteranceTracking(priority: SpeechPriority = SpeechPriority.FINAL): String {
        val uid = "opensky_${utteranceSeq.incrementAndGet()}"
        activeUtteranceId = uid
        activePriority = priority
        speaking = true
        notifySpeakingState(true)
        return uid
    }

    internal fun handleUtteranceStarted(utteranceId: String?) {
        if (utteranceId != null && utteranceId != activeUtteranceId) return
        speaking = true
        notifySpeakingState(true)
    }

    internal fun handleUtteranceEnded(utteranceId: String?) {
        // B-09 fix: ignore stale callbacks from previous interrupted utterances
        if (utteranceId != null && utteranceId != activeUtteranceId) return
        speaking = false
        activeUtteranceId = null
        lastSpeechEndMs = clockMs()
        abandonTransientDuckFocus()
        notifySpeakingState(false)
    }

    private fun requestTransientDuckFocus() {
        runCatching {
            val am = audioManager ?: return@runCatching
            if (hasAudioFocus) return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .build()
                val result = am.requestAudioFocus(req)
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    activeFocusRequest = req
                    hasAudioFocus = true
                }
            } else {
                @Suppress("DEPRECATION")
                val result = am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    hasAudioFocus = true
                }
            }
        }
    }

    private fun abandonTransientDuckFocus() {
        runCatching {
            val am = audioManager ?: return@runCatching
            val req = activeFocusRequest
            activeFocusRequest = null
            if (!hasAudioFocus && req == null) return@runCatching
            hasAudioFocus = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                am.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    private fun audioAttributesFor(profile: AudioRoutingProfile): AudioAttributes {
        val usage = when (profile) {
            AudioRoutingProfile.DUPLEX_AEC -> AudioAttributes.USAGE_VOICE_COMMUNICATION
            AudioRoutingProfile.MEDIA_SAFE -> AudioAttributes.USAGE_ASSISTANT
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private fun configureEngine(engine: TextToSpeech) {
        runCatching {
            engine.setSpeechRate(1.08f)
            val prof = routingProfile
            engine.setAudioAttributes(audioAttributesFor(prof))
            appliedProfile = prof
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    handleUtteranceStarted(utteranceId)
                }

                override fun onDone(utteranceId: String?) {
                    handleUtteranceEnded(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handleUtteranceEnded(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    handleUtteranceEnded(utteranceId)
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    handleUtteranceEnded(utteranceId)
                }
            })
        }
    }

    /** Silently pre-binds the Android TTS service without firing a spurious speaking state. */
    fun warmUp() {
        synchronized(this) {
            if (shutDown || ready || initializing) return
        }
        ensureInitAndSpeak(null, SpeechPriority.MILESTONE)
    }

    private fun ensureInitAndSpeak(text: String?, priority: SpeechPriority) {
        synchronized(this) {
            if (shutDown) return
            if (!text.isNullOrBlank()) {
                pendingText = text
                pendingPriority = priority
            }
            if (initializing) return
            initializing = true
        }
        runCatching {
            var createdEngine: TextToSpeech? = null
            var callbackFired = false
            var callbackStatus = TextToSpeech.ERROR

            fun finalizeInit(engine: TextToSpeech, status: Int) {
                var shouldShutdown = false
                var shouldConfigure = false
                val toSpeak: String?
                val toPriority: SpeechPriority
                synchronized(this) {
                    initializing = false
                    if (shutDown || status != TextToSpeech.SUCCESS) {
                        shouldShutdown = true
                        if (tts === engine) tts = null
                        ready = false
                        pendingText = null
                        toSpeak = null
                        toPriority = SpeechPriority.MILESTONE
                    } else {
                        tts = engine
                        ready = true
                        shouldConfigure = true
                        toSpeak = pendingText
                        toPriority = pendingPriority
                        pendingText = null
                    }
                }
                if (shouldShutdown) {
                    runCatching { engine.stop(); engine.shutdown() }
                    return
                }
                if (shouldConfigure) configureEngine(engine)
                if (!toSpeak.isNullOrBlank()) {
                    val gen = speechGeneration.incrementAndGet()
                    dispatchSpeakAsync(toSpeak, toPriority, gen)
                }
            }

            val engine = TextToSpeech(appContext) { status ->
                val e = synchronized(this) {
                    if (createdEngine == null) {
                        callbackFired = true
                        callbackStatus = status
                        null
                    } else {
                        createdEngine
                    }
                }
                if (e != null) finalizeInit(e, status)
            }

            val pendingStatus = synchronized(this) {
                createdEngine = engine
                if (shutDown && !callbackFired) {
                    initializing = false
                    pendingText = null
                    Int.MIN_VALUE
                } else if (callbackFired) {
                    callbackStatus
                } else {
                    tts = engine
                    null
                }
            }
            when (pendingStatus) {
                Int.MIN_VALUE -> runCatching { engine.shutdown() }
                null -> Unit
                else -> finalizeInit(engine, pendingStatus)
            }
        }.onFailure {
            synchronized(this) {
                initializing = false
                pendingText = null
            }
        }
    }

    internal fun trimToSentence(clean: String, maxLen: Int = 180): String {
        if (clean.length <= maxLen) return clean
        val slice = clean.take(maxLen)
        val lastPunct = slice.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?', '；', ';'))
        return if (lastPunct >= maxLen / 2) slice.substring(0, lastPunct + 1) else slice
    }

    private fun dispatchSpeakAsync(clean: String, priority: SpeechPriority, gen: Long) {
        if (shutDown) return
        runCatching {
            ttsExecutor.execute {
                if (shutDown || speechGeneration.get() != gen) return@execute
                val engine: TextToSpeech
                val uid: String
                synchronized(this) {
                    if (shutDown || !ready || speechGeneration.get() != gen) return@execute
                    engine = tts ?: return@execute
                    uid = beginUtteranceTracking(priority)
                }
                runCatching {
                    val hasCjk = clean.any { it.code in 0x4E00..0x9FFF }
                    engine.language = if (hasCjk) Locale.CHINA else Locale.US
                    val desiredProfile = routingProfile
                    if (appliedProfile != desiredProfile) {
                        engine.setAudioAttributes(audioAttributesFor(desiredProfile))
                        appliedProfile = desiredProfile
                    }
                    if (shutDown || speechGeneration.get() != gen) {
                        handleUtteranceEnded(uid)
                        return@execute
                    }
                    requestTransientDuckFocus()
                    val ret = engine.speak(
                        trimToSentence(clean, 180),
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        uid
                    )
                    if (ret != TextToSpeech.SUCCESS) {
                        handleUtteranceEnded(uid)
                    }
                }.onFailure {
                    handleUtteranceEnded(uid)
                }
            }
        }
    }

    fun speak(text: String, priority: SpeechPriority = SpeechPriority.FINAL) {
        if (shutDown || feedbackPolicy == VoiceFeedbackPolicy.SILENT) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        // Do not let a lower-priority milestone cut off an active FINAL summary reply
        if (priority == SpeechPriority.MILESTONE && speaking && activePriority == SpeechPriority.FINAL) {
            return
        }
        if (!ready) {
            ensureInitAndSpeak(clean, priority)
            return
        }
        val gen = speechGeneration.incrementAndGet()
        dispatchSpeakAsync(clean, priority, gen)
    }

    fun speakMilestone(text: String) {
        if (feedbackPolicy == VoiceFeedbackPolicy.SILENT || feedbackPolicy == VoiceFeedbackPolicy.SUMMARY_ONLY) return
        speak(text, SpeechPriority.MILESTONE)
    }

    fun stop(clearCooldownForBargeIn: Boolean = false) {
        speechGeneration.incrementAndGet()
        val engine = synchronized(this) {
            pendingText = null
            activeUtteranceId = null
            speaking = false
            // Preserve a brief 90ms acoustic reverb tail on barge-in instead of 0ms instant open
            lastSpeechEndMs = if (clearCooldownForBargeIn) {
                (clockMs() - (POST_SPEECH_COOLDOWN_MS - STOP_RESIDUAL_COOLDOWN_MS)).coerceAtLeast(0L)
            } else {
                clockMs()
            }
            tts
        }
        notifySpeakingState(false)
        abandonTransientDuckFocus()
        if (engine != null) {
            runCatching { ttsExecutor.execute { runCatching { engine.stop() } } }
        }
    }

    fun shutdown() {
        speechGeneration.incrementAndGet()
        val engine = synchronized(this) {
            shutDown = true
            pendingText = null
            activeUtteranceId = null
            speaking = false
            ready = false
            initializing = false
            val e = tts
            tts = null
            e
        }
        notifySpeakingState(false)
        abandonTransientDuckFocus()
        runCatching {
            ttsExecutor.execute {
                runCatching {
                    engine?.stop()
                    engine?.shutdown()
                }
            }
            ttsExecutor.shutdown()
        }
    }
}
