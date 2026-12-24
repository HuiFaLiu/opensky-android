package app.opensky.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Xiaomi HyperOS 3 / HyperOS 4 实时动态 (超级岛 / Super Island) & Android 16+ Live Updates Notifier.
 *
 * Verified HyperOS 4.0.2 (Android 16/17) Architecture:
 * - Tier 1 (Primary, Zero-Whitelist on HyperOS 4 & Android 16+):
 *   AOSP Promoted Ongoing Notification (`android.requestPromotedOngoing = true` + `android.shortCriticalText`
 *   + `POST_PROMOTED_NOTIFICATIONS` + `setOngoing(true)` + classic `setProgress()`, NO RemoteViews, NO setColorized).
 *   HyperOS 4's native Super Island ingests this directly without Xiaomi APP_ID whitelist!
 * - Tier 2 (Optional Enhancement for Global HyperOS 2/3 or whitelisted builds):
 *   Attaches `miui.focus.param` (<= 3072 bytes) + `miui.focus.pics` Icon Bundle when HyperOS island capability is present.
 * - Uses Handler auto-dismiss timer because HyperOS 4 ignores `setTimeoutAfter()` on ongoing notifications.
 */
class HyperIslandNotifier(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "opensky_hyper_island_v2"
        const val NOTIFICATION_ID = 2026
        const val ACTION_STOP_TASK = "app.opensky.android.ACTION_STOP_TASK"
        const val MAX_FOCUS_PARAM_BYTES = 3072
        const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
        const val ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS =
            "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"

        fun isXiaomiDevice(): Boolean {
            val m = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
            return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco")
        }

        fun supportsHyperIsland(): Boolean = runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
                .invoke(null, "persist.sys.feature.island", false) as? Boolean ?: false
        }.getOrDefault(false)

        fun focusProtocolVersion(ctx: Context): Int = runCatching {
            Settings.System.getInt(ctx.contentResolver, "notification_focus_protocol", 0)
        }.getOrDefault(0)

        @Volatile private var cachedCanShowFocus: Boolean? = null
        @Volatile private var cachedCanShowFocusAtMs: Long = 0L

        fun canShowFocus(ctx: Context): Boolean {
            val now = System.currentTimeMillis()
            val cached = cachedCanShowFocus
            if (cached != null && (now - cachedCanShowFocusAtMs) < 30_000L) return cached
            val result = runCatching {
                val uri = Uri.parse("content://miui.statusbar.notification.public")
                val extras = Bundle().apply { putString("package", ctx.packageName) }
                ctx.contentResolver.call(uri, "canShowFocus", null, extras)
                    ?.getBoolean("canShowFocus", false) ?: false
            }.getOrDefault(false)
            cachedCanShowFocus = result
            cachedCanShowFocusAtMs = now
            return result
        }

        fun canPostPromoted(ctx: Context): Boolean {
            if (Build.VERSION.SDK_INT < 36) return false
            val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return false
            return runCatching {
                mgr.javaClass.getMethod("canPostPromotedNotifications").invoke(mgr) as? Boolean ?: false
            }.getOrDefault(false)
        }

        fun buildShortCriticalText(step: Int, totalSteps: Int, isCompleted: Boolean): String = when {
            isCompleted -> "Sora · 已完成"
            totalSteps > 0 -> "Sora $step/$totalSteps"
            else -> "Sora · 执行中"
        }

        /**
         * Builds a compliant HyperOS 3/4 `miui.focus.param` JSON string (guaranteed <= 3072 bytes)
         * with proper `picInfo` references for `miui.focus.pics`.
         */
        fun buildFocusParamJson(
            title: String,
            content: String,
            step: Int = 0,
            totalSteps: Int = 0,
            isCompleted: Boolean = false,
            cancel: Boolean = false,
            enableFloat: Boolean = false
        ): String {
            val safeTitle = title.trim().take(24).ifBlank { "Sora" }
            val safeContent = content.trim().take(42).ifBlank { "正在执行操作" }
            val progressPct = if (totalSteps > 0) ((step.coerceAtLeast(0) * 100) / totalSteps).coerceIn(0, 100) else 0

            val picRef = JSONObject()
                .put("type", 1)
                .put("pic", "miui.focus.pic_opensky")

            val textInfo = JSONObject()
                .put("title", safeTitle)
                .put("content", safeContent)
                .put("colorTitle", "#FFFFFF")
                .put("colorTitleDark", "#FFFFFF")
                .put("colorContent", "#B8D8FF")
                .put("colorContentDark", "#B8D8FF")

            val bigIsland = JSONObject()
                .put("imageTextInfoLeft", JSONObject().put("type", 1).put("picInfo", picRef).put("textInfo", textInfo))

            val smallIsland = JSONObject()
                .put("picInfo", picRef)

            val paramIsland = JSONObject()
                .put("islandProperty", 1)
                .put("islandOrder", true)
                .put("islandTimeout", if (isCompleted) 5 else 300)
                .put("dismissIsland", cancel)
                .put("highlightColor", "#38BDF8")
                .put("bigIslandArea", bigIsland)
                .put("smallIslandArea", smallIsland)

            val baseInfo = JSONObject()
                .put("type", 1)
                .put("title", safeTitle)
                .put("content", safeContent)
                .put("picInfo", picRef)

            val paramV2 = JSONObject()
                .put("protocol", 1)
                .put("business", "opensky_agent")
                .put("ticker", safeTitle)
                .put("aodTitle", safeTitle)
                .put("updatable", true)
                .put("enableFloat", enableFloat)
                .put("islandFirstFloat", enableFloat)
                .put("reopen", "reopen")
                .put("filterWhenNoPermission", false)
                .put("timeout", if (isCompleted) 1 else 15)
                .put("cancel", cancel)
                .put("baseInfo", baseInfo)
                .put("param_island", paramIsland)
            if (!isCompleted && !cancel) {
                paramV2.put(
                    "actions",
                    org.json.JSONArray().put(JSONObject().put("action", "miui.focus.action_stop"))
                )
            }

            if (totalSteps > 0 && !isCompleted) {
                paramV2.put(
                    "progressInfo",
                    JSONObject()
                        .put("progress", progressPct)
                        .put("colorProgress", "#38BDF8")
                )
            }

            val root = JSONObject().put("param_v2", paramV2).toString()
            return if (root.toByteArray(Charsets.UTF_8).size <= MAX_FOCUS_PARAM_BYTES) root
            else JSONObject().put(
                "param_v2",
                JSONObject()
                    .put("protocol", 1)
                    .put("business", "opensky_agent")
                    .put("ticker", safeTitle.take(16))
                    .put("cancel", cancel)
            ).toString()
        }

        /** Builds standard AOSP Live Updates / HyperOS 4 Promoted Ongoing extras Bundle. */
        fun buildPromotedExtras(
            shortCriticalText: String,
            focusJson: String? = null,
            picIcon: Icon? = null,
            isOngoing: Boolean = true,
            stopAction: Notification.Action? = null
        ): Bundle = Bundle().apply {
            // Tier 1: AOSP Android 16+ / HyperOS 4 zero-whitelist Live Update promotion (ongoing only)
            if (isOngoing) {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                putCharSequence(EXTRA_SHORT_CRITICAL_TEXT, shortCriticalText.take(14))
            }
            // Tier 2: Optional HyperOS Focus Notification payload
            if (!focusJson.isNullOrBlank()) {
                putString("miui.focus.param", focusJson)
                if (picIcon != null) {
                    putBundle("miui.focus.pics", Bundle().apply {
                        putParcelable("miui.focus.pic_opensky", picIcon)
                    })
                }
                if (stopAction != null) {
                    putBundle("miui.focus.actions", Bundle().apply {
                        putParcelable("miui.focus.action_stop", stopAction)
                    })
                }
            }
        }

        fun openLiveUpdateSettings(ctx: Context): Boolean {
            val candidates = listOf(
                Intent(ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            for (intent in candidates) {
                val ok = runCatching {
                    ctx.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
            return false
        }
    }

    private val nm: NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoDismissRunnable: Runnable? = null
    private var pendingPromotedRefreshRunnable: Runnable? = null

    init {
        ensureChannel()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                nm?.notificationChannels
                    ?.filter { it.id != CHANNEL_ID && it.name?.toString()?.contains("浮光") == true }
                    ?.forEach { nm.deleteNotificationChannel(it.id) }
            }
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Sora 实时动态（超级岛）",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "在小米澎湃 OS 4 实时动态 / 超级岛与 Android 16 Live Updates 中展示任务进度"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm?.createNotificationChannel(ch)
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return nm?.areNotificationsEnabled() != false
    }

    private fun clearAutoDismiss() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
        pendingPromotedRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPromotedRefreshRunnable = null
    }

    fun showExecuting(statusText: String, suppressFloat: Boolean = false) = showExecuting(0, 0, statusText, suppressFloat)

    fun showExecuting(step: Int, totalSteps: Int, statusText: String, suppressFloat: Boolean = false, tierTag: String = "") {
        if (!hasNotificationPermission()) return
        clearAutoDismiss()
        val tierSuffix = if (tierTag.isNotBlank()) " · $tierTag" else ""
        val title = if (totalSteps > 0) "Sora · $step/$totalSteps$tierSuffix" else "Sora 正在执行$tierSuffix"
        val cleanStatus = statusText.trim().ifBlank { "正在观察并规划..." }
        val shortChip = buildShortCriticalText(step, totalSteps, isCompleted = false)

        val focusJson = if (isXiaomiDevice() && (supportsHyperIsland() || focusProtocolVersion(context) >= 2)) {
            buildFocusParamJson(
                title = title,
                content = cleanStatus,
                step = step,
                totalSteps = totalSteps,
                isCompleted = false,
                cancel = false,
                enableFloat = !suppressFloat && (step <= 1)
            )
        } else null

        val stopIntent = Intent(context, OverlayService::class.java).apply {
            action = ACTION_STOP_TASK
        }
        val stopPending = PendingIntent.getService(
            context, 2027, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIcon = runCatching {
            Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel)
        }.getOrNull()
        val stopAction = Notification.Action.Builder(stopIcon, "停止", stopPending).build()
        val picIcon = runCatching { Icon.createWithResource(context, R.drawable.ic_launcher_fg) }.getOrNull()
        val extras = buildPromotedExtras(
            shortCriticalText = shortChip,
            focusJson = focusJson,
            picIcon = picIcon,
            isOngoing = true,
            stopAction = if (focusJson != null) stopAction else null
        )
        val openPending = PendingIntent.getActivity(
            context, 2028,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle(title)
            .setContentText(cleanStatus)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(stopAction)
            .addExtras(extras)

        // Classic setProgress() works cleanly in HyperOS 4 drawer without ProgressStyle visual glitches
        if (totalSteps > 0) {
            builder.setProgress(totalSteps, step.coerceIn(0, totalSteps), false)
        } else {
            builder.setProgress(0, 0, true)
        }

        runCatching { nm?.notify(NOTIFICATION_ID, builder.build()) }
    }

    fun showCompleted(summaryText: String, suppressFloat: Boolean = false) {
        if (!hasNotificationPermission()) return
        clearAutoDismiss()
        val cleanSummary = summaryText.trim().ifBlank { "任务已执行完成" }
        val shortChip = buildShortCriticalText(0, 0, isCompleted = true)
        val focusJson = if (isXiaomiDevice() && (supportsHyperIsland() || focusProtocolVersion(context) >= 2)) {
            buildFocusParamJson(
                title = "任务已完成",
                content = cleanSummary,
                isCompleted = true,
                cancel = false,
                enableFloat = !suppressFloat
            )
        } else null

        val picIcon = runCatching { Icon.createWithResource(context, R.drawable.ic_launcher_fg) }.getOrNull()
        val extras = buildPromotedExtras(shortChip, focusJson, picIcon, isOngoing = false)
        val openPending = PendingIntent.getActivity(
            context, 2029,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle("Sora · 任务已完成")
            .setContentText(cleanSummary)
            .setStyle(Notification.BigTextStyle().bigText(cleanSummary))
            .setContentIntent(openPending)
            .setOngoing(false)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addExtras(extras)

        runCatching { nm?.notify(NOTIFICATION_ID, builder.build()) }

        // HyperOS 4 ignores setTimeoutAfter on some promoted notifications; cancel reliably via Handler after 8s
        val r = Runnable { cancel() }
        autoDismissRunnable = r
        mainHandler.postDelayed(r, 8_000L)
    }

    fun showPreviewDemo() {
        showExecuting(2, 5, "实时动态预览：正在同步澎湃 OS 4 超级岛")
        val r = Runnable { showCompleted("预览完成：若顶部出现实时动态胶囊即适配成功") }
        autoDismissRunnable = r
        mainHandler.postDelayed(r, 3_500L)
    }

    fun cancel() {
        clearAutoDismiss()
        runCatching { nm?.cancel(NOTIFICATION_ID) }
        _isPromotedActive.value = false
    }

    private val _isPromotedActive = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isPromotedActive: kotlinx.coroutines.flow.StateFlow<Boolean> = _isPromotedActive

    fun showProgress(step: Int, totalSteps: Int, statusText: String) {
        showExecuting(step, totalSteps, statusText)
        refreshPromotedFlag()
        pendingPromotedRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { refreshPromotedFlag() }
        pendingPromotedRefreshRunnable = r
        mainHandler.postDelayed(r, 150L)
    }

    fun clear() {
        cancel()
    }

    fun destroy() {
        clearAutoDismiss()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun refreshPromotedFlag() {
        val flagPromoted = 0x00008000 // Notification.FLAG_PROMOTED_ONGOING (API 36)
        val active = runCatching {
            nm?.activeNotifications?.firstOrNull { it.id == NOTIFICATION_ID }?.notification
        }.getOrNull()
        val promoted = when {
            active == null -> false
            Build.VERSION.SDK_INT >= 36 -> (active.flags and flagPromoted) != 0
            isXiaomiDevice() && supportsHyperIsland() && canShowFocus(context) ->
                active.extras?.getString("miui.focus.param")?.isNotBlank() == true
            else -> false
        }
        _isPromotedActive.value = promoted
    }
}
