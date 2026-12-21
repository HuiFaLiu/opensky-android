package app.opensky.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.Color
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
        containerColor = Color(0xFF0E1A33)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Opensky v3.0 实时引擎诊断", color = OpenskyTokens.Ice, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                StatusPillBadge(snap.activeBackend, OpenskyTokens.Ok)
            }
            DiagnosticRow("WSS TTFT-ASR", snap.asrTtftMs?.let { "${it} ms" } ?: "待首次语音")
            DiagnosticRow("音频路由 / VAD", "${snap.aecProfile} · ${snap.vadEngineName}")
            DiagnosticRow("VLM 单步耗时", snap.vlmLatencyMs?.let { "${it} ms" } ?: "待首次规划")
            DiagnosticRow("真实 KV-Cache 命中", "${snap.cacheHitRatePercent}% (${snap.cachedTokens}/${snap.promptTokens} tok)")
            DiagnosticRow("截屏通道", snap.captureChannel)
            DiagnosticRow("平均人机让权耗时", snap.avgYieldMs?.let { "${it} ms (共 ${snap.yieldCount} 次)" } ?: "0 次让权")
            DiagnosticRow("最近规划结果", snap.lastPlanOutcome)
            AuroraPrimaryButton(
                text = "关闭诊断面板",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 18.dp)
            )
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x6606122B))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = OpenskyTokens.TextHint, fontSize = 12.5.sp)
        Text(value, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
