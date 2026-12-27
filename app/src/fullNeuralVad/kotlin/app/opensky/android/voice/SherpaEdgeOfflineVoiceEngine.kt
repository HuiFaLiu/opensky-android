package app.opensky.android.voice

import android.content.Context
import android.content.res.AssetManager
import android.os.SystemClock
import app.opensky.android.PrefsStore
import app.opensky.core.AdaptiveVoiceprintGate
import app.opensky.core.AsrTextPostProcessor
import app.opensky.core.VoiceprintZone
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real on-device edge voice engine for the `fullNeuralVad` flavor powered by `sherpa-onnx`:
 * - ASR: `SenseVoice-Small int8` (zh/en/ja/ko/yue + ITN + AED tags)
 * - Voiceprint: `3D-Speaker CAM++` (`3dspeaker_campplus.onnx`) -> [AdaptiveVoiceprintGate]
 * - Post-processing: [AsrTextPostProcessor] (AED noise filter, hallucination drop, tech homophones)
 *
 * Model lookup precedence:
 * 1. External override directory (`PrefsStore.resolveOfflineAsrPackDir(...)`) if user placed updated models.
 * 2. Bundled APK assets under `assets/sora_edge_voice/` (loaded directly via `AssetManager`, zero extra copy).
 *
 * Completely safe on JVM unit tests or unsupported ABIs: any `UnsatisfiedLinkError` / init failure
 * degrades cleanly to `isAvailable = false` with zero crash.
 */
