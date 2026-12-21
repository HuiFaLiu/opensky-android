package app.opensky.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.opensky.core.ApprovalMode
import app.opensky.core.ProviderPreset
import app.opensky.core.VoiceReplyMode

/**
 * 4-Card Polished Settings Tab (v3.0): instant-apply, scrollable horizontal preset pills
 * for all 7 ProviderPresets, VoiceReplyMode, ApprovalMode, and generic MCP/Shizuku controls.
 */
@Composable
fun SettingsTabScreen(
    state: MainUiState,
    vm: MainSettingsViewModel
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Card 1: Model & Provider (ALL 7 :core/ProviderPresets in clean LazyRow)
        GlassCard(accentBorder = Color(0x4466D7FF)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("1. 模型与视觉大脑", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
                StatusPillBadge("自动同步生效", OpenskyTokens.Ice)
            }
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
                label = { Text("API Key（${state.selectedPreset.keyHint}）") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
            OutlinedTextField(
                value = state.apiBaseUrl,
                onValueChange = { vm.updateApiBaseUrl(it) },
                label = { Text("Base URL") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
            OutlinedTextField(
                value = state.modelName,
                onValueChange = { vm.updateModelName(it) },
                label = { Text("主规划模型") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AuroraPrimaryButton(
                    text = if (state.testingConnection) "测试中..." else "测试连通性",
                    enabled = !state.testingConnection,
                    onClick = { vm.testConnection() },
                    modifier = Modifier.weight(0.45f)
                )
                if (state.connectionStatus.isNotBlank()) {
                    val ok = state.connectionStatus.contains("成功")
                    Text(
                        text = state.connectionStatus,
                        color = if (ok) OpenskyTokens.Ok else OpenskyTokens.Stop,
                        fontSize = 12.5.sp,
                        modifier = Modifier.weight(0.55f)
                    )
                }
            }
        }

        // Card 2: Streaming Voice & Reply Mode
        GlassCard {
            Text("2. 全双工流式语音与播报", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            GlassToggleRow(
                title = "免 GMS 流式 WSS 语音识别",
                subtitle = "优先百炼 fun-asr-realtime / OpenAI Realtime，断网自动回落",
                checked = state.cloudAsrEnabled,
                onCheckedChange = { vm.updateCloudAsr(it) }
            )
            GlassToggleRow(
                title = "免提待命唤醒（本地 VAD 零 Token）",
                subtitle = "仅检测到唤醒词时才触发识别，息屏自动休眠省电",
                checked = state.alwaysReadyVoice,
                onCheckedChange = { vm.updateAlwaysReadyVoice(it) }
            )
            GlassToggleRow(
                title = "强制 MEDIA_SAFE 兼容模式",
                subtitle = "如遇外放回声异常可手动关闭硬件 AEC 改用软件降敏",
                checked = state.aecFallbackToMediaSafe,
                onCheckedChange = { vm.updateAecFallback(it) }
            )
            Text("语音播报策略", color = OpenskyTokens.TextHint, fontSize = 12.sp)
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
                label = { Text("自定义唤醒词") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
        }

        // Card 3: Overlay Feel & Island Avoidance
        GlassCard {
            Text("3. 浮光形态与单手手感", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            GlassToggleRow(
                title = "旋转极光边缘微光",
                subtitle = "优先挂载无障碍覆盖层，免触控拦截",
                checked = state.ambientGlowEnabled,
                onCheckedChange = { vm.updateAmbientGlow(it) }
            )
            GlassToggleRow(
                title = "系统实时动态 / 超级岛联动",
                subtitle = "系统实况窗激活时自动收缩顶部浮岛避免重叠",
                checked = state.hyperIslandEnabled,
                onCheckedChange = { vm.updateHyperIsland(it) }
            )
            GlassToggleRow(
                title = "SoM 视觉编号叠加",
                subtitle = "为视觉模型标注精准可点击控件序号",
                checked = state.somVisualEnabled,
                onCheckedChange = { vm.updateSomVisual(it) }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("65% 拇指微柄侧边", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassPillChip("左侧", state.thumbHandleSide == "LEFT", { vm.updateThumbSide("LEFT") })
                    GlassPillChip("右侧", state.thumbHandleSide != "LEFT", { vm.updateThumbSide("RIGHT") })
                }
            }
        }

        // Card 4: Safety, MCP & Optional Shizuku
        GlassCard {
            Text("4. 高危风控、MCP 与驱动后端", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ApprovalMode.entries) { mode ->
                    GlassPillChip(
                        text = mode.labelZh,
                        selected = state.approvalMode == mode,
                        onClick = { vm.updateApprovalMode(mode) },
                        accentColor = OpenskyTokens.Warn
                    )
                }
            }
            Text(state.approvalMode.descZh, color = OpenskyTokens.TextHint, fontSize = 12.sp)
            GlassToggleRow(
                title = "可选 Tier-2 Shizuku 极客后端",
                subtitle = "零 Root 无线调试增强输入；未安装时自动回落原生无障碍",
                checked = state.shizukuBackendEnabled,
                onCheckedChange = { vm.updateShizukuEnabled(it) }
            )
            OutlinedTextField(
                value = state.mcpServersJson,
                onValueChange = { vm.updateMcpServersJson(it) },
                label = { Text("用户自配 MCP Server 列表 (JSON)") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
