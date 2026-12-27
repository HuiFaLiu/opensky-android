package app.opensky.android.ui

import android.content.Context
import android.content.Intent
import app.opensky.android.OverlayService
import app.opensky.android.PrefsStore
import app.opensky.android.VisionAiClient
import app.opensky.android.memory.MemoryStore
import app.opensky.android.voice.EdgeOfflineVoiceFactory
import app.opensky.android.voice.EdgeVoiceProfileStore
import app.opensky.core.ApprovalMode
import app.opensky.core.MemoryFact
import app.opensky.core.ProviderPreset
import app.opensky.core.SavedWorkflow
import app.opensky.core.VoiceReplyMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(
    val selectedPreset: ProviderPreset = ProviderPreset.GEMINI,
    val apiBaseUrl: String = "",
    val apiKey: String = "",
    val modelName: String = "",
    val liveModelName: String = "",
    val approvalMode: ApprovalMode = ApprovalMode.FULL_AUTO,
    val voiceReplyMode: VoiceReplyMode = VoiceReplyMode.VOICE_INPUT_ONLY,
    val cloudAsrEnabled: Boolean = true,
    val edgeOfflineAsrPreferred: Boolean = false,
    val edgeVoiceModelReady: Boolean = false,
    val edgeVoiceStatusLabel: String = "",
    val voiceprintCalibrated: Boolean = false,
    val voiceprintSampleCount: Int = 0,
    val alwaysReadyVoice: Boolean = false,
    val wakeWord: String = "Sora",
    val ambientGlowEnabled: Boolean = true,
    val hyperIslandEnabled: Boolean = true,
    val somVisualEnabled: Boolean = true,
    val maxAgentTurns: Int = 40,
    val userPreferences: String = "",
    val humanFirstEnabled: Boolean = true,
    val backgroundAutoSuspendSec: Int = 120,
    val privacyDenylistPackages: Set<String> = emptySet(),
    val thumbHandleSide: String = "RIGHT",
    val islandOffsetX: Int = 0,
    val islandOffsetY: Int = 0,
    val mcpServersJson: String = "[]",
    val shizukuBackendEnabled: Boolean = false,
    val aecFallbackToMediaSafe: Boolean = false,
    val workflows: List<SavedWorkflow> = emptyList(),
    val commandHistory: List<String> = emptyList(),
    val memoryFacts: List<MemoryFact> = emptyList(),
    val exportedMemoryTitle: String? = null,
    val exportedMemoryPreview: String? = null,
    val connectionStatus: String = "",
    val testingConnection: Boolean = false
) {
    override fun toString(): String =
        "MainUiState(preset=$selectedPreset, model=$modelName, apiKey=${if (apiKey.isBlank()) "<empty>" else "<redacted:${apiKey.length}>"}, " +
            "approval=$approvalMode, voiceReply=$voiceReplyMode, maxTurns=$maxAgentTurns, shizuku=$shizukuBackendEnabled, " +
            "userPreferences=<redacted:${userPreferences.length}>, mcpServers=<redacted:${mcpServersJson.length}>)"
}

/**
 * Instant-apply + 200ms debounced sync ViewModel (v3.0 M4).
 * Eliminates the redundant "保存并同步到 Sora" button and duplicate `ModelPreset` (reuses `:core/ProviderPreset`).
 */
@OptIn(FlowPreview::class)
class MainSettingsViewModel(private val appContext: Context) {
    val prefs = PrefsStore(appContext)
    private val memoryStore = MemoryStore.shared(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val memoryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)

