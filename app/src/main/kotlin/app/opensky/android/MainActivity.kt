package app.opensky.android

import android.Manifest
import android.content.Intent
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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.opensky.android.ui.DiagnosticSheet
import app.opensky.android.ui.HomeTabScreen
import app.opensky.android.ui.LiquidGlassBackdrop
import app.opensky.android.ui.LocalSoraPalette
import app.opensky.android.ui.MainSettingsViewModel
import app.opensky.android.ui.SettingsTabScreen
import app.opensky.android.ui.SkillsPrivacyTabScreen
import app.opensky.android.ui.SoraTheme

/**
 * Slim 3-Tab Sora MainActivity (v3.6.0 adaptive Light/Dark minimalist shell).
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        )
        vm = MainSettingsViewModel(applicationContext)
        refreshRuntimeFlags()

        setContent {
            SoraTheme {
                val state by vm.uiState.collectAsState()
                var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                var showDiagnostics by rememberSaveable { mutableStateOf(false) }

                LiquidGlassBackdrop {
                    Scaffold(
                        containerColor = Color.Transparent,
                        bottomBar = {
                            AuroraBottomNavBar(
                                selectedTab = selectedTab,
                                onSelect = { selectedTab = it }
                            )
                        }
                    ) { padding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding)
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        ) {
                            AnimatedContent(
                                targetState = selectedTab,
                                transitionSpec = {
                                    val dir = if (targetState > initialState) 1 else -1
                                    val slideSpring = spring<IntOffset>(dampingRatio = 0.82f, stiffness = 380f)
                                    val floatSpring = spring<Float>(dampingRatio = 0.82f, stiffness = 380f)
                                    (slideInHorizontally(animationSpec = slideSpring) { dir * it / 10 } +
                                        fadeIn(animationSpec = floatSpring) +
                                        scaleIn(initialScale = 0.985f, animationSpec = floatSpring))
                                        .togetherWith(
                                            slideOutHorizontally(animationSpec = slideSpring) { -dir * it / 10 } +
                                                fadeOut(animationSpec = tween(150)) +
                                                scaleOut(targetScale = 0.985f, animationSpec = tween(150))
                                        )
                                },
                                label = "mainTabTransition"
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
                        DiagnosticSheet(onDismiss = { showDiagnostics = false })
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
    onSelect: (Int) -> Unit
) {
    val palette = LocalSoraPalette.current
    val tabs = listOf(
        0 to "首页",
        1 to "偏好",
        2 to "设置"
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = 24.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(999.dp))
                .background(Brush.verticalGradient(listOf(palette.navBarTop, palette.navBarBottom)))
                .border(
                    BorderStroke(
                        0.75.dp,
                        Brush.verticalGradient(listOf(palette.specularTop, palette.line, palette.specularBottom))
                    ),
                    RoundedCornerShape(999.dp)
                )
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            tabs.forEach { (idx, label) ->
                val active = selectedTab == idx
                val shape = RoundedCornerShape(999.dp)
                val interactionSource = remember { MutableInteractionSource() }
                val pressed by interactionSource.collectIsPressedAsState()
                val scale by animateFloatAsState(
                    targetValue = if (pressed) 0.95f else 1f,
                    animationSpec = spring(dampingRatio = 0.65f, stiffness = 540f),
                    label = "navTabScale"
                )
                val pillBg by animateColorAsState(
                    targetValue = if (active) palette.ctaBg else Color.Transparent,
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
                    label = "navPillBg"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (active) palette.ctaInk else palette.textSecondary,
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
                    label = "navLabelColor"
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .scale(scale)
                        .clip(shape)
                        .background(pillBg)
                        .clickable(interactionSource = interactionSource, indication = null) { onSelect(idx) }
                        .padding(vertical = 11.dp),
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
