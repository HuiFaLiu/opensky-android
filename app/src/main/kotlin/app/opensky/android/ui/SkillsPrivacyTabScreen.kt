package app.opensky.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.opensky.core.FactKind
import app.opensky.core.MemorySource

@Composable
fun SkillsPrivacyTabScreen(
    state: MainUiState,
    vm: MainSettingsViewModel,
    onRunWorkflow: (String) -> Unit = {}
) {
    var wfName by remember { mutableStateOf("") }
    var wfSteps by remember { mutableStateOf("") }
    var showAddWorkflow by remember { mutableStateOf(false) }
    var denyPkg by remember { mutableStateOf("") }
    var pendingDeleteWf by remember { mutableStateOf<String?>(null) }
    var showClearMemoryConfirm by remember { mutableStateOf(false) }
    val clipboardManager = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Text(
            text = "偏好",
            color = LocalSoraPalette.current.textPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.5).sp
        )

        // Personal Preferences (zero subtitle)
        GlassCard {
            Text("个人指令", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            OutlinedTextField(
                value = state.userPreferences,
                onValueChange = { vm.updateUserPreferences(it) },
                placeholder = { Text("微辣、回复简短", fontSize = 14.sp, color = LocalSoraPalette.current.textHint) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                colors = glassTextFieldColors(),
                shape = RoundedCornerShape(12.dp)
            )
        }

        // Personal Memory Inspector
        GlassCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("个人记忆库", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = "共 ${state.memoryFacts.size} 条活跃记忆",
                    color = LocalSoraPalette.current.textHint,
                    fontSize = 12.sp
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassPillChip(
                    text = "导出 Markdown",
                    selected = false,
                    onClick = { vm.exportMemoryMarkdown() }
                )
                GlassPillChip(
                    text = "导出 JSON",
                    selected = false,
                    onClick = { vm.exportMemoryJson() }
                )
                Text(
                    text = "清空全部",
                    color = LocalSoraPalette.current.stop,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable { showClearMemoryConfirm = true }
                        .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }

            if (state.memoryFacts.isEmpty()) {
                Text(
                    text = "暂无结构化长期记忆。你可以直接对 Sora 说「记住我喝拿铁要去冰」，系统会自动脱敏并加密保存。",
                    color = LocalSoraPalette.current.textHint,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            } else {
                state.memoryFacts.forEach { fact ->
                    val kindLabel = when (fact.kind) {
                        FactKind.PREFERENCE -> "偏好"
                        FactKind.FACT -> "事实"
                        FactKind.CONSTRAINT -> "约束"
                        FactKind.ALIAS -> "别名"
                    }
                    val sourceLabel = when (fact.source) {
                        MemorySource.USER_EXPLICIT -> "显式"
                        MemorySource.USER_CORRECTION -> "纠正"
                        MemorySource.INFERRED_HABIT -> "习惯"
                        MemorySource.UNTRUSTED_SCREEN -> "屏幕"
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(LocalSoraPalette.current.well)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = kindLabel,
                                color = LocalSoraPalette.current.accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(LocalSoraPalette.current.accent.copy(alpha = 0.14f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                            Text(
                                text = sourceLabel,
                                color = LocalSoraPalette.current.textSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(LocalSoraPalette.current.fill)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                            if (fact.pinned) {
                                Text(
                                    text = "已置顶",
                                    color = LocalSoraPalette.current.ok,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(LocalSoraPalette.current.ok.copy(alpha = 0.14f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = "${fact.predicate}: ${fact.objectValue}",
                            color = LocalSoraPalette.current.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (fact.pinned) "取消置顶" else "置顶",
                                color = LocalSoraPalette.current.accent,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clickable { vm.togglePinMemoryFact(fact.id) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            Text(
                                text = "遗忘",
                                color = LocalSoraPalette.current.stop,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clickable { vm.forgetMemoryFact(fact.id) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }

        // Privacy & Control
        GlassCard {
            Text("隐私", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            GlassToggleRow(
                title = "触摸时暂停操作",
                checked = state.humanFirstEnabled,
                onCheckedChange = { vm.updateHumanFirst(it) }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = denyPkg,
                    onValueChange = { denyPkg = it },
                    placeholder = { Text("排除的应用", fontSize = 14.sp, color = LocalSoraPalette.current.textHint) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (denyPkg.isNotBlank()) {
                            vm.addPrivacyPackage(denyPkg)
                            denyPkg = ""
                        }
                    }),
                    colors = glassTextFieldColors(),
                    shape = RoundedCornerShape(14.dp)
                )
                GlassPillChip(
                    text = "添加",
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
                        .clip(RoundedCornerShape(10.dp))
                        .background(LocalSoraPalette.current.well)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(pkg, color = LocalSoraPalette.current.textPrimary, fontSize = 13.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = "移除",
                        color = LocalSoraPalette.current.stop,
                        fontSize = 12.5.sp,
                        modifier = Modifier.clickable { vm.removePrivacyPackage(pkg) }.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 8.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // Shortcuts (collapsible creation form)
        GlassCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("快捷指令", color = LocalSoraPalette.current.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = if (showAddWorkflow) "取消" else "+ 新建",
                    color = LocalSoraPalette.current.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { showAddWorkflow = !showAddWorkflow }.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }

            AnimatedVisibility(
                visible = showAddWorkflow,
                enter = expandVertically(tween(220)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(180)) + fadeOut(tween(120))
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = wfName,
                        onValueChange = { wfName = it },
                        placeholder = { Text("名称", fontSize = 14.sp, color = LocalSoraPalette.current.textHint) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = glassTextFieldColors(),
                        shape = RoundedCornerShape(14.dp)
                    )
                    OutlinedTextField(
                        value = wfSteps,
                        onValueChange = { wfSteps = it },
                        placeholder = { Text("每行一条步骤", fontSize = 14.sp, color = LocalSoraPalette.current.textHint) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        colors = glassTextFieldColors(),
                        shape = RoundedCornerShape(14.dp)
                    )
                    AuroraPrimaryButton(
                        text = "保存",
                        enabled = wfName.isNotBlank() && wfSteps.isNotBlank(),
                        onClick = {
                            vm.saveWorkflow(wfName, wfSteps)
                            wfName = ""
                            wfSteps = ""
                            showAddWorkflow = false
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            state.workflows.forEach { wf ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(LocalSoraPalette.current.well)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(wf.name, color = LocalSoraPalette.current.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("${wf.commands.size} 步", color = LocalSoraPalette.current.textHint, fontSize = 12.sp, maxLines = 1)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "运行",
                            color = LocalSoraPalette.current.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clickable { onRunWorkflow(wf.name) }.padding(4.dp)
                        )
                        val confirming = pendingDeleteWf == wf.name
                        Text(
                            text = if (confirming) "确认删除?" else "删除",
                            color = if (confirming) LocalSoraPalette.current.stop else LocalSoraPalette.current.textHint,
                            fontSize = 13.sp,
                            fontWeight = if (confirming) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.clickable {
                                if (confirming) {
                                    vm.deleteWorkflow(wf.name)
                                    pendingDeleteWf = null
                                } else {
                                    pendingDeleteWf = wf.name
                                }
                            }.padding(4.dp)
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    if (showClearMemoryConfirm) {
        AlertDialog(
            onDismissRequest = { showClearMemoryConfirm = false },
            containerColor = LocalSoraPalette.current.surfaceSolid,
            title = {
                Text(
                    text = "清空全部记忆",
                    color = LocalSoraPalette.current.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    text = "确定要永久删除全部活跃记忆吗？此操作无法撤销。",
                    color = LocalSoraPalette.current.textSecondary,
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.clearAllMemoryFacts()
                        showClearMemoryConfirm = false
                    }
                ) {
                    Text("确认清空", color = LocalSoraPalette.current.stop, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearMemoryConfirm = false }) {
                    Text("取消", color = LocalSoraPalette.current.textSecondary)
                }
            }
        )
    }

    val exportPreview = state.exportedMemoryPreview
    if (exportPreview != null) {
        AlertDialog(
            onDismissRequest = { vm.dismissExportedMemoryPreview() },
            containerColor = LocalSoraPalette.current.surfaceSolid,
            title = {
                Text(
                    text = state.exportedMemoryTitle ?: "个人记忆导出",
                    color = LocalSoraPalette.current.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(LocalSoraPalette.current.well)
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    Text(
                        text = exportPreview,
                        color = LocalSoraPalette.current.textPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { clipboardManager.setText(AnnotatedString(exportPreview)) }
                ) {
                    Text("复制", color = LocalSoraPalette.current.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissExportedMemoryPreview() }) {
                    Text("关闭", color = LocalSoraPalette.current.textSecondary)
                }
            }
        )
    }
}
