package app.opensky.android.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class CaptureMode {
    IDLE_OFF,
    STANDBY_WAKE,
    ACTIVE_DICTATION,
    TASK_BARGE_IN,
    CLARIFY_DIRECT_REPLY,
    APPROVAL_VOICE_GUARD,
    GEMINI_LIVE_PASSTHROUGH
}

/**
 * Dual-profile audio routing without ever using VoIP communication mode.
 *  - DUPLEX_AEC: VOICE_COMMUNICATION source + hardware AcousticEchoCanceler/NoiseSuppressor + TTS USAGE_VOICE_COMMUNICATION
 *  - MEDIA_SAFE: MIC source + best-effort NoiseSuppressor + TTS USAGE_ASSISTANT
 */
enum class AudioRoutingProfile {
    DUPLEX_AEC,
    MEDIA_SAFE
}

data class CaptureFrame(
    val sessionEpoch: Long,
    val mode: CaptureMode,
    val profile: AudioRoutingProfile,
    val pcm16: ShortArray,
    val sampleCount: Int,
    val rmsDbfs: Float,
    val zcr: Float,
    val vad: VadFrameDecision,
    val capturedAtMs: Long
)

interface CaptureHubListener {
    fun onFrame(frame: CaptureFrame)
    fun onMicSilenced(silenced: Boolean, reason: String) {}
    fun onProfileChanged(profile: AudioRoutingProfile, reason: String) {}
    fun onWatchdogReopen(attempt: Int, reason: String) {}
}

/**
 * Hardware abstraction for AudioRecord so unit tests can deterministically stress-test
 * single-owner Mutex + split pumpEpoch/consumerEpoch ABA safety, deadlock-free stop(),
 * 120-zero-frame watchdog, and automatic TTS RMS echo-leak demotion.
 */
interface AudioRecorderHandle {
    val audioSessionId: Int
    fun startRecording()
    fun read(buffer: ShortArray, offset: Int, size: Int): Int
    /** Unblocks native JNI read() before stopAndRelease(); must be idempotent. */
    fun stop() {}
    fun stopAndRelease()
}

interface AudioRecorderFactory {
    fun open(profile: AudioRoutingProfile, sampleRateHz: Int, frameSamples: Int): AudioRecorderHandle?
    fun isHardwareAecAvailable(): Boolean = AcousticEchoCanceler.isAvailable()
}

private class AndroidAudioRecorderFactory : AudioRecorderFactory {
    @SuppressLint("MissingPermission")
    override fun open(profile: AudioRoutingProfile, sampleRateHz: Int, frameSamples: Int): AudioRecorderHandle? {
        val source = when (profile) {
            AudioRoutingProfile.DUPLEX_AEC -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            AudioRoutingProfile.MEDIA_SAFE -> MediaRecorder.AudioSource.MIC
        }
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 2 * 4)
        val rec = runCatching {
            AudioRecord(
                source,
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        }.getOrNull() ?: return null
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return null
        }
        val aec = if (profile == AudioRoutingProfile.DUPLEX_AEC && AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val ns = if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null

        val released = AtomicBoolean(false)
        return object : AudioRecorderHandle {
            override val audioSessionId: Int = rec.audioSessionId
            override fun startRecording() = rec.startRecording()
            override fun read(buffer: ShortArray, offset: Int, size: Int): Int = rec.read(buffer, offset, size)
            override fun stop() {
                runCatching { rec.stop() }
            }
            override fun stopAndRelease() {
                if (!released.compareAndSet(false, true)) return
                runCatching { rec.stop() }
                runCatching { aec?.enabled = false; aec?.release() }
                runCatching { ns?.enabled = false; ns?.release() }
                runCatching { rec.release() }
            }
        }
    }
}

/**
 * Automatic TTS-window RMS correlation echo-leak detector (v3.0 H-01).
 * Tracks quiet baseline RMS when TTS is silent and checks whether mic RMS + speech probability
 * spike consistently during TTS playback (indicating hardware AEC leak).
 */
