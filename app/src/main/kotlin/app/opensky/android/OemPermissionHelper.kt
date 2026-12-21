package app.opensky.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

data class OemProfile(
    val romName: String,
    val batteryTip: String,
    val overlayTip: String,
    val autostartComponents: List<Pair<String, String>>
)

object OemPermissionHelper {

    fun detectOemProfile(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): OemProfile {
        val m = "$manufacturer $brand".lowercase()
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> OemProfile(
                romName = "澎湃 OS / MIUI",
                batteryTip = "建议在省电策略中选择「无限制」并开启自启动，防止悬浮条后台被清理",
                overlayTip = "若提示受限，请在应用权限中开启「后台弹出界面」与「显示悬浮窗」",
                autostartComponents = listOf(
                    "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    "com.miui.powerkeeper" to "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                )
            )
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") -> OemProfile(
                romName = "ColorOS",
                batteryTip = "请在电池管理中开启「允许完全后台行为」与「允许自启动」",
                overlayTip = "请在应用权限中开启悬浮窗权限并关闭后台冻结",
                autostartComponents = listOf(
                    "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                    "com.oplus.battery" to "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                )
            )
            m.contains("vivo") || m.contains("iqoo") -> OemProfile(
                romName = "OriginOS / FuntouchOS",
                batteryTip = "请在电池与高耗电管理中允许 Opensky 后台高耗电与自启动",
                overlayTip = "请在 i管家 -> 权限管理中开启悬浮窗与后台弹出界面",
                autostartComponents = listOf(
                    "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                    "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                )
            )
            m.contains("honor") || m.contains("huawei") -> OemProfile(
                romName = "MagicOS / HarmonyOS",
                batteryTip = "请在应用启动管理中改为「手动管理」并允许自启动与后台活动",
                overlayTip = "请在系统设置 -> 应用 -> 悬浮窗中允许 Opensky 显示",
                autostartComponents = listOf(
                    "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.hihonor.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            )
            m.contains("samsung") -> OemProfile(
                romName = "One UI",
                batteryTip = "建议在电池设置中将 Opensky 设为「不受限制」",
                overlayTip = "请在「出现在其他应用上」中开启 Opensky",
                autostartComponents = emptyList()
            )
            else -> OemProfile(
                romName = "标准 Android",
                batteryTip = "关闭电池优化可确保悬浮胶囊与无障碍服务持续稳定运行",
                overlayTip = "在系统权限页允许 Opensky 显示在其他应用上层",
                autostartComponents = emptyList()
            )
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun canWriteSystemSettings(context: Context): Boolean {
        return runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
    }

    fun openWriteSettingsPermission(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun openBatteryOptimizationSettings(context: Context) {
        if (!isIgnoringBatteryOptimizations(context)) {
            val direct = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(direct) }.isSuccess) return
        }
        val profile = detectOemProfile()
        for ((pkg, cls) in profile.autostartComponents) {
            val oemIntent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(oemIntent) }.isSuccess) return
        }
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(fallback) }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}
