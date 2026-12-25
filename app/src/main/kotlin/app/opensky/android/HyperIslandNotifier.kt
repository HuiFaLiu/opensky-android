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
import app.opensky.core.IslandStatusSanitizer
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

    enum class IslandVendor { XIAOMI_HYPEROS, OPPO_COLOROS, VIVO_ORIGINOS, HONOR_MAGIC, SAMSUNG_ONEUI, AOSP_PIXEL }

    companion object {
        const val CHANNEL_ID = "opensky_hyper_island_v2"
        const val NOTIFICATION_ID = 2026
        const val ACTION_STOP_TASK = "app.opensky.android.ACTION_STOP_TASK"
        const val MAX_FOCUS_PARAM_BYTES = 3072
        const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
        const val ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS =
            "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"


        fun detectVendor(manufacturer: String = Build.MANUFACTURER, brand: String = Build.BRAND): IslandVendor {
            val m = ("$manufacturer $brand").lowercase()
            return when {
                m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> IslandVendor.XIAOMI_HYPEROS
                m.contains("oppo") || m.contains("oneplus") || m.contains("realme") -> IslandVendor.OPPO_COLOROS
                m.contains("vivo") || m.contains("iqoo") -> IslandVendor.VIVO_ORIGINOS
                m.contains("honor") || m.contains("huawei") -> IslandVendor.HONOR_MAGIC
                m.contains("samsung") -> IslandVendor.SAMSUNG_ONEUI
                else -> IslandVendor.AOSP_PIXEL
            }
        }

        fun isXiaomiDevice(): Boolean = detectVendor() == IslandVendor.XIAOMI_HYPEROS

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
            if (cached != null && (now - cachedCanShowFocusAtMs) < 10_000L) return cached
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

        private val stepPrefixRegex = Regex("""^第\s*\d+(?:\s*/\s*\d+)?\s*步\s*[·:：\-]?\s*""")
        private val soraPrefixRegex = Regex("""^Sora\s*[·:：\-]?\s*""", RegexOption.IGNORE_CASE)
        private val ongoingPrefixRegex = Regex("""^正在\s*""")

        private fun compressCapsuleLabel(text: String): String? {
            val key = text.trim().trimEnd('…')
            return when {
                key == "观察屏幕中" || key == "观察屏幕" || key == "感知屏幕中" || key == "感知屏幕" -> "看屏"
                key == "向上滑动" || key == "向上滚动" -> "上滑"
                key == "向下滑动" || key == "向下滚动" -> "下滑"
                key == "向左滑动" -> "左滑"
                key == "向右滑动" -> "右滑"
                key.contains("未点赞") || key.contains("点赞") -> "点赞"
                key == "思考中" || key == "思考" -> "思考"
                else -> null
            }
        }

        /**
         * Strips boilerplate prefixes and sanitizes raw step status into a concise action label
         * suitable for HyperOS 4 Super Island and Android 16 status-bar chips.
         */
        internal fun compactActionLabel(rawStatus: String, maxChars: Int = 6): String {
            var cleaned = rawStatus.trim()
            if (cleaned.isEmpty() || cleaned.equals("Sora", ignoreCase = true)) return ""
            repeat(2) {
                cleaned = cleaned
                    .replace(stepPrefixRegex, "")
                    .replace(soraPrefixRegex, "")
                    .replace(ongoingPrefixRegex, "")
                    .trim()
            }
            if (cleaned.isEmpty() || cleaned.equals("Sora", ignoreCase = true)) return ""
            compressCapsuleLabel(cleaned)?.let { return it.take(maxChars) }
            val sanitized = IslandStatusSanitizer.sanitize(cleaned, isWorking = true, maxChars = maxChars + 2)
                .trim()
                .trimEnd('…')
                .replace(ongoingPrefixRegex, "")
                .trim()
            if (sanitized.isEmpty() || sanitized.equals("Sora", ignoreCase = true)) return ""
            compressCapsuleLabel(sanitized)?.let { return it.take(maxChars) }
            return sanitized.take(maxChars)
        }

        /**
         * Android 16 / HyperOS 4 status-bar chip recommends <= 7 characters (max 96dp) to avoid truncation/drop.
         * Prefers the concise real action label over a bare step fraction like "4/60".
         */
        fun buildShortCriticalText(step: Int, totalSteps: Int, statusText: String): String {
            val label = compactActionLabel(statusText, maxChars = 6)
            if (label.isNotBlank()) {
                return if (step > 0 && label.length <= 4) {
                    val prefix = "$step·"
                    if (prefix.length + label.length <= 7) "$prefix$label" else label.take(6)
                } else {
                    label.take(6)
                }
            }
            return if (totalSteps > 0) "$step/$totalSteps" else "执行中"
        }

        /** Android 16 status-bar chip recommends < 7 characters (max 96dp) to avoid truncation/drop. */
        fun buildShortCriticalText(step: Int, totalSteps: Int, isCompleted: Boolean): String = when {
            isCompleted -> "已完成"
            totalSteps > 0 -> "$step/$totalSteps"
            else -> "执行中"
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
            enableFloat: Boolean = false,
            protocolVersion: Int = 1
        ): String {
            val safeProtocol = protocolVersion.coerceIn(1, 3)
            val progressPct = if (totalSteps > 0) ((step.coerceAtLeast(0) * 100) / totalSteps).coerceIn(0, 100) else 0
            val compactAction = if (!isCompleted && !cancel) compactActionLabel(content, maxChars = 6) else ""
            val rightChip = when {
                isCompleted -> "完成"
                totalSteps > 0 -> "$step/$totalSteps"
                else -> "进行中"
            }

            fun assemble(tLimit: Int, cLimit: Int): String {
                val safeTitle = title.trim().take(tLimit).ifBlank { "Sora" }
                val islandLeftTitle = compactAction.ifBlank { safeTitle }.take(tLimit)
                val safeContent = content.trim().take(cLimit).ifBlank { "正在执行操作" }
                val picRef = JSONObject()
                    .put("type", 1)
                    .put("pic", "miui.focus.pic_opensky")

                val textInfo = JSONObject()
                    .put("title", islandLeftTitle)
                    .put("content", safeContent)
                    .put("colorTitle", "#111827")
                    .put("colorTitleDark", "#FFFFFF")
                    .put("colorContent", "#374151")
                    .put("colorContentDark", "#B8D8FF")

                val rightTextInfo = JSONObject()
                    .put("title", rightChip)
                    .put("colorTitle", "#0284C7")
                    .put("colorTitleDark", "#38BDF8")
                    .put("useHighLight", true)

                val bigIsland = JSONObject()
                    .put("imageTextInfoLeft", JSONObject().put("type", 1).put("picInfo", picRef).put("textInfo", textInfo))
                    .put("imageTextInfoRight", JSONObject().put("type", 2).put("textInfo", rightTextInfo))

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
                    .put("protocol", safeProtocol)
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
                return JSONObject().put("param_v2", paramV2).toString()
            }

            // Iteratively shrink text before ever dropping param_island
            for ((tLim, cLim) in listOf(24 to 42, 16 to 24, 10 to 12)) {
                val candidate = assemble(tLim, cLim)
                if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_FOCUS_PARAM_BYTES) return candidate
            }
            return JSONObject().put(
                "param_v2",
                JSONObject()
                    .put("protocol", safeProtocol)
                    .put("business", "opensky_agent")
                    .put("ticker", title.trim().take(12).ifBlank { "Sora" })
                    .put("cancel", cancel)
            ).toString()
        }

        /**
         * Pure helper deciding whether the native OEM island (Xiaomi HyperOS 4 Super Island /
         * Android 16 Live Updates) should own the top status bar so the floating L2A pill never overlaps.
         */
        internal fun isNativeIslandPreferredForCaps(
            hyperIslandEnabled: Boolean,
            displayMode: app.opensky.core.IslandDisplayMode,
            isXiaomi: Boolean,
            supportsXiaomiIsland: Boolean,
            canPostPromoted: Boolean
        ): Boolean {
            if (displayMode == app.opensky.core.IslandDisplayMode.EDGE_ORB) return true
            if (displayMode == app.opensky.core.IslandDisplayMode.TOP_ISLAND) return false
            if (!hyperIslandEnabled) return false
            return (isXiaomi && supportsXiaomiIsland) || canPostPromoted
        }

        fun isNativeIslandPreferred(
            ctx: Context,
            hyperIslandEnabled: Boolean,
            displayMode: app.opensky.core.IslandDisplayMode
        ): Boolean = isNativeIslandPreferredForCaps(
            hyperIslandEnabled = hyperIslandEnabled,
            displayMode = displayMode,
            isXiaomi = isXiaomiDevice(),
            supportsXiaomiIsland = supportsHyperIsland() || focusProtocolVersion(ctx) >= 2,
            canPostPromoted = canPostPromoted(ctx)
        )

        /**
         * Pure helper evaluating whether an active notification is promoted on AOSP API 36+
         * OR Xiaomi HyperOS 4 Super Island (where FLAG_PROMOTED_ONGOING may not be set when
         * promoted via miui.focus.param / HyperOS SystemUI bridge).
         */
        internal fun evaluatePromotedActive(
            sdkInt: Int,
            hasNotification: Boolean,
            flags: Int,
            hasRequestedPromotedExtra: Boolean,
            hasXiaomiFocusParam: Boolean,
            isXiaomiSuperIslandCapable: Boolean
        ): Boolean {
            if (!hasNotification) return false
            val flagPromoted = 0x00008000 // Notification.FLAG_PROMOTED_ONGOING (API 36)
            if (sdkInt >= 36 && (flags and flagPromoted) != 0) return true
            if (isXiaomiSuperIslandCapable && (hasXiaomiFocusParam || hasRequestedPromotedExtra)) return true
            return false
        }

        /** Builds standard AOSP Live Updates / HyperOS 4 Promoted Ongoing extras Bundle. */
        fun buildPromotedExtras(
            shortCriticalText: String,
            focusJson: String? = null,
            picIcon: Icon? = null,
            isOngoing: Boolean = true,
            stopAction: Notification.Action? = null,
            includeFocusParamInExtras: Boolean = true
        ): Bundle = Bundle().apply {
            // Tier 1: AOSP Android 16+ / HyperOS 4 zero-whitelist Live Update promotion (ongoing only)
            if (isOngoing) {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                putCharSequence(EXTRA_SHORT_CRITICAL_TEXT, shortCriticalText.take(14))
            }
            // Tier 2: Optional HyperOS Focus Notification payload
            if (!focusJson.isNullOrBlank()) {
                if (includeFocusParamInExtras) {
                    putString("miui.focus.param", focusJson)
                }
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
    private var pendingPromotedConfirmRunnable: Runnable? = null
    private var sessionStartMs: Long = 0L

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
        pendingPromotedConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPromotedConfirmRunnable = null
    }

    fun showExecuting(statusText: String, suppressFloat: Boolean = false) = showExecuting(0, 0, statusText, suppressFloat)

    private fun applyAndroid16ProgressStyleIfSupported(
        builder: Notification.Builder,
        step: Int,
        totalSteps: Int
    ): Boolean {
        // Keep classic setProgress() on Xiaomi to avoid HyperOS drawer ProgressStyle glitches
        if (Build.VERSION.SDK_INT < 36 || isXiaomiDevice()) return false
        return runCatching {
            val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
            val style = styleClass.getDeclaredConstructor().newInstance()
            val max = totalSteps.coerceAtLeast(1)
            val cur = if (totalSteps > 0) step.coerceIn(0, max) else 0
            styleClass.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType).invoke(style, true)
            styleClass.getMethod("setProgress", Int::class.javaPrimitiveType)
                .invoke(style, if (totalSteps > 0) ((cur * 100) / max).coerceIn(0, 100) else 15)
            builder.javaClass.getMethod("setStyle", Notification.Style::class.java).invoke(builder, style)
            true
        }.getOrDefault(false)
    }

    fun showExecuting(step: Int, totalSteps: Int, statusText: String, suppressFloat: Boolean = false, tierTag: String = "") {
        if (!hasNotificationPermission()) {
            _isPromotedActive.value = false
            return
        }
        clearAutoDismiss()
        if (sessionStartMs == 0L || step <= 1) sessionStartMs = System.currentTimeMillis()
        val tierSuffix = if (tierTag.isNotBlank()) " · $tierTag" else ""
        val cleanStatus = statusText.trim().ifBlank { "正在观察并规划..." }
        val compactAction = compactActionLabel(cleanStatus, maxChars = 6)
        val title = when {
            compactAction.isNotBlank() && totalSteps > 0 -> "$compactAction · $step/$totalSteps$tierSuffix"
            compactAction.isNotBlank() -> "$compactAction$tierSuffix"
            totalSteps > 0 -> "Sora · $step/$totalSteps$tierSuffix"
            else -> "Sora 正在执行$tierSuffix"
        }
        val shortChip = buildShortCriticalText(step, totalSteps, cleanStatus)
        val protoVer = focusProtocolVersion(context)
        val xiaomiFocusAllowed = isXiaomiDevice() &&
            (supportsHyperIsland() || protoVer >= 2) &&
            (Build.VERSION.SDK_INT >= 36 || canShowFocus(context))

        val focusJson = if (xiaomiFocusAllowed) {
            buildFocusParamJson(
                title = title,
                content = cleanStatus,
                step = step,
                totalSteps = totalSteps,
                isCompleted = false,
                cancel = false,
                enableFloat = !suppressFloat && (step <= 1),
                protocolVersion = protoVer.coerceIn(1, 3)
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
            stopAction = if (focusJson != null) stopAction else null,
            includeFocusParamInExtras = false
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
            .setColor(0xFF38BDF8.toInt())
            .setWhen(sessionStartMs)
            .setUsesChronometer(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(stopAction)
            .addExtras(extras)
        // HyperOS 4 expanded Super Island renders duplicate lines if both contentText and subText are set
        if (!isXiaomiDevice()) {
            builder.setSubText("Sora")
        }

        if (!applyAndroid16ProgressStyleIfSupported(builder, step, totalSteps)) {
            if (totalSteps > 0) {
                builder.setProgress(totalSteps, step.coerceIn(0, totalSteps), false)
            } else {
                builder.setProgress(0, 0, true)
            }
        }

        val notif = builder.build()
        // Official Xiaomi HyperOS Focus spec: attach miui.focus.param after builder.build()
        if (!focusJson.isNullOrBlank()) {
            notif.extras.putString("miui.focus.param", focusJson)
        }
        if ((Build.VERSION.SDK_INT >= 36 && canPostPromoted(context)) || xiaomiFocusAllowed) {
            _isPromotedActive.value = true
        }
        runCatching { nm?.notify(NOTIFICATION_ID, notif) }
        schedulePromotedRefresh()
    }

    fun showCompleted(summaryText: String, suppressFloat: Boolean = false) {
        sessionStartMs = 0L
        if (!hasNotificationPermission()) {
            _isPromotedActive.value = false
            return
        }
        clearAutoDismiss()
        val cleanSummary = summaryText.trim().ifBlank { "任务已执行完成" }
        val shortChip = buildShortCriticalText(0, 0, isCompleted = true)
        val protoVer = focusProtocolVersion(context)
        val xiaomiFocusAllowed = isXiaomiDevice() &&
            (supportsHyperIsland() || protoVer >= 2) &&
            (Build.VERSION.SDK_INT >= 36 || canShowFocus(context))
        val focusJson = if (xiaomiFocusAllowed) {
            buildFocusParamJson(
                title = "任务已完成",
                content = cleanSummary,
                isCompleted = true,
                cancel = false,
                enableFloat = !suppressFloat,
                protocolVersion = protoVer.coerceIn(1, 3)
            )
        } else null

        val picIcon = runCatching { Icon.createWithResource(context, R.drawable.ic_launcher_fg) }.getOrNull()
        val extras = buildPromotedExtras(
            shortCriticalText = shortChip,
            focusJson = focusJson,
            picIcon = picIcon,
            isOngoing = false,
            includeFocusParamInExtras = false
        )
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

        val notif = builder.build()
        if (!focusJson.isNullOrBlank()) {
            notif.extras.putString("miui.focus.param", focusJson)
        }
        // Keep _isPromotedActive true during the 8s completed island window so L2A never overlaps it
        if ((Build.VERSION.SDK_INT >= 36 && canPostPromoted(context)) || xiaomiFocusAllowed) {
            _isPromotedActive.value = true
        }
        runCatching { nm?.notify(NOTIFICATION_ID, notif) }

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

    fun showPaused(statusText: String = "已交由人工操作", suppressFloat: Boolean = true) {
        if (!hasNotificationPermission()) {
            _isPromotedActive.value = false
            return
        }
        clearAutoDismiss()
        val cleanStatus = statusText.trim().ifBlank { "已交由人工操作" }
        val protoVer = focusProtocolVersion(context)
        val xiaomiFocusAllowed = isXiaomiDevice() &&
            (supportsHyperIsland() || protoVer >= 2) &&
            (Build.VERSION.SDK_INT >= 36 || canShowFocus(context))
        val focusJson = if (xiaomiFocusAllowed) {
            buildFocusParamJson(
                title = "Sora · 已暂停",
                content = cleanStatus,
                step = 0,
                totalSteps = 0,
                isCompleted = false,
                cancel = false,
                enableFloat = !suppressFloat,
                protocolVersion = protoVer.coerceIn(1, 3)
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
            shortCriticalText = "已暂停",
            focusJson = focusJson,
            picIcon = picIcon,
            isOngoing = true,
            stopAction = if (focusJson != null) stopAction else null,
            includeFocusParamInExtras = false
        )
        val openPending = PendingIntent.getActivity(
            context, 2030,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle("Sora · 已暂停")
            .setContentText(cleanStatus)
            .setContentIntent(openPending)
            .setColor(0xFF38BDF8.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(stopAction)
            .addExtras(extras)
        if (!isXiaomiDevice()) {
            builder.setSubText("Sora")
        }
        val notif = builder.build()
        if (!focusJson.isNullOrBlank()) {
            notif.extras.putString("miui.focus.param", focusJson)
        }
        if ((Build.VERSION.SDK_INT >= 36 && canPostPromoted(context)) || xiaomiFocusAllowed) {
            _isPromotedActive.value = true
        }
        runCatching { nm?.notify(NOTIFICATION_ID, notif) }
        schedulePromotedRefresh()
    }

    fun cancel() {
        clearAutoDismiss()
        runCatching { nm?.cancel(NOTIFICATION_ID) }
        _isPromotedActive.value = false
    }

    private val _isPromotedActive = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isPromotedActive: kotlinx.coroutines.flow.StateFlow<Boolean> = _isPromotedActive

    private fun schedulePromotedRefresh() {
        // Avoid synchronous 0ms check before NotificationManager registers activeNotifications
        pendingPromotedRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPromotedConfirmRunnable?.let { mainHandler.removeCallbacks(it) }
        val r1 = Runnable { refreshPromotedFlag(keepOptimisticIfMissing = true) }
        val r2 = Runnable { refreshPromotedFlag(keepOptimisticIfMissing = false) }
        pendingPromotedRefreshRunnable = r1
        pendingPromotedConfirmRunnable = r2
        mainHandler.postDelayed(r1, 250L)
        mainHandler.postDelayed(r2, 800L)
    }

    fun showProgress(step: Int, totalSteps: Int, statusText: String) {
        showExecuting(step, totalSteps, statusText)
    }

    fun clear() {
        cancel()
    }

    fun destroy() {
        clearAutoDismiss()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun refreshPromotedFlag(keepOptimisticIfMissing: Boolean = false) {
        val active = runCatching {
            nm?.activeNotifications?.firstOrNull { it.id == NOTIFICATION_ID }?.notification
        }.getOrNull()
        if (active == null && keepOptimisticIfMissing) return
        val protoVer = focusProtocolVersion(context)
        val xiaomiCapable = isXiaomiDevice() && (supportsHyperIsland() || protoVer >= 2) &&
            (Build.VERSION.SDK_INT >= 36 || canShowFocus(context))
        val promoted = evaluatePromotedActive(
            sdkInt = Build.VERSION.SDK_INT,
            hasNotification = active != null,
            flags = active?.flags ?: 0,
            hasRequestedPromotedExtra = active?.extras?.getBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, false) == true,
            hasXiaomiFocusParam = active?.extras?.getString("miui.focus.param")?.isNotBlank() == true,
            isXiaomiSuperIslandCapable = xiaomiCapable
        )
        _isPromotedActive.value = promoted
    }
}