private class TtsEchoLeakTracker(
    private val leakRmsThresholdDbfs: Float = -38f,
    private val minSpeechRatioDuringTts: Float = 0.55f,
    private val minTtsWindowFrames: Int = 10,
    private val minLeakDeltaDb: Float = 8f
) {
    private var wasTtsSpeaking = false
    private var ttsFrameCount = 0
    private var ttsVoicedFrames = 0
    private var ttsRmsSum = 0.0
    private var quietRmsEma = -60f

    enum class Outcome { NONE, CLEAN_TTS_FINISHED, ECHO_LEAK_DETECTED }

    fun reset() {
        wasTtsSpeaking = false
        ttsFrameCount = 0
        ttsVoicedFrames = 0
        ttsRmsSum = 0.0
        quietRmsEma = -60f
    }

    fun observe(ttsSpeaking: Boolean, rmsDbfs: Float, vadSpeechProb: Float): Outcome {
        if (ttsSpeaking) {
            wasTtsSpeaking = true
            ttsFrameCount++
            ttsRmsSum += rmsDbfs.toDouble()
            if (rmsDbfs >= leakRmsThresholdDbfs || vadSpeechProb >= 0.50f) {
                ttsVoicedFrames++
            }
            return Outcome.NONE
        }
        if (wasTtsSpeaking) {
            val outcome = if (ttsFrameCount >= minTtsWindowFrames) {
                val meanTtsDbfs = (ttsRmsSum / ttsFrameCount).toFloat()
                val ratio = ttsVoicedFrames.toFloat() / ttsFrameCount.toFloat()
                if (meanTtsDbfs >= (quietRmsEma + minLeakDeltaDb) && ratio >= minSpeechRatioDuringTts) {
                    Outcome.ECHO_LEAK_DETECTED
                } else {
                    Outcome.CLEAN_TTS_FINISHED
                }
            } else {
                Outcome.NONE
            }
            wasTtsSpeaking = false
            ttsFrameCount = 0
            ttsVoicedFrames = 0
            ttsRmsSum = 0.0
            return outcome
        } else if (rmsDbfs > -90f && vadSpeechProb < 0.30f) {
            quietRmsEma = (quietRmsEma * 0.92f + rmsDbfs * 0.08f).coerceIn(-75f, -35f)
        }
        return Outcome.NONE
    }
}

/**
 * Single-Owner AudioCaptureHub (v3.0 H-01 hardened).
 *
 * Key invariants:
 *  - Split epochs: [_pumpEpoch] increments ONLY on hardware open/reopen/stop; [_consumerEpoch]
 *    increments on EVERY mode/listener swap so STANDBY_WAKE -> ACTIVE_DICTATION -> TASK_BARGE_IN
 *    is a true 0ms in-place consumer swap that NEVER kills `pumpJob`!
 *  - Deadlock-free `stopPumpLocked()`: cancels job, calls `rec.stop()` to unblock JNI `read()`,
 *    awaits `withTimeoutOrNull(1200L) { job.join() }`, then calls `stopAndRelease()`.
 *  - Automatic TTS-window RMS correlation echo-leak detector inside pump loop -> calls
 *    `reportEchoLeakDetected()` outside pumpJob via `scope.launch`, auto-demoting DUPLEX_AEC to MEDIA_SAFE.
 */
