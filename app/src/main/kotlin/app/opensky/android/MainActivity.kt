package app.opensky.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.opensky.android.ui.DiagnosticSheet
import app.opensky.android.ui.HomeTabScreen
import app.opensky.android.ui.MainSettingsViewModel
import app.opensky.android.ui.OpenskyTokens
import app.opensky.android.ui.SettingsTabScreen
import app.opensky.android.ui.SkillsPrivacyTabScreen

/**
 * Slim 3-Tab MainActivity (v3.0 polished night-sky aurora shell).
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
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        vm = MainSettingsViewModel(applicationContext)
        refreshRuntimeFlags()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = OpenskyTokens.SkyTop,
                    surface = OpenskyTokens.SurfaceSolid,
                    primary = OpenskyTokens.Ice,
                    secondary = OpenskyTokens.Sky
                )
            ) {
                val state by vm.uiState.collectAsState()
                var selectedTab by remember { mutableIntStateOf(0) }
                var showDiagnostics by remember { mutableStateOf(false) }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(OpenskyTokens.SkyTop)
                ) {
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
                                .statusBarsPadding()
                                .padding(padding)
                        ) {
                            when (selectedTab) {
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
                                    onRunWorkflow = { wfName -> dispatchCommandToOverlay("运行工作流 $wfName") }
                                )
                                else -> SettingsTabScreen(
                                    state = state,
                                    vm = vm,
                                    onOpenDiagnostics = { showDiagnostics = true }
                                )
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
        refreshRuntimeFlags()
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
    val tabs = listOf(
        0 to "首页",
        1 to "偏好",
        2 to "设置"
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xF0111113))
                .border(0.5.dp, OpenskyTokens.Line, RoundedCornerShape(999.dp))
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            tabs.forEach { (idx, label) ->
                val active = selectedTab == idx
                val shape = RoundedCornerShape(999.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(if (active) Color(0xFFF5F5F7) else Color.Transparent)
                        .clickable { onSelect(idx) }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        fontSize = 13.5.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (active) Color(0xFF0A0A0C) else OpenskyTokens.TextSecondary
                    )
                }
            }
        }
    }
}
