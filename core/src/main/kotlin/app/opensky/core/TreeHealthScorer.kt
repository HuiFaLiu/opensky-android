package app.opensky.core

/**
 * Pure-JVM Accessibility Tree Health Scorer (<0.5ms budget, v3.0 M3).
 *
 * Inspects normalized node metadata to detect empty trees, dominant WebView/Flutter/SurfaceView
 * canvases, and password/sensitive content so TurnObservationManager only escalates to VLM
 * screenshots when the accessibility tree alone is insufficient.
 */
data class TreeNodeSample(
    val className: String,
    val hasTextOrDesc: Boolean,
    val isInteractive: Boolean,
    val isPassword: Boolean = false,
    val isAccessibilitySensitive: Boolean = false,
    val areaFraction: Float = 0f
)

data class TreeHealthReport(
    val score: Float,
    val isEmptyTree: Boolean,
    val hasDominantWebView: Boolean,
    val hasDominantSurfaceView: Boolean,
    val hasSensitiveContent: Boolean,
    val shouldForceScreenshot: Boolean,
    val summary: String
)

object TreeHealthScorer {
    fun score(nodes: List<TreeNodeSample>, rootAreaPx: Long = 0L): TreeHealthReport {
        if (nodes.isEmpty()) {
            return TreeHealthReport(
                score = 0f,
                isEmptyTree = true,
                hasDominantWebView = false,
                hasDominantSurfaceView = false,
                hasSensitiveContent = false,
                shouldForceScreenshot = true,
                summary = "empty_tree"
            )
        }

        var interactiveCount = 0
        var labeledCount = 0
        var hasDominantWebView = false
        var hasDominantSurfaceView = false
        var hasSensitiveContent = false

        for (n in nodes) {
            if (n.isInteractive) interactiveCount++
            if (n.hasTextOrDesc) labeledCount++
            if (n.isPassword || n.isAccessibilitySensitive) hasSensitiveContent = true
            val cls = n.className
            if (n.areaFraction >= 0.45f) {
                if (cls.contains("WebView", ignoreCase = true) || cls.contains("X5WebView", ignoreCase = true)) {
                    hasDominantWebView = true
                }
                if (cls.contains("SurfaceView", ignoreCase = true) ||
                    cls.contains("TextureView", ignoreCase = true) ||
                    cls.contains("FlutterView", ignoreCase = true)
                ) {
                    hasDominantSurfaceView = true
                }
            }
        }

        val labelRatio = labeledCount.toFloat() / nodes.size.toFloat()
        val interactiveScore = (interactiveCount.coerceAtMost(8) / 8f)
        var rawScore = 0.55f * interactiveScore + 0.45f * labelRatio
        if (hasDominantSurfaceView) rawScore -= 0.45f
        if (hasDominantWebView && labeledCount < 4) rawScore -= 0.30f
        if (nodes.size < 3) rawScore -= 0.25f
        val clamped = rawScore.coerceIn(0f, 1f)

        val forceShot = !hasSensitiveContent && (
            hasDominantSurfaceView ||
                (hasDominantWebView && labeledCount < 4) ||
                clamped < 0.40f
            )
        val reason = buildString {
            append("n=${nodes.size},int=$interactiveCount,lbl=$labeledCount,s=${"%.2f".format(clamped)}")
            if (hasDominantSurfaceView) append(",surface")
            if (hasDominantWebView) append(",webview")
            if (hasSensitiveContent) append(",sensitive")
        }
        return TreeHealthReport(
            score = clamped,
            isEmptyTree = false,
            hasDominantWebView = hasDominantWebView,
            hasDominantSurfaceView = hasDominantSurfaceView,
            hasSensitiveContent = hasSensitiveContent,
            shouldForceScreenshot = forceShot,
            summary = reason
        )
    }
}
