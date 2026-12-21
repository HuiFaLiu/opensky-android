package app.opensky.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import app.opensky.android.ui.OpenskyTokens
import app.opensky.core.ApprovalMode
import app.opensky.core.IslandDisplayMode
import app.opensky.core.VoiceReplyMode
import app.opensky.core.ProviderPreset
import app.opensky.core.SavedWorkflow
import kotlinx.coroutines.launch
import app.opensky.core.ControlNormalizer
import app.opensky.core.LocalCommandRouter
import app.opensky.core.RiskClassifier

data class ModelPreset(val label: String, val baseUrl: String, val model: String, val suggested: Boolean = false)

class MainActivity : ComponentActivity() {
    private lateinit var prefs: PrefsStore
    private val refreshTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsStore(this)
        setContent {
            val tick by refreshTick
            OpenskyTheme {
                OpenskyDashboard(
                    tick = tick,
                    prefs = prefs,
                    isAccEnabled = { OpenskyAccessibilityService.instance != null },
                    isOverlayEnabled = { Settings.canDrawOverlays(this) },
                    isMicEnabled = {
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                    },
                    isOverlayRunning = { OverlayService.isRunning },
                    onOpenAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    onOpenOverlay = {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    },
                    onRequestMic = {
                        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                    },
                    isNotifEnabled = {
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                            PackageManager.PERMISSION_GRANTED
                    },
                    onRequestNotif = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
                        }
                    },
                    onToggleOverlay = { start ->
                        if (start) {
                            if (!Settings.canDrawOverlays(this)) {
                                Toast.makeText(this, "请先开启「在应用上方显示」权限", Toast.LENGTH_SHORT).show()
                                return@OpenskyDashboard
                            }
                            val svc = Intent(this, OverlayService::class.java)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
                        } else {
                            stopService(Intent(this, OverlayService::class.java))
                        }
                        refreshTick.intValue++
                    },
                    onQuickCommand = { cmd ->
                        if (!Settings.canDrawOverlays(this)) {
                            Toast.makeText(this, "请先开启「在应用上方展示浮光胶囊」权限", Toast.LENGTH_SHORT).show()
                            return@OpenskyDashboard
                        }
                        val svc = Intent(this, OverlayService::class.java).putExtra("quick_command", cmd)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
                        refreshTick.intValue++
                    },
                    onSaveToast = { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTick.intValue++
    }
}

@Composable
private fun OpenskyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = OpenskyTokens.Sky,
            onPrimary = Color.White,
            background = OpenskyTokens.SkyTop,
            surface = OpenskyTokens.SurfaceSolid,
            onSurface = OpenskyTokens.TextPrimary
        ),
        content = content
    )
}

