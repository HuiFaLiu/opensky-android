package app.opensky.core

/**
 * Lifecycle status of an optional on-device model artifact under `filesDir/models/<id>/`.
 */
enum class OnDeviceModelStatus {
    MISSING,
    READY,
    CORRUPT,
    FALLBACK
}

/**
 * Pure-JVM descriptor for an optional on-device voice/intent model.
 *
 * [approxSizeBytes] is an approximate preflight estimate for disk-space checks.
 * [expectedSha256] stays `null` until a release artifact hash is pinned.
 */
data class OnDeviceModelSpec(
    val id: String,
    val fileName: String,
    val approxSizeBytes: Long,
    val expectedSha256: String? = null,
    val optional: Boolean = false
) {
    val relativePath: String
        get() = "$id/$fileName"

    companion object {
        val SILERO_VAD_V5 = OnDeviceModelSpec(
            id = "silero_vad_v5",
            fileName = "silero_vad.onnx",
            approxSizeBytes = 2L * 1024L * 1024L,
            expectedSha256 = null
        )

        val SHERPA_KWS_ZH_EN_3M = OnDeviceModelSpec(
            id = "sherpa_kws_zh_en_3m",
            fileName = "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            approxSizeBytes = 3L * 1024L * 1024L,
            expectedSha256 = null
        )

        val CAMPPLUS_SV_ZH_CN = OnDeviceModelSpec(
            id = "campplus_sv_zh_cn",
            fileName = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
            approxSizeBytes = 28L * 1024L * 1024L,
            expectedSha256 = null
        )

        val BGE_SMALL_ZH_INT8_INTENT = OnDeviceModelSpec(
            id = "bge_small_zh_int8_intent",
            fileName = "bge-small-zh-v1.5-int8.onnx",
            approxSizeBytes = 24L * 1024L * 1024L,
            expectedSha256 = null
        )

        /** Optional pluggable semantic turn detector (not included in [ALL] default list). */
        val SMART_TURN_V3_2_INT8 = OnDeviceModelSpec(
            id = "smart-turn-v3.2-int8",
            fileName = "smart-turn-v3.2-int8.onnx",
            approxSizeBytes = 8L * 1024L * 1024L,
            expectedSha256 = null,
            optional = true
        )

        val ALL: List<OnDeviceModelSpec> = listOf(
            SILERO_VAD_V5,
            SHERPA_KWS_ZH_EN_3M,
            CAMPPLUS_SV_ZH_CN,
            BGE_SMALL_ZH_INT8_INTENT
        )

        fun byId(id: String): OnDeviceModelSpec? = ALL.firstOrNull { it.id == id }
    }
}
