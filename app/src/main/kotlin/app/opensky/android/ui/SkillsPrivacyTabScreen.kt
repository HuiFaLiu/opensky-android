package app.opensky.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SkillsPrivacyTabScreen(
    state: MainUiState,
    vm: MainSettingsViewModel,
    onRunWorkflow: (String) -> Unit = {}
) {
    var wfName by remember { mutableStateOf("") }
    var wfSteps by remember { mutableStateOf("") }
    var denyPkg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Custom Instructions
        GlassCard {
            Text("个性化指令与偏好", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            Text("自动注入任务半静态前缀，即时生效无需手动保存。", color = OpenskyTokens.TextHint, fontSize = 12.sp)
            OutlinedTextField(
                value = state.userPreferences,
                onValueChange = { vm.updateUserPreferences(it) },
                placeholder = { Text("例如：点外卖默认微辣去香菜、回复简洁不超过两句", fontSize = 13.sp, color = OpenskyTokens.TextHint) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
        }

        // 2. Human-First Priority & Zero-Screenshot Privacy Shield
        GlassCard(accentBorder = Color(0x444FE0B0)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("人机优先与隐私盾", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
                StatusPillBadge("0ms 隐私清窗", OpenskyTokens.Ok)
            }
            GlassToggleRow(
                title = "人类操作 <50ms 绝对优先",
                subtitle = "手指触屏或切出应用时立即交权挂起并锁定截屏",
                checked = state.humanFirstEnabled,
                onCheckedChange = { vm.updateHumanFirst(it) }
            )
            Text("隐私零截屏黑名单（进入对应包名立刻撤除全部浮窗）", color = OpenskyTokens.TextHint, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = denyPkg,
                    onValueChange = { denyPkg = it },
                    placeholder = { Text("输入包名，如 com.bank.app", fontSize = 13.sp, color = OpenskyTokens.TextHint) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    colors = glassTextFieldColors(),
                    shape = RoundedCornerShape(14.dp)
                )
                GlassPillChip(
                    text = "+ 添加",
                    selected = denyPkg.isNotBlank(),
                    onClick = {
                        if (denyPkg.isNotBlank()) {
                            vm.addPrivacyPackage(denyPkg)
                            denyPkg = ""
                        }
                    }
                )
            }
            state.privacyDenylistPackages.forEach { pkg ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x5906122B))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(pkg, color = OpenskyTokens.TextSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    GlassPillChip("移除", selected = false, onClick = { vm.removePrivacyPackage(pkg) }, accentColor = OpenskyTokens.Stop)
                }
            }
        }

        // 3. Workflows
        GlassCard {
            Text("快捷工作流（0 Token 零模型直达）", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = wfName,
                onValueChange = { wfName = it },
                label = { Text("工作流名称") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
            OutlinedTextField(
                value = wfSteps,
                onValueChange = { wfSteps = it },
                label = { Text("步骤列表（每行一条指令）") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(14.dp)
            )
            AuroraPrimaryButton(
                text = "+ 添加快捷工作流",
                enabled = wfName.isNotBlank() && wfSteps.isNotBlank(),
                onClick = {
                    vm.saveWorkflow(wfName, wfSteps)
                    wfName = ""
                    wfSteps = ""
                },
                modifier = Modifier.fillMaxWidth()
            )
            state.workflows.forEach { wf ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x5906122B))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(wf.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("${wf.commands.size} 步 · ${wf.commands.joinToString(" → ")}", color = OpenskyTokens.TextHint, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassPillChip("▶", selected = true, onClick = { onRunWorkflow(wf.name) }, accentColor = OpenskyTokens.Ok)
                        GlassPillChip("删", selected = false, onClick = { vm.deleteWorkflow(wf.name) }, accentColor = OpenskyTokens.Stop)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}
