package app.opensky.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.opensky.android.agent.AgentTelemetryBus

internal fun yieldReasonLabelZh(key: String): String = when (key) {
    "OUTSIDE_PHYSICAL_TOUCH" -> "触控打断"
    "GESTURE_CANCELLED_BY_HUMAN" -> "手势取消"
    "UNEXPECTED_A11Y_INTERACTION" -> "手动操作"
    "FOREGROUND_APP_ESCAPE" -> "切换应用"
    "HARDWARE_KEY_STOP" -> "音量键"
    "SECURITY_OR_PRIVACY_BARRIER" -> "隐私保护"
    "MANUAL_PAUSE_BUTTON" -> "手动暂停"
    "NO_OP_STALL" -> "无响应"
    else -> key
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticSheet(onDismiss: () -> Unit) {
    val snap by AgentTelemetryBus.snapshot.collectAsState()
    val palette = LocalSoraPalette.current
    val sheetBg = if (palette.isDark) palette.surfaceSolid else palette.bg

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        scrimColor = Color.Black.copy(alpha = 0.56f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "诊断",
                    color = palette.textPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() }
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPillBadge(snap.activeBackend, palette.ok)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { AgentTelemetryBus.reset() }
                            .semantics { role = Role.Button }
                            .padding(horizontal = 8.dp)
                    ) {
                        Text(
                            text = "重置",
                            color = palette.accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            DiagnosticSectionCaption("性能")
            val vlmText = when {
                snap.vlmLatencyMs == null -> "—"
                snap.vlmP50Ms != null && snap.vlmP95Ms != null ->
                    "${snap.vlmLatencyMs} ms · P50 ${snap.vlmP50Ms} / P95 ${snap.vlmP95Ms}"
                else -> "${snap.vlmLatencyMs} ms"
            }
            DiagnosticRow("视觉理解耗时", vlmText)
            DiagnosticRow(
                "批量执行比例",
                if (snap.totalTurns > 0) "${snap.batchRatioPercent}% (${snap.batchTurns}/${snap.totalTurns})" else "—"
            )
            DiagnosticRow("缓存命中率", "${snap.cacheHitRatePercent}% (${snap.cachedTokens}/${snap.promptTokens})")
            DiagnosticRow("语音识别延迟", snap.asrTtftMs?.let { "${it} ms" } ?: "—")

            DiagnosticSectionCaption("自愈与接管")
            val selfHealTotal = snap.splashDismissedCount + snap.anrHealedCount + snap.crashHealedCount
            DiagnosticRow(
                "自动处理",
                if (selfHealTotal == 0) {
                    "暂无"
                } else {
                    "开屏 ${snap.splashDismissedCount} · ANR ${snap.anrHealedCount} · 崩溃 ${snap.crashHealedCount}"
                }
            )
            DiagnosticRow("暂停响应耗时", snap.avgYieldMs?.let { "${it} ms (${snap.yieldCount})" } ?: "—")
            if (snap.yieldByReason.isNotEmpty()) {
                val dist = snap.yieldByReason.entries
                    .sortedByDescending { it.value }
                    .take(3)
                    .joinToString(" · ") { (k, v) -> "${yieldReasonLabelZh(k)} $v" }
                DiagnosticRow("接管原因分布", dist)
            }

            DiagnosticSectionCaption("运行环境")
            DiagnosticRow("音频 / 人声检测", "${snap.aecProfile} · ${snap.vadEngineName}")
            DiagnosticRow("屏幕获取方式", snap.captureChannel)
            DiagnosticRow("界面树健康度", snap.lastTreeHealthScore?.let { "${(it * 100).toInt()}%" } ?: "—")
            DiagnosticRow("最近结果", snap.lastPlanOutcome)
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun DiagnosticSectionCaption(title: String) {
    val palette = LocalSoraPalette.current
    Text(
        text = title,
        color = palette.textSecondary,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 4.dp, start = 2.dp)
    )
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    val palette = LocalSoraPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.well)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = palette.textSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            color = palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}
