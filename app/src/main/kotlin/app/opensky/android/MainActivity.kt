package app.opensky.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.opensky.android.agent.TaskTraceExporter
import app.opensky.android.agent.TaskTraceRecorder
import app.opensky.android.ui.DiagnosticSheet
import app.opensky.android.ui.HomeTabScreen
import app.opensky.android.ui.LiquidGlassBackdrop
import app.opensky.android.ui.LocalSoraPalette
import app.opensky.android.ui.MainSettingsViewModel
import app.opensky.android.ui.SettingsTabScreen
import app.opensky.android.ui.SkillsPrivacyTabScreen
import app.opensky.android.ui.SoraTheme
import kotlinx.coroutines.launch

/**
 * Slim 3-Tab Sora MainActivity (v4.0.1 — GPU-warm HorizontalPager & physics-coupled pill nav).
 */
class MainActivity : ComponentActivity() {
    private lateinit var vm: MainSettingsViewModel
    private var micGranted by mutableStateOf(false)
    private var overlayRunning by mutableStateOf(false)
    private var hasOverlayPerm by mutableStateOf(false)
    private var hasA11yPerm by mutableStateOf(false)

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> micGranted = granted }

    private val saveTraceZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            val ok = TaskTraceExporter.writeZipToUri(applicationContext, uri)
            Toast.makeText(
                this,
                if (ok) "任务诊断包已保存" else "保存失败，请重试",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        )
        TaskTraceRecorder.init(applicationContext)
        vm = MainSettingsViewModel(applicationContext)
        refreshRuntimeFlags()

        setContent {
            SoraTheme {
                val state by vm.uiState.collectAsState()
                val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
                val coroutineScope = rememberCoroutineScope()
                var showDiagnostics by rememberSaveable { mutableStateOf(false) }

                LiquidGlassBackdrop {
                    Scaffold(
                        containerColor = Color.Transparent,
                        bottomBar = {
                            AuroraBottomNavBar(
                                selectedTab = pagerState.currentPage,
                                pagePosition = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                                    .coerceIn(0f, 2f),
                                onSelect = { target ->
                                    if (target != pagerState.currentPage) {
                                        coroutineScope.launch {
                                            pagerState.animateScrollToPage(
                                                page = target,
                                                animationSpec = spring(
                                                    dampingRatio = 0.88f,
                                                    stiffness = 460f
                                                )
                                            )
                                        }
                                    }
                                }
                            )
                        }
                    ) { padding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding)
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        ) {
                            HorizontalPager(
                                state = pagerState,
                                beyondBoundsPageCount = 2,
                                modifier = Modifier.fillMaxSize()
                            ) { tab ->
                                when (tab) {
                                    0 -> HomeTabScreen(
                                        state = state,
                                        overlayRunning = overlayRunning,
                                        hasOverlayPerm = hasOverlayPerm,
                                        hasA11yPerm = hasA11yPerm,
                                        hasMicPerm = micGranted,
                                        onToggleOverlay = { toggleOverlayService() },
                                        onTriggerVoice = { triggerVoiceOverlay() },
                                        onOpenOverlayPerm = {
                                            startActivity(
                                                Intent(
                                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                    Uri.parse("package:$packageName")
                                                )
                                            )
                                        },
                                        onOpenA11yPerm = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                                        onRequestMicPerm = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                                        onOpenAppDetails = {
                                            startActivity(
                                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                                            )
                                        },
                                        onOpenDiagnostics = { showDiagnostics = true },
                                        onQuickCommand = { cmd -> dispatchCommandToOverlay(cmd) }
                                    )
                                    1 -> SkillsPrivacyTabScreen(
                                        state = state,
                                        vm = vm,
                                        onRunWorkflow = { wfName -> dispatchCommandToOverlay("执行快捷指令 $wfName") }
                                    )
                                    else -> SettingsTabScreen(
                                        state = state,
                                        vm = vm,
                                        onOpenDiagnostics = { showDiagnostics = true }
                                    )
                                }
                            }
                        }
                    }

                    if (showDiagnostics) {
                        DiagnosticSheet(
                            onDismiss = { showDiagnostics = false },
                            onShareTraceZip = {
                                runCatching {
                                    val zipFile = TaskTraceExporter.exportToCacheZip(applicationContext)
                                    val intent = TaskTraceExporter.buildShareIntent(applicationContext, zipFile)
                                    startActivity(Intent.createChooser(intent, "分享 Sora 任务诊断包"))
                                }.onFailure {
                                    Toast.makeText(this@MainActivity, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onSaveTraceZip = {
                                saveTraceZipLauncher.launch(TaskTraceExporter.suggestedFileName())
                            },
                            onCopyLatestTrace = {
                                val md = TaskTraceRecorder.formatLatestMarkdown()
                                val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("sora_trace", md))
                                Toast.makeText(this@MainActivity, "已复制最新任务轨迹（Markdown）", Toast.LENGTH_SHORT).show()
                            },
                            onClearTraces = {
                                TaskTraceRecorder.clearAll()
                                Toast.makeText(this@MainActivity, "已清空任务日志", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        OverlayService.onOwnAppForegroundChanged(true)
        refreshRuntimeFlags()
    }

    override fun onPause() {
        OverlayService.onOwnAppForegroundChanged(false)
        super.onPause()
    }

    override fun onDestroy() {
        vm.destroy()
        super.onDestroy()
    }

    private fun refreshRuntimeFlags() {
        micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        hasOverlayPerm = Settings.canDrawOverlays(this)
        hasA11yPerm = OpenskyAccessibilityService.instance != null
        overlayRunning = OverlayService.isRunning
    }

    private fun toggleOverlayService() {
        if (OverlayService.isRunning) {
            OverlayService.stop(this)
            overlayRunning = false
        } else {
            OverlayService.start(this, triggerVoice = false)
            overlayRunning = true
        }
    }

    private fun triggerVoiceOverlay() {
        OverlayService.start(this, triggerVoice = true)
        overlayRunning = true
    }

    private fun dispatchCommandToOverlay(cmd: String) {
        OverlayService.runCommand(this, cmd)
        overlayRunning = true
    }
}

@Composable
private fun AuroraBottomNavBar(
    selectedTab: Int,
    pagePosition: Float,
    onSelect: (Int) -> Unit
) {
    val palette = LocalSoraPalette.current
    val tabs = remember {
        listOf(
            0 to "首页",
            1 to "偏好",
            2 to "设置"
        )
    }
    val barShape = remember { RoundedCornerShape(999.dp) }
    val barBgBrush = remember(palette.navBarTop, palette.navBarBottom) {
        Brush.verticalGradient(listOf(palette.navBarTop, palette.navBarBottom))
    }
    val barBorderBrush = remember(palette.specularTop, palette.line, palette.specularBottom) {
        Brush.verticalGradient(listOf(palette.specularTop, palette.line, palette.specularBottom))
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = 24.dp, vertical = 10.dp)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .clip(barShape)
                .background(barBgBrush)
                .border(BorderStroke(0.75.dp, barBorderBrush), barShape)
                .padding(5.dp)
        ) {
            val slotWidth = maxWidth / tabs.size
            // GPU-driven physics-coupled sliding indicator pill
            Box(
                modifier = Modifier
                    .width(slotWidth)
                    .fillMaxHeight()
                    .graphicsLayer {
                        translationX = pagePosition * slotWidth.toPx()
                    }
                    .clip(barShape)
                    .background(palette.ctaBg)
            )
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.Start
            ) {
                tabs.forEach { (idx, label) ->
                    val active = selectedTab == idx
                    val interactionSource = remember { MutableInteractionSource() }
                    val pressed by interactionSource.collectIsPressedAsState()
                    val scale by animateFloatAsState(
                        targetValue = if (pressed) 0.94f else 1f,
                        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
                        label = "navTabScale"
                    )
                    val labelColor by animateColorAsState(
                        targetValue = if (active) palette.ctaInk else palette.textSecondary,
                        animationSpec = tween(140),
                        label = "navLabelColor"
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .heightIn(min = 48.dp)
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            }
                            .clip(barShape)
                            .clickable(interactionSource = interactionSource, indication = null) { onSelect(idx) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.5.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = labelColor
                        )
                    }
                }
            }
        }
    }
}
