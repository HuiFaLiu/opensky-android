package app.opensky.android

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class VoiceOutputManager(context: Context) {
    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    @Volatile
    private var initializing = false
    @Volatile
    private var shutDown = false
    @Volatile
    private var speaking = false
    @Volatile
    private var lastSpeechEndMs = 0L
    @Volatile
    private var pendingText: String? = null

    fun isSpeakingOrCoolingDown(cooldownMs: Long = 550L): Boolean {
        if (speaking) return true
        val elapsed = System.currentTimeMillis() - lastSpeechEndMs
        return lastSpeechEndMs > 0L && elapsed in 0L..cooldownMs
    }

    private fun configureEngine(engine: TextToSpeech) {
        runCatching {
            engine.setSpeechRate(1.08f)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    speaking = true
                }

                override fun onDone(utteranceId: String?) {
                    speaking = false
                    lastSpeechEndMs = System.currentTimeMillis()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    speaking = false
                    lastSpeechEndMs = System.currentTimeMillis()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    speaking = false
                    lastSpeechEndMs = System.currentTimeMillis()
                }
            })
        }
    }

    private fun ensureInitAndSpeak(text: String) {
        synchronized(this) {
            if (shutDown) return
            if (initializing) {
                pendingText = text
                return
            }
            initializing = true
            pendingText = text
        }
        runCatching {
            var createdEngine: TextToSpeech? = null
            var callbackEngineReady = false
            val engine = TextToSpeech(appContext) { status ->
                val toSpeak: String?
                synchronized(this) {
                    initializing = false
                    val activeEngine = tts ?: createdEngine
                    if (shutDown) {
                        runCatching { activeEngine?.stop(); activeEngine?.shutdown() }
                        tts = null
                        ready = false
                        pendingText = null
                        return@TextToSpeech
                    }
                    ready = (status == TextToSpeech.SUCCESS)
                    if (ready) {
                        if (activeEngine != null) {
                            configureEngine(activeEngine)
                        } else {
                            callbackEngineReady = true
                        }
                        toSpeak = pendingText
                        pendingText = null
                    } else {
                        runCatching { activeEngine?.shutdown() }
                        tts = null
                        pendingText = null
                        toSpeak = null
                    }
                }
                if (toSpeak != null) speakNow(toSpeak)
            }
            val deferredSpeak: String? = synchronized(this) {
                createdEngine = engine
                if (shutDown) {
                    runCatching { engine.shutdown() }
                    null
                } else {
                    tts = engine
                    if (callbackEngineReady && ready) {
                        configureEngine(engine)
                        val p = pendingText
                        pendingText = null
                        p
                    } else null
                }
            }
            if (deferredSpeak != null) speakNow(deferredSpeak)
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
        runCatching {
            val hasCjk = clean.any { it.code in 0x4E00..0x9FFF }
            engine.language = if (hasCjk) Locale.CHINA else Locale.US
            speaking = true
            val ret = engine.speak(
                trimToSentence(clean, 180),
                TextToSpeech.QUEUE_FLUSH,
                null,
                "opensky_${System.currentTimeMillis()}"
            )
            if (ret != TextToSpeech.SUCCESS) {
                speaking = false
                lastSpeechEndMs = System.currentTimeMillis()
            }
        }.onFailure {
            speaking = false
            lastSpeechEndMs = System.currentTimeMillis()
        }
    }

    fun speak(text: String) {
        if (shutDown) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (!ready) {
            ensureInitAndSpeak(clean)
            return
        }
        speakNow(clean)
    }

    fun stop() {
        synchronized(this) {
            pendingText = null
            speaking = false
            lastSpeechEndMs = System.currentTimeMillis()
            runCatching { tts?.stop() }
        }
    }

    fun shutdown() {
        synchronized(this) {
            shutDown = true
            pendingText = null
            speaking = false
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            ready = false
            initializing = false
        }
    }
}
