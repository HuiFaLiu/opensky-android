package app.opensky.android.voice

import android.content.Context

/**
 * Lightweight no-op offline voice stub for the `cloudOnly` flavor (keeps cloud-only APK tiny).
 */
class NoOpEdgeOfflineVoiceEngine : EdgeOfflineVoiceEngine {
    override val backendName: String = "cloud_only_disabled"
    override val modelSpec: EdgeVoiceModelSpec = EdgeVoiceModelSpec(EdgeModelSourceType.UNAVAILABLE)
    override val isAvailable: Boolean = false

    override fun warmup(): Boolean = false

    override fun transcribeAndVerify(
        pcm16LeBytes: ByteArray,
        sampleRate: Int,
        isBargeIn: Boolean
    ): EdgeVoiceTranscriptionResult? = null

    override fun enrollOwnerVoice(pcm16LeBytes: ByteArray, sampleRate: Int): Boolean = false

    override fun resetOwnerVoiceprint(): Boolean = true

    override fun reloadOwnerVoiceprint() = Unit

    override fun diagnostics(): EdgeVoiceDiagnostics = EdgeVoiceDiagnostics(
        sourceType = EdgeModelSourceType.UNAVAILABLE,
        hasSenseVoice = false,
        hasCampplus = false,
        hasSileroVad = false,
        voiceprintCalibrated = false,
        voiceprintSampleCount = 0
    )

    override fun release() = Unit
}

object EdgeOfflineVoiceFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context? = null): EdgeOfflineVoiceEngine = NoOpEdgeOfflineVoiceEngine()
}
