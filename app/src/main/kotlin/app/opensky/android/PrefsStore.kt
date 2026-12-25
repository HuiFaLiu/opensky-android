package app.opensky.android

import android.content.Context
import app.opensky.core.ApprovalMode
import app.opensky.core.DecodeProtocolMode
import app.opensky.core.PiiScrubber
import app.opensky.core.ProviderPreset
import app.opensky.core.SavedWorkflow
import app.opensky.core.IslandDisplayMode
import app.opensky.core.VoiceReplyMode
import org.json.JSONArray
import org.json.JSONObject

class PrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("opensky_prefs", Context.MODE_PRIVATE)

    init {
        migrateLegacyBranding()
    }

    private fun migrateLegacyBranding() {
        val savedWake = prefs.getString("wake_word", null)
        if (savedWake != null && savedWake.contains("浮光")) {
            prefs.edit().putString("wake_word", "Sora").apply()
        }
        val savedPref = prefs.getString("user_preferences", null)
        if (savedPref != null && savedPref.contains("浮光")) {
            prefs.edit().putString("user_preferences", savedPref.replace("浮光", "Sora")).apply()
        }
    }
    private val jsonLock = Any()

    var providerPreset: ProviderPreset
        get() = ProviderPreset.fromId(prefs.getString("provider_preset", ProviderPreset.GEMINI.id))
        set(value) = prefs.edit().putString("provider_preset", value.id).apply()

    var apiBaseUrl: String
        get() = prefs.getString("api_base_url", ProviderPreset.GEMINI.baseUrl) ?: ProviderPreset.GEMINI.baseUrl
        set(value) = prefs.edit().putString("api_base_url", value.trim()).apply()

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(value) = prefs.edit().putString("api_key", value.trim()).apply()

    var modelName: String
        get() = prefs.getString("model_name", ProviderPreset.GEMINI.defaultModel) ?: ProviderPreset.GEMINI.defaultModel
        set(value) = prefs.edit().putString("model_name", value.trim()).apply()

    var liveModelName: String
        get() = prefs.getString("live_model_name", ProviderPreset.GEMINI.defaultLiveModel)
            ?: ProviderPreset.GEMINI.defaultLiveModel
        set(value) = prefs.edit().putString("live_model_name", value.trim()).apply()

    var approvalMode: ApprovalMode
        get() = ApprovalMode.fromWire(prefs.getString("approval_mode", ApprovalMode.FULL_AUTO.wire))
        set(value) = prefs.edit().putString("approval_mode", value.wire).apply()

    var shareControlHints: Boolean
        get() = prefs.getBoolean("share_control_hints", true)
        set(value) = prefs.edit().putBoolean("share_control_hints", value).apply()

    /**
     * v2.3.0: Default ON for ultra-low latency & ~65% token reduction on routine GUI taps.
     * Adaptive thinking still auto-enables on stuck/error recovery turns!
     */
    var fastNoThinking: Boolean
        get() = prefs.getBoolean("fast_no_thinking", true)
        set(value) = prefs.edit().putBoolean("fast_no_thinking", value).apply()

    var cloudAsrEnabled: Boolean
        get() = prefs.getBoolean("cloud_asr_enabled", true)
        set(value) = prefs.edit().putBoolean("cloud_asr_enabled", value).apply()

    var voiceReplyMode: VoiceReplyMode
        get() = VoiceReplyMode.fromWire(prefs.getString("voice_reply_mode", VoiceReplyMode.OFF.wire))
        set(value) = prefs.edit()
            .putString("voice_reply_mode", value.wire)
            .putBoolean("tts_enabled", value != VoiceReplyMode.OFF)
            .apply()

    var ttsEnabled: Boolean
        get() = voiceReplyMode != VoiceReplyMode.OFF
        set(value) {
            voiceReplyMode = if (value) VoiceReplyMode.ALWAYS else VoiceReplyMode.OFF
        }

    var showNumbersOnStart: Boolean
        get() = prefs.getBoolean("show_numbers", false)
        set(value) = prefs.edit().putBoolean("show_numbers", value).apply()

    var autoListen: Boolean
        get() = prefs.getBoolean("auto_listen", false)
        set(value) = prefs.edit().putBoolean("auto_listen", value).apply()

    /**
     * Low-token Always-Ready standby voice mode: local RMS VAD stays at 0 tokens while silent,
     * only transcribing short speech bursts that include the wake word (or within 10s post-task follow-up).
     */
    var alwaysReadyVoice: Boolean
        get() = prefs.getBoolean("always_ready_voice", false)
        set(value) = prefs.edit().putBoolean("always_ready_voice", value).apply()

    var wakeWord: String
        get() = (prefs.getString("wake_word", "Sora") ?: "Sora").ifBlank { "Sora" }
        set(value) = prefs.edit().putString("wake_word", value.trim().ifBlank { "Sora" }).apply()

    var ambientGlowEnabled: Boolean
        get() = prefs.getBoolean("ambient_glow_enabled", true)
        set(v) = prefs.edit().putBoolean("ambient_glow_enabled", v).apply()

    var hyperIslandEnabled: Boolean
        get() = prefs.getBoolean("hyper_island_enabled", true)
        set(value) = prefs.edit().putBoolean("hyper_island_enabled", value).apply()

    var userPreferences: String
        get() = prefs.getString("user_preferences", "") ?: ""
        set(value) = prefs.edit().putString("user_preferences", PiiScrubber.redactForLog(value.trim())).apply()

    var islandDisplayMode: IslandDisplayMode
        get() = IslandDisplayMode.fromWire(prefs.getString("island_display_mode", IslandDisplayMode.AUTO.wire))
        set(value) = prefs.edit().putString("island_display_mode", value.wire).apply()

    var islandOffsetX: Int
        get() = prefs.getInt("island_offset_x", 0).coerceIn(-120, 120)
        set(value) = prefs.edit().putInt("island_offset_x", value.coerceIn(-120, 120)).apply()

    var islandOffsetY: Int
        get() = prefs.getInt("island_offset_y", 0).coerceIn(-60, 120)
        set(value) = prefs.edit().putInt("island_offset_y", value.coerceIn(-60, 120)).apply()

    var somVisualEnabled: Boolean
        get() = prefs.getBoolean("som_visual_enabled", true)
        set(value) = prefs.edit().putBoolean("som_visual_enabled", value).apply()

    var maxAgentTurns: Int
        get() = prefs.getInt("max_agent_turns", 40).coerceIn(5, 100)
        set(value) = prefs.edit().putInt("max_agent_turns", value.coerceIn(5, 100)).apply()

    fun applyPreset(preset: ProviderPreset) {
        prefs.edit().apply {
            putString("provider_preset", preset.id)
            putString("api_base_url", preset.baseUrl.trim())
            putString("model_name", preset.defaultModel.trim())
            if (preset.defaultLiveModel.isNotEmpty()) {
                putString("live_model_name", preset.defaultLiveModel.trim())
            }
        }.apply()
    }

    fun getWorkflows(): List<SavedWorkflow> = synchronized(jsonLock) {
        val raw = prefs.getString("saved_workflows_json", null)
        if (raw == null) {
            val defaults = listOf(
                SavedWorkflow(
                    name = "查蓝牙设置",
                    commands = listOf("打开 设置", "等待", "点击 蓝牙"),
                    description = "快速进入系统蓝牙设置页"
                ),
                SavedWorkflow(
                    name = "显示屏幕编号",
                    commands = listOf("显示编号"),
                    description = "叠加当前界面可点击控件编号"
                )
            )
            saveWorkflows(defaults)
            return defaults
        }
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = obj.optString("name", "").trim()
                val desc = obj.optString("description", "")
                val stepsArr = obj.optJSONArray("commands") ?: JSONArray()
                val cmds = (0 until stepsArr.length()).mapNotNull { j ->
                    stepsArr.optString(j, "").trim().takeIf { it.isNotEmpty() }
                }
                if (name.isNotEmpty() && cmds.isNotEmpty()) SavedWorkflow(name, cmds, desc) else null
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun getCommandHistory(): List<String> = synchronized(jsonLock) {
        val raw = prefs.getString("command_history_json", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it, "").trim().takeIf { s -> s.isNotEmpty() } }
        }.getOrDefault(emptyList())
    }

    fun recordCommandHistory(command: String, maxSize: Int = 12) = synchronized(jsonLock) {
        val clean = PiiScrubber.redactForLog(command.trim())
        if (clean.isEmpty()) return
        val updated = (listOf(clean) + getCommandHistory().filterNot { it.equals(clean, ignoreCase = true) })
            .take(maxSize.coerceAtLeast(1))
        val arr = JSONArray()
        updated.forEach { arr.put(it) }
        prefs.edit().putString("command_history_json", arr.toString()).apply()
    }

    fun clearCommandHistory() = synchronized(jsonLock) {
        prefs.edit().remove("command_history_json").apply()
    }

    fun saveWorkflows(list: List<SavedWorkflow>) = synchronized(jsonLock) {
        val arr = JSONArray()
        list.forEach { wf ->
            val steps = JSONArray()
            wf.commands.forEach { steps.put(it) }
            arr.put(
                JSONObject()
                    .put("name", wf.name)
                    .put("description", wf.description)
                    .put("commands", steps)
            )
        }
        prefs.edit().putString("saved_workflows_json", arr.toString()).apply()
    }

    fun upsertWorkflow(wf: SavedWorkflow) = synchronized(jsonLock) {
        val current = getWorkflows().filterNot { it.name.equals(wf.name, ignoreCase = true) } + wf
        saveWorkflows(current)
    }

    fun deleteWorkflow(name: String): Boolean = synchronized(jsonLock) {
        val current = getWorkflows()
        val next = current.filterNot { it.name.equals(name, ignoreCase = true) }
        if (next.size == current.size) return false
        saveWorkflows(next)
        return true
    }

    var aecFallbackToMediaSafe: Boolean
        get() = prefs.getBoolean("aec_fallback_media_safe", false)
        set(value) = prefs.edit().putBoolean("aec_fallback_media_safe", value).apply()

    var thumbHandleSide: String
        get() = prefs.getString("thumb_handle_side", "RIGHT") ?: "RIGHT"
        set(value) = prefs.edit().putString("thumb_handle_side", value).apply()

    var thumbHandleYRatio: Float
        get() = prefs.getFloat("thumb_handle_y_ratio", 0.65f).coerceIn(0.2f, 0.85f)
        set(value) = prefs.edit().putFloat("thumb_handle_y_ratio", value.coerceIn(0.2f, 0.85f)).apply()

    var humanFirstEnabled: Boolean
        get() = prefs.getBoolean("human_first_enabled", true)
        set(value) = prefs.edit().putBoolean("human_first_enabled", value).apply()

    var yieldSensitivity: Float
        get() = prefs.getFloat("yield_sensitivity", 0.6f).coerceIn(0.2f, 1.0f)
        set(value) = prefs.edit().putFloat("yield_sensitivity", value.coerceIn(0.2f, 1.0f)).apply()

    var backgroundAutoSuspendSec: Int
        get() = prefs.getInt("bg_auto_suspend_sec", 120).coerceIn(30, 600)
        set(value) = prefs.edit().putInt("bg_auto_suspend_sec", value.coerceIn(30, 600)).apply()

    var privacyDenylistPackages: Set<String>
        get() = prefs.getStringSet("privacy_denylist_pkgs", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("privacy_denylist_pkgs", HashSet(value)).apply()

    var asrTransportMode: String
        get() = prefs.getString("asr_transport_mode", "STREAMING_WS") ?: "STREAMING_WS"
        set(value) = prefs.edit().putString("asr_transport_mode", value).apply()

    var mcpServersJson: String
        get() = prefs.getString("mcp_servers_json", "[]") ?: "[]"
        set(value) = prefs.edit().putString("mcp_servers_json", value.trim()).apply()

    var shizukuBackendEnabled: Boolean
        get() = prefs.getBoolean("shizuku_backend_enabled", false)
        set(value) = prefs.edit().putBoolean("shizuku_backend_enabled", value).apply()

    var decodeProtocolMode: String
        get() = parseDecodeProtocolMode(prefs.getString(KEY_DECODE_PROTOCOL_MODE, "FAST_JSON")).name
        set(value) = prefs.edit()
            .putString(KEY_DECODE_PROTOCOL_MODE, parseDecodeProtocolMode(value).name)
            .apply()

    var enableVDroidShortCoder: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_VDROID_SHORT_CODER, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLE_VDROID_SHORT_CODER, value).apply()

    var experimentalWeakNetHttp3Enabled: Boolean
        get() = prefs.getBoolean(KEY_EXPERIMENTAL_WEAK_NET_HTTP3_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_EXPERIMENTAL_WEAK_NET_HTTP3_ENABLED, value).apply()

    var experimentalShizukuBackendEnabled: Boolean
        get() = prefs.getBoolean(KEY_EXPERIMENTAL_SHIZUKU_BACKEND_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_EXPERIMENTAL_SHIZUKU_BACKEND_ENABLED, value).apply()

    var onDemandOfflineAsrPackEnabled: Boolean
        get() = prefs.getBoolean(KEY_ON_DEMAND_OFFLINE_ASR_PACK_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ON_DEMAND_OFFLINE_ASR_PACK_ENABLED, value).apply()

    companion object {
        const val KEY_DECODE_PROTOCOL_MODE = "decode_protocol_mode"
        const val KEY_ENABLE_VDROID_SHORT_CODER = "enable_vdroid_short_coder"
        const val KEY_EXPERIMENTAL_WEAK_NET_HTTP3_ENABLED = "experimental_weak_net_http3_enabled"
        const val KEY_EXPERIMENTAL_SHIZUKU_BACKEND_ENABLED = "experimental_shizuku_backend_enabled"
        const val KEY_ON_DEMAND_OFFLINE_ASR_PACK_ENABLED = "on_demand_offline_asr_pack_enabled"

        fun parseDecodeProtocolMode(raw: String?): DecodeProtocolMode =
            DecodeProtocolMode.entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: DecodeProtocolMode.FAST_JSON

        fun resolveOfflineAsrPackDir(externalFilesDir: java.io.File?): java.io.File? =
            externalFilesDir?.let { java.io.File(it, "sora_models/offline_asr") }
    }
}
