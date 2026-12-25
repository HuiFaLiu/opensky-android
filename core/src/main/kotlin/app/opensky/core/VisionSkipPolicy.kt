package app.opensky.core

/**
 * Pure-JVM conservative visual gating policy (Sora v6.5.0, Tier-1, <0.5ms budget).
 *
 * Determines whether a turn can safely skip VLM screenshot capture and execute with
 * the accessibility text tree alone ([ExecutionTier.TIER_1_TEXT]). Any detected risk
 * fails safe to [ExecutionTier.TIER_2_VISION].
 */
data class VisionSkipInput(
    val goal: String,
    val foregroundPackage: String,
    val treeHealth: TreeHealthReport,
    val interactiveControlCount: Int,
    val labeledControlCount: Int,
    val previousTurnFailed: Boolean = false,
    val stagnantTurnCount: Int = 0,
    val hasActiveDialogOrOverlay: Boolean = false,
    val isFirstTurnInApp: Boolean = false,
    val forceVisionRequested: Boolean = false
)

data class VisionSkipDecision(
    val allowTextOnly: Boolean,
    val tier: ExecutionTier,
    val reason: String
)

object VisionSkipPolicy {
    const val MIN_TREE_HEALTH_SCORE = 0.65f
    const val MIN_INTERACTIVE_CONTROLS = 4
    const val MIN_LABELED_CONTROLS = 4

    private val CANVAS_OR_MEDIA_PACKAGES = setOf(
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
        "com.tencent.map",
        "com.google.android.apps.maps",
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.smile.gifmaker",
        "com.kuaishou.nebula",
        "com.xingin.xhs",
        "com.android.camera",
        "com.miui.camera",
        "com.miui.gallery",
        "com.google.android.apps.photos"
    )

    private val CANVAS_OR_MEDIA_PREFIXES = listOf(
        "com.tencent.tmgp.",
        "com.miHoYo.",
        "com.netease.",
        "com.unity3d.",
        "com.epicgames."
    )

    private val VISUAL_SEMANTIC_GOAL_REGEX = Regex(
        pattern = "(?:刷视频|视频|看图|识图|图片|照片|相册|拍照|扫码|二维码|颜色|表情|截图|画|海报|封面|穿搭|地图|放大|缩小|双指|无畏契约|游戏)" +
            "|\\b(?:pinch|zoom|video|image|photo|picture|screenshot|qr|scan|color|map|canvas)\\b",
        option = RegexOption.IGNORE_CASE
    )

    fun evaluate(input: VisionSkipInput): VisionSkipDecision {
        if (input.forceVisionRequested) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "force_vision_requested")
        }
        if (input.previousTurnFailed || input.stagnantTurnCount > 0) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "previous_failure_or_stagnant")
        }
        if (input.hasActiveDialogOrOverlay) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "active_dialog_or_overlay")
        }
        if (input.treeHealth.isEmptyTree) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "empty_tree")
        }
        if (input.treeHealth.hasDominantSurfaceView) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "dominant_surface_or_flutter")
        }
        if (input.treeHealth.hasDominantWebView) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "dominant_webview")
        }
        if (input.treeHealth.shouldForceScreenshot || input.treeHealth.score < MIN_TREE_HEALTH_SCORE) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "low_tree_health")
        }
        if (input.interactiveControlCount < MIN_INTERACTIVE_CONTROLS ||
            input.labeledControlCount < MIN_LABELED_CONTROLS
        ) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "insufficient_controls")
        }
        if (isCanvasOrVisualMediaPackage(input.foregroundPackage)) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "canvas_or_media_package")
        }
        if (isVisualSemanticGoal(input.goal)) {
            return VisionSkipDecision(false, ExecutionTier.TIER_2_VISION, "visual_semantic_task")
        }
        return VisionSkipDecision(true, ExecutionTier.TIER_1_TEXT, "healthy_text_a11y_tree")
    }

    fun isCanvasOrVisualMediaPackage(pkg: String): Boolean {
        val trimmed = pkg.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed in CANVAS_OR_MEDIA_PACKAGES) return true
        return CANVAS_OR_MEDIA_PREFIXES.any { prefix -> trimmed.startsWith(prefix) }
    }

    fun isVisualSemanticGoal(goal: String): Boolean {
        if (goal.isBlank()) return false
        return VISUAL_SEMANTIC_GOAL_REGEX.containsMatchIn(goal)
    }
}
