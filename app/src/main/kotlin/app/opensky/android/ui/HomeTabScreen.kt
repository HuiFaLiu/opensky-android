package app.opensky.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.IntSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.input.ImeAction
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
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
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(LocalSoraPalette.current.surfaceSolid)
                    .border(0.75.dp, LocalSoraPalette.current.line, RoundedCornerShape(999.dp))
                    .clickable(onClick = onOpenDiagnostics)
                    .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp)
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
                val voiceInteraction = remember { MutableInteractionSource() }
                val voicePressed by voiceInteraction.collectIsPressedAsState()
                val voiceScale by animateFloatAsState(
                    targetValue = if (voicePressed) 0.95f else 1f,
                    animationSpec = spring(dampingRatio = 0.62f, stiffness = 520f),
                    label = "voiceBtnScale"
                )
                val palette = LocalSoraPalette.current
                Box(
                    modifier = Modifier
                        .height(48.dp)
                        .scale(voiceScale)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brush.verticalGradient(listOf(palette.surfaceTop, palette.surfaceBottom)))
                        .border(
                            BorderStroke(0.75.dp, Brush.verticalGradient(listOf(palette.specularTop, palette.line))),
                            RoundedCornerShape(14.dp)
                        )
                        .clickable(interactionSource = voiceInteraction, indication = null, onClick = onTriggerVoice)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "语音",
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            AnimatedVisibility(
                visible = overlayRunning,
                enter = expandVertically(spring(dampingRatio = 0.82f, stiffness = 380f)) + fadeIn(spring(dampingRatio = 0.82f, stiffness = 380f)),
                exit = shrinkVertically(spring(dampingRatio = 0.88f, stiffness = 440f)) + fadeOut(tween(140))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(LocalSoraPalette.current.well)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "悬浮操控已开启 · 侧边胶囊随时语音或暂停",
                        color = LocalSoraPalette.current.textSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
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
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(spring<IntSize>(dampingRatio = 0.82f, stiffness = 380f)),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                val submitQuick = {
                    val cmd = quickInput.trim()
                    if (cmd.isNotEmpty()) {
                        quickInput = ""
                        onQuickCommand(cmd)
                    }
                }
                OutlinedTextField(
                    value = quickInput,
                    onValueChange = { quickInput = it },
                    placeholder = { Text("输入指令", fontSize = 14.sp, color = LocalSoraPalette.current.textHint) },
                    singleLine = false,
                    minLines = 1,
                    maxLines = 4,
                    trailingIcon = if (quickInput.isNotBlank()) {
                        {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable { quickInput = "" }
                            ) {
                                Text(
                                    text = "×",
                                    color = LocalSoraPalette.current.textSecondary,
                                    fontSize = 18.sp
                                )
                            }
                        }
                    } else null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitQuick() }),
                    colors = glassTextFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
                AuroraPrimaryButton(
                    text = "↑",
                    enabled = quickInput.isNotBlank(),
                    onClick = submitQuick,
                    modifier = Modifier.width(54.dp).height(56.dp)
                )
            }
            val samples = listOf("返回桌面", "打开设置", "调大音量", "显示编号")
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(end = 16.dp)
            ) {
                items(samples) { cmd ->
                    GlassPillChip(text = cmd, selected = false, onClick = { onQuickCommand(cmd) })
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
