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
                        .background(
                            Brush.verticalGradient(
                                listOf(OpenskyTokens.SkyTop, Color(0xFF0A1938), Color(0xFF060E22))
                            )
                        )
                        .background(
                            Brush.radialGradient(
                                colors = listOf(Color(0x33268BFF), Color.Transparent),
                                center = Offset(920f, 180f),
                                radius = 780f
                            )
                        )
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
                                else -> SettingsTabScreen(state = state, vm = vm)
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
        Triple(0, "✦", "首页"),
        Triple(1, "🛡", "技能与隐私"),
        Triple(2, "⚙", "设置")
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xEB0E1A33))
                .border(1.dp, Color(0x3066D7FF), RoundedCornerShape(24.dp))
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            tabs.forEach { (idx, icon, label) ->
                val active = selectedTab == idx
                val shape = RoundedCornerShape(18.dp)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(if (active) Color(0x2E268BFF) else Color.Transparent)
                        .border(1.dp, if (active) Color(0x6666D7FF) else Color.Transparent, shape)
                        .clickable { onSelect(idx) }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(icon, fontSize = 16.sp, color = if (active) OpenskyTokens.Ice else OpenskyTokens.TextHint)
                    Text(
                        text = label,
                        fontSize = 11.5.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) Color.White else OpenskyTokens.TextHint
                    )
                }
            }
        }
    }
}
