package app.opensky.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.opensky.android.agent.AgentTelemetryBus

@Composable
fun HomeTabScreen(
    state: MainUiState,
    overlayRunning: Boolean,
    hasOverlayPerm: Boolean,
    hasA11yPerm: Boolean,
    hasMicPerm: Boolean,
    onToggleOverlay: () -> Unit,
    onTriggerVoice: () -> Unit,
    onOpenOverlayPerm: () -> Unit,
    onOpenA11yPerm: () -> Unit,
    onRequestMicPerm: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onQuickCommand: (String) -> Unit
) {
    val telemetry by AgentTelemetryBus.snapshot.collectAsState()
    val allPermsReady = hasOverlayPerm && hasA11yPerm && hasMicPerm
    var quickInput by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Aurora Hero Card
        GlassCard(accentBorder = Color(0x5566D7FF)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    listOf(OpenskyTokens.Ice, OpenskyTokens.Sky, OpenskyTokens.Indigo)
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("✦", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                    Column {
                        Text(
                            text = "Opensky 浮光",
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "v3.0 · L2 人机协同全双工引擎",
                            color = OpenskyTokens.TextHint,
                            fontSize = 12.sp
                        )
                    }
                }
                StatusPillBadge(
                    text = if (overlayRunning) "● 运行中" else "○ 待命",
                    color = if (overlayRunning) OpenskyTokens.Ok else OpenskyTokens.Ice
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x5906122B))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${state.selectedPreset.displayName} · ${state.modelName.ifBlank { state.selectedPreset.defaultModel }}",
                    color = OpenskyTokens.TextSecondary,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = if (state.apiKey.isNotBlank()) "Key 已配置" else "仅本地模式",
                    color = if (state.apiKey.isNotBlank()) OpenskyTokens.Ok else OpenskyTokens.Warn,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AuroraPrimaryButton(
                    text = if (overlayRunning) "■ 停止浮光悬浮窗" else "▶ 唤起浮光悬浮窗",
                    onClick = onToggleOverlay,
                    danger = overlayRunning,
                    modifier = Modifier.weight(1f)
                )
                GlassPillChip(
                    text = "🎙 说话",
                    selected = true,
                    onClick = onTriggerVoice,
                    modifier = Modifier.height(48.dp)
                )
            }
        }

        // 2. Progressive ROM-aware Permission Bar
        if (allPermsReady) {
            GlassCard(
                accentBorder = Color(0x444FE0B0),
                cornerRadius = 16.dp
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "✓ 3/3 核心零 Root 权限已就绪",
                        color = OpenskyTokens.Ok,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text("无障碍 + 悬浮窗 + 麦克风", color = OpenskyTokens.TextHint, fontSize = 11.5.sp)
                }
            }
        } else {
            GlassCard(accentBorder = Color(0x66FFC861)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("权限就绪引导（零 Root）", color = OpenskyTokens.Warn, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    StatusPillBadge("国产 ROM 兼容", OpenskyTokens.Warn)
                }
                Text(
                    text = "Android 14–16 侧载如遇无障碍灰显，先点「应用详情」右上角开启「允许受限制的设置」。",
                    color = OpenskyTokens.TextHint,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!hasOverlayPerm) item { GlassPillChip("1. 悬浮窗授权", false, onOpenOverlayPerm, accentColor = OpenskyTokens.Warn) }
                    if (!hasA11yPerm) item { GlassPillChip("2. 无障碍服务", false, onOpenA11yPerm, accentColor = OpenskyTokens.Warn) }
                    if (!hasMicPerm) item { GlassPillChip("3. 麦克风权限", false, onRequestMicPerm, accentColor = OpenskyTokens.Warn) }
                    item { GlassPillChip("应用详情 (受限解锁)", false, onOpenAppDetails, accentColor = OpenskyTokens.Ice) }
                }
            }
        }

        // 3. Direct Quick Command + Sample Chips
        GlassCard {
            Text("快速下达指令", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = quickInput,
                    onValueChange = { quickInput = it },
                    placeholder = { Text("例如：打开设置、返回桌面、帮我查天气", fontSize = 13.sp, color = OpenskyTokens.TextHint) },
                    singleLine = true,
                    colors = glassTextFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
                AuroraPrimaryButton(
                    text = "执行",
                    enabled = quickInput.isNotBlank(),
                    onClick = {
                        val cmd = quickInput.trim()
                        if (cmd.isNotEmpty()) {
                            quickInput = ""
                            onQuickCommand(cmd)
                        }
                    },
                    modifier = Modifier.padding(top = 2.dp).height(52.dp)
                )
            }
            val samples = listOf("返回桌面", "打开设置", "调大音量", "显示编号")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(samples) { cmd ->
                    GlassPillChip(text = "⚡ $cmd", selected = false, onClick = { onQuickCommand(cmd) })
                }
            }
        }

        // 4. Live Engine Telemetry 2x2 Strip
        GlassCard(
            accentBorder = Color(0x3866D7FF),
            onClick = onOpenDiagnostics
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("实时引擎诊断", color = OpenskyTokens.Ice, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                Text("查看详情 →", color = OpenskyTokens.TextHint, fontSize = 12.sp)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TelemetryTile("KV 缓存命中", "${telemetry.cacheHitRatePercent}%", OpenskyTokens.Ok, Modifier.weight(1f))
                TelemetryTile("音频 / VAD", telemetry.aecProfile, OpenskyTokens.Ice, Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TelemetryTile("截屏通道", telemetry.captureChannel.take(18), OpenskyTokens.Sky, Modifier.weight(1f))
                TelemetryTile("平均让权", telemetry.avgYieldMs?.let { "${it}ms" } ?: "<50ms", OpenskyTokens.Warn, Modifier.weight(1f))
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun TelemetryTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x5906122B))
            .border(1.dp, Color(0x1CFFFFFF), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, color = OpenskyTokens.TextHint, fontSize = 11.sp, maxLines = 1)
        Text(
            text = value,
            color = accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
