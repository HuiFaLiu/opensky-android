package app.opensky.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.opensky.core.ApprovalMode
import app.opensky.core.ProviderPreset
import app.opensky.core.VoiceReplyMode

@Composable
fun SettingsTabScreen(
    state: MainUiState,
    vm: MainSettingsViewModel,
    onOpenDiagnostics: () -> Unit = {}
) {
    var showAdvanced by remember { mutableStateOf(false) }
    var showApiKey by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Text(
            text = "设置",
            color = LocalSoraPalette.current.textPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.5).sp
        )

        // Model
        GlassCard {
            Text("模型", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ProviderPreset.entries) { preset ->
                    GlassPillChip(
                        text = preset.displayName,
                        selected = state.selectedPreset == preset,
                        onClick = { vm.selectPreset(preset) }
                    )
                }
            }
            OutlinedTextField(
                value = state.apiKey,
                onValueChange = { vm.updateApiKey(it) },
                placeholder = { Text("API Key (${state.selectedPreset.keyHint})", color = LocalSoraPalette.current.textHint, fontSize = 14.sp) },
                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = if (state.apiKey.isNotBlank()) {
                    {
                        Text(
                            text = if (showApiKey) "隐藏" else "显示",
                            color = LocalSoraPalette.current.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clickable { showApiKey = !showApiKey }
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                } else null,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
            OutlinedTextField(
                value = state.apiBaseUrl,
                onValueChange = { vm.updateApiBaseUrl(it) },
                placeholder = { Text("Base URL", color = LocalSoraPalette.current.textHint, fontSize = 14.sp) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(12.dp)
            )
            OutlinedTextField(
                value = state.modelName,
                onValueChange = { vm.updateModelName(it) },
                placeholder = { Text("模型名称", color = LocalSoraPalette.current.textHint, fontSize = 14.sp) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(12.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AuroraPrimaryButton(
                    text = if (state.testingConnection) "测试中" else "测试",
                    enabled = !state.testingConnection,
                    onClick = { vm.testConnection() },
                    modifier = Modifier.weight(0.38f)
                )
                if (state.connectionStatus.isNotBlank()) {
                    val ok = state.connectionStatus.contains("成功")
                    Text(
                        text = state.connectionStatus,
                        color = if (ok) LocalSoraPalette.current.ok else LocalSoraPalette.current.stop,
                        fontSize = 12.5.sp,
                        modifier = Modifier.weight(0.62f)
                    )
                }
            }
        }

        // Voice
        GlassCard {
            Text("语音", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            GlassToggleRow(
                title = "云端识别",
                checked = state.cloudAsrEnabled,
                onCheckedChange = { vm.updateCloudAsr(it) }
            )
            GlassToggleRow(
                title = "优先端侧离线识别",
                checked = state.edgeOfflineAsrPreferred,
                onCheckedChange = { vm.updateEdgeOfflineAsrPreferred(it) }
            )
            if (state.edgeVoiceStatusLabel.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = state.edgeVoiceStatusLabel,
                            color = if (state.edgeVoiceModelReady) LocalSoraPalette.current.ok else LocalSoraPalette.current.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                        val vpLabel = when {
                            state.voiceprintCalibrated -> "主人声纹已校准（${state.voiceprintSampleCount} 样本 · 防陌生人误触发）"
                            state.voiceprintSampleCount > 0 -> "主人声纹学习中（${state.voiceprintSampleCount}/2 样本）"
                            state.edgeVoiceModelReady -> "主人声纹自动学习（前 2 条有效指令自动建立）"
                            else -> "声纹门控需端侧模型支持"
                        }
                        Text(
                            text = vpLabel,
                            color = LocalSoraPalette.current.textHint,
                            fontSize = 11.5.sp
                        )
                    }
                    if (state.voiceprintSampleCount > 0 || state.voiceprintCalibrated) {
                        GlassPillChip(
                            text = "重置声纹",
                            selected = false,
                            onClick = { vm.resetOwnerVoiceprint() }
                        )
                    }
                }
            }
            GlassToggleRow(
                title = "语音唤醒",
                checked = state.alwaysReadyVoice,
                onCheckedChange = { vm.updateAlwaysReadyVoice(it) }
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(VoiceReplyMode.entries) { mode ->
                    GlassPillChip(
                        text = mode.labelZh,
                        selected = state.voiceReplyMode == mode,
                        onClick = { vm.updateVoiceReplyMode(mode) }
                    )
                }
            }
            OutlinedTextField(
                value = state.wakeWord,
                onValueChange = { vm.updateWakeWord(it) },
                placeholder = { Text("唤醒词", color = LocalSoraPalette.current.textHint, fontSize = 14.sp) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(12.dp)
            )
        }

        // Appearance & Execution Budget
        GlassCard {
            Text("外观", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            GlassToggleRow(
                title = "边缘微光",
                checked = state.ambientGlowEnabled,
                onCheckedChange = { vm.updateAmbientGlow(it) }
            )
            GlassToggleRow(
                title = "实时状态通知",
                checked = state.hyperIslandEnabled,
                onCheckedChange = { vm.updateHyperIsland(it) }
            )
            GlassToggleRow(
                title = "操作编号提示",
                checked = state.somVisualEnabled,
                onCheckedChange = { vm.updateSomVisual(it) }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("侧边位置", color = LocalSoraPalette.current.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassPillChip("左", state.thumbHandleSide == "LEFT", { vm.updateThumbSide("LEFT") })
                    GlassPillChip("右", state.thumbHandleSide != "LEFT", { vm.updateThumbSide("RIGHT") })
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("最大步数", color = LocalSoraPalette.current.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text("${state.maxAgentTurns}", color = LocalSoraPalette.current.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listOf(25, 40, 60, 80, 100)) { presetTurns ->
                        GlassPillChip(
                            text = "$presetTurns",
                            selected = state.maxAgentTurns == presetTurns,
                            onClick = { vm.updateMaxAgentTurns(presetTurns) }
                        )
                    }
                }
            }
        }

        // Safety
        GlassCard {
            Text("安全", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ApprovalMode.entries) { mode ->
                    GlassPillChip(
                        text = mode.labelZh,
                        selected = state.approvalMode == mode,
                        onClick = { vm.updateApprovalMode(mode) }
                    )
                }
            }
        }

        // Advanced (collapsed by default for first-layer restraint)
        GlassCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAdvanced = !showAdvanced },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("高级", color = LocalSoraPalette.current.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Text(if (showAdvanced) "收起" else "展开", color = LocalSoraPalette.current.textHint, fontSize = 13.sp)
            }
            AnimatedVisibility(
                visible = showAdvanced,
                enter = expandVertically(tween(220)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(180)) + fadeOut(tween(120))
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassToggleRow(
                        title = "兼容录音模式",
                        checked = state.aecFallbackToMediaSafe,
                        onCheckedChange = { vm.updateAecFallback(it) }
                    )
                    GlassToggleRow(
                        title = "Shizuku 后端",
                        checked = state.shizukuBackendEnabled,
                        onCheckedChange = { vm.updateShizukuEnabled(it) }
                    )
                    OutlinedTextField(
                        value = state.mcpServersJson,
                        onValueChange = { vm.updateMcpServersJson(it) },
                        placeholder = { Text("MCP Servers (JSON)", color = LocalSoraPalette.current.textHint, fontSize = 13.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        colors = glassTextFieldColors(),
                        shape = RoundedCornerShape(14.dp)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenDiagnostics)
                            .heightIn(min = 48.dp).padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("运行状态与诊断", color = LocalSoraPalette.current.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("→", color = LocalSoraPalette.current.textHint, fontSize = 14.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
