package app.opensky.android

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.opensky.android.voice.AudioRoutingProfile
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class VoiceFeedbackPolicy {
    SILENT,
    MILESTONES_ONLY,
    SUMMARY_ONLY,
    ALWAYS
}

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
    private var tts: TextToSpeech? = null
    private val utteranceSeq = AtomicLong(0L)
    @Volatile
    private var ready = false
    @Volatile
    private var initializing = false
    @Volatile
    private var shutDown = false
    @Volatile
    private var speaking = false
    @Volatile
    private var activeUtteranceId: String? = null
    @Volatile
    private var lastSpeechEndMs = 0L
    @Volatile
    private var pendingText: String? = null

    private fun notifySpeakingState(isSpeaking: Boolean) {
        val cb = onSpeakingStateChanged ?: return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post { cb(isSpeaking) }
        } else {
            cb(isSpeaking)
        }
    }

    fun isSpeakingOrCoolingDown(cooldownMs: Long = 550L): Boolean {
        if (speaking) return true
        val elapsed = clockMs() - lastSpeechEndMs
        return lastSpeechEndMs > 0L && elapsed in 0L..cooldownMs
    }

    internal fun currentActiveUtteranceId(): String? = activeUtteranceId

    internal fun beginUtteranceTracking(): String {
        val uid = "opensky_${utteranceSeq.incrementAndGet()}"
        activeUtteranceId = uid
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
        notifySpeakingState(false)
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
            engine.setAudioAttributes(audioAttributesFor(routingProfile))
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

    fun warmUp() {
        synchronized(this) {
            if (shutDown || ready || initializing) return
        }
        ensureInitAndSpeak("")
    }

    private fun ensureInitAndSpeak(text: String) {
        synchronized(this) {
            if (shutDown) return
            pendingText = text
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
                synchronized(this) {
                    initializing = false
                    if (shutDown || status != TextToSpeech.SUCCESS) {
                        shouldShutdown = true
                        if (tts === engine) tts = null
                        ready = false
                        pendingText = null
                        toSpeak = null
                    } else {
                        tts = engine
                        ready = true
                        shouldConfigure = true
                        toSpeak = pendingText
                        pendingText = null
                    }
                }
                if (shouldShutdown) {
                    runCatching { engine.stop(); engine.shutdown() }
                    return
                }
                if (shouldConfigure) configureEngine(engine)
                if (toSpeak != null) speakNow(toSpeak)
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

    private fun speakNow(clean: String) {
        val engine = synchronized(this) { if (shutDown || !ready) null else tts } ?: return
        val uid = beginUtteranceTracking()
        runCatching {
            val hasCjk = clean.any { it.code in 0x4E00..0x9FFF }
            engine.language = if (hasCjk) Locale.CHINA else Locale.US
            engine.setAudioAttributes(audioAttributesFor(routingProfile))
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

    fun speak(text: String) {
        if (shutDown || feedbackPolicy == VoiceFeedbackPolicy.SILENT) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (!ready) {
            ensureInitAndSpeak(clean)
            return
        }
        speakNow(clean)
    }

    fun speakMilestone(text: String) {
        if (feedbackPolicy == VoiceFeedbackPolicy.SILENT || feedbackPolicy == VoiceFeedbackPolicy.SUMMARY_ONLY) return
        speak(text)
    }

    fun stop() {
        val engine = synchronized(this) {
            pendingText = null
            activeUtteranceId = null
            speaking = false
            lastSpeechEndMs = clockMs()
            tts
        }
        notifySpeakingState(false)
        runCatching { engine?.stop() }
    }

    fun shutdown() {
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
        runCatching {
            engine?.stop()
            engine?.shutdown()
        }
    }
}