class SherpaEdgeOfflineVoiceEngine(
    private val context: Context?,
    private val voiceprintGate: AdaptiveVoiceprintGate = AdaptiveVoiceprintGate(),
    private val numAsrThreads: Int = 4,
    private val numSpeakerThreads: Int = 2
) : EdgeOfflineVoiceEngine {

    private val released = AtomicBoolean(false)
    private val initAttempted = AtomicBoolean(false)
    private val profileFile: File? = EdgeVoiceProfileStore.defaultProfileFile(context?.filesDir)

    @Volatile private var recognizer: OfflineRecognizer? = null
    @Volatile private var speakerExtractor: SpeakerEmbeddingExtractor? = null
    @Volatile private var nativeInitialized: Boolean = false

    override val modelSpec: EdgeVoiceModelSpec = discoverModelSpec(context)

    override val backendName: String
        get() = when {
            nativeInitialized && speakerExtractor != null -> "sherpa_onnx_sensevoice_int8+campplus"
            nativeInitialized -> "sherpa_onnx_sensevoice_int8"
            modelSpec.hasAsr -> "sherpa_onnx_pending_init"
            else -> "sherpa_onnx_unavailable"
        }

    override val isAvailable: Boolean
        get() = !released.get() && modelSpec.hasAsr && (!initAttempted.get() || nativeInitialized)

    init {
        restorePersistedVoiceprint()
    }

    @Synchronized
    override fun warmup(): Boolean {
        if (released.get() || !modelSpec.hasAsr) return false
        if (nativeInitialized && recognizer != null) return true
        if (initAttempted.get()) return nativeInitialized
        initAttempted.set(true)

        val assetManager: AssetManager? = when (modelSpec.sourceType) {
            EdgeModelSourceType.BUNDLED_ASSETS -> context?.assets
            EdgeModelSourceType.EXTERNAL_OVERRIDE -> null
            EdgeModelSourceType.UNAVAILABLE -> return false
        }

        val rec = runCatching {
            val senseVoiceCfg = OfflineSenseVoiceModelConfig(
                model = modelSpec.senseVoiceModelPath,
                language = "zh",
                useInverseTextNormalization = true
            )
            val modelCfg = OfflineModelConfig(
                senseVoice = senseVoiceCfg,
                tokens = modelSpec.senseVoiceTokensPath,
                numThreads = numAsrThreads.coerceIn(1, 4),
                debug = false,
                provider = "cpu"
            )
            val recCfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = modelCfg,
                decodingMethod = "greedy_search"
            )
            OfflineRecognizer(assetManager = assetManager, config = recCfg)
        }.getOrNull()

        if (rec == null) {
            nativeInitialized = false
            return false
        }
        recognizer = rec

        if (modelSpec.hasSpeakerEmbedding) {
            speakerExtractor = runCatching {
                val spkCfg = SpeakerEmbeddingExtractorConfig(
                    model = modelSpec.speakerModelPath,
                    numThreads = numSpeakerThreads.coerceIn(1, 2),
                    debug = false,
                    provider = "cpu"
                )
                SpeakerEmbeddingExtractor(assetManager = assetManager, config = spkCfg)
            }.getOrNull()
        }

        nativeInitialized = true
        return true
    }

    @Synchronized
    override fun transcribeAndVerify(
        pcm16LeBytes: ByteArray,
        sampleRate: Int,
        isBargeIn: Boolean
    ): EdgeVoiceTranscriptionResult? {
        if (released.get() || pcm16LeBytes.size < MIN_PCM_BYTES) return null
        if (!warmup()) return null
        val rec = recognizer ?: return null

        val startMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(System.currentTimeMillis())
        val samples = EdgeVoiceAudioUtil.pcm16LeToFloatArray(pcm16LeBytes)
        if (samples.isEmpty()) return null

        val rawText = runCatching {
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                rec.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        }.getOrNull() ?: return null

        val processed = AsrTextPostProcessor.process(rawText)
        val elapsedMs = (runCatching { SystemClock.elapsedRealtime() }.getOrDefault(System.currentTimeMillis()) - startMs)
            .coerceAtLeast(0L)

        if (processed.shouldDrop || processed.cleanText.isBlank()) {
            return EdgeVoiceTranscriptionResult(
                rawText = rawText,
                cleanText = "",
                shouldDrop = true,
                dropReason = processed.dropReason.ifBlank { "empty_after_postprocess" },
                detectedAedTags = processed.detectedAedTags,
                homophoneApplied = processed.homophoneApplied,
                voiceprintVerdict = null,
                inferenceMs = elapsedMs,
                backend = backendName
            )
        }

        // Run optional CAM++ voiceprint gate when audio >= 0.4s
        val verdict = if (samples.size >= MIN_SPEAKER_SAMPLES) {
            val embedding = extractEmbeddingLocked(samples, sampleRate)
            if (embedding != null && embedding.isNotEmpty()) {
                val v = voiceprintGate.evaluate(embedding)
                if (v.zone == VoiceprintZone.UNCALIBRATED && !isBargeIn) {
                    if (voiceprintGate.enrollVerifiedCommand(embedding)) {
                        persistVoiceprintSnapshot()
                    }
                } else if (v.zone == VoiceprintZone.OWNER) {
                    persistVoiceprintSnapshot()
                }
                v
            } else {
                null
            }
        } else {
            null
        }

        if (verdict != null && !verdict.allowExecute) {
            return EdgeVoiceTranscriptionResult(
                rawText = rawText,
                cleanText = "",
                shouldDrop = true,
                dropReason = "voiceprint_${verdict.zone.name.lowercase()}",
                detectedAedTags = processed.detectedAedTags,
                homophoneApplied = processed.homophoneApplied,
                voiceprintVerdict = verdict,
                inferenceMs = elapsedMs,
                backend = backendName
            )
        }

        return EdgeVoiceTranscriptionResult(
            rawText = rawText,
            cleanText = processed.cleanText,
            shouldDrop = false,
            dropReason = "",
            detectedAedTags = processed.detectedAedTags,
            homophoneApplied = processed.homophoneApplied,
            voiceprintVerdict = verdict,
            inferenceMs = elapsedMs,
            backend = backendName
        )
    }

    @Synchronized
    override fun enrollOwnerVoice(pcm16LeBytes: ByteArray, sampleRate: Int): Boolean {
        if (released.get() || pcm16LeBytes.size < MIN_PCM_BYTES) return false
        if (!warmup()) return false
        val samples = EdgeVoiceAudioUtil.pcm16LeToFloatArray(pcm16LeBytes)
        if (samples.size < MIN_SPEAKER_SAMPLES) return false
        val embedding = extractEmbeddingLocked(samples, sampleRate) ?: return false
        val ok = voiceprintGate.enrollVerifiedCommand(embedding)
        if (ok) persistVoiceprintSnapshot()
        return ok
    }

    @Synchronized
    override fun resetOwnerVoiceprint(): Boolean {
        voiceprintGate.reset()
        return if (profileFile != null) EdgeVoiceProfileStore.clear(profileFile) else true
    }

    @Synchronized
    override fun reloadOwnerVoiceprint() {
        voiceprintGate.reset()
        restorePersistedVoiceprint()
    }

    @Synchronized
    override fun diagnostics(): EdgeVoiceDiagnostics {
        val persisted = profileFile?.let { EdgeVoiceProfileStore.load(it) }
        val calibrated = voiceprintGate.isCalibrated() ||
            (persisted != null && persisted.sampleCount >= AdaptiveVoiceprintGate.MIN_CALIBRATION_SAMPLES)
        val samples = persisted?.sampleCount ?: if (voiceprintGate.isCalibrated()) AdaptiveVoiceprintGate.MIN_CALIBRATION_SAMPLES else 0
        return EdgeVoiceDiagnostics(
            sourceType = modelSpec.sourceType,
            hasSenseVoice = modelSpec.hasAsr,
            hasCampplus = modelSpec.hasSpeakerEmbedding,
            hasSileroVad = modelSpec.hasSileroVad,
            voiceprintCalibrated = calibrated,
            voiceprintSampleCount = samples
        )
    }

    @Synchronized
    override fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { recognizer?.release() }
        runCatching { speakerExtractor?.release() }
        recognizer = null
        speakerExtractor = null
        nativeInitialized = false
    }

    private fun extractEmbeddingLocked(samples: FloatArray, sampleRate: Int): FloatArray? {
        val extractor = speakerExtractor ?: return null
        return runCatching {
            val stream = extractor.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                stream.inputFinished()
                if (extractor.isReady(stream)) {
                    extractor.compute(stream)
                } else {
                    null
                }
            } finally {
                stream.release()
            }
        }.getOrNull()
    }

    private fun restorePersistedVoiceprint() {
        val file = profileFile ?: return
        val persisted = EdgeVoiceProfileStore.load(file) ?: return
        voiceprintGate.importProfile(persisted.embedding, persisted.sampleCount)
    }

    private fun persistVoiceprintSnapshot() {
        val file = profileFile ?: return
        val profile = voiceprintGate.exportProfile() ?: return
        val count = if (voiceprintGate.isCalibrated()) AdaptiveVoiceprintGate.MIN_CALIBRATION_SAMPLES else 1
        EdgeVoiceProfileStore.save(file, count, profile)
    }

    companion object {
        private const val PROFILE_FILENAME = "sora_owner_voiceprint.bin"
        private const val MIN_PCM_BYTES = 3_200        // 100ms @ 16kHz PCM16
        private const val MIN_SPEAKER_SAMPLES = 6_400  // 400ms @ 16kHz

        fun discoverModelSpec(context: Context?): EdgeVoiceModelSpec {
            if (context == null) return EdgeVoiceModelSpec(EdgeModelSourceType.UNAVAILABLE)

            // 1. Prefer user-placed external override directory if present
            val externalDir = runCatching {
                PrefsStore.resolveOfflineAsrPackDir(context.getExternalFilesDir(null))
            }.getOrNull()
            EdgeVoiceAudioUtil.resolveExternalModelSpec(externalDir)?.let { return it }

            // 2. Fallback to bundled APK assets (`assets/sora_edge_voice/...`)
            val hasAsset: (String) -> Boolean = { path ->
                runCatching { context.assets.open(path).use { true } }.getOrDefault(false)
            }
            val hasSvModel = hasAsset(EdgeVoiceAudioUtil.ASSET_SENSE_VOICE_MODEL)
            val hasSvTokens = hasAsset(EdgeVoiceAudioUtil.ASSET_SENSE_VOICE_TOKENS)
            if (!hasSvModel || !hasSvTokens) {
                return EdgeVoiceModelSpec(EdgeModelSourceType.UNAVAILABLE)
            }
            val hasSpeaker = hasAsset(EdgeVoiceAudioUtil.ASSET_SPEAKER_CAMPPLUS)
            val hasVad = hasAsset(EdgeVoiceAudioUtil.ASSET_SILERO_VAD)
            return EdgeVoiceModelSpec(
                sourceType = EdgeModelSourceType.BUNDLED_ASSETS,
                senseVoiceModelPath = EdgeVoiceAudioUtil.ASSET_SENSE_VOICE_MODEL,
                senseVoiceTokensPath = EdgeVoiceAudioUtil.ASSET_SENSE_VOICE_TOKENS,
                speakerModelPath = if (hasSpeaker) EdgeVoiceAudioUtil.ASSET_SPEAKER_CAMPPLUS else "",
                sileroVadPath = if (hasVad) EdgeVoiceAudioUtil.ASSET_SILERO_VAD else ""
            )
        }
    }
}

object EdgeOfflineVoiceFactory {
    fun create(context: Context? = null): EdgeOfflineVoiceEngine =
        SherpaEdgeOfflineVoiceEngine(context)
}
