package app.opensky.android.voice

import app.opensky.core.VoiceprintVerdict
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

enum class EdgeModelSourceType {
    EXTERNAL_OVERRIDE,
    BUNDLED_ASSETS,
    UNAVAILABLE
}

data class EdgeVoiceModelSpec(
    val sourceType: EdgeModelSourceType,
    val senseVoiceModelPath: String = "",
    val senseVoiceTokensPath: String = "",
    val speakerModelPath: String = "",
    val sileroVadPath: String = ""
) {
    val hasAsr: Boolean
        get() = sourceType != EdgeModelSourceType.UNAVAILABLE &&
            senseVoiceModelPath.isNotBlank() &&
            senseVoiceTokensPath.isNotBlank()

    val hasSpeakerEmbedding: Boolean
        get() = sourceType != EdgeModelSourceType.UNAVAILABLE &&
            speakerModelPath.isNotBlank()

    val hasSileroVad: Boolean
        get() = sourceType != EdgeModelSourceType.UNAVAILABLE &&
            sileroVadPath.isNotBlank()
}

data class EdgeVoiceDiagnostics(
    val sourceType: EdgeModelSourceType,
    val hasSenseVoice: Boolean,
    val hasCampplus: Boolean,
    val hasSileroVad: Boolean,
    val voiceprintCalibrated: Boolean,
    val voiceprintSampleCount: Int
) {
    fun formatStatusLabelZh(): String = when {
        hasSenseVoice && hasCampplus && hasSileroVad ->
            "端侧就绪 · SenseVoice int8 + CAM++ + Silero VAD"
        hasSenseVoice && hasSileroVad ->
            "端侧就绪 · SenseVoice int8 + Silero VAD"
        hasSenseVoice ->
            "端侧就绪 · SenseVoice int8"
        else ->
            "仅云端模式（未检测到端侧模型）"
    }
}

data class EdgeVoiceTranscriptionResult(
    val rawText: String,
    val cleanText: String,
    val shouldDrop: Boolean,
    val dropReason: String = "",
    val detectedAedTags: List<String> = emptyList(),
    val homophoneApplied: Boolean = false,
    val voiceprintVerdict: VoiceprintVerdict? = null,
    val inferenceMs: Long = 0L,
    val backend: String = "sherpa_onnx_sensevoice_int8"
)

interface EdgeOfflineVoiceEngine {
    val backendName: String
    val modelSpec: EdgeVoiceModelSpec
    val isAvailable: Boolean

    /**
     * Eagerly initializes native ONNX sessions (SenseVoice + CAM++). Safe to call on IO thread.
     * Returns true if at least SenseVoice ASR is ready.
     */
    fun warmup(): Boolean

    /**
     * Runs on-device SenseVoice-Small int8 ASR -> [app.opensky.core.AsrTextPostProcessor] ->
     * optional CAM++ speaker embedding + [app.opensky.core.AdaptiveVoiceprintGate].
     *
     * Returns `null` when offline models or native runtime are unavailable (caller should fall back).
     */
    fun transcribeAndVerify(
        pcm16LeBytes: ByteArray,
        sampleRate: Int = 16_000,
        isBargeIn: Boolean = false
    ): EdgeVoiceTranscriptionResult?

    /**
     * Explicitly enrolls an owner voiceprint sample from a verified user command.
     */
    fun enrollOwnerVoice(
        pcm16LeBytes: ByteArray,
        sampleRate: Int = 16_000
    ): Boolean

    /**
     * Clears the persisted owner voiceprint file and resets the in-memory voiceprint gate.
     */
    fun resetOwnerVoiceprint(): Boolean

    /**
     * Reloads the in-memory voiceprint gate from disk (e.g. after Settings reset).
     */
    fun reloadOwnerVoiceprint()

    /**
     * Returns a lightweight diagnostics snapshot suitable for Settings UI display.
     */
    fun diagnostics(): EdgeVoiceDiagnostics

    fun release()
}

data class PersistedVoiceprintProfile(
    val sampleCount: Int,
    val embedding: FloatArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersistedVoiceprintProfile) return false
        return sampleCount == other.sampleCount && embedding.contentEquals(other.embedding)
    }

    override fun hashCode(): Int = 31 * sampleCount + embedding.contentHashCode()
}

