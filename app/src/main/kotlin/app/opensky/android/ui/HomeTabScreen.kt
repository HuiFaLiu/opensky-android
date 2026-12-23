package app.opensky.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
    val allPermsReady = hasOverlayPerm && hasA11yPerm && hasMicPerm
    var quickInput by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // Minimal Header: Brand + Quiet Status Dot (tap status dot for diagnostics)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Sora",
                color = LocalSoraPalette.current.textPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.5).sp
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onOpenDiagnostics)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                StatusPillBadge(
                    text = if (overlayRunning) "运行中" else "待命",
                    color = if (overlayRunning) LocalSoraPalette.current.ok else LocalSoraPalette.current.textHint
                )
            }
        }

        // Primary Control Surface
        GlassCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.modelName.ifBlank { state.selectedPreset.defaultModel },
                    color = LocalSoraPalette.current.textSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (state.apiKey.isNotBlank()) LocalSoraPalette.current.ok else LocalSoraPalette.current.warn)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AuroraPrimaryButton(
                    text = if (overlayRunning) "停止" else "启动",
                    onClick = onToggleOverlay,
                    danger = overlayRunning,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .height(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(LocalSoraPalette.current.surfaceSolid)
                        .border(0.5.dp, LocalSoraPalette.current.line, RoundedCornerShape(12.dp))
                        .clickable(onClick = onTriggerVoice)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "语音",
                        color = LocalSoraPalette.current.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // Permission Bar — strictly hidden once all 3 permissions are granted
        if (!allPermsReady) {
            GlassCard {
                Text(
                    text = "权限",
                    color = LocalSoraPalette.current.textSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!hasOverlayPerm) item { GlassPillChip("悬浮窗", false, onOpenOverlayPerm) }
                    if (!hasA11yPerm) item { GlassPillChip("无障碍", false, onOpenA11yPerm) }
                    if (!hasMicPerm) item { GlassPillChip("麦克风", false, onRequestMicPerm) }
                    item { GlassPillChip("受限设置", false, onOpenAppDetails) }
                }
            }
        }

        // Clean Direct Command Input
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = quickInput,
                    onValueChange = { quickInput = it },
                    placeholder = { Text("输入指令", fontSize = 14.sp, color = LocalSoraPalette.current.textHint) },
                    singleLine = true,
                    colors = glassTextFieldColors(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                AuroraPrimaryButton(
                    text = "↑",
                    enabled = quickInput.isNotBlank(),
                    onClick = {
                        val cmd = quickInput.trim()
                        if (cmd.isNotEmpty()) {
                            quickInput = ""
                            onQuickCommand(cmd)
                        }
                    },
                    modifier = Modifier.height(52.dp)
                )
            }
            val samples = listOf("返回桌面", "打开设置", "调大音量", "显示编号")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(samples) { cmd ->
                    GlassPillChip(text = cmd, selected = false, onClick = { onQuickCommand(cmd) })
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