@Composable
private fun OpenskyDashboard(
    tick: Int,
    prefs: PrefsStore,
    isAccEnabled: () -> Boolean,
    isOverlayEnabled: () -> Boolean,
    isMicEnabled: () -> Boolean,
    isOverlayRunning: () -> Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onRequestMic: () -> Unit,
    isNotifEnabled: () -> Boolean,
    onRequestNotif: () -> Unit,
    onToggleOverlay: (Boolean) -> Unit,
    onQuickCommand: (String) -> Unit,
    onSaveToast: (String) -> Unit
) {
    @Suppress("UNUSED_VARIABLE")
    val forceRecompose = tick
    val accOk = isAccEnabled()
    val ovlOk = isOverlayEnabled()
    val micOk = isMicEnabled()
    val notifOk = isNotifEnabled()
    val runningFlow by OverlayService.runningState.collectAsState()
    val running = runningFlow || isOverlayRunning()

    var baseUrl by remember { mutableStateOf(prefs.apiBaseUrl) }
    var modelName by remember { mutableStateOf(prefs.modelName) }
    var liveModelName by remember { mutableStateOf(prefs.liveModelName) }
    var voiceReplyMode by remember { mutableStateOf(prefs.voiceReplyMode) }
    var islandMode by remember { mutableStateOf(prefs.islandDisplayMode) }
    var islandOffsetX by remember { mutableStateOf(prefs.islandOffsetX) }
    var islandOffsetY by remember { mutableStateOf(prefs.islandOffsetY) }
    var userPreferences by remember { mutableStateOf(prefs.userPreferences) }
    val appCtx = androidx.compose.ui.platform.LocalContext.current
    var fastNoThinking by remember { mutableStateOf(prefs.fastNoThinking) }
    var cloudAsrEnabled by remember { mutableStateOf(prefs.cloudAsrEnabled) }
    var connTestResult by remember { mutableStateOf<String?>(null) }
    var testingConn by remember { mutableStateOf(false) }
    var workflows by remember { mutableStateOf(prefs.getWorkflows()) }
    var newWfName by remember { mutableStateOf("") }
    var newWfSteps by remember { mutableStateOf("") }
    val coroutineScope = rememberCoroutineScope()
    var apiKey by remember { mutableStateOf(prefs.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    var approvalMode by remember { mutableStateOf(prefs.approvalMode) }
    var shareHints by remember { mutableStateOf(prefs.shareControlHints) }
    var somVisualEnabled by remember { mutableStateOf(prefs.somVisualEnabled) }
    var maxAgentTurns by remember { mutableStateOf(prefs.maxAgentTurns) }
    var alwaysReadyVoice by remember { mutableStateOf(prefs.alwaysReadyVoice) }
    var wakeWord by remember { mutableStateOf(prefs.wakeWord) }
    var hyperIslandEnabled by remember { mutableStateOf(prefs.hyperIslandEnabled) }
    var ambientGlowEnabled by remember { mutableStateOf(prefs.ambientGlowEnabled) }
    var selectedTab by remember { mutableIntStateOf(0) } // 0: 首页, 1: 技能, 2: 设置
    var selfCheckResult by remember { mutableStateOf<String?>(null) }

    val presets = remember {
        listOf(
            ModelPreset("阿里百炼 Qwen3.8", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3.8-flash", suggested = true),
            ModelPreset("Gemini (AIza...)", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
            ModelPreset("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
            ModelPreset("OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash"),
            ModelPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
            ModelPreset("Ollama 局域网", "http://127.0.0.1:11434/v1", "qwen2.5vl:7b"),
            ModelPreset("本地零模型", "", "")
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(OpenskyTokens.SkyTop, OpenskyTokens.SkyMid, OpenskyTokens.SkyTop)
                )
            )
    ) {
        NightMountainBackdrop(modifier = Modifier.fillMaxWidth().height(230.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Hero Header ("Opensky 浮光")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(OpenskyTokens.Sky, OpenskyTokens.Indigo)))
                        .border(1.dp, OpenskyTokens.TextPrimary.copy(alpha = 0.40f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Opensky 浮光", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = OpenskyTokens.TextPrimary)
                    Text("随时待命的随行视觉与语音助手", fontSize = 13.sp, color = OpenskyTokens.TextSecondary)
                }
                StatusPill(
                    text = if (running) "待命中" else if (accOk && ovlOk) "已就绪" else "待授权",
                    color = if (running || (accOk && ovlOk)) OpenskyTokens.Ok else OpenskyTokens.Warn
                )
            }

            // Clean 3-Tab Segmented Navigation (首页 / 技能 / 设置)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(OpenskyTokens.Well)
                    .border(1.dp, OpenskyTokens.Line, CircleShape)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf("首页", "技能与偏好", "模型与设置").forEachIndexed { idx, label ->
                    val active = selectedTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(if (active) OpenskyTokens.Accent else Color.Transparent)
                            .clickable { selectedTab = idx }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) Color.White else OpenskyTokens.TextSecondary
                        )
                    }
                }
            }

            if (selectedTab == 0) {
            // Primary Hero CTA Card (Consumer-grade copy)
            GlassCard {
                Text(
                    text = if (running) "浮光正在待命" else "唤起随行浮光",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpenskyTokens.TextPrimary
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (running)
                        "任务完成后仅在顶部轻提示，不打断当前画面；点胶囊左侧 ✦ 可展开快捷菜单。也可从控制中心添加「浮光助手」磁贴一键唤起。"
                    else
                        "一句话调节音量亮度、打开应用或跨应用执行复杂任务（支持最高 $maxAgentTurns 步自动规划）。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = OpenskyTokens.TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                ToggleRow("随时待命唤醒（零 Token 本地静音监听，说「$wakeWord…」直达）", alwaysReadyVoice) { enabled ->
                    alwaysReadyVoice = enabled
                    prefs.alwaysReadyVoice = enabled
                    if (OverlayService.isRunning) {
                        appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_VOICE))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        onClick = { onToggleOverlay(!running) },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (running) OpenskyTokens.Stop else Color.White,
                            contentColor = OpenskyTokens.OnLight
                        )
                    ) {
                        Icon(
                            if (running) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (running) "收起浮光" else "唤起浮光",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }

            // Permissions Card (Rule 8: Whole rows are buttons)
            GlassCard {
                Text("系统权限", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text("点击任意一行前往开启", fontSize = 13.sp, color = OpenskyTokens.TextHint)
                Spacer(Modifier.height(10.dp))

                PermissionRow(
                    icon = Icons.Rounded.TouchApp,
                    title = "点击与滑动屏幕",
                    subtitle = "用于本地控件编号、无障碍直触与手势",
                    granted = accOk,
                    onClick = onOpenAccessibility
                )
                Spacer(Modifier.height(8.dp))
                PermissionRow(
                    icon = Icons.Rounded.Layers,
                    title = "在应用上方展示浮光胶囊",
                    subtitle = "用于在任意页面轻巧呼出浮光胶囊与完成提示",
                    granted = ovlOk,
                    onClick = onOpenOverlay
                )
                Spacer(Modifier.height(8.dp))
                PermissionRow(
                    icon = Icons.Rounded.Mic,
                    title = "让 Opensky 听见你",
                    subtitle = "流式语音抢跑识别，不开启也可用文字输入",
                    granted = micOk,
                    onClick = onRequestMic
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Spacer(Modifier.height(8.dp))
                    PermissionRow(
                        icon = Icons.Rounded.NotificationsActive,
                        title = "超级岛与实时动态通知（澎湃 4.0 / Android 13+）",
                        subtitle = "开启后在小米超级岛与状态栏实时展示任务进度与停止按钮",
                        granted = notifOk,
                        onClick = onRequestNotif
                    )
                }
                Spacer(Modifier.height(8.dp))
                val oemProfile = remember { OemPermissionHelper.detectOemProfile() }
                val writeSettingsOk = OemPermissionHelper.canWriteSystemSettings(appCtx)
                val batteryOk = OemPermissionHelper.isIgnoringBatteryOptimizations(appCtx)
                PermissionRow(
                    icon = Icons.Rounded.Tune,
                    title = "修改系统屏幕亮度",
                    subtitle = "开启后可直接说“调亮屏幕”“亮度调到 60%”极速调节",
                    granted = writeSettingsOk,
                    onClick = { OemPermissionHelper.openWriteSettingsPermission(appCtx) }
                )
                Spacer(Modifier.height(8.dp))
                PermissionRow(
                    icon = Icons.Rounded.BatteryChargingFull,
                    title = "${oemProfile.romName} 后台保活与电池优化",
                    subtitle = oemProfile.batteryTip,
                    granted = batteryOk,
                    onClick = { OemPermissionHelper.openBatteryOptimizationSettings(appCtx) }
                )
            }

            // Quick Try Chips
            GlassCard {
                Text("零模型快速体验", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text("点击胶囊立即体验本地极速指令（0 截屏、0 Token）", fontSize = 13.sp, color = OpenskyTokens.TextHint)
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("标注 你好 Opensky", "显示编号", "向下滚动", "打开设置").forEach { sample ->
                        Surface(
                            shape = CircleShape,
                            color = OpenskyTokens.Fill,
                            border = BorderStroke(1.dp, OpenskyTokens.Line),
                            modifier = Modifier.clickable { onQuickCommand(sample) }
                        ) {
                            Text(
                                text = sample,
                                fontSize = 13.sp,
                                color = OpenskyTokens.TextPrimary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
                var historyItems by remember(tick) { mutableStateOf(prefs.getCommandHistory()) }
                if (historyItems.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("最近执行（点胶囊 ✦ 也可展开）", fontSize = 12.sp, color = OpenskyTokens.TextHint)
                        Text(
                            text = "清空",
                            fontSize = 12.sp,
                            color = OpenskyTokens.Ice,
                            modifier = Modifier.clickable {
                                prefs.clearCommandHistory()
                                historyItems = emptyList()
                            }
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        historyItems.take(8).forEach { cmd ->
                            Surface(
                                shape = CircleShape,
                                color = OpenskyTokens.Well,
                                border = BorderStroke(1.dp, OpenskyTokens.Line),
                                modifier = Modifier.clickable { onQuickCommand(cmd) }
                            ) {
                                Text(
                                    text = "🕘 ${cmd.take(18)}",
                                    fontSize = 12.sp,
                                    color = OpenskyTokens.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }

            } // end Tab 0 (首页)

            if (selectedTab == 2) {
            // AI Provider & Safety Settings
            GlassCard {
                Text("视觉模型与安全", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text("仅在本地指令无法处理时，才将截屏发往你指定的服务", fontSize = 13.sp, color = OpenskyTokens.TextHint)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { preset ->
                        val selected = (preset.baseUrl == baseUrl && preset.model == modelName)
                        Surface(
                            shape = CircleShape,
                            color = if (selected) OpenskyTokens.Accent else OpenskyTokens.Fill,
                            modifier = Modifier.clickable {
                                baseUrl = preset.baseUrl
                                modelName = preset.model
                                prefs.apiBaseUrl = preset.baseUrl
                                prefs.modelName = preset.model
                                if (preset.baseUrl.isEmpty()) {
                                    apiKey = ""
                                    prefs.apiKey = ""
                                }
                            }
                        ) {
                            Text(
                                text = if (preset.suggested) "${preset.label} · 推荐" else preset.label,
                                fontSize = 13.sp,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                OpenskyField(
                    value = baseUrl,
                    onValueChange = {
                        baseUrl = it
                        prefs.apiBaseUrl = it
                    },
                    label = "API Base URL"
                )
                Spacer(Modifier.height(8.dp))
                OpenskyField(
                    value = modelName,
                    onValueChange = {
                        modelName = it
                        prefs.modelName = it
                    },
                    label = "模型名称"
                )
                Spacer(Modifier.height(8.dp))
                OpenskyField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        prefs.apiKey = it
                    },
                    label = "API Key（留空仅用本地指令）",
                    isSecret = !showKey,
                    trailingText = if (showKey) "隐藏" else "显示",
                    onTrailingClick = { showKey = !showKey }
                )

                Spacer(Modifier.height(12.dp))
                Text("权限与确认模式", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ApprovalMode.entries.forEach { m ->
                        val active = approvalMode == m
                        Surface(
                            shape = CircleShape,
                            color = if (active) OpenskyTokens.Ok.copy(alpha = 0.22f) else OpenskyTokens.Fill,
                            border = BorderStroke(1.dp, if (active) OpenskyTokens.Ok else OpenskyTokens.Line),
                            modifier = Modifier.clickable {
                                approvalMode = m
                                prefs.approvalMode = m
                            }
                        ) {
                            Text(
                                text = m.displayName,
                                fontSize = 12.sp,
                                color = if (active) OpenskyTokens.Ok else OpenskyTokens.TextSecondary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OpenskyField(
                    value = liveModelName,
                    onValueChange = {
                        liveModelName = it
                        prefs.liveModelName = it
                    },
                    label = "Gemini Live 实时语音模型（悬浮栏 ⚡ 按钮使用）"
                )
                Spacer(Modifier.height(8.dp))
                ToggleRow("极速自适应思考（常规快路径，复杂/卡顿自动升档深度推理）", fastNoThinking) {
                    fastNoThinking = it
                    prefs.fastNoThinking = it
                }
                ToggleRow("国产手机云端高清语音（免 GMS，同 Key 录音直连识别）", cloudAsrEnabled) {
                    cloudAsrEnabled = it
                    prefs.cloudAsrEnabled = it
                }
                ToggleRow("附带脱敏控件列表（自适应 32–64 个）", shareHints) {
                    shareHints = it
                    prefs.shareControlHints = it
                }
                ToggleRow("离屏视觉编号标注 SoM（截屏自动标号，显著提升点按准确率）", somVisualEnabled) {
                    somVisualEnabled = it
                    prefs.somVisualEnabled = it
                }
                ToggleRow("操作时显示手机最外圈氛围光（呼吸流光边框）", ambientGlowEnabled) {
                    ambientGlowEnabled = it
                    prefs.ambientGlowEnabled = it
                }
                ToggleRow("小米澎湃 OS 4 实时动态（超级岛 / Android 16 零白名单直连）", hyperIslandEnabled) {
                    hyperIslandEnabled = it
                    prefs.hyperIslandEnabled = it
                }
                Spacer(Modifier.height(6.dp))
                val islandCtx = androidx.compose.ui.platform.LocalContext.current
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        onClick = { HyperIslandNotifier(islandCtx).showPreviewDemo() },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        color = OpenskyTokens.SurfaceBottom,
                        border = BorderStroke(1.dp, OpenskyTokens.Line)
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("预览实时动态", fontSize = 12.sp, color = OpenskyTokens.Ice)
                        }
                    }
                    Surface(
                        onClick = { HyperIslandNotifier.openLiveUpdateSettings(islandCtx) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        color = OpenskyTokens.SurfaceBottom,
                        border = BorderStroke(1.dp, OpenskyTokens.Line)
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("开启实时动态权限", fontSize = 12.sp, color = OpenskyTokens.TextPrimary)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("单次任务最大步数（默认 25 步）", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
                    Text("$maxAgentTurns 步", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = OpenskyTokens.Ice)
                }
                Slider(
                    value = maxAgentTurns.toFloat(),
                    onValueChange = {
                        maxAgentTurns = it.toInt().coerceIn(5, 50)
                        prefs.maxAgentTurns = maxAgentTurns
                    },
                    valueRange = 5f..50f,
                    steps = 8
                )
                OpenskyField(
                    value = wakeWord,
                    onValueChange = {
                        wakeWord = it
                        prefs.wakeWord = it
                    },
                    label = "本地待命唤醒词（默认：浮光，同时支持 Opensky）"
                )
                Spacer(Modifier.height(8.dp))
                Text("语音回复模式（默认静音，不想一直出声可选「静音」）", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VoiceReplyMode.entries.forEach { mode ->
                        val active = voiceReplyMode == mode
                        Surface(
                            shape = CircleShape,
                            color = if (active) OpenskyTokens.Sky.copy(alpha = 0.22f) else OpenskyTokens.Fill,
                            border = BorderStroke(1.dp, if (active) OpenskyTokens.Sky else OpenskyTokens.Line),
                            modifier = Modifier.clickable {
                                voiceReplyMode = mode
                                prefs.voiceReplyMode = mode
                            }
                        ) {
                            Text(
                                text = mode.displayName,
                                fontSize = 12.sp,
                                color = if (active) OpenskyTokens.Ice else OpenskyTokens.TextSecondary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text("灵动岛 / 悬浮形态（按机型挖孔自动适配）", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IslandDisplayMode.entries.forEach { mode ->
                        val active = islandMode == mode
                        Surface(
                            shape = CircleShape,
                            color = if (active) OpenskyTokens.Indigo.copy(alpha = 0.25f) else OpenskyTokens.Fill,
                            border = BorderStroke(1.dp, if (active) OpenskyTokens.Indigo else OpenskyTokens.Line),
                            modifier = Modifier.clickable {
                                islandMode = mode
                                prefs.islandDisplayMode = mode
                                if (OverlayService.isRunning) {
                                    appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_ISLAND))
                                }
                            }
                        ) {
                            Text(
                                text = mode.displayName,
                                fontSize = 12.sp,
                                color = if (active) OpenskyTokens.TextPrimary else OpenskyTokens.TextSecondary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
                val cutoutDiag = remember(islandMode) {
                    val info = CutoutDetector.detect(islandCtx)
                    val posLabel = when (info.position) {
                        CutoutPosition.CENTER -> "居中挖孔"
                        CutoutPosition.LEFT -> "左上挖孔"
                        CutoutPosition.RIGHT -> "右上挖孔"
                        CutoutPosition.NONE -> "无挖孔"
                    }
                    val srcLabel = if (info.isEstimated) "估算" else "实测"
                    "挖孔：$posLabel · 顶栏 ${info.safeInsetTop}px · $srcLabel"
                }
                var lastSliderPreviewMs by remember { mutableStateOf(0L) }
                Spacer(Modifier.height(6.dp))
                Text(cutoutDiag, fontSize = 11.sp, color = OpenskyTokens.TextHint)
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("灵动岛位置微调（X: ${islandOffsetX}px / Y: ${islandOffsetY}px）", fontSize = 12.sp, color = OpenskyTokens.TextSecondary)
                    Text(
                        text = "重置",
                        fontSize = 12.sp,
                        color = OpenskyTokens.Ice,
                        modifier = Modifier.clickable {
                            islandOffsetX = 0
                            islandOffsetY = 0
                            prefs.islandOffsetX = 0
                            prefs.islandOffsetY = 0
                            if (OverlayService.isRunning) {
                                appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_ISLAND))
                            }
                        }
                    )
                }
                Slider(
                    value = islandOffsetX.toFloat(),
                    onValueChange = {
                        islandOffsetX = it.toInt()
                        val now = System.currentTimeMillis()
                        if (OverlayService.isRunning && now - lastSliderPreviewMs >= 60L) {
                            lastSliderPreviewMs = now
                            prefs.islandOffsetX = islandOffsetX
                            appCtx.startService(
                                Intent(appCtx, OverlayService::class.java)
                                    .setAction(OverlayService.ACTION_REFRESH_ISLAND)
                                    .putExtra("animate", false)
                            )
                        }
                    },
                    onValueChangeFinished = {
                        prefs.islandOffsetX = islandOffsetX
                        if (OverlayService.isRunning) {
                            appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_ISLAND))
                        }
                    },
                    valueRange = -120f..120f
                )
                Slider(
                    value = islandOffsetY.toFloat(),
                    onValueChange = {
                        islandOffsetY = it.toInt()
                        val now = System.currentTimeMillis()
                        if (OverlayService.isRunning && now - lastSliderPreviewMs >= 60L) {
                            lastSliderPreviewMs = now
                            prefs.islandOffsetY = islandOffsetY
                            appCtx.startService(
                                Intent(appCtx, OverlayService::class.java)
                                    .setAction(OverlayService.ACTION_REFRESH_ISLAND)
                                    .putExtra("animate", false)
                            )
                        }
                    },
                    onValueChangeFinished = {
                        prefs.islandOffsetY = islandOffsetY
                        if (OverlayService.isRunning) {
                            appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_ISLAND))
                        }
                    },
                    valueRange = -60f..120f
                )

                Spacer(Modifier.height(10.dp))
                Text("个性化指令（Custom Instructions）", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(4.dp))
                OpenskyField(
                    value = userPreferences,
                    onValueChange = {
                        userPreferences = it
                        prefs.userPreferences = it
                    },
                    label = "例：放歌优先用网易云音乐；回复简短；不要自动发送消息"
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("放歌用网易云音乐", "放歌用汽水音乐", "回复尽量简短", "不自动发消息").forEach { tip ->
                        Surface(
                            shape = CircleShape,
                            color = OpenskyTokens.Fill,
                            border = BorderStroke(1.dp, OpenskyTokens.Line),
                            modifier = Modifier.clickable {
                                val updated = if (userPreferences.isBlank()) tip
                                else if (userPreferences.contains(tip)) userPreferences
                                else "$userPreferences；$tip"
                                userPreferences = updated
                                prefs.userPreferences = updated
                            }
                        ) {
                            Text(
                                text = "+ $tip",
                                fontSize = 11.sp,
                                color = OpenskyTokens.TextSecondary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = OpenskyTokens.Fill,
                        modifier = Modifier.clickable(enabled = !testingConn) {
                            prefs.apiBaseUrl = baseUrl
                            prefs.modelName = modelName
                            prefs.liveModelName = liveModelName
                            prefs.apiKey = apiKey
                            testingConn = true
                            connTestResult = "正在测试 API 连接..."
                            coroutineScope.launch {
                                try {
                                    val res = VisionAiClient(prefs).testConnection()
                                    connTestResult = if (res.ok) "✓ ${res.message}" else "✕ ${res.message}"
                                } catch (t: Throwable) {
                                    connTestResult = "✕ 连接测试异常：${t.message?.take(80) ?: "未知错误"}"
                                } finally {
                                    testingConn = false
                                }
                            }
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(if (testingConn) "测试中..." else "测试连接", fontSize = 13.sp, color = OpenskyTokens.Ice)
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = OpenskyTokens.Fill,
                        modifier = Modifier.clickable {
                            val r = LocalCommandRouter()
                            val c1 = r.route("显示编号") != null
                            val c2 = RiskClassifier.classifyLabel("确认支付 ¥99").wire == "pay"
                            val c3 = ControlNormalizer.cleanName("sk-secret123456").isEmpty()
                            selfCheckResult = if (c1 && c2 && c3)
                                "✓ 本地路由、支付风控、密钥脱敏 3/3 自检通过"
                            else
                                "✕ 自检存在异常"
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.VerifiedUser, null, tint = OpenskyTokens.Ok, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("核心自检", fontSize = 13.sp, color = OpenskyTokens.TextPrimary)
                        }
                    }

                    Button(
                        onClick = {
                            prefs.apiBaseUrl = baseUrl
                            prefs.modelName = modelName
                            prefs.liveModelName = liveModelName
                            prefs.apiKey = apiKey
                            prefs.approvalMode = approvalMode
                            prefs.shareControlHints = shareHints
                            prefs.somVisualEnabled = somVisualEnabled
                            prefs.voiceReplyMode = voiceReplyMode
                            prefs.fastNoThinking = fastNoThinking
                            prefs.cloudAsrEnabled = cloudAsrEnabled
                            prefs.ambientGlowEnabled = ambientGlowEnabled
                            prefs.hyperIslandEnabled = hyperIslandEnabled
                            prefs.maxAgentTurns = maxAgentTurns
                            prefs.wakeWord = wakeWord
                            prefs.islandDisplayMode = islandMode
                            prefs.islandOffsetX = islandOffsetX
                            prefs.islandOffsetY = islandOffsetY
                            prefs.userPreferences = userPreferences
                            prefs.alwaysReadyVoice = alwaysReadyVoice
                            if (OverlayService.isRunning) {
                                appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_ISLAND))
                                appCtx.startService(Intent(appCtx, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_VOICE))
                            }
                            onSaveToast("配置已保存并同步到浮光")
                        },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = OpenskyTokens.OnLight
                        )
                    ) {
                        Icon(Icons.Rounded.Key, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("保存并同步到浮光", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                }

                connTestResult?.let { res ->
                    Spacer(Modifier.height(8.dp))
                    Text(res, fontSize = 13.sp, color = if (res.startsWith("✓")) OpenskyTokens.Ok else OpenskyTokens.Stop)
                }
                selfCheckResult?.let { res ->
                    Spacer(Modifier.height(6.dp))
                    Text(res, fontSize = 13.sp, color = OpenskyTokens.Ok)
                }
            }

            } // end Tab 2 (模型与设置)

            if (selectedTab == 1) {
            // Saved Workflows Management Card (aligned with opensky/app/workflows.js)
            GlassCard {
                Text("快捷工作流（Workflows）", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OpenskyTokens.TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text("对齐原版工作流引擎，在悬浮栏说「运行工作流 名称」或支持 {{变量}} 传参", fontSize = 12.sp, color = OpenskyTokens.TextHint)
                Spacer(Modifier.height(10.dp))

                workflows.forEach { wf ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(wf.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
                            Text(
                                wf.commands.joinToString(" → "),
                                fontSize = 12.sp,
                                color = OpenskyTokens.TextSecondary
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = OpenskyTokens.Accent.copy(alpha = 0.22f),
                            border = BorderStroke(1.dp, OpenskyTokens.Ice.copy(alpha = 0.5f)),
                            modifier = Modifier.clickable {
                                onQuickCommand("运行工作流 ${wf.name}")
                            }
                        ) {
                            Text(
                                "运行",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = OpenskyTokens.Ice,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            shape = CircleShape,
                            color = OpenskyTokens.Fill,
                            modifier = Modifier.clickable {
                                prefs.deleteWorkflow(wf.name)
                                workflows = prefs.getWorkflows()
                                onSaveToast("已删除工作流：${wf.name}")
                            }
                        ) {
                            Text(
                                "删除",
                                fontSize = 12.sp,
                                color = OpenskyTokens.Stop,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                OpenskyField(value = newWfName, onValueChange = { newWfName = it }, label = "新工作流名称（如：查天气）")
                Spacer(Modifier.height(6.dp))
                OpenskyField(value = newWfSteps, onValueChange = { newWfSteps = it }, label = "步骤（用分号隔开，如：打开 设置；等待；点击 蓝牙）")
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Surface(
                        shape = CircleShape,
                        color = OpenskyTokens.Accent,
                        modifier = Modifier.clickable {
                            val steps = newWfSteps.split(Regex("[;；\n]+")).map { it.trim() }.filter { it.isNotEmpty() }
                            if (newWfName.isBlank() || steps.isEmpty()) {
                                onSaveToast("请填写工作流名称和至少一个步骤")
                            } else {
                                prefs.upsertWorkflow(SavedWorkflow(newWfName.trim(), steps))
                                workflows = prefs.getWorkflows()
                                newWfName = ""
                                newWfSteps = ""
                                onSaveToast("工作流已保存")
                            }
                        }
                    ) {
                        Text(
                            "+ 添加工作流",
                            fontSize = 13.sp,
                            color = Color.White,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            } // end Tab 1 (技能与偏好)

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun GlassCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.verticalGradient(listOf(OpenskyTokens.SurfaceTop, OpenskyTokens.SurfaceBottom)))
            .border(1.dp, OpenskyTokens.Line, RoundedCornerShape(20.dp))
            .padding(18.dp)
    ) {
        content()
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(OpenskyTokens.Fill)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(if (granted) OpenskyTokens.Ok.copy(alpha = 0.15f) else OpenskyTokens.Warn.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (granted) OpenskyTokens.Ok else OpenskyTokens.Warn,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = OpenskyTokens.TextPrimary)
            Text(subtitle, fontSize = 13.sp, color = OpenskyTokens.TextHint)
        }
        Spacer(Modifier.width(8.dp))
        if (granted) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = OpenskyTokens.Ok, modifier = Modifier.size(20.dp))
        } else {
            Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = OpenskyTokens.TextHint, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Surface(
        shape = CircleShape,
        color = color.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f))
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun OpenskyField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    isSecret: Boolean = false,
    trailingText: String? = null,
    onTrailingClick: (() -> Unit)? = null
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 13.sp) },
        singleLine = true,
        visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (trailingText != null && onTrailingClick != null) {
            {
                Text(
                    trailingText,
                    fontSize = 12.sp,
                    color = OpenskyTokens.Ice,
                    modifier = Modifier.clickable(onClick = onTrailingClick).padding(end = 12.dp)
                )
            }
        } else null,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = OpenskyTokens.Ice,
            unfocusedBorderColor = OpenskyTokens.Line,
            focusedContainerColor = OpenskyTokens.Well,
            unfocusedContainerColor = OpenskyTokens.Well,
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedLabelColor = OpenskyTokens.Ice,
            unfocusedLabelColor = OpenskyTokens.TextHint
        ),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Shield, null, tint = OpenskyTokens.Ice, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, fontSize = 14.sp, color = OpenskyTokens.TextSecondary, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = OpenskyTokens.Accent)
        )
    }
}

@Composable
private fun NightMountainBackdrop(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        // Subtle starfield
        val stars = listOf(
            0.12f to 0.18f, 0.28f to 0.11f, 0.45f to 0.22f, 0.68f to 0.14f,
            0.84f to 0.26f, 0.91f to 0.12f, 0.36f to 0.34f, 0.74f to 0.31f
        )
        stars.forEach { (sx, sy) ->
            drawCircle(OpenskyTokens.TextPrimary.copy(alpha = 0.40f), radius = 2.5f, center = Offset(w * sx, h * sy))
        }
        // Soft horizon glow
        drawCircle(
            brush = Brush.radialGradient(
                listOf(OpenskyTokens.Sky.copy(alpha = 0.27f), Color.Transparent),
                center = Offset(w * 0.75f, h * 0.4f),
                radius = w * 0.65f
            ),
            radius = w * 0.65f,
            center = Offset(w * 0.75f, h * 0.4f)
        )
        // Distant mountain ridge silhouette
        val ridge = Path().apply {
            moveTo(0f, h)
            lineTo(0f, h * 0.72f)
            lineTo(w * 0.24f, h * 0.56f)
            lineTo(w * 0.48f, h * 0.70f)
            lineTo(w * 0.74f, h * 0.48f)
            lineTo(w, h * 0.66f)
            lineTo(w, h)
            close()
        }
        drawPath(ridge, OpenskyTokens.SkyTop.copy(alpha = 0.45f))
    }
}
