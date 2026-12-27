package app.opensky.android

import kotlinx.coroutines.flow.first

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.app.SearchManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.os.Build
import android.view.KeyEvent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.opensky.core.ActionValidator
import app.opensky.core.ControlNormalizer
import app.opensky.core.DeepLinkRouter
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionProfile
import app.opensky.core.PopupSafetyClassifier
import app.opensky.core.RawControl
import app.opensky.core.ZoomRegion
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

enum class CaptureChannel {
    WINDOW_API34_ZERO_FLICKER,
    DISPLAY_FALLBACK_ALPHA_ZERO,
    TREE_ONLY_API26_29
}

data class ScreenshotResult(
    val base64Jpeg: String,
    val frameHash: Long,
    val width: Int,
    val height: Int,
    val isLikelySecureBlack: Boolean = false,
    val captureChannel: CaptureChannel = CaptureChannel.DISPLAY_FALLBACK_ALPHA_ZERO,
    val skippedUnchanged: Boolean = false
)

data class ControlsAndPageText(
    val controls: List<NormalizedControl>,
    val visiblePageText: String
)

class OpenskyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: OpenskyAccessibilityService? = null
            private set

        internal fun scoreAppMatch(label: String, pkg: String, terms: List<String>): Int {
            val l = label.trim().lowercase()
            val p = pkg.trim().lowercase()
            if (p.isEmpty()) return -1
            var best = -1
            for (rawTerm in terms) {
                val t = rawTerm.trim().lowercase()
                if (t.isEmpty()) continue
                val s = when {
                    l == t -> 100
                    p == t -> 95
                    l.startsWith(t) -> 80 - (l.length - t.length).coerceAtMost(20)
                    t.length >= 2 && l.contains(t) -> 60 - (l.length - t.length).coerceAtMost(25)
                    t.length >= 3 && p.contains(t) -> 40
                    else -> -1
                }
                if (s > best) best = s
            }
            return best
        }

        internal fun isSystemUiOverlayPackage(pkg: String?): Boolean {
            val p = pkg?.trim()?.lowercase().orEmpty()
            if (p.isEmpty()) return false
            return p == "com.android.systemui" ||
                p.startsWith("miui.systemui") ||
                p.startsWith("com.miui.systemui") ||
                p.startsWith("com.xiaomi.xmsf") ||
                p.startsWith("com.oplus.systemui") ||
                p.startsWith("com.coloros.systemui") ||
                p.startsWith("com.huawei.systemui")
        }

        internal fun shouldExcludeSystemOverlayNode(
            pkg: String?,
            text: String?,
            contentDesc: String?,
            ownPkg: String,
            topPx: Int,
            statusBarHeightPx: Int
        ): Boolean {
            val p = pkg?.trim().orEmpty()
            if (p.isNotEmpty() && p == ownPkg) return true
            if (!isSystemUiOverlayPackage(p)) return false
            if (topPx <= statusBarHeightPx + 32) return true
            val t = text?.trim().orEmpty()
            val d = contentDesc?.trim().orEmpty()
            val combined = "$t $d".trim()
            return combined.contains("Sora:") ||
                t.startsWith("Sora ") || t.startsWith("Sora·") ||
                d.startsWith("Sora ") || d.startsWith("Sora·") ||
                combined.startsWith("Sora ") || combined.startsWith("Sora·")
        }

        internal val SUBMIT_BUTTON_LABELS = setOf("搜索", "发送", "search", "send", "确定", "完成", "前往")

        internal fun isSubmitButtonLabel(raw: String?): Boolean {
            val norm = raw?.trim()?.lowercase().orEmpty()
            return norm.isNotEmpty() && norm in SUBMIT_BUTTON_LABELS
        }

        internal fun isTransientSystemUiPackage(pkg: String?): Boolean {
            val p = pkg?.trim()?.lowercase().orEmpty()
            if (p.isEmpty()) return false
            return p == "com.android.systemui" ||
                p == "com.miui.screenrecorder" ||
                p.startsWith("miui.systemui") ||
                p.startsWith("com.miui.systemui") ||
                p.startsWith("com.xiaomi.xmsf") ||
                p.startsWith("com.sohu.inputmethod") ||
                p.startsWith("com.baidu.input") ||
                p.startsWith("com.iflytek.inputmethod") ||
                p.startsWith("com.google.android.inputmethod") ||
                p.startsWith("com.tencent.wetype")
        }

        internal fun isAppLaunchConfirmDialogText(text: String): Boolean {
            val t = text.trim()
            if (t.isEmpty()) return false
            return (t.contains("想打开") && t.contains("是否允许")) ||
                t.contains("是否允许打开")
        }

        internal val GESTURE_PREFERRED_CLICK_PACKAGES = setOf(
            "com.autonavi.minimap",
            "com.baidu.BaiduMap",
            "com.tencent.map"
        )

        internal val BLOCKING_PERMISSION_DIALOG_PACKAGES = setOf(
            "com.miui.securitycenter",
            "com.lbe.security.miui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller"
        )

        internal fun resolveAppAliasCandidates(query: String): List<String> {
            val norm = query.trim().removePrefix("打开").trim().lowercase().replace(" ", "")
            return when (norm) {
                "bilibili", "b站", "bili", "哔哩哔哩" -> listOf("tv.danmaku.bili", "哔哩哔哩", "bilibili")
                "高德", "高德地图", "amap", "gaode" -> listOf("com.autonavi.minimap", "高德地图")
                "抖音", "douyin", "tiktok" -> listOf("com.ss.android.ugc.aweme", "抖音")
                "微信", "wechat", "weixin" -> listOf("com.tencent.mm", "微信")
                "小红书", "xiaohongshu", "xhs" -> listOf("com.xingin.xhs", "小红书")
                "知乎", "zhihu" -> listOf("com.zhihu.android", "知乎")
                "淘宝", "taobao" -> listOf("com.taobao.taobao", "淘宝")
                "美团", "meituan" -> listOf("com.sankuai.meituan", "美团")
                "支付宝", "alipay" -> listOf("com.eg.android.AlipayGphone", "支付宝")
                "百度地图", "baidumap" -> listOf("com.baidu.BaiduMap", "百度地图")
                "京东", "jd" -> listOf("com.jingdong.app.mall", "京东")
                "微博", "weibo" -> listOf("com.sina.weibo", "微博")
                "qq" -> listOf("com.tencent.mobileqq", "QQ")
                else -> emptyList()
            }
        }

        internal fun prefersGestureTapOverA11yClick(pkg: String?, nodeText: String?): Boolean {
            val p = pkg?.trim().orEmpty()
            if (p.isNotEmpty() && GESTURE_PREFERRED_CLICK_PACKAGES.any { it.equals(p, ignoreCase = true) }) {
                return true
            }
            val t = nodeText.orEmpty()
            return t.contains("<font", ignoreCase = true) || t.contains("</font>", ignoreCase = true)
        }

        internal fun isBlockingPermissionDialog(pkg: String?, visibleTexts: Iterable<String>): Boolean {
            val p = pkg?.trim()?.lowercase().orEmpty()
            if (p.isEmpty() || p !in BLOCKING_PERMISSION_DIALOG_PACKAGES) return false
            return visibleTexts.any { isAppLaunchConfirmDialogText(it) }
        }

    }

    @Volatile private var cachedNodes: Map<String, AccessibilityNodeInfo> = emptyMap()
    @Volatile private var lastSawDominantWebView: Boolean = false
    @Volatile private var lastSawDominantSurfaceView: Boolean = false

    fun isDominantNonNativeSurface(): Boolean = lastSawDominantWebView || lastSawDominantSurfaceView
    private val ignoredTransientOverlayPkgs = setOf("com.miui.screenshot")
    @Volatile private var lastKnownAppPackage: String = ""
    @Volatile var lastCaptureRawCount: Int = 0
        private set
    @Volatile var lastCaptureTruncated: Boolean = false
        private set
    @Volatile var lastVisibleTextTruncated: Boolean = false
        private set
    private val nodeSeq = AtomicInteger(0)
    private val uiDirtyEpoch = AtomicLong(0L)
    private data class ControlTreeCacheEntry(
        val epoch: Long,
        val packageName: String,
        val capturedAtMs: Long,
        val namedSearch: Boolean,
        val maxNodes: Int,
        val maxPageTextChars: Int,
        val result: ControlsAndPageText
    )
    @Volatile private var cachedControlTree: ControlTreeCacheEntry? = null
    private val STATIC_PAGE_CACHE_TTL_MS = 450L
    private val whitespaceRegex = Regex("\\s+")
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var cachedInstalledAppEntries: List<Pair<String, String>> = emptyList()
    @Volatile
    private var cachedInstalledAppsAtMs: Long = 0L
    @Volatile
    private var cachedHomeLaunchers: Set<String> = emptySet()
    @Volatile
    private var cachedHomeLaunchersAtMs: Long = 0L
    private class DHashCacheEntry(val hash: Long, val atMs: Long)
    @Volatile private var lastScreenshotAtMs: Long = 0L
    @Volatile private var lastScreenshotDHashEntry: DHashCacheEntry? = null
    @Volatile private var lastWindowShotErrorCode: Int = 0
    private val screenshotMutex = Mutex()
    private val captureExecutor = java.util.concurrent.Executors.newFixedThreadPool(2)
    private val clipboardGen = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching {
            val prefs = PrefsStore(this)
            humanFirstEnabled = prefs.humanFirstEnabled
            humanPriorityArbiter.touchYieldEnabled = prefs.humanFirstEnabled
            privacyDenylistPackages = prefs.privacyDenylistPackages
        }
        OverlayService.notifyAccessibilityStateChanged()
    }

    val mutationEvents = kotlinx.coroutines.flow.MutableSharedFlow<app.opensky.core.ScreenMutationTracker.MutationEvent>(
        extraBufferCapacity = 64
    )
    val screenWatcher = app.opensky.core.ScreenMutationTracker(
        onMutationRecorded = { ev -> mutationEvents.tryEmit(ev) }
    )
    val humanPriorityArbiter: app.opensky.core.HumanPriorityArbiter = app.opensky.core.HumanPriorityArbiter()
    @Volatile var privacyDenylistPackages: Set<String> = emptySet()

    fun resolveZeroFlickerTargetWindowId(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (isSoftKeyboardVisible()) return null
        val appWindows = runCatching {
            windows?.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
        }.getOrNull().orEmpty()
        if (appWindows.size != 1) return null
        return appWindows.first().id
    }

    @Volatile var hasFocusedPasswordField: Boolean = false
        private set
    @Volatile var hasAccessibilitySensitiveNode: Boolean = false
        private set
    @Volatile var humanFirstEnabled: Boolean = true

    fun canUseZeroFlickerWindowCapture(): Boolean = resolveZeroFlickerTargetWindowId() != null

    fun scoreTreeHealth(controls: List<NormalizedControl>): app.opensky.core.TreeHealthReport {
        val (sw, sh) = screenSize()
        val rootArea = (sw.toLong() * sh.toLong()).coerceAtLeast(1L)
        val samples = controls.map { c ->
            val areaFrac = ((c.width.toFloat() / 1000f) * (c.height.toFloat() / 1000f)).coerceIn(0f, 1f)
            app.opensky.core.TreeNodeSample(
                className = c.className.ifBlank { c.role },
                hasTextOrDesc = c.name.isNotBlank() && c.name !in setOf("图标按钮", "输入框", "滑块"),
                isInteractive = c.clickable || c.role == "edittext",
                isPassword = c.isPassword,
                isAccessibilitySensitive = false,
                areaFraction = areaFrac
            )
        }.toMutableList()
        if (lastSawDominantWebView) {
            samples += app.opensky.core.TreeNodeSample(
                className = "android.webkit.WebView",
                hasTextOrDesc = false,
                isInteractive = false,
                isPassword = false,
                isAccessibilitySensitive = false,
                areaFraction = 0.70f
            )
        }
        if (lastSawDominantSurfaceView) {
            samples += app.opensky.core.TreeNodeSample(
                className = "android.view.SurfaceView",
                hasTextOrDesc = false,
                isInteractive = false,
                isPassword = false,
                isAccessibilitySensitive = false,
                areaFraction = 0.70f
            )
        }
        val baseReport = app.opensky.core.TreeHealthScorer.score(samples, rootArea)
        val report = if (hasFocusedPasswordField || hasAccessibilitySensitiveNode) {
            baseReport.copy(
                hasSensitiveContent = true,
                shouldForceScreenshot = false,
                summary = "${baseReport.summary},focused_sensitive"
            )
        } else {
            baseReport
        }
        app.opensky.android.agent.AgentTelemetryBus.recordTreeHealth(report)
        return report
    }

    @Volatile private var swallowingVolumeDown: Boolean = false
    @Volatile private var swallowingVolumeDownAtMs: Long = 0L

    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (event != null && event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            val nowMs = System.currentTimeMillis()
            if (swallowingVolumeDown && (nowMs - swallowingVolumeDownAtMs) > 1_500L) {
                swallowingVolumeDown = false
            }
            if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                if (swallowingVolumeDown) return true
                if (event.repeatCount == 0 &&
                    humanPriorityArbiter.state == app.opensky.core.ArbiterState.AGENT_ACTIVE &&
                    humanPriorityArbiter.onHardwareStopKey(nowMs)
                ) {
                    swallowingVolumeDown = true
                    swallowingVolumeDownAtMs = nowMs
                    return true
                }
            } else if (event.action == android.view.KeyEvent.ACTION_UP && swallowingVolumeDown) {
                swallowingVolumeDown = false
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return
        val nowMs = System.currentTimeMillis()
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            type == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            uiDirtyEpoch.incrementAndGet()
        }
        val isWin = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val arbiterState = humanPriorityArbiter.state
        val agentRunning = arbiterState != app.opensky.core.ArbiterState.IDLE
        val isSystemUiContentTick = !isWin && pkg == "com.android.systemui"
        if ((isWin || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) &&
            !isSystemUiContentTick &&
            (agentRunning || mutationEvents.subscriptionCount.value > 0)
        ) {
            val cls = event.className?.toString().orEmpty()
            screenWatcher.recordEvent(
                timestampMs = nowMs,
                packageName = pkg,
                isWindowChange = isWin,
                summary = cls,
                regionKey = if (!isWin) "$pkg:$cls" else null
            )
        }
        if (!agentRunning && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val isImePkg = pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true) ||
            pkg.contains(".ime", ignoreCase = true) ||
            pkg.endsWith("ime", ignoreCase = true) ||
            pkg == "com.sohu.inputmethod.sogou" ||
            pkg == "com.baidu.input" ||
            pkg == "com.iflytek.inputmethod"
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isImePkg) {
            val cls = event.className?.toString().orEmpty()
            val isDenylisted = privacyDenylistPackages.contains(pkg)
            // Always enforce privacy denylist BEFORE transient popup skip & regardless of humanFirstEnabled
            if (isDenylisted) {
                humanPriorityArbiter.onWindowChanged(
                    newPkg = pkg,
                    newActivity = cls,
                    isSystemLauncherOrUi = false,
                    isPrivacyDenylisted = true,
                    nowMs = nowMs
                )
                return
            }
            // Auto-restore overlay anchor once user leaves a security/privacy screen
            if (!hasFocusedPasswordField && !hasAccessibilitySensitiveNode) {
                OverlayService.onSecurityScreenExited(pkg)
            }
            if (humanFirstEnabled && arbiterState == app.opensky.core.ArbiterState.AGENT_ACTIVE) {
                val isTransientSysPopup = (pkg == "com.android.systemui" &&
                    !cls.contains("Recents", ignoreCase = true) &&
                    !cls.contains("NotificationShade", ignoreCase = true)) ||
                    pkg == "com.miui.screenshot" ||
                    pkg == "com.miui.securitycenter" ||
                    pkg == "com.android.permissioncontroller" ||
                    pkg == "com.google.android.permissioncontroller" ||
                    pkg == "com.lbe.security.miui" ||
                    pkg == "android"
                if (!isTransientSysPopup) {
                    val isLauncherOrUi = pkg in getHomeLauncherPackages()
                    val corroboratedByTouch = humanPriorityArbiter.hasRecentOutsideTouch(withinMs = 1_500L, nowMs = nowMs)
                    if (isLauncherOrUi || corroboratedByTouch) {
                        humanPriorityArbiter.onWindowChanged(
                            newPkg = pkg,
                            newActivity = cls,
                            isSystemLauncherOrUi = isLauncherOrUi,
                            isPrivacyDenylisted = false,
                            nowMs = nowMs
                        )
                    } else {
                        humanPriorityArbiter.updateObservationContext(pkg = pkg, activity = cls)
                    }
                }
            }
        } else if (humanFirstEnabled && arbiterState == app.opensky.core.ArbiterState.AGENT_ACTIVE && !isImePkg && (type == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED)
        ) {
            if (humanPriorityArbiter.hasRecentOutsideTouch(withinMs = 900L, nowMs = nowMs)) {
                val delta = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    kotlin.math.abs(event.scrollDeltaX) + kotlin.math.abs(event.scrollDeltaY)
                } else 0
                humanPriorityArbiter.onAccessibilityUserEvent(
                    eventType = type,
                    pkg = pkg,
                    scrollDelta = delta,
                    nowMs = nowMs
                )
            }
        }
    }

    /** Event-driven SharedFlow zero-polling quiet wait until transient loading mutations settle. */
    suspend fun waitForUiQuiet(quietMs: Long = 300L, maxWaitMs: Long = 1_400L): Boolean {
        val startMs = System.currentTimeMillis()
        val deadline = startMs + maxWaitMs
        while (true) {
            val now = System.currentTimeMillis()
            if (screenWatcher.isScreenQuietFor(quietMs, now)) return true
            val remaining = deadline - now
            if (remaining <= 0L) return false
            val waitSlice = minOf(quietMs, remaining)
            val nextEvent = withTimeoutOrNull(waitSlice) {
                mutationEvents.first()
            }
            if (nextEvent == null && screenWatcher.isScreenQuietFor(quietMs, System.currentTimeMillis())) {
                return true
            }
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        clearCachedNodes()
        if (instance === this) instance = null
        OverlayService.notifyAccessibilityStateChanged()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearCachedNodes()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { captureExecutor.shutdownNow() }
        if (instance === this) instance = null
        OverlayService.notifyAccessibilityStateChanged()
        super.onDestroy()
    }

    /**
     * Reads live display/window bounds on every call so rotation, split-screen resizing,
     * and foldable state transitions never cause coordinate drift.
     */
    @Suppress("DEPRECATION")
    private fun currentDisplayBounds(): Pair<Int, Int> {
        val wm = runCatching { getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            runCatching {
                val b = wm.currentWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
            }
        } else if (wm != null) {
            val realDm = android.util.DisplayMetrics()
            runCatching { wm.defaultDisplay.getRealMetrics(realDm) }
            if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                return realDm.widthPixels to realDm.heightPixels
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    fun screenSize(): Pair<Int, Int> = currentDisplayBounds()

    /**
     * Returns interactive app/system window roots sorted topmost-layer first, deduplicated by windowId,
     * so foreground popups, permission dialogs, and red-packet modals are never masked by background apps.
     */
    private fun orderedInteractiveRoots(): List<AccessibilityNodeInfo> {
        val ownPkg = packageName
        val seenWinIds = HashSet<Int>()
        val result = mutableListOf<AccessibilityNodeInfo>()
        val winList = runCatching { windows }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
            .sortedByDescending { it.layer }
        for (win in winList) {
            val r = win.root ?: continue
            val pkg = r.packageName?.toString()
            if (pkg == ownPkg || pkg in ignoredTransientOverlayPkgs) continue
            if (seenWinIds.add(win.id)) {
                result += r
            }
        }
        val activeRoot = rootInActiveWindow
        val activePkg = activeRoot?.packageName?.toString()
        if (activeRoot != null && activePkg != ownPkg && activePkg !in ignoredTransientOverlayPkgs) {
            if (seenWinIds.add(activeRoot.windowId)) {
                result.add(0, activeRoot)
            }
        }
        return result
    }

    /**
     * Lightweight raw visible text hash without volatile regex stripping or 24-char truncation.
     * Captures numeric display mutations (e.g. Calculator digit taps) where structural bounds stay static.
     */
    fun rawVisibleTextHash(maxNodes: Int = 180): Long {
        val roots = orderedInteractiveRoots()
            .filter { it.packageName?.toString() != "com.android.systemui" }
            .take(2)
        var h = 1469598103934665603L
        var visited = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18 || visited >= maxNodes) return
            visited++
            if (node.isVisibleToUser && !node.isPassword) {
                val t = node.text?.toString()
                val d = node.contentDescription?.toString()
                if (!t.isNullOrEmpty()) {
                    for (ch in t) { h = (h xor ch.code.toLong()) * 1099511628211L }
                    h = (h xor 0x1FL) * 1099511628211L
                } else if (!d.isNullOrEmpty() && (node.isEditable || node.isSelected)) {
                    for (ch in d) { h = (h xor ch.code.toLong()) * 1099511628211L }
                    h = (h xor 0x1EL) * 1099511628211L
                }
            }
            for (i in 0 until node.childCount) {
                if (visited >= maxNodes) break
                walk(node.getChild(i), depth + 1)
            }
        }
        roots.forEach { walk(it, 0) }
        return h
    }

    fun currentPackageName(): String {
        val ownPkg = packageName
        val activePkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        if (activePkg.isNotEmpty() &&
            activePkg != ownPkg &&
            activePkg !in ignoredTransientOverlayPkgs &&
            !isTransientSystemUiPackage(activePkg)
        ) {
            lastKnownAppPackage = activePkg
            return activePkg
        }
        val appWinPkg = runCatching { windows }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .mapNotNull { it.root?.packageName?.toString() }
            .firstOrNull {
                it.isNotEmpty() &&
                    it != ownPkg &&
                    it !in ignoredTransientOverlayPkgs &&
                    !isTransientSystemUiPackage(it)
            }
        if (!appWinPkg.isNullOrEmpty()) {
            lastKnownAppPackage = appWinPkg
            return appWinPkg
        }
        val nonTransientRootPkg = orderedInteractiveRoots()
            .mapNotNull { it.packageName?.toString() }
            .firstOrNull {
                it.isNotEmpty() &&
                    it != ownPkg &&
                    it !in ignoredTransientOverlayPkgs &&
                    !isTransientSystemUiPackage(it)
            }
        if (!nonTransientRootPkg.isNullOrEmpty()) {
            lastKnownAppPackage = nonTransientRootPkg
            return nonTransientRootPkg
        }
        return lastKnownAppPackage
    }

    /**
     * Ultra-fast (~5ms) UI tree fingerprint for smart settle detection without taking a screenshot.
     */
    private val volatileTextRegex = Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b|\b\d+\s*(s|sec|秒)\b|\b\d+(\.\d+)?%\b|\b\d+(\.\d+)?\s*(?:B|KB|MB|GB|K|M|G)/s\b""", RegexOption.IGNORE_CASE)

    private fun normalizeStableText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val stripped = volatileTextRegex.replace(raw, "#").trim()
        return if (stripped.length > 24) stripped.take(12) + stripped.takeLast(12) else stripped
    }

    fun fastUiFingerprint(): Long {
        val allRoots = orderedInteractiveRoots()
        val appRoots = allRoots.filter { it.packageName?.toString() != "com.android.systemui" }
        val roots = (if (appRoots.isNotEmpty()) appRoots else allRoots).take(2)
        if (roots.isEmpty()) {
            val fallback = rootInActiveWindow ?: return 0L
            return (fallback.packageName?.toString()?.hashCode()?.toLong() ?: 0L) * 31L
        }
        var h = (roots.first().packageName?.toString()?.hashCode()?.toLong() ?: 0L) * 31L +
            roots.size * 97L +
            (if (isSoftKeyboardVisible()) 7919L else 0L)
        var visited = 0
        val maxVisit = 240
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 16 || visited >= maxVisit) return
            visited++
            val t = node.text?.toString()
            val d = node.contentDescription?.toString()
            if (!t.isNullOrEmpty() || !d.isNullOrEmpty() || node.isClickable || node.isEditable || node.isCheckable) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val stateBits = (if (node.isChecked) 1 else 0) or
                    (if (node.isSelected) 2 else 0) or
                    (if (node.isEnabled) 4 else 0) or
                    (if (node.isFocused) 8 else 0)
                val tBrief = normalizeStableText(t)
                val dBrief = normalizeStableText(d)
                h = h * 31L + tBrief.hashCode()
                h = h * 31L + dBrief.hashCode()
                h = h * 31L + stateBits * 131L
                h = h * 31L + (r.left / 16) + (r.top / 16) * 7 + (r.right / 16) * 13 + (r.bottom / 16) * 17
            }
            for (i in 0 until node.childCount) {
                if (visited >= maxVisit) break
                walk(node.getChild(i), depth + 1)
            }
        }
        for (r in roots) {
            if (visited >= maxVisit) break
            walk(r, 0)
        }
        return h
    }

    /**
     * GKD-style deterministic 0-token splash-ad auto-dismisser.
     * Detects common Chinese/English splash skip buttons ("跳过", "跳过广告", "跳过 3s", "Skip")
     * and dismisses them locally before burning a VLM turn.
     */
    suspend fun dismissSplashAdIfPresent(): Boolean {
        val roots = orderedInteractiveRoots()
        if (roots.isEmpty()) return false
        val (sw, sh) = screenSize()
        fun collectWindowText(root: AccessibilityNodeInfo): String {
            val sb = StringBuilder()
            var seen = 0
            fun walkText(n: AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 12 || seen >= 120 || sb.length >= 420) return
                seen++
                if (n.isVisibleToUser && !n.isPassword) {
                    val t = n.text?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty()) sb.append(t).append(' ')
                }
                for (i in 0 until n.childCount) {
                    if (seen >= 120 || sb.length >= 420) break
                    walkText(n.getChild(i), d + 1)
                }
            }
            walkText(root, 0)
            return sb.toString()
        }
        var target: AccessibilityNodeInfo? = null
        var visited = 0
        fun search(node: AccessibilityNodeInfo?, depth: Int, windowText: String) {
            if (node == null || target != null || depth > 14 || visited >= 140) return
            visited++
            if (node.isVisibleToUser) {
                val label = (node.text?.toString()?.trim().orEmpty())
                    .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
                if (label.isNotEmpty() && label.length <= 24 && PopupSafetyClassifier.isSafeToAutoDismiss(label, windowText)) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (r.width() in 20..(sw / 2) && r.height() in 20..(sh / 6)) {
                        target = node
                        return
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (target != null) return
                search(node.getChild(i), depth + 1, windowText)
            }
        }
        for (r in roots) {
            if (target != null) break
            val wText = collectWindowText(r)
            search(r, 0, wText)
        }
        val hit = target ?: return false
        if (!hit.isEnabled) return false
        if (hit.isClickable && hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var parent = hit.parent
        var hops = 0
        while (parent != null && hops < 3) {
            if (parent.isEnabled && parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            parent = parent.parent
            hops++
        }
        val r = Rect()
        hit.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            val nx = ((r.centerX().toDouble() / sw) * 1000.0).toInt().coerceIn(1, 999)
            val ny = ((r.centerY().toDouble() / sh) * 1000.0).toInt().coerceIn(1, 999)
            val lease = humanPriorityArbiter.acquireActionLease(app.opensky.core.ActionLeaseKind.TAP, 500L)
            return try {
                tapNormalized(nx, ny)
            } finally {
                humanPriorityArbiter.clearLeaseIfMatches(lease.leaseId)
            }
        }
        return false
    }

    /**
     * Extracts readable non-clickable TextView lines from the active screen (capped at maxChars)
     * so the VLM can accurately read About Phone specs, browser summaries, and product prices.
     */
    fun captureVisiblePageText(maxChars: Int = 360, excludeLabels: Set<String> = emptySet()): String {
        val roots = orderedInteractiveRoots()
        if (roots.isEmpty()) return ""
        val lines = LinkedHashSet<String>()
        var totalChars = 0
        var visited = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || visited >= 220 || totalChars >= maxChars) return
            visited++
            if (node.isVisibleToUser && !node.isPassword) {
                val t = node.text?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
                    ?: node.contentDescription?.toString()?.trim().orEmpty()
                if (t.length >= 2 && !t.startsWith("sk-") && !t.startsWith("AIza") && !t.startsWith("rc-")) {
                    val clean = t.replace(whitespaceRegex, " ").take(100)
                    if (clean.lowercase() !in excludeLabels && lines.add(clean)) {
                        totalChars += clean.length + 3
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (visited >= 220 || totalChars >= maxChars) break
                walk(node.getChild(i), depth + 1)
            }
        }
        for (r in roots) {
            if (visited >= 220 || totalChars >= maxChars) break
            walk(r, 0)
        }
        lastVisibleTextTruncated = (totalChars >= maxChars || visited >= 220)
        return lines.joinToString(" | ").take(maxChars)
    }

    @Suppress("DEPRECATION")
    private fun recycleIfLegacy(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }

    private fun clearCachedNodes() {
        val old = cachedNodes
        cachedNodes = emptyMap()
        cachedControlTree = null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            old.values.forEach { recycleIfLegacy(it) }
        }
    }

    private fun aggregateDescendantText(node: AccessibilityNodeInfo, maxDepth: Int = 3): String {
        val parts = mutableListOf<String>()
        fun collect(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > maxDepth || parts.size >= 4) return
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            val txt = n.text?.toString()?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.hintText?.toString()?.trim().orEmpty() else ""
            val best = desc.ifEmpty { txt }.ifEmpty { hint }
            if (best.isNotEmpty() && best !in parts) parts.add(best)
            for (i in 0 until minOf(n.childCount, 8)) {
                collect(n.getChild(i), d + 1)
            }
        }
        for (i in 0 until minOf(node.childCount, 8)) {
            collect(node.getChild(i), 1)
        }
        return parts.joinToString(" ").take(96)
    }

    private fun getChildWithHybridPrefetch(
        node: AccessibilityNodeInfo,
        index: Int,
        useHybridPrefetch: Boolean
    ): AccessibilityNodeInfo? {
        if (useHybridPrefetch && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val prefetched = runCatching {
                node.getChild(index, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID)
            }.getOrNull()
            if (prefetched != null) return prefetched
        }
        return runCatching { node.getChild(index) }.getOrNull()
    }

    private fun statusBarHeightPx(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) runCatching { resources.getDimensionPixelSize(resId) }.getOrDefault(0)
        else (24f * resources.displayMetrics.density).toInt()
    }

    fun captureControls(
        namedSearch: Boolean = false,
        maxNodesOverride: Int? = null,
        updateTierSignals: Boolean = true,
        forceRefresh: Boolean = false
    ): List<NormalizedControl> = captureControlsAndPageText(
        namedSearch = namedSearch,
        maxNodesOverride = maxNodesOverride,
        updateTierSignals = updateTierSignals,
        maxPageTextChars = 0,
        forceRefresh = forceRefresh
    ).controls

    fun captureControlsAndPageText(
        namedSearch: Boolean = false,
        maxNodesOverride: Int? = null,
        updateTierSignals: Boolean = true,
        maxPageTextChars: Int = 360,
        forceRefresh: Boolean = false
    ): ControlsAndPageText {
        val startEpoch = uiDirtyEpoch.get()
        val captureStartMs = SystemClock.elapsedRealtime()
        val fgPkg = runCatching { currentPackageName() }.getOrDefault("")
        val maxNodes = maxNodesOverride ?: if (namedSearch) 420 else 160
        if (!forceRefresh && fgPkg.isNotEmpty()) {
            val cached = cachedControlTree
            if (cached != null &&
                cached.epoch == startEpoch &&
                cached.packageName == fgPkg &&
                cached.namedSearch == namedSearch &&
                cached.maxNodes >= maxNodes &&
                (maxPageTextChars == 0 || cached.maxPageTextChars >= maxPageTextChars) &&
                (captureStartMs - cached.capturedAtMs) in 0L..STATIC_PAGE_CACHE_TTL_MS
            ) {
                val safeControls = cached.result.controls.toList()
                val safeText = if (maxPageTextChars > 0) cached.result.visiblePageText.take(maxPageTextChars) else ""
                return ControlsAndPageText(controls = safeControls, visiblePageText = safeText)
            }
        }
        val localNodes = HashMap<String, AccessibilityNodeInfo>(128)
        nodeSeq.set(0)
        val (sw, sh) = screenSize()
        val raw = mutableListOf<RawControl>()
        val seenKeyIdx = HashMap<String, Int>(128)
        val maxVisitedNodes = (maxNodes * 8).coerceIn(800, 3200)
        var visitedNodes = 0
        var prefetchFallbackTriggered = false
        val ownPkg = packageName
        val statusBarH = statusBarHeightPx()
        var sawFocusedPassword = false
        var sawA11ySensitive = false
        var sawDominantWebView = false
        var sawDominantSurfaceView = false
        val screenArea = (sw.toLong() * sh.toLong()).coerceAtLeast(1L)
        val collectPageText = maxPageTextChars > 0
        val pageTextLines = if (collectPageText) LinkedHashSet<String>() else null
        var totalTextChars = 0
        var visitedTextNodes = 0

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 35 || raw.size >= maxNodes) return
            if (visitedNodes >= maxVisitedNodes) {
                prefetchFallbackTriggered = true
                return
            }
            visitedNodes++
            if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return
            val nodePkg = runCatching { node.packageName?.toString() }.getOrNull()
            if (nodePkg == ownPkg) return

            if (collectPageText && pageTextLines != null && depth <= 20 && visitedTextNodes < 220 && totalTextChars < maxPageTextChars) {
                visitedTextNodes++
                if (!runCatching { node.isPassword }.getOrDefault(false)) {
                    val t = node.text?.toString()?.trim().takeIf { !it.isNullOrEmpty() }
                        ?: node.contentDescription?.toString()?.trim().orEmpty()
                    if (t.length >= 2 && !t.startsWith("sk-") && !t.startsWith("AIza") && !t.startsWith("rc-")) {
                        val clean = t.replace(whitespaceRegex, " ").take(100)
                        if (pageTextLines.add(clean)) {
                            totalTextChars += clean.length + 3
                        }
                    }
                }
            }

            if (runCatching { node.isPassword && (node.isFocused || node.isAccessibilityFocused) }.getOrDefault(false)) {
                sawFocusedPassword = true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                runCatching { node.isAccessibilityDataSensitive }.getOrDefault(false)
            ) {
                sawA11ySensitive = true
            }

            val cls = node.className?.toString().orEmpty().lowercase()
            if (cls.contains("webview") || cls.contains("surfaceview") || cls.contains("textureview")) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val frac = (r.width().toLong().coerceAtLeast(0L) * r.height().toLong().coerceAtLeast(0L)).toFloat() / screenArea.toFloat()
                if (frac >= 0.35f) {
                    if (cls.contains("webview")) sawDominantWebView = true
                    else sawDominantSurfaceView = true
                }
            }
            val isEditable = node.isEditable || cls.contains("edittext")
            val isClickable = node.isClickable
            val isCheckable = node.isCheckable

            val role = when {
                isEditable -> "edittext"
                cls.contains("seekbar") || cls.contains("slider") -> "seekbar"
                cls.contains("switch") -> "switch"
                cls.contains("checkbox") -> "checkbox"
                cls.contains("radiobutton") -> "radio"
                cls.contains("tab") -> "tab"
                cls.contains("button") -> "button"
                cls.contains("imageview") && isClickable -> "imageview"
                cls.contains("textview") && isClickable -> "textview"
                isClickable || isCheckable -> "container"
                else -> ""
            }

            var ownLabel = node.contentDescription?.toString()?.trim().orEmpty()
            if (ownLabel.isEmpty()) ownLabel = node.text?.toString()?.trim().orEmpty()
            if (ownLabel.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ownLabel = node.hintText?.toString()?.trim().orEmpty()
            }
            if (ownLabel.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ownLabel = node.stateDescription?.toString()?.trim().orEmpty()
            }

            if (ownLabel.isEmpty() && role.isNotEmpty() && (isClickable || isEditable)) {
                ownLabel = aggregateDescendantText(node, maxDepth = 3)
            }
            if (ownLabel.isEmpty() && isEditable) {
                ownLabel = "输入框"
            }

            val isCompactClickableIcon = ownLabel.isEmpty() && isClickable &&
                (role in setOf("button", "imageview") || (role == "container" && node.childCount <= 2))
            if (role.isNotEmpty() && (ownLabel.isNotEmpty() || role == "seekbar" || isCompactClickableIcon) && (isClickable || isEditable || isCheckable || role in setOf("button", "tab", "switch", "checkbox", "radio", "seekbar"))) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val rawText = runCatching { node.text?.toString() }.getOrNull()
                val rawDesc = runCatching { node.contentDescription?.toString() }.getOrNull()
                if (shouldExcludeSystemOverlayNode(
                        pkg = nodePkg,
                        text = if (rawText.isNullOrBlank()) ownLabel else rawText,
                        contentDesc = rawDesc,
                        ownPkg = ownPkg,
                        topPx = rect.top,
                        statusBarHeightPx = statusBarH
                    )
                ) {
                    val count = runCatching { node.childCount }.getOrDefault(0)
                    for (i in 0 until count) {
                        if (raw.size >= maxNodes) break
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        runCatching { walk(child, depth + 1) }
                    }
                    return
                }
                if (isCompactClickableIcon) {
                    val density = resources.displayMetrics.density.coerceAtLeast(1f)
                    val wDp = rect.width() / density
                    val hDp = rect.height() / density
                    val maxIconDp = if (role == "container") 68f else 84f
                    val minIconDp = if (role == "container") 24f else 20f
                    if (wDp !in minIconDp..maxIconDp || hDp !in minIconDp..maxIconDp) {
                        val count = runCatching { node.childCount }.getOrDefault(0)
                        for (i in 0 until count) {
                            if (raw.size >= maxNodes) break
                            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                            runCatching { walk(child, depth + 1) }
                        }
                        return
                    }
                    ownLabel = "图标按钮"
                }
                if (ownLabel.isEmpty() && role == "seekbar") ownLabel = "滑块"
                if (rect.width() >= 4 && rect.height() >= 4 && rect.right > 0 && rect.bottom > 0 && rect.left < sw && rect.top < sh) {
                    val dedupeKey = "${ownLabel.lowercase()}|${(rect.centerX() / 24)}|${(rect.centerY() / 24)}"
                    val prevIdx = seenKeyIdx[dedupeKey]
                    val shouldReplace = if (prevIdx != null) {
                        val prev = raw[prevIdx]
                        val prevArea = (prev.right - prev.left).toLong() * (prev.bottom - prev.top).toLong()
                        val newArea = rect.width().toLong() * rect.height().toLong()
                        (prev.role == "container" && role != "container") ||
                            (prev.role == role && newArea < prevArea)
                    } else false
                    if (prevIdx == null || shouldReplace) {
                        val id = "n_${nodeSeq.incrementAndGet()}"
                        localNodes[id] = node
                        val item = RawControl(
                            id = id,
                            role = role,
                            name = ownLabel,
                            left = rect.left,
                            top = rect.top,
                            right = rect.right,
                            bottom = rect.bottom,
                            clickable = isClickable || isEditable,
                            checked = if (isCheckable) node.isChecked else null,
                            enabled = node.isEnabled,
                            selected = node.isSelected,
                            className = cls,
                            isPassword = node.isPassword
                        )
                        if (prevIdx != null) {
                            val removed = localNodes.remove(raw[prevIdx].id)
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                @Suppress("DEPRECATION")
                                runCatching { removed?.recycle() }
                            }
                            raw[prevIdx] = item
                        } else {
                            seenKeyIdx[dedupeKey] = raw.size
                            raw += item
                        }
                    }
                    // If we aggregated a clickable container's children, still recurse in case there's a nested button inside (e.g. "购买" button inside product card)
                }
            }

            val count = runCatching { node.childCount }.onFailure { prefetchFallbackTriggered = true }.getOrDefault(0)
            for (i in 0 until count) {
                if (raw.size >= maxNodes) break
                if (visitedNodes >= maxVisitedNodes) {
                    prefetchFallbackTriggered = true
                    break
                }
                val child = getChildWithHybridPrefetch(node, i, useHybridPrefetch = !prefetchFallbackTriggered && visitedNodes < (maxVisitedNodes / 2)) ?: continue
                runCatching { walk(child, depth + 1) }.onFailure { prefetchFallbackTriggered = true }
            }
        }

        // Walk topmost-layer interactive windows first so foreground popups/dialogs are never starved by background apps
        for (r in orderedInteractiveRoots()) {
            if (raw.size >= maxNodes) break
            if (visitedNodes >= maxVisitedNodes) {
                prefetchFallbackTriggered = true
                break
            }
            runCatching { walk(r, 0) }.onFailure { prefetchFallbackTriggered = true }
        }

        val oldNodes = cachedNodes
        cachedNodes = localNodes
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && oldNodes.isNotEmpty()) {
            oldNodes.values.forEach { old ->
                @Suppress("DEPRECATION")
                runCatching { old.recycle() }
            }
        }
        hasFocusedPasswordField = sawFocusedPassword
        hasAccessibilitySensitiveNode = sawA11ySensitive
        if (updateTierSignals) {
            lastCaptureRawCount = raw.size
            lastCaptureTruncated = (raw.size >= maxNodes) || prefetchFallbackTriggered
            lastSawDominantWebView = sawDominantWebView
            lastSawDominantSurfaceView = sawDominantSurfaceView
        }
        val visibleText = if (collectPageText && pageTextLines != null) {
            lastVisibleTextTruncated = (totalTextChars >= maxPageTextChars || visitedTextNodes >= 220)
            pageTextLines.joinToString(" | ").take(maxPageTextChars)
        } else {
            ""
        }
        val normalizedControls = ControlNormalizer.normalize(raw, sw, sh, namedSearch)
        val result = ControlsAndPageText(
            controls = normalizedControls,
            visiblePageText = visibleText
        )
        if (!prefetchFallbackTriggered && fgPkg.isNotEmpty() && uiDirtyEpoch.get() == startEpoch) {
            cachedControlTree = ControlTreeCacheEntry(
                epoch = startEpoch,
                packageName = fgPkg,
                capturedAtMs = SystemClock.elapsedRealtime(),
                namedSearch = namedSearch,
                maxNodes = maxNodes,
                maxPageTextChars = maxPageTextChars,
                result = ControlsAndPageText(
                    controls = normalizedControls.toList(),
                    visiblePageText = visibleText
                )
            )
        }
        return result
    }

    /**
     * Returns true when the active root window is a blocking system app-launch
     * confirmation dialog. Never auto-clicks permission buttons.
     */
    fun hasBlockingAppLaunchConfirmDialog(): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull()
            ?: orderedInteractiveRoots().firstOrNull()
            ?: return false
        val pkg = runCatching { root.packageName?.toString() }.getOrNull()
        val texts = ArrayList<String>()
        var visited = 0
        fun collect(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 14 || visited >= 140) return
            visited++
            if (runCatching { node.isVisibleToUser }.getOrDefault(false)) {
                val t = runCatching { node.text?.toString()?.trim() }.getOrNull()
                if (!t.isNullOrEmpty()) texts.add(t)
                val d = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()
                if (!d.isNullOrEmpty()) texts.add(d)
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until minOf(count, 24)) {
                if (visited >= 140) return
                collect(runCatching { node.getChild(i) }.getOrNull(), depth + 1)
            }
        }
        collect(root, 0)
        return isBlockingPermissionDialog(pkg, texts)
    }

    fun clickNodeDirect(controlId: String): Boolean {
        val node = cachedNodes[controlId] ?: return false
        return runCatching {
            if (!node.refresh()) return@runCatching false
            val currentPkg = runCatching { node.packageName?.toString() }.getOrNull()
                .orEmpty()
                .ifBlank { currentPackageName() }
            val nodeText = runCatching { node.text?.toString() }.getOrNull()
                ?: runCatching { node.contentDescription?.toString() }.getOrNull()
            if (prefersGestureTapOverA11yClick(currentPkg, nodeText)) {
                val rect = Rect()
                runCatching { node.getBoundsInScreen(rect) }
                if (!rect.isEmpty) {
                    val (sw, sh) = screenSize()
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    if (cx in 1 until sw && cy in 1 until sh && dispatchTapAtPx(cx, cy)) {
                        return@runCatching true
                    }
                }
            }
            var cur: AccessibilityNodeInfo? = node
            for (depth in 0..4) {
                if (cur == null) break
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return@runCatching true
                }
                cur = cur.parent
            }
            false
        }.getOrDefault(false)
    }

    suspend fun tapNormalized(nx: Int, ny: Int, durationMs: Long = 55L): Boolean {
        val (sw, sh) = screenSize()
        val px = ActionValidator.toPixel(nx, sw).toFloat()
        val py = ActionValidator.toPixel(ny, sh).toFloat()
        val path = Path().apply { moveTo(px, py) }
        val clampedDur = durationMs.coerceIn(25L, 1200L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDur)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build(), clampedDur)
    }

    suspend fun swipeNormalized(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long = 240L,
        holdAtEndMs: Long = 0L
    ): Boolean {
        val (sw, sh) = screenSize()
        val sx = ActionValidator.toPixel(x1, sw).toFloat()
        val sy = ActionValidator.toPixel(y1, sh).toFloat()
        val ex = ActionValidator.toPixel(x2, sw).toFloat()
        val ey = ActionValidator.toPixel(y2, sh).toFloat()
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val clampedDur = durationMs.coerceIn(140L, 1_200L)
        val clampedHold = holdAtEndMs.coerceIn(0L, 400L)
        if (clampedHold <= 0L) {
            val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDur)
            return dispatch(GestureDescription.Builder().addStroke(stroke).build(), clampedDur)
        }
        // Two-stroke hold (API 26+): zero out VelocityTracker release velocity to eliminate list fling inertia
        val moveStroke = GestureDescription.StrokeDescription(path, 0L, clampedDur, true)
        if (!dispatch(GestureDescription.Builder().addStroke(moveStroke).build(), clampedDur)) {
            return false
        }
        val holdPath = Path().apply {
            moveTo(ex, ey)
            lineTo(ex, ey)
        }
        val holdStroke = moveStroke.continueStroke(holdPath, 0L, clampedHold, false)
        return dispatch(GestureDescription.Builder().addStroke(holdStroke).build(), clampedHold)
    }

    suspend fun pinchNormalized(
        cxNorm: Int = 500,
        cyNorm: Int = 500,
        scale: Float = 1.8f,
        durationMs: Long = app.opensky.core.MultiTouchGeometry.DEFAULT_PINCH_DURATION_MS
    ): Boolean {
        if (GestureDescription.getMaxStrokeCount() < 2) return false
        val (sw, sh) = screenSize()
        val pair = app.opensky.core.MultiTouchGeometry.computePinch(cxNorm, cyNorm, scale, sw, sh)
            ?: return false
        val clampedDur = app.opensky.core.MultiTouchGeometry.clampPinchDurationMs(durationMs)
        val p1 = Path().apply {
            moveTo(pair.f1StartX, pair.f1StartY)
            lineTo(pair.f1EndX, pair.f1EndY)
        }
        val p2 = Path().apply {
            moveTo(pair.f2StartX, pair.f2StartY)
            lineTo(pair.f2EndX, pair.f2EndY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, clampedDur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, clampedDur))
            .build()
        return dispatch(gesture, clampedDur)
    }

    suspend fun scrollByDy(dy: Int): Boolean {
        val (sw, sh) = screenSize()
        val roots = orderedInteractiveRoots()
        val sliderRects = mutableListOf<Rect>()
        var bestScrollable: AccessibilityNodeInfo? = null
        var bestArea = 0L

        fun scan(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            if (node.isVisibleToUser) {
                val cls = node.className?.toString().orEmpty().lowercase()
                val r = Rect()
                node.getBoundsInScreen(r)
                if (cls.contains("seekbar") || cls.contains("slider") || cls.contains("sliding") || cls.contains("numberpicker") || node.rangeInfo != null) {
                    if (r.width() > 0 && r.height() > 0) sliderRects.add(r)
                } else if (node.isScrollable) {
                    val area = r.width().toLong().coerceAtLeast(0L) * r.height().toLong().coerceAtLeast(0L)
                    if (area > bestArea) {
                        bestArea = area
                        bestScrollable = node
                    }
                }
            }
            for (i in 0 until minOf(node.childCount, 24)) {
                scan(node.getChild(i), depth + 1)
            }
        }
        roots.take(2).forEach { scan(it, 0) }

        // Channel 1: Native accessibility scroll (immune to brightness/volume SeekBar traps)
        val nativeAction = if (dy >= 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (bestScrollable?.performAction(nativeAction) == true) return true

        // Channel 2: Safe-band gesture swipe avoiding SeekBar/Slider bounds
        val delta = (kotlin.math.abs(dy).coerceIn(120, 1200) * 0.42).toInt().coerceIn(140, 440)
        var startY = if (dy >= 0) 740 else 300
        fun hitsSlider(ny: Int): Boolean {
            val py = ActionValidator.toPixel(ny, sh)
            val pad = (24 * resources.displayMetrics.density).toInt()
            val probeXs = intArrayOf(sw / 4, sw / 2, (sw * 3) / 4)
            return sliderRects.any { r ->
                py in (r.top - pad)..(r.bottom + pad) && probeXs.any { px -> px in r.left..r.right }
            }
        }
        if (hitsSlider(startY)) {
            val candidates = if (dy >= 0) listOf(820, 780, 680, 320, 260) else listOf(220, 260, 320, 720, 780)
            startY = candidates.firstOrNull { !hitsSlider(it) } ?: startY
        }
        val endY = if (dy >= 0) (startY - delta).coerceAtLeast(120) else (startY + delta).coerceAtMost(880)
        return swipeNormalized(500, startY, 500, endY, durationMs = 240L, holdAtEndMs = 120L)
    }

    @Volatile var lastTypeSubmitFailed: Boolean = false
        private set

    fun isSoftKeyboardVisible(): Boolean {
        return runCatching {
            windows.orEmpty().any { w ->
                if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@any false
                val b = Rect()
                w.getBoundsInScreen(b)
                w.isActive || b.height() > 100
            }
        }.getOrDefault(false)
    }

    suspend fun typeText(text: String, submit: Boolean = false, append: Boolean = false): Boolean {
        lastTypeSubmitFailed = false
        val root = rootInActiveWindow
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val roots = buildList {
            if (root != null) add(root)
            addAll(orderedInteractiveRoots())
        }
        val focusedEditable = focused != null &&
            focused.isVisibleToUser &&
            (focused.isEditable || focused.className?.toString().orEmpty().contains("edittext", ignoreCase = true))
        val target = if (focusedEditable) {
            focused
        } else {
            selectBestEditable(roots)
        }
        if (target == null) return false

        val isPwdField = target.isPassword
        if (!target.isFocused) {
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            kotlinx.coroutines.delay(90L)
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        fun readEffectiveText(): String {
            val raw = target.text?.toString().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                target.hintText?.toString().orEmpty()
            } else ""
            return if (hint.isNotEmpty() && raw == hint) "" else raw
        }

        val norm = { s: String -> s.trim().replace(whitespaceRegex, " ") }
        val expectedNorm = norm(text)
        val beforeText = if (!isPwdField) readEffectiveText() else ""
        val beforeNorm = norm(beforeText)

        // Idempotency guard: if field already holds the exact text, skip re-injection to avoid duplicate drafts
        if (!isPwdField && expectedNorm.isNotEmpty() && beforeNorm.equals(expectedNorm, ignoreCase = true)) {
            if (submit) lastTypeSubmitFailed = !triggerImeEnter(target)
            return true
        }

        val textToSet = if (append && !isPwdField && beforeText.isNotEmpty()) {
            if (beforeText.endsWith(text)) {
                if (submit) lastTypeSubmitFailed = !triggerImeEnter(target)
                return true
            }
            val sep = if (beforeText.endsWith("\n") || text.startsWith("\n")) "" else "\n"
            beforeText + sep + text
        } else {
            text
        }
        val targetNorm = norm(textToSet)

        fun matchesTargetText(actual: String): Boolean {
            val a = norm(actual)
            if (targetNorm.isEmpty()) return a.isEmpty()
            if (a.equals(targetNorm, ignoreCase = true)) return true
            // Guard against silent 2x duplication on fallback paste
            val maxAllowedLen = (targetNorm.length * 1.15).toInt() + 4
            if (a.length > maxAllowedLen) return false
            return if (targetNorm.length <= 24) {
                a.contains(targetNorm, ignoreCase = true)
            } else {
                a.length >= (targetNorm.length * 0.9).toInt() &&
                    a.contains(targetNorm.take(12), ignoreCase = true) &&
                    a.contains(targetNorm.takeLast(12), ignoreCase = true)
            }
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToSet)
        }
        var ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        // Never verify readback or copy plaintext passwords into system clipboard!
        if (!isPwdField && ok && targetNorm.isNotEmpty()) {
            var verified = false
            for (waitMs in longArrayOf(40L, 40L, 40L, 60L, 60L, 80L, 100L, 120L)) {
                kotlinx.coroutines.delay(waitMs)
                runCatching { target.refresh() }
                if (matchesTargetText(readEffectiveText())) {
                    verified = true
                    break
                }
            }
            if (!verified) {
                ok = false
            }
        }

        if (!ok && !isPwdField) {
            // Re-check before clipboard paste to prevent doubling when ACTION_SET_TEXT settles late
            runCatching { target.refresh() }
            val currentAfterSet = readEffectiveText()
            if (matchesTargetText(currentAfterSet)) {
                ok = true
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (cm != null) {
                    val previous = runCatching { cm.primaryClip }.getOrNull()
                    val gen = clipboardGen.incrementAndGet()
                    var clearedOrSelected = currentAfterSet.isEmpty()
                    if (!clearedOrSelected) {
                        val selArgs = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, currentAfterSet.length)
                        }
                        clearedOrSelected = runCatching {
                            target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                        }.getOrDefault(false)
                    }
                    // If replacing non-empty text and select-all was rejected, abort paste instead of duplicating
                    if (!append && !clearedOrSelected) {
                        return false
                    }
                    val tempClip = ClipData.newPlainText("sora", textToSet).apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                    }
                    val clipOk = runCatching {
                        cm.setPrimaryClip(tempClip)
                        true
                    }.getOrDefault(false)
                    if (!clipOk) return false
                    try {
                        kotlinx.coroutines.delay(50L)
                        ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        if (ok && targetNorm.isNotEmpty()) {
                            kotlinx.coroutines.delay(140L)
                            runCatching { target.refresh() }
                            if (!matchesTargetText(readEffectiveText())) {
                                ok = false
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            kotlinx.coroutines.delay(120L)
                            if (clipboardGen.get() == gen) {
                                runCatching {
                                    val current = cm.primaryClip
                                    val isStillOurs = current?.description?.label?.toString() == "sora" &&
                                        current.itemCount > 0 &&
                                        current.getItemAt(0)?.text?.toString() == textToSet
                                    if (isStillOurs) {
                                        if (previous != null) {
                                            cm.setPrimaryClip(previous)
                                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                            cm.clearPrimaryClip()
                                        } else {
                                            cm.setPrimaryClip(ClipData.newPlainText("", ""))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (ok && submit) {
            lastTypeSubmitFailed = !triggerImeEnter(target)
        }
        return ok
    }

    private fun triggerImeEnter(target: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            target.refresh()
            val supportsImeEnter = target.actionList?.any {
                it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            } == true
            supportsImeEnter && target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }.getOrDefault(false)
    }

    private fun selectBestEditable(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rect = Rect()
        val (_, sh) = screenSize()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28) return
            if (runCatching {
                    node.isVisibleToUser &&
                        (node.isEditable || node.className?.toString().orEmpty().contains("edittext", ignoreCase = true))
                }.getOrDefault(false)) {
                node.getBoundsInScreen(rect)
                val area = (rect.width().coerceAtLeast(0) * rect.height().coerceAtLeast(0))
                var score = (area / 1000).coerceAtMost(200)
                if (node.isFocused || node.isAccessibilityFocused) score += 500
                if (node.isEnabled) score += 100
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString().orEmpty() else ""
                if (hint.isNotBlank() || !node.contentDescription.isNullOrBlank()) score += 40
                if (rect.top > sh / 2) score += 15
                if (score > bestScore) {
                    bestScore = score
                    best = node
                }
            }
            for (i in 0 until minOf(node.childCount, 24)) {
                walk(node.getChild(i), depth + 1)
            }
        }
        for (r in roots.take(3)) walk(r, 0)
        return best
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        if (node != null) selectBestEditable(listOf(node)) else null

    private fun audioManager(): AudioManager? =
        runCatching { getSystemService(Context.AUDIO_SERVICE) as AudioManager }.getOrNull()

    private fun dispatchMediaKey(keyCode: Int): Boolean {
        val am = audioManager() ?: return false
        return runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)
    }

    private fun dispatchTapAtPx(cx: Int, cy: Int): Boolean {
        val path = Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 48L))
            .build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    private fun clickSubmitFallbackButton(roots: List<AccessibilityNodeInfo>): Boolean {
        val (sw, sh) = screenSize()
        val rect = Rect()

        fun tryClickOrTapSubmitNode(node: AccessibilityNodeInfo): Boolean {
            val currentPkg = runCatching { node.packageName?.toString() }.getOrNull()
                .orEmpty()
                .ifBlank { currentPackageName() }
            val nodeText = runCatching { node.text?.toString() }.getOrNull()
                ?: runCatching { node.contentDescription?.toString() }.getOrNull()
            if (prefersGestureTapOverA11yClick(currentPkg, nodeText)) {
                runCatching { node.getBoundsInScreen(rect) }
                if (!rect.isEmpty) {
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    if (cx in 1 until sw && cy in 1 until sh && dispatchTapAtPx(cx, cy)) {
                        return true
                    }
                }
            }
            if (runCatching { node.isClickable }.getOrDefault(false) &&
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            ) {
                return true
            }
            var parent = runCatching { node.parent }.getOrNull()
            var hops = 0
            while (parent != null && hops < 3) {
                val curParent = parent
                if (runCatching { curParent.isClickable }.getOrDefault(false) &&
                    runCatching { curParent.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                ) {
                    return true
                }
                parent = runCatching { curParent.parent }.getOrNull()
                hops++
            }
            runCatching { node.getBoundsInScreen(rect) }
            if (!rect.isEmpty) {
                val cx = rect.centerX()
                val cy = rect.centerY()
                if (cx in 1 until sw && cy in 1 until sh) {
                    return dispatchTapAtPx(cx, cy)
                }
            }
            return false
        }

        fun walk(node: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (node == null || depth > 28) return false
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            if (!visible) return false
            val text = runCatching { node.text?.toString()?.trim() }.getOrNull().orEmpty()
            val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull().orEmpty()
            if (isSubmitButtonLabel(text) || isSubmitButtonLabel(desc)) {
                if (tryClickOrTapSubmitNode(node)) return true
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until minOf(count, 24)) {
                if (walk(runCatching { node.getChild(i) }.getOrNull(), depth + 1)) return true
            }
            return false
        }
        for (r in roots.take(3)) {
            if (walk(r, 0)) return true
        }
        return false
    }

    fun runSystemAction(name: String, number: Int? = null): Boolean {
        val norm = name.trim().lowercase()
        return when {
            norm in setOf("enter", "search", "submit", "go", "done", "ime_enter", "send") -> {
                val roots = orderedInteractiveRoots()
                val editable = selectBestEditable(roots)
                if (editable != null && triggerImeEnter(editable)) {
                    true
                } else {
                    clickSubmitFallbackButton(roots)
                }
            }
            norm == "hide_keyboard" || norm == "dismiss_keyboard" -> {
                if (isSoftKeyboardVisible()) performGlobalAction(GLOBAL_ACTION_BACK) else true
            }
            norm == "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            norm == "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            norm == "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            norm == "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            norm == "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            norm == "take_screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            } else false
            norm == "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            } else false
            norm == "flashlight_on" -> setFlashlight(true)
            norm == "flashlight_off" -> setFlashlight(false)
            norm == "clipboard_clear" -> runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("opensky", ""))
                }
                true
            }.getOrDefault(false)
            norm.startsWith("clipboard_copy:") -> runCatching {
                val content = name.substringAfter(":", "").trim()
                if (content.isEmpty()) return false
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                cm.setPrimaryClip(ClipData.newPlainText("opensky", content))
                true
            }.getOrDefault(false)
            norm == "volume_up" -> audioManager()?.let { am ->
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val delta = maxOf(1, (max * 0.14f).toInt())
                val target = (cur + delta).coerceAtMost(max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                true
            } ?: false
            norm == "volume_down" -> audioManager()?.let { am ->
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val delta = maxOf(1, (max * 0.14f).toInt())
                val target = (cur - delta).coerceAtLeast(0)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                true
            } ?: false
            norm == "volume_mute" -> audioManager()?.let { am ->
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                true
            } ?: false
            norm == "volume_unmute" -> audioManager()?.let { am ->
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                true
            } ?: false
            norm == "volume_max" -> audioManager()?.let { am ->
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                true
            } ?: false
            norm == "volume_set" || norm.startsWith("volume_set:") -> audioManager()?.let { am ->
                val pct = number ?: norm.substringAfter(":", "").toIntOrNull() ?: return false
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = Math.round(pct.coerceIn(0, 100) / 100.0 * max).toInt().coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                true
            } ?: false
            norm == "media_play_pause" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            norm == "media_next" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            norm == "media_prev" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            norm == "open_wifi_settings" -> launchSettings(Settings.ACTION_WIFI_SETTINGS)
            norm == "open_bluetooth_settings" -> launchSettings(Settings.ACTION_BLUETOOTH_SETTINGS)
            norm == "open_about_phone" -> launchSettings(Settings.ACTION_DEVICE_INFO_SETTINGS)
            norm == "open_display_settings" -> launchSettings(Settings.ACTION_DISPLAY_SETTINGS)
            norm == "open_sound_settings" -> launchSettings(Settings.ACTION_SOUND_SETTINGS)
            norm == "open_battery_settings" -> launchSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            norm.startsWith("share_text:") -> runCatching {
                val payload = name.substringAfter(":", "").trim()
                if (payload.isEmpty()) return false
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, payload)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(Intent.createChooser(intent, "分享文本").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            DeepLinkRouter.resolve(name) != null -> runCatching {
                val spec = DeepLinkRouter.resolve(name) ?: return false
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(spec.uri)).apply {
                    if (!spec.preferredPackage.isNullOrBlank()) setPackage(spec.preferredPackage)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    true
                } else {
                    val generic = Intent(Intent.ACTION_VIEW, Uri.parse(spec.uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (generic.resolveActivity(packageManager) != null) {
                        startActivity(generic)
                        true
                    } else {
                        val fb = spec.fallbackAppName
                        if (!fb.isNullOrBlank()) openAppByName(fb) else false
                    }
                }
            }.getOrDefault(false)
            norm.startsWith("web_search:") -> runCatching {
                val query = name.substringAfter(":", "").trim()
                if (query.isEmpty()) return false
                val uri = Uri.parse("https://www.baidu.com/s?wd=" + Uri.encode(query))
                startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            norm.startsWith("dial_number:") -> runCatching {
                val tel = name.substringAfter(":", "").trim()
                if (tel.isEmpty()) return false
                startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$tel")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            norm.startsWith("media_search_play:") -> runCatching {
                val query = name.substringAfter(":", "").trim()
                if (query.isEmpty()) return false
                val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    putExtra(SearchManager.QUERY, query)
                    putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                true
            }.getOrDefault(false)
            norm.startsWith("set_timer:") -> runCatching {
                val secs = (number ?: name.substringAfter(":", "").toIntOrNull() ?: return false).coerceIn(1, 86400)
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                true
            }.getOrDefault(false)
            norm in setOf("brightness_up", "brightness_down", "brightness_max", "brightness_min", "brightness_set") || norm.startsWith("brightness_set:") ->
                adjustBrightness(
                    if (norm.startsWith("brightness_set:")) "brightness_set" else norm,
                    number ?: norm.substringAfter(":", "").toIntOrNull()
                )
            norm.startsWith("set_alarm:") -> runCatching {
                val hm = name.substringAfter(":", "").trim().split(":")
                val hour = hm.getOrNull(0)?.toIntOrNull() ?: return false
                val min = hm.getOrNull(1)?.toIntOrNull() ?: 0
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                    putExtra(AlarmClock.EXTRA_MINUTES, min.coerceIn(0, 59))
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                true
            }.getOrDefault(false)
            else -> false
        }
    }

    private fun adjustBrightness(mode: String, targetPercent: Int?): Boolean {
        if (!OemPermissionHelper.canWriteSystemSettings(this)) {
            OemPermissionHelper.openWriteSettingsPermission(this)
            return false
        }
        return runCatching {
            val cr = contentResolver
            Settings.System.putInt(
                cr,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val current = runCatching {
                Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
            }.getOrDefault(128).coerceIn(10, 255)
            val next = when (mode) {
                "brightness_up" -> (current + 45).coerceAtMost(255)
                "brightness_down" -> (current - 45).coerceAtLeast(10)
                "brightness_max" -> 255
                "brightness_min" -> 12
                "brightness_set" -> {
                    val pct = (targetPercent ?: 50).coerceIn(0, 100)
                    ((pct / 100.0) * 255.0).toInt().coerceIn(10, 255)
                }
                else -> current
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, next)
            true
        }.getOrDefault(false)
    }

    private fun setFlashlight(enabled: Boolean): Boolean = runCatching {
        val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return@runCatching false
        val camId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            hasFlash && isBack
        } ?: cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return@runCatching false
        cm.setTorchMode(camId, enabled)
        true
    }.getOrDefault(false)

    private fun launchSettings(action: String): Boolean = runCatching {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
        } else {
            startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        true
    }.getOrDefault(false)

    private fun getCachedInstalledApps(): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        if (cachedInstalledAppEntries.isNotEmpty() && now - cachedInstalledAppsAtMs < 60_000L) {
            return cachedInstalledAppEntries
        }
        return runCatching {
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            val ownPkg = packageName
            val entries = apps.mapNotNull { info ->
                val pkg = info.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isEmpty() || pkg == ownPkg) return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                label to pkg
            }.distinctBy { it.first to it.second }
            cachedInstalledAppEntries = entries
            cachedInstalledAppsAtMs = now
            entries
        }.getOrDefault(emptyList())
    }

    fun getHomeLauncherPackages(): Set<String> {
        val now = System.currentTimeMillis()
        if (cachedHomeLaunchers.isNotEmpty() && now - cachedHomeLaunchersAtMs < 300_000L) {
            return cachedHomeLaunchers
        }
        return runCatching {
            val pm = packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val homes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(homeIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(homeIntent, 0)
            }
            val pkgs = homes.mapNotNull { it.activityInfo?.packageName?.trim()?.takeIf { p -> p.isNotEmpty() } }.toSet()
            cachedHomeLaunchers = pkgs
            cachedHomeLaunchersAtMs = now
            pkgs
        }.getOrDefault(emptySet())
    }

    fun listInstalledAppNames(maxCount: Int = 80): List<String> {
        return getCachedInstalledApps()
            .map { it.first }
            .filter { it.isNotEmpty() && it.length <= 24 }
            .distinct()
            .sortedBy { it.length }
            .take(maxCount)
    }


    fun isLauncherPackage(pkg: String): Boolean =
        pkg.isNotBlank() && pkg in getHomeLauncherPackages()

    private fun buildAppSearchTerms(clean: String): List<String> {
        val compact = clean.replace(" ", "")
        val aliasCandidates = resolveAppAliasCandidates(clean)
        val aliases = when (compact) {
            "备忘录", "小米笔记", "笔记", "便签", "记事本", "三星笔记", "minotes", "xiaominotes", "notes", "memo", "keep" ->
                listOf("备忘录", "小米笔记", "笔记", "便签", "记事本", "notes", "memo", "keep", "com.miui.notes", "com.samsung.android.app.notes", "com.google.android.keep")
            "计算器", "calculator", "calc" ->
                listOf("计算器", "calculator", "com.miui.calculator", "com.android.calculator2", "com.google.android.calculator", "com.sec.android.app.popupcalculator")
            "设置", "系统设置", "settings" ->
                listOf("设置", "系统设置", "settings", "com.android.settings")
            "微信", "wechat", "weixin" ->
                listOf("微信", "wechat", "com.tencent.mm")
            "浏览器", "browser", "自带浏览器" ->
                listOf("浏览器", "browser", "chrome", "edge", "com.android.browser", "com.miui.browser", "com.android.chrome")
            "edge", "edge浏览器", "微软浏览器", "microsoftedge", "msedge" ->
                listOf("edge", "microsoft edge", "emmx", "com.microsoft.emmx")
            "时钟", "闹钟", "clock", "alarm" ->
                listOf("时钟", "闹钟", "clock", "com.android.deskclock", "com.google.android.deskclock", "com.sec.android.app.clockpackage")
            "短信", "信息", "messages", "sms" ->
                listOf("短信", "信息", "messages", "com.android.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging")
            "相册", "图库", "photos", "gallery" ->
                listOf("相册", "图库", "photos", "gallery", "com.miui.gallery", "com.android.gallery3d", "com.google.android.apps.photos", "com.sec.android.gallery3d")
            else -> emptyList()
        }
        return (listOf(clean, compact) + aliasCandidates + aliases).distinct()
    }

    fun resolveAppPackage(query: String): String? {
        val clean = query.trim().removePrefix("打开").trim().lowercase()
        if (clean.isEmpty()) return null
        val terms = buildAppSearchTerms(clean)
        var bestPkg: String? = null
        var bestScore = -1
        for ((label, pkg) in getCachedInstalledApps()) {
            val score = scoreAppMatch(label, pkg, terms)
            if (score > bestScore) {
                bestScore = score
                bestPkg = pkg
            }
        }
        return if (bestPkg != null && bestScore >= 40) bestPkg else null
    }

    suspend fun waitForPackageForeground(
        targetPkg: String? = null,
        beforePkg: String = "",
        timeoutMs: Long = 2_400L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val cur = currentPackageName()
            if (cur.isNotBlank() && cur != packageName) {
                if (targetPkg != null && cur == targetPkg) return true
                if (targetPkg == null && cur != beforePkg) return true
            }
            kotlinx.coroutines.delay(120L)
        }
        val finalPkg = currentPackageName()
        return if (targetPkg != null) finalPkg == targetPkg else (finalPkg.isNotBlank() && finalPkg != beforePkg)
    }

    fun openAppByName(query: String): Boolean = runCatching {
        val clean = query.trim().removePrefix("打开").trim().lowercase()
        val compact = clean.replace(" ", "")
        if (compact.isEmpty()) return@runCatching false
        val pm = packageManager

        // v5.6.0: Try direct package-name launch for known alias candidates first
        for (candidate in resolveAppAliasCandidates(clean)) {
            if (candidate.contains('.')) {
                val directLaunch = pm.getLaunchIntentForPackage(candidate)
                if (directLaunch != null) {
                    directLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(directLaunch)
                    return@runCatching true
                }
            }
        }

        val bestPkg = resolveAppPackage(clean)
        if (bestPkg != null) {
            val launch = pm.getLaunchIntentForPackage(bestPkg) ?: run {
                val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(bestPkg)
                val ri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(queryIntent, PackageManager.ResolveInfoFlags.of(0)).firstOrNull()
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(queryIntent, 0).firstOrNull()
                }
                ri?.activityInfo?.let {
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(android.content.ComponentName(it.packageName, it.name))
                }
            } ?: return@runCatching false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            return@runCatching true
        }

        // Standard AOSP public system Intent fallback (locale-independent, matched on compact)
        val systemIntent: Intent? = when (compact) {
            "设置", "系统设置", "settings" -> Intent(android.provider.Settings.ACTION_SETTINGS)
            "wifi", "wi-fi", "无线网络", "无线网" -> Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
            "蓝牙", "bluetooth" -> Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
            "电池", "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            "电话", "拨号", "phone" -> Intent(Intent.ACTION_DIAL)
            "短信", "信息", "messages", "sms" -> Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)
            "浏览器", "browser", "自带浏览器" -> Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
            "日历", "calendar" -> Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
            "计算器", "calculator", "calc" -> Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALCULATOR)
            "闹钟", "时钟", "clock", "alarm" -> Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)
            "相机", "拍照", "camera" -> Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            "相册", "图库", "photos", "gallery" -> Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY)
            else -> null
        }
        if (systemIntent != null) {
            systemIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (systemIntent.resolveActivity(pm) != null) {
                startActivity(systemIntent)
                return@runCatching true
            }
        }
        false
    }.getOrDefault(false)

    suspend fun takeScreenJpeg(
        cropRegion: ZoomRegion? = null,
        somControls: List<NormalizedControl> = emptyList(),
        profile: PerceptionProfile = PerceptionProfile.FAST,
        hideOverlayForDisplayFallback: (suspend () -> Unit)? = null,
        restoreOverlayAfterFallback: (() -> Unit)? = null,
        allowDisplayFallback: Boolean = true,
        skipEncodeIfHashMatches: Long? = null,
        skipWindowCapture: Boolean = false
    ): app.opensky.android.ScreenshotResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            app.opensky.android.agent.AgentTelemetryBus.recordCaptureChannel(CaptureChannel.TREE_ONLY_API26_29.name)
            return null
        }
        return screenshotMutex.withLock {
        if (!humanPriorityArbiter.isScreenshotAllowed &&
            humanPriorityArbiter.state != app.opensky.core.ArbiterState.IDLE
        ) {
            return@withLock null
        }
        val sinceLast = System.currentTimeMillis() - lastScreenshotAtMs
        val minIntervalMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) 350L else 1050L
        if (sinceLast in 0L until minIntervalMs) {
            kotlinx.coroutines.delay(minIntervalMs - sinceLast)
        }
        val targetWindowId = if (skipWindowCapture) null else resolveZeroFlickerTargetWindowId()
        if (!skipWindowCapture && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && targetWindowId != null) {
            var winShot = captureViaWindowApi34(targetWindowId, cropRegion, somControls, profile, skipEncodeIfHashMatches)
            if (winShot == null && lastWindowShotErrorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                kotlinx.coroutines.delay(450L)
                winShot = captureViaWindowApi34(targetWindowId, cropRegion, somControls, profile, skipEncodeIfHashMatches)
            }
            if (winShot != null) {
                app.opensky.android.agent.AgentTelemetryBus.recordCaptureChannel(CaptureChannel.WINDOW_API34_ZERO_FLICKER.name)
                return@withLock winShot
            }
            if (!humanPriorityArbiter.isScreenshotAllowed &&
                humanPriorityArbiter.state != app.opensky.core.ArbiterState.IDLE
            ) {
                return@withLock null
            }
            if (!allowDisplayFallback) {
                return@withLock null
            }
        }
        if (!allowDisplayFallback) {
            return@withLock null
        }
        try {
            hideOverlayForDisplayFallback?.invoke()
            val displayShot = withTimeoutOrNull(2200L) {
            suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        if (!cont.isActive) {
                            runCatching { result.hardwareBuffer.close() }
                            return
                        }
                        var hw: Bitmap? = null
                        var soft: Bitmap? = null
                        var sourceBmp: Bitmap? = null
                        var scaled: Bitmap? = null
                        var annotated: Bitmap? = null
                        var bufferClosed = false
                        fun closeBufferOnce() {
                            if (!bufferClosed) {
                                bufferClosed = true
                                runCatching { result.hardwareBuffer.close() }
                            }
                        }
                        try {
                            hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            if (hw == null) {
                                closeBufferOnce()
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                            // v2.9 fix: immediately release SurfaceFlinger HardwareBuffer before dHash/SoM/JPEG
                            runCatching { hw?.recycle() }
                            hw = null
                            closeBufferOnce()
                            if (soft == null) {
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            // Scale down BEFORE dHash & early-recycle full-res hardware/software bitmaps to cut RAM peak & CPU time!
                            val wantSom = cropRegion == null && somControls.isNotEmpty()
                            val maxEdge = when {
                                cropRegion != null -> maxOf(960, profile.maxEdgePx)
                                wantSom -> profile.maxEdgePx
                                else -> profile.maxEdgeNoSomPx
                            }
                            sourceBmp = if (cropRegion != null) {
                                val cx = ((cropRegion.x / 1000.0) * soft.width).toInt().coerceIn(0, (soft.width - 2).coerceAtLeast(0))
                                val cy = ((cropRegion.y / 1000.0) * soft.height).toInt().coerceIn(0, (soft.height - 2).coerceAtLeast(0))
                                val cw = ((cropRegion.w / 1000.0) * soft.width).toInt().coerceIn(1, soft.width - cx)
                                val ch = ((cropRegion.h / 1000.0) * soft.height).toInt().coerceIn(1, soft.height - cy)
                                Bitmap.createBitmap(soft, cx, cy, cw, ch)
                            } else {
                                soft
                            }
                            scaled = scaleDownIfNeeded(sourceBmp, maxEdge)
                            // Early-release large full-screen bitmaps before dHash/SoM/JPEG encoding
                            runCatching { hw?.recycle() }
                            hw = null
                            if (sourceBmp !== soft) {
                                runCatching { soft?.recycle() }
                                soft = null
                            } else if (scaled !== soft) {
                                runCatching { soft?.recycle() }
                                soft = null
                                sourceBmp = null
                            }
                            val (hash, isBlack) = computeFrameHashAndBlackCheck(scaled)
                            if (cropRegion == null && !isBlack && hash != 0L) {
                                lastScreenshotDHashEntry = DHashCacheEntry(hash, SystemClock.elapsedRealtime())
                            }
                            val hashUnchanged = !isBlack &&
                                skipEncodeIfHashMatches != null &&
                                skipEncodeIfHashMatches != 0L &&
                                app.opensky.core.FrameDiffGate.hammingDistance(hash, skipEncodeIfHashMatches) <= 2
                            val useSom = wantSom && !isBlack && !hashUnchanged
                            val quality = when {
                                cropRegion != null -> maxOf(78, profile.jpegQuality)
                                useSom -> profile.jpegQuality
                                else -> (profile.jpegQuality - 5).coerceAtLeast(58)
                            }
                            val finalBmp = if (useSom) {
                                val somResult = SoMRenderer.annotateInPlaceOrCopy(
                                    scaled,
                                    somControls,
                                    skipForPureGesture = somControls.isEmpty()
                                )
                                annotated = somResult.bitmap
                                annotated ?: scaled
                            } else {
                                scaled
                            }
                            val outW = finalBmp.width
                            val outH = finalBmp.height
                            val b64 = if (isBlack || hashUnchanged) {
                                ""
                            } else {
                                val baos = ByteArrayOutputStream(32 * 1024)
                                finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                            }
                            if (cont.isActive) {
                                cont.resume(
                                    app.opensky.android.ScreenshotResult(
                                        base64Jpeg = b64,
                                        frameHash = hash,
                                        width = outW,
                                        height = outH,
                                        isLikelySecureBlack = isBlack,
                                        skippedUnchanged = hashUnchanged
                                    )
                                )
                            }
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(null)
                        } finally {
                            lastScreenshotAtMs = System.currentTimeMillis()
                            if (annotated != null && annotated !== scaled) runCatching { annotated.recycle() }
                            if (scaled != null && scaled !== sourceBmp) runCatching { scaled.recycle() }
                            if (sourceBmp != null && sourceBmp !== soft) runCatching { sourceBmp.recycle() }
                            runCatching { soft?.recycle() }
                            runCatching { hw?.recycle() }
                            closeBufferOnce()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastScreenshotAtMs = System.currentTimeMillis()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                        ) {
                            humanPriorityArbiter.onSecurityBarrierDetected(
                                "ERROR_TAKE_SCREENSHOT_SECURE_WINDOW",
                                System.currentTimeMillis()
                            )
                        }
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
            }
        }
            if (displayShot != null) {
                app.opensky.android.agent.AgentTelemetryBus.recordCaptureChannel(CaptureChannel.DISPLAY_FALLBACK_ALPHA_ZERO.name)
            }
            displayShot
        } finally {
            restoreOverlayAfterFallback?.invoke()
        }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun captureViaWindowApi34(
        windowId: Int,
        cropRegion: ZoomRegion?,
        somControls: List<NormalizedControl>,
        profile: PerceptionProfile,
        skipEncodeIfHashMatches: Long? = null
    ): app.opensky.android.ScreenshotResult? = withTimeoutOrNull(2200L) {
        suspendCancellableCoroutine { cont ->
            takeScreenshotOfWindow(
                windowId,
                captureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        if (!cont.isActive) {
                            runCatching { result.hardwareBuffer.close() }
                            return
                        }
                        var hw: Bitmap? = null
                        var soft: Bitmap? = null
                        var sourceBmp: Bitmap? = null
                        var scaled: Bitmap? = null
                        var annotated: Bitmap? = null
                        var bufferClosed = false
                        fun closeBufferOnce() {
                            if (!bufferClosed) {
                                bufferClosed = true
                                runCatching { result.hardwareBuffer.close() }
                            }
                        }
                        try {
                            hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            if (hw == null) {
                                closeBufferOnce()
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                            hw.recycle(); hw = null
                            closeBufferOnce()
                            val (fullW, fullH) = screenSize()
                            if (kotlin.math.abs(soft.width - fullW) > 2 || kotlin.math.abs(soft.height - fullH) > 2) {
                                app.opensky.android.agent.SoraLog.info(
                                    "WIN_CAPTURE_INSET",
                                    "win=${soft.width}x${soft.height} display=${fullW}x${fullH} -> fallback full display"
                                )
                                soft.recycle(); soft = null
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            sourceBmp = if (cropRegion != null) {
                                val cx = ActionValidator.toPixel(cropRegion.x, soft.width).coerceIn(0, (soft.width - 2).coerceAtLeast(0))
                                val cy = ActionValidator.toPixel(cropRegion.y, soft.height).coerceIn(0, (soft.height - 2).coerceAtLeast(0))
                                val cw = ((cropRegion.w / 1000.0) * soft.width).toInt().coerceIn(1, (soft.width - cx).coerceAtLeast(1))
                                val ch = ((cropRegion.h / 1000.0) * soft.height).toInt().coerceIn(1, (soft.height - cy).coerceAtLeast(1))
                                Bitmap.createBitmap(soft, cx, cy, cw, ch)
                            } else soft
                            val useSom = cropRegion == null && somControls.isNotEmpty()
                            val targetMaxEdge = when {
                                cropRegion != null -> maxOf(960, profile.maxEdgePx)
                                useSom -> profile.maxEdgePx
                                else -> profile.maxEdgeNoSomPx
                            }
                            val targetQuality = when {
                                cropRegion != null -> maxOf(78, profile.jpegQuality)
                                useSom -> profile.jpegQuality
                                else -> (profile.jpegQuality - 5).coerceAtLeast(58)
                            }
                            scaled = scaleDownIfNeeded(sourceBmp!!, targetMaxEdge)
                            if (sourceBmp !== soft) {
                                runCatching { soft?.recycle() }
                                soft = null
                            } else if (scaled !== soft) {
                                runCatching { soft?.recycle() }
                                soft = null
                                sourceBmp = null
                            }
                            val (hash, isBlack) = computeFrameHashAndBlackCheck(scaled)
                            if (cropRegion == null && !isBlack && hash != 0L) {
                                lastScreenshotDHashEntry = DHashCacheEntry(hash, SystemClock.elapsedRealtime())
                            }
                            val hashUnchanged = !isBlack &&
                                skipEncodeIfHashMatches != null &&
                                skipEncodeIfHashMatches != 0L &&
                                app.opensky.core.FrameDiffGate.hammingDistance(hash, skipEncodeIfHashMatches) <= 2
                            val b64 = if (isBlack || hashUnchanged) {
                                ""
                            } else {
                                val encodedBmp = if (useSom) {
                                    val somResult = SoMRenderer.annotateInPlaceOrCopy(
                                        scaled,
                                        somControls,
                                        skipForPureGesture = somControls.isEmpty()
                                    )
                                    annotated = somResult.bitmap
                                    annotated ?: scaled
                                } else scaled
                                val baos = ByteArrayOutputStream(32 * 1024)
                                encodedBmp.compress(Bitmap.CompressFormat.JPEG, targetQuality, baos)
                                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                            }
                            if (cont.isActive) {
                                cont.resume(
                                    app.opensky.android.ScreenshotResult(
                                        base64Jpeg = b64,
                                        frameHash = hash,
                                        width = scaled.width,
                                        height = scaled.height,
                                        isLikelySecureBlack = isBlack,
                                        captureChannel = CaptureChannel.WINDOW_API34_ZERO_FLICKER,
                                        skippedUnchanged = hashUnchanged
                                    )
                                )
                            }
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(null)
                        } finally {
                            lastScreenshotAtMs = System.currentTimeMillis()
                            closeBufferOnce()
                            if (annotated != null && annotated !== scaled) runCatching { annotated.recycle() }
                            if (scaled != null && scaled !== sourceBmp) runCatching { scaled.recycle() }
                            if (sourceBmp != null && sourceBmp !== soft) runCatching { sourceBmp.recycle() }
                            runCatching { soft?.recycle() }
                            runCatching { hw?.recycle() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastScreenshotAtMs = System.currentTimeMillis()
                        lastWindowShotErrorCode = errorCode
                        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                            humanPriorityArbiter.onSecurityBarrierDetected(
                                "ERROR_TAKE_SCREENSHOT_SECURE_WINDOW",
                                System.currentTimeMillis()
                            )
                        }
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
    }

    /** Lightweight API 30+ hash-only capture (no JPEG/SoM encode) for WebView/Canvas stagnation checks. */
    suspend fun captureFrameHash(): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0L
        if (!humanPriorityArbiter.isScreenshotAllowed) return 0L
        val cachedEntry = lastScreenshotDHashEntry
        val cachedNow = SystemClock.elapsedRealtime()
        if (cachedEntry != null && cachedEntry.hash != 0L && (cachedNow - cachedEntry.atMs) in 0L..250L) {
            return cachedEntry.hash
        }
        return screenshotMutex.withLock {
            if (!humanPriorityArbiter.isScreenshotAllowed) return@withLock 0L
            val lockEntry = lastScreenshotDHashEntry
            val lockNow = SystemClock.elapsedRealtime()
            if (lockEntry != null && lockEntry.hash != 0L && (lockNow - lockEntry.atMs) in 0L..250L) {
                return@withLock lockEntry.hash
            }
            val sinceLast = System.currentTimeMillis() - lastScreenshotAtMs
            val minIntervalMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) 350L else 1050L
            if (sinceLast in 0L until minIntervalMs) {
                kotlinx.coroutines.delay(minIntervalMs - sinceLast)
            }
            withTimeoutOrNull(700L) {
                suspendCancellableCoroutine { cont ->
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        captureExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(res: AccessibilityService.ScreenshotResult) {
                                if (!cont.isActive) {
                                    runCatching { res.hardwareBuffer.close() }
                                    return
                                }
                                var hw: Bitmap? = null
                                var soft: Bitmap? = null
                                try {
                                    hw = Bitmap.wrapHardwareBuffer(res.hardwareBuffer, res.colorSpace)
                                    soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                    val hash = soft?.let { computeDHash(it) } ?: 0L
                                    if (hash != 0L) {
                                        lastScreenshotDHashEntry = DHashCacheEntry(hash, SystemClock.elapsedRealtime())
                                    }
                                    if (cont.isActive) cont.resume(hash)
                                } catch (_: Throwable) {
                                    if (cont.isActive) cont.resume(0L)
                                } finally {
                                    lastScreenshotAtMs = System.currentTimeMillis()
                                    runCatching { res.hardwareBuffer.close() }
                                    runCatching { soft?.recycle() }
                                    runCatching { hw?.recycle() }
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                lastScreenshotAtMs = System.currentTimeMillis()
                                if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                    humanPriorityArbiter.onSecurityBarrierDetected(
                                        "ERROR_TAKE_SCREENSHOT_SECURE_WINDOW",
                                        System.currentTimeMillis()
                                    )
                                }
                                if (cont.isActive) cont.resume(0L)
                            }
                        }
                    )
                }
            } ?: 0L
        }
    }

    private fun computeDHash(bmp: Bitmap): Long = computeFrameHashAndBlackCheck(bmp).first

    private fun scaleDownIfNeeded(bmp: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bmp.width, bmp.height)
        if (longest <= maxEdge) return bmp
        val ratio = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
    }

    private fun computeFrameHashAndBlackCheck(bmp: Bitmap): Pair<Long, Boolean> {
        val small = Bitmap.createScaledBitmap(bmp, 9, 8, true)
        return try {
            var hash = 0L
            var nonBlack = 0
            var minG = 255
            var maxG = 0
            var bit = 0
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val p1 = small.getPixel(x, y)
                    val p2 = small.getPixel(x + 1, y)
                    val g1 = ((p1 shr 16 and 0xff) * 3 + (p1 shr 8 and 0xff) * 6 + (p1 and 0xff)) / 10
                    val g2 = ((p2 shr 16 and 0xff) * 3 + (p2 shr 8 and 0xff) * 6 + (p2 and 0xff)) / 10
                    if (g1 > 10) nonBlack++
                    if (g1 < minG) minG = g1
                    if (g1 > maxG) maxG = g1
                    if (g1 > g2) hash = hash or (1L shl bit)
                    bit++
                }
            }
            val lowEntropyUniform = (nonBlack <= 2) || (maxG - minG <= 3)
            hash to lowEntropyUniform
        } finally {
            if (small !== bmp) runCatching { small.recycle() }
        }
    }

    private suspend fun dispatch(gesture: GestureDescription, durationMs: Long = 300L): Boolean =
        withTimeoutOrNull(maxOf(2200L, durationMs + 1200L)) {
            suspendCancellableCoroutine { cont ->
                val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
                val leaseId = humanPriorityArbiter.activeLease?.leaseId ?: -1L
                val ok = runCatching {
                    dispatchGesture(gesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (leaseId > 0L) {
                                humanPriorityArbiter.shortenTouchLeaseAfterGestureComplete(leaseId, System.currentTimeMillis())
                            }
                            if (resumed.compareAndSet(false, true) && cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            humanPriorityArbiter.onGestureCancelledBySystem(System.currentTimeMillis())
                            if (resumed.compareAndSet(false, true) && cont.isActive) cont.resume(false)
                        }
                    }, null)
                }.getOrDefault(false)
                if (!ok && resumed.compareAndSet(false, true) && cont.isActive) cont.resume(false)
            }
        } ?: false
}