class AudioCaptureHub(
    private val context: Context? = null,
    private val vadEngine: VadEngine = VadEngineFactory.create(context),
    private val recorderFactory: AudioRecorderFactory = AndroidAudioRecorderFactory(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sampleRateHz: Int = 16_000,
    private val zeroFrameWatchdogThreshold: Int = 120,
    private val onDemotedToMediaSafePersist: ((Boolean) -> Unit)? = null,
    initialAecDemoted: Boolean = false,
    private val ttsSpeakingProvider: (() -> Boolean)? = null
) {
    companion object {
        const val AEC_RECOVERY_COOLDOWN_MS = 30_000L
        const val AEC_RECOVERY_CLEAN_UTTERANCES = 3

        internal fun shouldRecoverDuplexAec(
            nowMs: Long,
            demotedAtMs: Long,
            cleanUtterances: Int
        ): Boolean = demotedAtMs > 0L && (
            nowMs - demotedAtMs >= AEC_RECOVERY_COOLDOWN_MS ||
                cleanUtterances >= AEC_RECOVERY_CLEAN_UTTERANCES
            )
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val stateMutex = Mutex()
    private val destroyed = AtomicBoolean(false)
    private val vadReleased = AtomicBoolean(false)
    private val _pumpEpoch = AtomicLong(0L)
    private val _consumerEpoch = AtomicLong(0L)
    private val _ttsSpeaking = AtomicBoolean(false)
    private val _musicActive = AtomicBoolean(false)
    private val _externalMediaPlaying = AtomicBoolean(false)
    private val playbackCallbackRegistered = AtomicBoolean(false)
    private val _isSilenced = AtomicBoolean(false)
    private val _consecutiveEchoLeaks = AtomicInteger(0)
    private val _aecDemoted = AtomicBoolean(initialAecDemoted)
    private val aecDemotedAtMs = AtomicLong(if (initialAecDemoted) System.currentTimeMillis() else 0L)
    private val cleanUtterancesSinceDemotion = AtomicInteger(0)
    private val echoTracker = TtsEchoLeakTracker()
    @Volatile private var utterancePeakSnrDb: Float = 0f
    @Volatile private var lastSpeechSnrDb: Float = 0f
    @Volatile private var inSpeechSnrTracking: Boolean = false

    private val _routingProfile = MutableStateFlow(
        if (!initialAecDemoted && recorderFactory.isHardwareAecAvailable()) {
            AudioRoutingProfile.DUPLEX_AEC
        } else {
            AudioRoutingProfile.MEDIA_SAFE
        }
    )
    val routingProfile: StateFlow<AudioRoutingProfile> = _routingProfile.asStateFlow()

    @Volatile var currentMode: CaptureMode = CaptureMode.IDLE_OFF
        private set
    val pumpEpoch: Long get() = _pumpEpoch.get()
    val sessionEpoch: Long get() = _consumerEpoch.get()
    val isSilenced: Boolean get() = _isSilenced.get()
    val isAecDemoted: Boolean get() = _aecDemoted.get()
    val vadEngineName: String get() = vadEngine.name

    @Volatile private var currentListener: CaptureHubListener? = null
    @Volatile private var pumpJob: Job? = null
    @Volatile private var activeRecorder: AudioRecorderHandle? = null

    private val audioManager: AudioManager? by lazy {
        context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val powerManager: PowerManager? by lazy {
        context?.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    @Volatile private var communicationModeActive = false
    @Volatile private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    @Volatile private var savedSpeakerphoneOn: Boolean = false

    private fun hasExternalHeadsetOutput(am: AudioManager): Boolean = runCatching {
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        devices.any { d ->
            d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }.getOrDefault(false)

    private fun enterCommunicationModeIfNeeded(profile: AudioRoutingProfile) {
        if (profile != AudioRoutingProfile.DUPLEX_AEC) {
            restoreCommunicationModeIfNeeded()
            return
        }
        val am = audioManager ?: return
        runCatching {
            if (!communicationModeActive) {
                savedAudioMode = am.mode
                @Suppress("DEPRECATION")
                savedSpeakerphoneOn = am.isSpeakerphoneOn
                communicationModeActive = true
            }
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (!hasExternalHeadsetOutput(am)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) {
                        am.setCommunicationDevice(speaker)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = true
                }
            }
        }
    }

    private fun restoreCommunicationModeIfNeeded() {
        if (!communicationModeActive) return
        communicationModeActive = false
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = savedSpeakerphoneOn
            }
            am.mode = savedAudioMode
        }
    }

    fun setTtsSpeaking(speaking: Boolean) {
        _ttsSpeaking.set(speaking)
    }

    fun setMusicActive(active: Boolean) {
        _musicActive.set(active)
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val active = configs.orEmpty().any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
            _externalMediaPlaying.set(active)
        }
    }

    private fun registerPlaybackCallbackIfNeeded() {
        val am = audioManager ?: return
        if (!playbackCallbackRegistered.compareAndSet(false, true)) return
        runCatching {
            val hasMedia = am.activePlaybackConfigurations.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
            _externalMediaPlaying.set(hasMedia)
            am.registerAudioPlaybackCallback(playbackCallback, Handler(Looper.getMainLooper()))
        }.onFailure {
            playbackCallbackRegistered.set(false)
        }
    }

    private fun unregisterPlaybackCallbackIfNeeded() {
        if (!playbackCallbackRegistered.compareAndSet(true, false)) return
        val am = audioManager ?: return
        runCatching { am.unregisterAudioPlaybackCallback(playbackCallback) }
        _externalMediaPlaying.set(false)
    }

    fun isScreenInteractive(): Boolean =
        powerManager?.isInteractive ?: true

    fun isExternalMediaPlaying(): Boolean =
        _externalMediaPlaying.get() || isMusicPlayingNow()

    fun isMusicPlayingNow(): Boolean {
        if (_musicActive.get() || _externalMediaPlaying.get()) return true
        return runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
    }

    fun getLastSpeechSnrDb(): Float = lastSpeechSnrDb

    fun computePreferredProfile(): AudioRoutingProfile {
        if (_aecDemoted.get()) {
            val nowMs = System.currentTimeMillis()
            if (shouldRecoverDuplexAec(nowMs, aecDemotedAtMs.get(), cleanUtterancesSinceDemotion.get())) {
                if (_aecDemoted.compareAndSet(true, false)) {
                    aecDemotedAtMs.set(0L)
                    cleanUtterancesSinceDemotion.set(0)
                    _consecutiveEchoLeaks.set(0)
                    onDemotedToMediaSafePersist?.invoke(false)
                }
            } else {
                return AudioRoutingProfile.MEDIA_SAFE
            }
        }
        if (!recorderFactory.isHardwareAecAvailable()) {
            return AudioRoutingProfile.MEDIA_SAFE
        }
        val scoOrBtActive = runCatching {
            val am = audioManager ?: return@runCatching false
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn || am.isBluetoothA2dpOn
        }.getOrDefault(false)
        if (scoOrBtActive && isMusicPlayingNow()) {
            return AudioRoutingProfile.MEDIA_SAFE
        }
        return AudioRoutingProfile.DUPLEX_AEC
    }

    /**
     * Reports a TTS echo-leak event. After 2 consecutive leaky utterances, temporarily demotes
     * DUPLEX_AEC -> MEDIA_SAFE with timed cooldown / clean-utterance recovery and seamlessly
     * reopens AudioRecord under the new profile.
     */
    suspend fun reportEchoLeakDetected(reason: String = "tts_echo_leak"): Boolean {
        val count = _consecutiveEchoLeaks.incrementAndGet()
        if (count >= 2 && _aecDemoted.compareAndSet(false, true)) {
            aecDemotedAtMs.set(System.currentTimeMillis())
            cleanUtterancesSinceDemotion.set(0)
            onDemotedToMediaSafePersist?.invoke(true)
            stateMutex.withLock {
                if (_routingProfile.value != AudioRoutingProfile.MEDIA_SAFE) {
                    _routingProfile.value = AudioRoutingProfile.MEDIA_SAFE
                    currentListener?.onProfileChanged(AudioRoutingProfile.MEDIA_SAFE, reason)
                    if (currentMode != CaptureMode.IDLE_OFF) {
                        reopenWithProfileLocked(AudioRoutingProfile.MEDIA_SAFE)
                    }
                }
            }
            return true
        }
        return false
    }

    fun resetEchoLeakCounter() {
        _consecutiveEchoLeaks.set(0)
        if (_aecDemoted.get()) {
            val clean = cleanUtterancesSinceDemotion.incrementAndGet()
            if (shouldRecoverDuplexAec(System.currentTimeMillis(), aecDemotedAtMs.get(), clean)) {
                if (_aecDemoted.compareAndSet(true, false)) {
                    aecDemotedAtMs.set(0L)
                    cleanUtterancesSinceDemotion.set(0)
                    onDemotedToMediaSafePersist?.invoke(false)
                }
            }
        }
    }

    /**
     * Atomically transitions the single AudioRecord owner to [target] mode.
     * In-place transitions between active modes (e.g., STANDBY_WAKE -> ACTIVE_DICTATION -> TASK_BARGE_IN)
     * bump ONLY `_consumerEpoch` and leave `_pumpEpoch` untouched, keeping `pumpJob` alive with 0ms reopen!
     */
    suspend fun switchMode(
        target: CaptureMode,
        listener: CaptureHubListener? = null
    ): Long {
        return stateMutex.withLock {
            if (destroyed.get()) return@withLock _consumerEpoch.get()
            val newConsumerEpoch = _consumerEpoch.incrementAndGet()
            currentMode = target
            currentListener = listener

            if (target == CaptureMode.IDLE_OFF) {
                _pumpEpoch.incrementAndGet()
                stopPumpLocked()
                return@withLock newConsumerEpoch
            }

            val desiredProfile = computePreferredProfile()
            val profileChanged = desiredProfile != _routingProfile.value
            if (profileChanged) {
                _routingProfile.value = desiredProfile
                listener?.onProfileChanged(desiredProfile, "mode_switch")
            }

            val existingAlive = pumpJob?.isActive == true && activeRecorder != null
            if (existingAlive && !profileChanged) {
                // Zero-ms in-place consumer swap: _pumpEpoch UNCHANGED so pumpJob continues uninterrupted!
                vadEngine.reset()
                echoTracker.reset()
                return@withLock newConsumerEpoch
            }

            val newPumpEpoch = _pumpEpoch.incrementAndGet()
            stopPumpLocked()
            startPumpLocked(newPumpEpoch, desiredProfile)
            newConsumerEpoch
        }
    }

    private suspend fun reopenWithProfileLocked(profile: AudioRoutingProfile) {
        if (destroyed.get()) return
        val newPumpEpoch = _pumpEpoch.incrementAndGet()
        stopPumpLocked()
        if (!destroyed.get() && currentMode != CaptureMode.IDLE_OFF) {
            startPumpLocked(newPumpEpoch, profile)
        }
    }

    suspend fun stopAndAwaitRelease() {
        stateMutex.withLock {
            _pumpEpoch.incrementAndGet()
            _consumerEpoch.incrementAndGet()
            currentMode = CaptureMode.IDLE_OFF
            currentListener = null
            stopPumpLocked()
        }
    }

    private fun releaseVadOnce() {
        if (vadReleased.compareAndSet(false, true)) {
            runCatching { vadEngine.release() }
        }
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        _pumpEpoch.incrementAndGet()
        _consumerEpoch.incrementAndGet()
        currentMode = CaptureMode.IDLE_OFF
        currentListener = null
        val job = pumpJob
        pumpJob = null
        val rec = activeRecorder
        activeRecorder = null
        job?.cancel()
        runCatching { rec?.stop() }
        unregisterPlaybackCallbackIfNeeded()
        restoreCommunicationModeIfNeeded()
        if (job != null && !job.isCompleted) {
            job.invokeOnCompletion {
                runCatching { rec?.stopAndRelease() }
                releaseVadOnce()
            }
        } else {
            runCatching { rec?.stopAndRelease() }
            releaseVadOnce()
        }
        scope.cancel()
    }

    private suspend fun stopPumpLocked() {
        val job = pumpJob
        pumpJob = null
        val rec = activeRecorder
        activeRecorder = null

        job?.cancel()
        // Unblock native JNI AudioRecord.read() BEFORE awaiting job.join() to prevent ROM deadlock!
        runCatching { rec?.stop() }
        if (job != null) {
            withTimeoutOrNull(1_200L) { job.join() }
        }
        runCatching { rec?.stopAndRelease() }
        unregisterPlaybackCallbackIfNeeded()
        restoreCommunicationModeIfNeeded()
        inSpeechSnrTracking = false
        echoTracker.reset()
        vadEngine.reset()
    }

    private fun wrapSingleRelease(delegate: AudioRecorderHandle): AudioRecorderHandle {
        val released = AtomicBoolean(false)
        return object : AudioRecorderHandle {
            override val audioSessionId: Int get() = delegate.audioSessionId
            override fun startRecording() = delegate.startRecording()
            override fun read(buffer: ShortArray, offset: Int, size: Int): Int = delegate.read(buffer, offset, size)
            override fun stop() = delegate.stop()
            override fun stopAndRelease() {
                if (released.compareAndSet(false, true)) {
                    delegate.stopAndRelease()
                }
            }
        }
    }

    private fun startPumpLocked(myPumpEpoch: Long, profile: AudioRoutingProfile) {
        if (destroyed.get()) return
        registerPlaybackCallbackIfNeeded()
        enterCommunicationModeIfNeeded(profile)
        val frameSamples = vadEngine.frameSamples
        val rawRec = recorderFactory.open(profile, sampleRateHz, frameSamples)
        if (rawRec == null) {
            restoreCommunicationModeIfNeeded()
            return
        }
        if (destroyed.get()) {
            runCatching { rawRec.stopAndRelease() }
            return
        }
        val rec = wrapSingleRelease(rawRec)
        activeRecorder = rec
        vadEngine.reset()
        echoTracker.reset()
        _isSilenced.set(false)

        pumpJob = scope.launch {
            var currentRec: AudioRecorderHandle = rec
            val buf = ShortArray(frameSamples)
            var zeroStreak = 0
            var reopenAttempts = 0

            try {
                currentRec.startRecording()
                while (isActive && _pumpEpoch.get() == myPumpEpoch && currentMode != CaptureMode.IDLE_OFF) {
                    if (currentMode == CaptureMode.STANDBY_WAKE && !isScreenInteractive()) {
                        delay(1_000L)
                        continue
                    }

                    kotlinx.coroutines.yield()
                    val read = try {
                        currentRec.read(buf, 0, buf.size)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        -1
                    }

                    if (read <= 0) {
                        zeroStreak++
                        if (zeroStreak >= zeroFrameWatchdogThreshold && reopenAttempts < 2) {
                            reopenAttempts++
                            zeroStreak = 0
                            currentListener?.onWatchdogReopen(reopenAttempts, "read_error_or_zero_streak")
                            runCatching { currentRec.stopAndRelease() }
                            val reopened = recorderFactory.open(profile, sampleRateHz, frameSamples)?.let(::wrapSingleRelease)
                            if (reopened == null) break
                            if (_pumpEpoch.get() != myPumpEpoch) {
                                runCatching { reopened.stopAndRelease() }
                                break
                            }
                            activeRecorder = reopened
                            currentRec = reopened
                            runCatching { currentRec.startRecording() }
                        } else {
                            delay(20L)
                        }
                        continue
                    }

                    if (_pumpEpoch.get() != myPumpEpoch) break

                    var allZero = true
                    for (i in 0 until read) {
                        if (buf[i].toInt() != 0) {
                            allZero = false
                            break
                        }
                    }
                    if (allZero) {
                        zeroStreak++
                        if (zeroStreak >= zeroFrameWatchdogThreshold) {
                            if (_isSilenced.compareAndSet(false, true)) {
                                currentListener?.onMicSilenced(true, "zero_frame_watchdog")
                            }
                            if (reopenAttempts < 2) {
                                reopenAttempts++
                                zeroStreak = 0
                                currentListener?.onWatchdogReopen(reopenAttempts, "120_zero_frames")
                                runCatching { currentRec.stopAndRelease() }
                                val reopened = recorderFactory.open(profile, sampleRateHz, frameSamples)?.let(::wrapSingleRelease)
                                if (reopened == null) break
                                if (_pumpEpoch.get() != myPumpEpoch) {
                                    runCatching { reopened.stopAndRelease() }
                                    break
                                }
                                activeRecorder = reopened
                                currentRec = reopened
                                runCatching { currentRec.startRecording() }
                                continue
                            }
                        }
                    } else {
                        zeroStreak = 0
                        if (_isSilenced.compareAndSet(true, false)) {
                            currentListener?.onMicSilenced(false, "audio_resumed")
                        }
                    }

                    val ttsNow = ttsSpeakingProvider?.invoke() ?: _ttsSpeaking.get()
                    val vadDecision = vadEngine.processFrame(
                        pcm16 = buf,
                        sampleCount = read,
                        ttsSpeaking = ttsNow,
                        musicActive = isExternalMediaPlaying()
                    )
                    when {
                        vadDecision.isSpeechOnset -> {
                            inSpeechSnrTracking = true
                            utterancePeakSnrDb = vadDecision.snrDb
                            lastSpeechSnrDb = vadDecision.snrDb
                        }
                        inSpeechSnrTracking -> {
                            if (vadDecision.snrDb > utterancePeakSnrDb) {
                                utterancePeakSnrDb = vadDecision.snrDb
                                lastSpeechSnrDb = utterancePeakSnrDb
                            }
                            if (vadDecision.isEndpoint || vadDecision.shouldInvalidateEarly) {
                                inSpeechSnrTracking = false
                            }
                        }
                    }

                    if (profile == AudioRoutingProfile.DUPLEX_AEC) {
                        when (echoTracker.observe(ttsNow, vadDecision.rmsDbfs, vadDecision.speechProb)) {
                            TtsEchoLeakTracker.Outcome.ECHO_LEAK_DETECTED -> {
                                scope.launch { reportEchoLeakDetected("auto_tts_rms_correlation") }
                            }
                            TtsEchoLeakTracker.Outcome.CLEAN_TTS_FINISHED -> {
                                resetEchoLeakCounter()
                            }
                            TtsEchoLeakTracker.Outcome.NONE -> Unit
                        }
                    } else if (_aecDemoted.get()) {
                        when (echoTracker.observe(ttsNow, vadDecision.rmsDbfs, vadDecision.speechProb)) {
                            TtsEchoLeakTracker.Outcome.CLEAN_TTS_FINISHED -> {
                                resetEchoLeakCounter()
                            }
                            TtsEchoLeakTracker.Outcome.ECHO_LEAK_DETECTED -> {
                                cleanUtterancesSinceDemotion.set(0)
                            }
                            TtsEchoLeakTracker.Outcome.NONE -> Unit
                        }
                    }

                    val consumerSnap = _consumerEpoch.get()
                    val listenerSnap = currentListener
                    val modeSnap = currentMode
                    if (listenerSnap != null && modeSnap != CaptureMode.IDLE_OFF && _pumpEpoch.get() == myPumpEpoch) {
                        listenerSnap.onFrame(
                            CaptureFrame(
                                sessionEpoch = consumerSnap,
                                mode = modeSnap,
                                profile = profile,
                                pcm16 = buf.copyOf(read),
                                sampleCount = read,
                                rmsDbfs = vadDecision.rmsDbfs,
                                zcr = vadDecision.zcr,
                                vad = vadDecision,
                                capturedAtMs = System.currentTimeMillis()
                            )
                        )
                    }
                }
            } finally {
                runCatching { currentRec.stopAndRelease() }
                if (activeRecorder === currentRec) {
                    activeRecorder = null
                }
                if (_pumpEpoch.get() == myPumpEpoch && currentMode == CaptureMode.IDLE_OFF) {
                    currentListener = null
                }
            }
        }
    }

    fun isApi34OrAbove(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
}
