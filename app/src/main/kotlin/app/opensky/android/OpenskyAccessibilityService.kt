package app.opensky.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

data class ScreenshotResult(
    val base64Jpeg: String,
    val frameHash: Long,
    val width: Int,
    val height: Int,
    val isLikelySecureBlack: Boolean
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

        private val APP_ALIASES: Map<String, List<String>> = mapOf(
            "微信" to listOf("com.tencent.mm", "微信", "wechat"),
            "wechat" to listOf("com.tencent.mm", "微信", "wechat"),
            "支付宝" to listOf("com.eg.android.AlipayGphone", "支付宝", "alipay"),
            "alipay" to listOf("com.eg.android.AlipayGphone", "支付宝", "alipay"),
            "淘宝" to listOf("com.taobao.taobao", "淘宝", "taobao"),
            "taobao" to listOf("com.taobao.taobao", "淘宝", "taobao"),
            "京东" to listOf("com.jingdong.app.mall", "京东", "jd"),
            "拼多多" to listOf("com.xunmeng.pinduoduo", "拼多多", "pdd"),
            "美团" to listOf("com.sankuai.meituan", "美团", "meituan"),
            "饿了么" to listOf("me.ele", "饿了么", "eleme"),
            "抖音" to listOf("com.ss.android.ugc.aweme", "抖音", "douyin"),
            "tiktok" to listOf("com.ss.android.ugc.aweme", "com.zhiliaoapp.musically", "抖音", "tiktok"),
            "小红书" to listOf("com.xingin.xhs", "小红书", "xiaohongshu"),
            "b站" to listOf("tv.danmaku.bili", "哔哩哔哩", "bilibili"),
            "哔哩哔哩" to listOf("tv.danmaku.bili", "哔哩哔哩", "bilibili"),
            "bilibili" to listOf("tv.danmaku.bili", "哔哩哔哩", "bilibili"),
            "高德" to listOf("com.autonavi.minimap", "高德地图", "amap"),
            "高德地图" to listOf("com.autonavi.minimap", "高德地图", "amap"),
            "百度地图" to listOf("com.baidu.BaiduMap", "百度地图"),
            "滴滴" to listOf("com.sdu.didi.psnger", "滴滴出行", "didi"),
            "qq" to listOf("com.tencent.mobileqq", "QQ"),
            "网易云" to listOf("com.netease.cloudmusic", "网易云音乐"),
            "网易云音乐" to listOf("com.netease.cloudmusic", "网易云音乐"),
            "qq音乐" to listOf("com.tencent.qqmusic", "QQ音乐"),
            "知乎" to listOf("com.zhihu.android", "知乎", "zhihu"),
            "微博" to listOf("com.sina.weibo", "微博", "weibo"),
            "闲鱼" to listOf("com.taobao.idlefish", "闲鱼"),
            "钉钉" to listOf("com.alibaba.android.rimet", "钉钉", "dingtalk"),
            "飞书" to listOf("com.ss.android.lark", "飞书", "lark"),
            "携程" to listOf("ctrip.android.view", "携程旅行", "携程"),
            "设置" to listOf("com.android.settings", "设置", "settings"),
            "settings" to listOf("com.android.settings", "设置", "settings"),
            "浏览器" to listOf("com.android.chrome", "com.mi.globalbrowser", "com.android.browser", "com.huawei.browser", "chrome", "浏览器"),
            "chrome" to listOf("com.android.chrome", "chrome"),
            "相机" to listOf("com.android.camera", "相机", "camera"),
            "camera" to listOf("com.android.camera", "相机", "camera"),
            "相册" to listOf("com.miui.gallery", "com.android.gallery3d", "com.google.android.apps.photos", "相册", "图库", "photos"),
            "时钟" to listOf("com.android.deskclock", "时钟", "闹钟", "clock"),
            "闹钟" to listOf("com.android.deskclock", "时钟", "闹钟", "clock"),
            "日历" to listOf("com.android.calendar", "com.google.android.calendar", "日历", "calendar"),
            "计算器" to listOf("com.android.calculator2", "com.miui.calculator", "计算器", "calculator"),
            "短信" to listOf("com.android.mms", "短信", "信息", "messages"),
            "电话" to listOf("com.android.contacts", "com.android.dialer", "电话", "拨号", "phone"),
            "备忘录" to listOf("com.miui.notes", "com.example.android.notepad", "备忘录", "笔记", "notes"),
            "notes" to listOf("com.miui.notes", "备忘录", "笔记", "notes")
        )
    }

    @Volatile private var cachedNodes: Map<String, AccessibilityNodeInfo> = emptyMap()
    @Volatile var lastCaptureRawCount: Int = 0
        private set
    @Volatile var lastCaptureTruncated: Boolean = false
        private set
    @Volatile var lastVisibleTextTruncated: Boolean = false
        private set
    private val nodeSeq = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var cachedInstalledAppEntries: List<Pair<String, String>> = emptyList()
    @Volatile
    private var cachedInstalledAppsAtMs: Long = 0L
    @Volatile
    private var cachedHomeLaunchers: Set<String> = emptySet()
    @Volatile
    private var cachedHomeLaunchersAtMs: Long = 0L
    @Volatile
    private var lastScreenshotAtMs: Long = 0L
    private val screenshotMutex = Mutex()
    private val captureExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val clipboardGen = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    val screenWatcher = app.opensky.core.ScreenMutationTracker()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return
        val type = event.eventType
        val isWin = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (isWin || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            screenWatcher.recordEvent(
                timestampMs = System.currentTimeMillis(),
                packageName = pkg,
                isWindowChange = isWin,
                summary = event.className?.toString().orEmpty()
            )
        }
    }

    /** Event-driven zero-LLM quiet wait until transient loading mutations settle. */
    suspend fun waitForUiQuiet(quietMs: Long = 300L, maxWaitMs: Long = 1_400L): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (screenWatcher.isScreenQuietFor(quietMs, System.currentTimeMillis())) return true
            kotlinx.coroutines.delay(90L)
        }
        return false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        clearCachedNodes()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { captureExecutor.shutdownNow() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    fun screenSize(): Pair<Int, Int> {
        val wm = runCatching { getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            runCatching {
                val b = wm.maximumWindowMetrics.bounds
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
            if (r.packageName?.toString() == ownPkg) continue
            if (seenWinIds.add(win.id)) {
                result += r
            }
        }
        val activeRoot = rootInActiveWindow
        if (activeRoot != null && activeRoot.packageName?.toString() != ownPkg) {
            if (seenWinIds.add(activeRoot.windowId)) {
                result.add(0, activeRoot)
            }
        }
        return result
    }

    fun currentPackageName(): String =
        rootInActiveWindow?.packageName?.toString().orEmpty()

    /**
     * Ultra-fast (~5ms) UI tree fingerprint for smart settle detection without taking a screenshot.
     */
    fun fastUiFingerprint(): Long {
        val roots = orderedInteractiveRoots().take(2)
        if (roots.isEmpty()) {
            val fallback = rootInActiveWindow ?: return 0L
            return (fallback.packageName?.toString()?.hashCode()?.toLong() ?: 0L) * 31L
        }
        var h = (roots.first().packageName?.toString()?.hashCode()?.toLong() ?: 0L) * 31L + roots.size * 97L
        var visited = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 14 || visited >= 96) return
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
                val tBrief = if (t != null && t.length > 24) t.take(12) + t.takeLast(12) else t
                h = h * 31L + (tBrief?.hashCode() ?: 0)
                h = h * 31L + (d?.take(24)?.hashCode() ?: 0)
                h = h * 31L + stateBits * 131L
                h = h * 31L + (r.left / 16) + (r.top / 16) * 7 + (r.right / 16) * 13 + (r.bottom / 16) * 17
            }
            for (i in 0 until node.childCount) {
                if (visited >= 96) break
                walk(node.getChild(i), depth + 1)
            }
        }
        for (r in roots) {
            if (visited >= 96) break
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
        if (hit.isClickable && hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var parent = hit.parent
        var hops = 0
        while (parent != null && hops < 3) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            parent = parent.parent
            hops++
        }
        val r = Rect()
        hit.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            val nx = ((r.centerX().toDouble() / sw) * 1000.0).toInt().coerceIn(1, 999)
            val ny = ((r.centerY().toDouble() / sh) * 1000.0).toInt().coerceIn(1, 999)
            tapNormalized(nx, ny)
            return true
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
                val t = node.text?.toString()?.trim().orEmpty()
                if (t.length >= 2 && !t.startsWith("sk-") && !t.startsWith("AIza") && !t.startsWith("rc-")) {
                    val clean = t.replace(Regex("\\s+"), " ").take(100)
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

    private fun clearCachedNodes() {
        cachedNodes = emptyMap()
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

    fun captureControls(
        namedSearch: Boolean = false,
        maxNodesOverride: Int? = null,
        updateTierSignals: Boolean = true
    ): List<NormalizedControl> {
        val localNodes = HashMap<String, AccessibilityNodeInfo>(128)
        nodeSeq.set(0)
        val (sw, sh) = screenSize()
        val raw = mutableListOf<RawControl>()
        val seenKeyIdx = HashMap<String, Int>(128)
        val maxNodes = maxNodesOverride ?: if (namedSearch) 420 else 160
        val ownPkg = packageName

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 35 || raw.size >= maxNodes) return
            if (!node.isVisibleToUser) return
            if (node.packageName?.toString() == ownPkg) return

            val cls = node.className?.toString().orEmpty().lowercase()
            val isEditable = node.isEditable || cls.contains("edittext")
            val isClickable = node.isClickable
            val isCheckable = node.isCheckable

            val role = when {
                isEditable -> "edittext"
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

            if (role.isNotEmpty() && ownLabel.isNotEmpty() && (isClickable || isEditable || isCheckable || role in setOf("button", "tab", "switch", "checkbox", "radio"))) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() >= 4 && rect.height() >= 4 && rect.right > 0 && rect.bottom > 0 && rect.left < sw && rect.top < sh) {
                    val dedupeKey = "${ownLabel.lowercase()}|${(rect.centerX() / 48)}|${(rect.centerY() / 48)}"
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
                            selected = node.isSelected
                        )
                        if (prevIdx != null) {
                            localNodes.remove(raw[prevIdx].id)
                            raw[prevIdx] = item
                        } else {
                            seenKeyIdx[dedupeKey] = raw.size
                            raw += item
                        }
                    }
                    // If we aggregated a clickable container's children, still recurse in case there's a nested button inside (e.g. "购买" button inside product card)
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (raw.size >= maxNodes) break
                walk(node.getChild(i), depth + 1)
            }
        }

        // Walk topmost-layer interactive windows first so foreground popups/dialogs are never starved by background apps
        for (r in orderedInteractiveRoots()) {
            if (raw.size >= maxNodes) break
            walk(r, 0)
        }

        cachedNodes = localNodes
        if (updateTierSignals) {
            lastCaptureRawCount = raw.size
            lastCaptureTruncated = (raw.size >= maxNodes)
        }
        return ControlNormalizer.normalize(raw, sw, sh, namedSearch)
    }

    fun clickNodeDirect(controlId: String): Boolean {
        val node = cachedNodes[controlId] ?: return false
        return runCatching {
            if (!node.refresh()) return@runCatching false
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
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(25L, 1200L))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipeNormalized(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 240L): Boolean {
        val (sw, sh) = screenSize()
        val path = Path().apply {
            moveTo(ActionValidator.toPixel(x1, sw).toFloat(), ActionValidator.toPixel(y1, sh).toFloat())
            lineTo(ActionValidator.toPixel(x2, sw).toFloat(), ActionValidator.toPixel(y2, sh).toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 1200L))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun scrollByDy(dy: Int): Boolean {
        val delta = (kotlin.math.abs(dy).coerceIn(120, 1200) * 0.42).toInt().coerceIn(140, 440)
        return if (dy >= 0) {
            swipeNormalized(500, (500 + delta / 2).coerceAtMost(860), 500, (500 - delta / 2).coerceAtLeast(160), 220L)
        } else {
            swipeNormalized(500, (500 - delta / 2).coerceAtLeast(180), 500, (500 + delta / 2).coerceAtMost(860), 220L)
        }
    }

    fun typeText(text: String, submit: Boolean = false): Boolean {
        val root = rootInActiveWindow
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        var target = if (focused != null && focused.isEditable) focused else findFirstEditable(root)
        if (target == null) {
            for (r in orderedInteractiveRoots()) {
                target = findFirstEditable(r)
                if (target != null) break
            }
        }
        if (target == null) return false

        if (!target.isFocused) {
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val expectedPrefix = text.trim().take(minOf(text.trim().length, 8))
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        // Verify typed text actually landed (Taobao/WeChat prefilled hint text causes actual.isEmpty() false positives!)
        if (ok && expectedPrefix.isNotEmpty()) {
            runCatching { target.refresh() }
            val actual = target.text?.toString().orEmpty()
            if (!actual.contains(expectedPrefix, ignoreCase = true)) {
                ok = false
            }
        }

        if (!ok) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                val previous = runCatching { cm.primaryClip }.getOrNull()
                val gen = clipboardGen.incrementAndGet()
                // Clear existing prefilled text before pasting so we replace instead of appending
                runCatching {
                    target.refresh()
                    val existingLen = target.text?.length ?: 0
                    if (existingLen > 0) {
                        val selArgs = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                        }
                        target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                    }
                }
                cm.setPrimaryClip(ClipData.newPlainText("opensky", text))
                ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (ok && expectedPrefix.isNotEmpty()) {
                    runCatching { target.refresh() }
                    val actualAfterPaste = target.text?.toString().orEmpty()
                    if (actualAfterPaste.isNotEmpty() && !actualAfterPaste.contains(expectedPrefix, ignoreCase = true)) {
                        ok = false
                    }
                }
                if (previous != null) {
                    mainHandler.postDelayed({
                        if (clipboardGen.get() == gen) {
                            runCatching {
                                val current = cm.primaryClip
                                val isStillOurs = current?.description?.label?.toString() == "opensky" &&
                                    current.itemCount > 0 &&
                                    current.getItemAt(0)?.text?.toString() == text
                                if (isStillOurs) {
                                    cm.setPrimaryClip(previous)
                                }
                            }
                        }
                    }, 550L)
                }
            }
        }

        if (ok && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                target.refresh()
                val supportsImeEnter = target.actionList?.any {
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                } == true
                if (supportsImeEnter) {
                    target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
            }
        }
        return ok
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 28) return null
        if (node.isVisibleToUser && node.isEditable) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i), depth + 1)?.let { return it }
        }
        return null
    }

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

    fun runSystemAction(name: String, number: Int? = null): Boolean {
        val norm = name.lowercase().trim()
        return when {
            norm == "enter" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val root = rootInActiveWindow
                    val target = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
                    target?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
                } else false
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
        val priorityKeywords = listOf(
            "音乐", "music", "网易云", "汽水", "酷狗", "酷我", "spotify",
            "哔哩", "抖音", "快手", "小红书", "视频", "youtube", "爱奇艺", "腾讯视频", "优酷",
            "微信", "qq", "支付宝", "淘宝", "京东", "拼多多", "美团", "饿了么",
            "高德", "百度", "浏览器", "chrome", "设置", "笔记", "备忘录", "notes", "便签", "小米", "文件", "相机", "相册", "时钟", "日历", "短信", "电话"
        )
        return getCachedInstalledApps()
            .map { it.first }
            .filter { it.isNotEmpty() && it.length <= 24 }
            .distinct()
            .sortedWith(compareByDescending<String> { name ->
                val low = name.lowercase()
                if (priorityKeywords.any { low.contains(it) }) 1 else 0
            }.thenBy { it.length })
            .take(maxCount)
    }

    fun openAppByName(query: String): Boolean = runCatching {
        val clean = query.trim().removePrefix("打开").trim().lowercase()
        if (clean.isEmpty()) return@runCatching false
        val pm = packageManager

        // 1. Direct package hit from APP_ALIASES
        val aliasCandidates = APP_ALIASES[clean].orEmpty()
        for (cand in aliasCandidates) {
            if (cand.contains('.')) {
                val intent = pm.getLaunchIntentForPackage(cand)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    return@runCatching true
                }
            }
        }

        // 2. Ranked search across cached launchable apps (avoids ~150ms PackageManager IPC per call)
        val terms = (listOf(clean) + aliasCandidates.map { it.lowercase() }).distinct()
        val entries = getCachedInstalledApps()

        var bestPkg: String? = null
        var bestScore = -1
        for ((label, pkg) in entries) {
            val score = scoreAppMatch(label, pkg, terms)
            if (score > bestScore) {
                bestScore = score
                bestPkg = pkg
            }
        }

        if (bestPkg != null && bestScore > 0) {
            val launch = pm.getLaunchIntentForPackage(bestPkg) ?: return@runCatching false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            return@runCatching true
        }
        false
    }.getOrDefault(false)

    suspend fun takeScreenJpeg(
        cropRegion: ZoomRegion? = null,
        somControls: List<NormalizedControl> = emptyList(),
        profile: PerceptionProfile = PerceptionProfile.FAST
    ): app.opensky.android.ScreenshotResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return screenshotMutex.withLock {
        val sinceLast = System.currentTimeMillis() - lastScreenshotAtMs
        if (sinceLast in 0L..190L) {
            kotlinx.coroutines.delay(200L - sinceLast)
        }
        withTimeoutOrNull(2200L) {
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
                        try {
                            hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            if (hw == null) {
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            soft = hw.copy(Bitmap.Config.ARGB_8888, false)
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
                            val useSom = wantSom && !isBlack
                            val quality = when {
                                cropRegion != null -> maxOf(78, profile.jpegQuality)
                                useSom -> profile.jpegQuality
                                else -> (profile.jpegQuality - 5).coerceAtLeast(58)
                            }
                            val finalBmp = if (useSom) {
                                annotated = SoMRenderer.annotateCopy(scaled, somControls)
                                annotated ?: scaled
                            } else {
                                scaled
                            }
                            val outW = finalBmp.width
                            val outH = finalBmp.height
                            val baos = ByteArrayOutputStream()
                            finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                            if (cont.isActive) {
                                cont.resume(
                                    app.opensky.android.ScreenshotResult(
                                        base64Jpeg = b64,
                                        frameHash = hash,
                                        width = outW,
                                        height = outH,
                                        isLikelySecureBlack = isBlack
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
                            runCatching { result.hardwareBuffer.close() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastScreenshotAtMs = System.currentTimeMillis()
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
            }
        }
        }
    }

    private fun scaleDownIfNeeded(bmp: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bmp.width, bmp.height)
        if (longest <= maxEdge) return bmp
        val ratio = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
    }

    private fun computeFrameHashAndBlackCheck(bmp: Bitmap): Pair<Long, Boolean> {
        val small = Bitmap.createScaledBitmap(bmp, 9, 8, true)
        var hash = 0L
        var nonBlack = 0
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val p1 = small.getPixel(x, y)
                val p2 = small.getPixel(x + 1, y)
                val g1 = ((p1 shr 16 and 0xff) * 3 + (p1 shr 8 and 0xff) * 6 + (p1 and 0xff)) / 10
                val g2 = ((p2 shr 16 and 0xff) * 3 + (p2 shr 8 and 0xff) * 6 + (p2 and 0xff)) / 10
                if (g1 > 8) nonBlack++
                if (g1 > g2) hash = hash or (1L shl bit)
                bit++
            }
        }
        if (small !== bmp) small.recycle()
        return hash to (nonBlack == 0)
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean =
        withTimeoutOrNull(2000L) {
            suspendCancellableCoroutine { cont ->
                val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
                if (!ok && cont.isActive) cont.resume(false)
            }
        } ?: false
}