    private val _uiState = MutableStateFlow(loadFromPrefs())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        memoryScope.launch {
            memoryStore.activeFactsFlow.collect { facts ->
                _uiState.update { it.copy(memoryFacts = facts) }
            }
        }
        scope.launch {
            syncEvents.debounce(200L).collect { action ->
                if (OverlayService.isRunning) {
                    runCatching {
                        appContext.startService(Intent(appContext, OverlayService::class.java).setAction(action))
                    }
                }
            }
        }
    }

    private fun loadFromPrefs(): MainUiState = MainUiState(
        selectedPreset = prefs.providerPreset,
        apiBaseUrl = prefs.apiBaseUrl,
        apiKey = prefs.apiKey,
        modelName = prefs.modelName,
        liveModelName = prefs.liveModelName,
        approvalMode = prefs.approvalMode,
        voiceReplyMode = prefs.voiceReplyMode,
        cloudAsrEnabled = prefs.cloudAsrEnabled,
        edgeOfflineAsrPreferred = prefs.onDemandOfflineAsrPackEnabled,
        edgeVoiceModelReady = probeEdgeVoiceDiagnostics().hasSenseVoice,
        edgeVoiceStatusLabel = probeEdgeVoiceDiagnostics().formatStatusLabelZh(),
        voiceprintCalibrated = probeEdgeVoiceDiagnostics().voiceprintCalibrated,
        voiceprintSampleCount = probeEdgeVoiceDiagnostics().voiceprintSampleCount,
        alwaysReadyVoice = prefs.alwaysReadyVoice,
        wakeWord = prefs.wakeWord,
        ambientGlowEnabled = prefs.ambientGlowEnabled,
        hyperIslandEnabled = prefs.hyperIslandEnabled,
        somVisualEnabled = prefs.somVisualEnabled,
        maxAgentTurns = prefs.maxAgentTurns,
        userPreferences = prefs.userPreferences,
        humanFirstEnabled = prefs.humanFirstEnabled,
        backgroundAutoSuspendSec = prefs.backgroundAutoSuspendSec,
        privacyDenylistPackages = prefs.privacyDenylistPackages,
        thumbHandleSide = prefs.thumbHandleSide,
        islandOffsetX = prefs.islandOffsetX,
        islandOffsetY = prefs.islandOffsetY,
        mcpServersJson = prefs.mcpServersJson,
        shizukuBackendEnabled = prefs.shizukuBackendEnabled,
        aecFallbackToMediaSafe = prefs.aecFallbackToMediaSafe,
        workflows = prefs.getWorkflows(),
        commandHistory = prefs.getCommandHistory(),
        memoryFacts = runCatching { memoryStore.activeFacts() }.getOrDefault(emptyList())
    )

    fun selectPreset(preset: ProviderPreset) {
        prefs.providerPreset = preset
        prefs.apiBaseUrl = preset.baseUrl
        prefs.modelName = preset.defaultModel
        prefs.liveModelName = preset.defaultLiveModel
        _uiState.update {
            it.copy(
                selectedPreset = preset,
                apiBaseUrl = preset.baseUrl,
                modelName = preset.defaultModel,
                liveModelName = preset.defaultLiveModel
            )
        }
        syncEvents.tryEmit(OverlayService.ACTION_REFRESH_CONFIG)
    }

    fun updateApiKey(v: String) = mutate(OverlayService.ACTION_REFRESH_VOICE) { prefs.apiKey = v; it.copy(apiKey = v) }
    fun updateApiBaseUrl(v: String) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.apiBaseUrl = v; it.copy(apiBaseUrl = v) }
    fun updateModelName(v: String) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.modelName = v; it.copy(modelName = v) }
    fun updateApprovalMode(m: ApprovalMode) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.approvalMode = m; it.copy(approvalMode = m) }
    fun updateVoiceReplyMode(m: VoiceReplyMode) = mutate(OverlayService.ACTION_REFRESH_VOICE) { prefs.voiceReplyMode = m; it.copy(voiceReplyMode = m) }
    fun updateCloudAsr(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_VOICE) { prefs.cloudAsrEnabled = v; it.copy(cloudAsrEnabled = v) }
    fun updateEdgeOfflineAsrPreferred(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_VOICE) {
        prefs.onDemandOfflineAsrPackEnabled = v
        it.copy(edgeOfflineAsrPreferred = v)
    }

    fun resetOwnerVoiceprint() {
        val file = EdgeVoiceProfileStore.defaultProfileFile(appContext.filesDir)
        EdgeVoiceProfileStore.clear(file)
        val diag = probeEdgeVoiceDiagnostics()
        _uiState.update {
            it.copy(
                edgeVoiceModelReady = diag.hasSenseVoice,
                edgeVoiceStatusLabel = diag.formatStatusLabelZh(),
                voiceprintCalibrated = diag.voiceprintCalibrated,
                voiceprintSampleCount = diag.voiceprintSampleCount
            )
        }
        syncEvents.tryEmit(OverlayService.ACTION_REFRESH_VOICE)
    }

    private fun probeEdgeVoiceDiagnostics() = runCatching {
        val engine = EdgeOfflineVoiceFactory.create(appContext)
        try {
            engine.diagnostics()
        } finally {
            engine.release()
        }
    }.getOrElse {
        app.opensky.android.voice.EdgeVoiceDiagnostics(
            sourceType = app.opensky.android.voice.EdgeModelSourceType.UNAVAILABLE,
            hasSenseVoice = false,
            hasCampplus = false,
            hasSileroVad = false,
            voiceprintCalibrated = false,
            voiceprintSampleCount = 0
        )
    }
    fun updateAlwaysReadyVoice(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_VOICE) { prefs.alwaysReadyVoice = v; it.copy(alwaysReadyVoice = v) }
    fun updateWakeWord(v: String) = mutate(OverlayService.ACTION_REFRESH_VOICE) { prefs.wakeWord = v; it.copy(wakeWord = v) }
    fun updateAmbientGlow(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.ambientGlowEnabled = v; it.copy(ambientGlowEnabled = v) }
    fun updateHyperIsland(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.hyperIslandEnabled = v; it.copy(hyperIslandEnabled = v) }
    fun updateSomVisual(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.somVisualEnabled = v; it.copy(somVisualEnabled = v) }
    fun updateUserPreferences(v: String) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.userPreferences = v; it.copy(userPreferences = v) }
    fun updateHumanFirst(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.humanFirstEnabled = v; it.copy(humanFirstEnabled = v) }
    fun updateThumbSide(v: String) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.thumbHandleSide = v; it.copy(thumbHandleSide = v) }
    fun updateMcpServersJson(v: String) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.mcpServersJson = v; it.copy(mcpServersJson = v) }
    fun updateMaxAgentTurns(v: Int) = mutate(OverlayService.ACTION_REFRESH_CONFIG) {
        val clamped = v.coerceIn(5, 100)
        prefs.maxAgentTurns = clamped
        it.copy(maxAgentTurns = clamped)
    }
    fun updateShizukuEnabled(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_CONFIG) { prefs.shizukuBackendEnabled = v; it.copy(shizukuBackendEnabled = v) }
    fun updateAecFallback(v: Boolean) = mutate(OverlayService.ACTION_REFRESH_VOICE) { prefs.aecFallbackToMediaSafe = v; it.copy(aecFallbackToMediaSafe = v) }

    fun addPrivacyPackage(pkg: String) {
        val clean = pkg.trim()
        if (clean.isEmpty()) return
        val next = _uiState.value.privacyDenylistPackages + clean
        mutate(OverlayService.ACTION_REFRESH_CONFIG) {
            prefs.privacyDenylistPackages = next
            it.copy(privacyDenylistPackages = next)
        }
    }

    fun removePrivacyPackage(pkg: String) {
        val next = _uiState.value.privacyDenylistPackages - pkg
        mutate(OverlayService.ACTION_REFRESH_CONFIG) {
            prefs.privacyDenylistPackages = next
            it.copy(privacyDenylistPackages = next)
        }
    }

    fun saveWorkflow(name: String, rawSteps: String) {
        val cmds = rawSteps.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (name.isBlank() || cmds.isEmpty()) return
        prefs.upsertWorkflow(SavedWorkflow(name.trim(), cmds))
        _uiState.update { it.copy(workflows = prefs.getWorkflows()) }
    }

    fun deleteWorkflow(name: String) {
        prefs.deleteWorkflow(name)
        _uiState.update { it.copy(workflows = prefs.getWorkflows()) }
    }

    fun refreshMemoryFacts() {
        val facts = runCatching { memoryStore.activeFacts() }.getOrDefault(emptyList())
        _uiState.update { it.copy(memoryFacts = facts) }
    }

    fun forgetMemoryFact(factId: String) {
        runCatching { memoryStore.forgetFact(factId) }
        refreshMemoryFacts()
    }

    fun togglePinMemoryFact(factId: String) {
        val current = _uiState.value.memoryFacts.firstOrNull { it.id == factId } ?: return
        runCatching { memoryStore.setPinned(factId, !current.pinned) }
        refreshMemoryFacts()
    }

    fun clearAllMemoryFacts() {
        runCatching { memoryStore.clearAll() }
        refreshMemoryFacts()
    }

    fun exportMemoryMarkdown(): String {
        val md = runCatching { memoryStore.exportMarkdown() }.getOrDefault("")
        _uiState.update {
            it.copy(
                exportedMemoryTitle = "个人记忆导出 (Markdown)",
                exportedMemoryPreview = md
            )
        }
        return md
    }

    fun exportMemoryJson(): String {
        val json = runCatching { memoryStore.exportRedactedJson() }.getOrDefault("[]")
        _uiState.update {
            it.copy(
                exportedMemoryTitle = "个人记忆导出 (脱敏 JSON)",
                exportedMemoryPreview = json
            )
        }
        return json
    }

    fun dismissExportedMemoryPreview() {
        _uiState.update {
            it.copy(
                exportedMemoryTitle = null,
                exportedMemoryPreview = null
            )
        }
    }

    fun testConnection() {
        if (_uiState.value.testingConnection) return
        _uiState.update { it.copy(testingConnection = true, connectionStatus = "正在测试连接...") }
        scope.launch {
            val res = VisionAiClient(prefs).testConnection()
            _uiState.update {
                it.copy(
                    testingConnection = false,
                    connectionStatus = if (res.ok) "连接成功 (${res.latencyMs}ms)" else "连接失败：${res.message}"
                )
            }
        }
    }

    private fun mutate(syncAction: String, transform: (MainUiState) -> MainUiState) {
        _uiState.update(transform)
        syncEvents.tryEmit(syncAction)
    }

    fun destroy() {
        scope.cancel()
        memoryScope.cancel()
    }
}