/**
 * Pure JVM-safe binary store for the owner's L2-normalized CAM++ speaker embedding profile.
 */
object EdgeVoiceProfileStore {
    const val PROFILE_FILENAME = "sora_owner_voiceprint.bin"
    private const val MAGIC = 0x534F5256 // "SORV"
    private const val VERSION = 1
    private const val MAX_DIM = 4096

    fun defaultProfileFile(filesDir: File?): File? =
        filesDir?.let { File(it, PROFILE_FILENAME) }

    fun save(file: File, sampleCount: Int, embedding: FloatArray): Boolean {
        if (sampleCount <= 0 || embedding.isEmpty() || embedding.size > MAX_DIM) return false
        return runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            DataOutputStream(FileOutputStream(tmp).buffered()).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeInt(sampleCount)
                out.writeInt(embedding.size)
                for (v in embedding) {
                    out.writeFloat(if (v.isFinite()) v else 0f)
                }
            }
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.getOrDefault(false)
    }

    fun load(file: File): PersistedVoiceprintProfile? {
        if (!file.isFile || file.length() < 16L) return null
        return runCatching {
            DataInputStream(FileInputStream(file).buffered()).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                if (magic != MAGIC || version != VERSION) return null
                val sampleCount = input.readInt()
                val dim = input.readInt()
                if (sampleCount <= 0 || dim <= 0 || dim > MAX_DIM) return null
                val vec = FloatArray(dim) { input.readFloat() }
                if (vec.any { !it.isFinite() }) return null
                PersistedVoiceprintProfile(sampleCount = sampleCount, embedding = vec)
            }
        }.getOrNull()
    }

    fun clear(file: File?): Boolean {
        if (file == null) return false
        return runCatching {
            if (!file.exists()) true else file.delete()
        }.getOrDefault(false)
    }
}

/**
 * Pure PCM16 little-endian -> normalized [-1, 1] Float32 converter & model path resolver.
 */
object EdgeVoiceAudioUtil {
    const val ASSET_ROOT = "sora_edge_voice"
    const val ASSET_SILERO_VAD = "$ASSET_ROOT/silero_vad.onnx"
    const val ASSET_SENSE_VOICE_MODEL = "$ASSET_ROOT/sense-voice-int8/model.int8.onnx"
    const val ASSET_SENSE_VOICE_TOKENS = "$ASSET_ROOT/sense-voice-int8/tokens.txt"
    const val ASSET_SPEAKER_CAMPPLUS = "$ASSET_ROOT/3dspeaker_campplus.onnx"

    fun pcm16LeToFloatArray(pcm16LeBytes: ByteArray): FloatArray {
        val sampleCount = pcm16LeBytes.size / 2
        if (sampleCount <= 0) return FloatArray(0)
        val out = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = pcm16LeBytes[i * 2].toInt() and 0xFF
            val hi = pcm16LeBytes[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            out[i] = (sample / 32768.0f).coerceIn(-1.0f, 1.0f)
        }
        return out
    }

    fun resolveExternalModelSpec(externalPackDir: File?): EdgeVoiceModelSpec? {
        if (externalPackDir == null || !externalPackDir.isDirectory) return null
        val svModel = File(externalPackDir, "sense-voice-int8/model.int8.onnx")
        val svTokens = File(externalPackDir, "sense-voice-int8/tokens.txt")
        if (!svModel.isFile || !svTokens.isFile) return null
        val speaker = File(externalPackDir, "3dspeaker_campplus.onnx")
        val vad = File(externalPackDir, "silero_vad.onnx")
        return EdgeVoiceModelSpec(
            sourceType = EdgeModelSourceType.EXTERNAL_OVERRIDE,
            senseVoiceModelPath = svModel.absolutePath,
            senseVoiceTokensPath = svTokens.absolutePath,
            speakerModelPath = if (speaker.isFile) speaker.absolutePath else "",
            sileroVadPath = if (vad.isFile) vad.absolutePath else ""
        )
    }
}
