package app.opensky.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.opensky.android.agent.AgentTelemetryBus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticSheet(onDismiss: () -> Unit) {
    val snap by AgentTelemetryBus.snapshot.collectAsState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = LocalSoraPalette.current.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("诊断", color = LocalSoraPalette.current.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                StatusPillBadge(snap.activeBackend, LocalSoraPalette.current.ok)
            }
            DiagnosticRow("语音识别延迟", snap.asrTtftMs?.let { "${it} ms" } ?: "—")
            DiagnosticRow("音频 / 人声检测", "${snap.aecProfile} · ${snap.vadEngineName}")
            DiagnosticRow("视觉理解耗时", snap.vlmLatencyMs?.let { "${it} ms" } ?: "—")
            DiagnosticRow("缓存命中率", "${snap.cacheHitRatePercent}% (${snap.cachedTokens}/${snap.promptTokens})")
            DiagnosticRow("屏幕获取方式", snap.captureChannel)
            DiagnosticRow("暂停响应耗时", snap.avgYieldMs?.let { "${it} ms (${snap.yieldCount})" } ?: "—")
            DiagnosticRow("最近结果", snap.lastPlanOutcome)
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(LocalSoraPalette.current.well)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = LocalSoraPalette.current.textSecondary, fontSize = 13.sp)
        Text(value, color = LocalSoraPalette.current.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace)
    }
}
