package app.opensky.android

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.DisplayCutout
import android.view.View
import android.view.WindowManager
import app.opensky.core.IslandDisplayMode

enum class CutoutPosition { CENTER, LEFT, RIGHT, NONE }

enum class IslandVisualState { IDLE, ACTIVE_STEP, RESULT_TOAST }

data class IslandLayoutSpec(
    val useIsland: Boolean,
    val width: Int,
    val height: Int,
    val x: Int,
    val y: Int,
    val cornerRadiusPx: Float,
    val cutoutGapPx: Int = 0,
    val drawerAnchorY: Int = 0
)

data class CutoutInfo(
    val rect: Rect,
    val position: CutoutPosition,
    val safeInsetTop: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val isEstimated: Boolean
) {
    val width: Int get() = rect.width()
    val height: Int get() = rect.height()
    val centerX: Int get() = rect.centerX()
    val centerY: Int get() = rect.centerY()
    val isPortrait: Boolean get() = screenWidth < screenHeight
}

/**
 * Cross-OEM / cross-API DisplayCutout & punch-hole detector for Android Dynamic Island ("灵动岛").
 * Supports API 30+ WindowMetrics, API 28-29 View rootWindowInsets, and API 26-27 fallback.
 */
object CutoutDetector {
    fun createOverlayContext(serviceContext: Context): Context {
        return runCatching {
            val dm = serviceContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return serviceContext
            val displayContext = serviceContext.createDisplayContext(display)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                displayContext.createWindowContext(
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    null
                )
            } else {
                displayContext
            }
        }.getOrDefault(serviceContext)
    }

    fun detect(overlayContext: Context, attachedView: View? = null): CutoutInfo {
        val wm = overlayContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (screenW, screenH) = getScreenSize(wm, overlayContext)
        val statusBarH = getStatusBarHeight(overlayContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val metrics = wm.currentWindowMetrics
                val cutout = metrics.windowInsets.displayCutout
                val bounds = metrics.bounds
                extractFromDisplayCutout(cutout, bounds.width(), bounds.height(), statusBarH)?.let {
                    if (!it.rect.isEmpty || it.position == CutoutPosition.NONE) {
                        return it
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val rootCutout = runCatching { attachedView?.rootWindowInsets?.displayCutout }.getOrNull()
            extractFromDisplayCutout(rootCutout, screenW, screenH, statusBarH)?.let {
                return it
            }
        }

        val density = overlayContext.resources.displayMetrics.density
        val estSize = (24 * density).toInt()
        val estTop = ((statusBarH - estSize) / 2).coerceAtLeast(0)
        val left = (screenW - estSize) / 2
        return CutoutInfo(
            rect = Rect(left, estTop, left + estSize, estTop + estSize),
            position = CutoutPosition.NONE,
            safeInsetTop = statusBarH,
            screenWidth = screenW,
            screenHeight = screenH,
            isEstimated = true
        )
    }

    private fun extractFromDisplayCutout(
        cutout: DisplayCutout?,
        screenW: Int,
        screenH: Int,
        fallbackStatusBarH: Int
    ): CutoutInfo? {
        if (cutout == null) return null
        val safeTop = cutout.safeInsetTop.takeIf { it > 0 } ?: fallbackStatusBarH
        // Prefer exact punch-hole rect from boundingRects when available (some OEMs inflate boundingRectTop)
        val tightTopRect = cutout.boundingRects
            .filter { !it.isEmpty && it.top <= safeTop && it.height() <= safeTop + 24 }
            .minByOrNull { it.width() }
        val topRect = tightTopRect ?: when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> cutout.boundingRectTop
            else -> Rect()
        }

        if (topRect.isEmpty) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val leftRect = cutout.boundingRectLeft
                val rightRect = cutout.boundingRectRight
                val sideRect = when {
                    !leftRect.isEmpty -> leftRect
                    !rightRect.isEmpty -> rightRect
                    else -> Rect()
                }
                if (!sideRect.isEmpty) {
                    val sidePos = if (!leftRect.isEmpty) CutoutPosition.LEFT else CutoutPosition.RIGHT
                    return CutoutInfo(
                        rect = Rect(sideRect),
                        position = sidePos,
                        safeInsetTop = safeTop,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        isEstimated = false
                    )
                }
            }
            return CutoutInfo(
                rect = Rect(),
                position = CutoutPosition.NONE,
                safeInsetTop = safeTop,
                screenWidth = screenW,
                screenHeight = screenH,
                isEstimated = false
            )
        }

        val cx = topRect.centerX()
        val position = when {
            cx < screenW * 0.35f -> CutoutPosition.LEFT
            cx > screenW * 0.65f -> CutoutPosition.RIGHT
            else -> CutoutPosition.CENTER
        }
        return CutoutInfo(
            rect = Rect(topRect),
            position = position,
            safeInsetTop = safeTop,
            screenWidth = screenW,
            screenHeight = screenH,
            isEstimated = false
        )
    }

    @Suppress("DEPRECATION")
    private fun getScreenSize(wm: WindowManager, context: Context): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            }.getOrElse {
                val dm = context.resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
        } else {
            val dm = DisplayMetrics()
            runCatching { wm.defaultDisplay.getRealMetrics(dm) }
            if (dm.widthPixels > 0 && dm.heightPixels > 0) dm.widthPixels to dm.heightPixels
            else context.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        }
    }

    fun computeIslandRect(
        cutout: CutoutInfo,
        mode: IslandDisplayMode,
        state: IslandVisualState,
        density: Float,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): IslandLayoutSpec {
        fun dp(v: Float): Int = (v * density).toInt()
        val useIsland = when (mode) {
            IslandDisplayMode.TOP_ISLAND -> true
            IslandDisplayMode.EDGE_ORB -> false
            IslandDisplayMode.AUTO -> cutout.isPortrait
        }
        val screenW = cutout.screenWidth.coerceAtLeast(dp(320f))
        val screenH = cutout.screenHeight.coerceAtLeast(dp(320f))
        if (!useIsland) {
            val orbSize = dp(52f)
            return IslandLayoutSpec(
                useIsland = false,
                width = orbSize,
                height = orbSize,
                x = (dp(14f) - offsetX).coerceIn(0, (screenW - orbSize).coerceAtLeast(0)),
                y = (dp(180f) + offsetY).coerceIn(dp(20f), (screenH - orbSize).coerceAtLeast(dp(20f))),
                cornerRadiusPx = orbSize / 2f,
                cutoutGapPx = 0,
                drawerAnchorY = maxOf(cutout.safeInsetTop + dp(8f), dp(48f))
            )
        }
        val maxW = (screenW - dp(20f)).coerceAtLeast(dp(120f))
        val physicalHoleW = if (cutout.width > 0 && cutout.width < screenW / 3) cutout.width else dp(28f)
        val cutoutGap = if (cutout.position == CutoutPosition.CENTER || cutout.position == CutoutPosition.NONE) {
            (physicalHoleW + dp(4f)).coerceIn(dp(24f), dp(40f))
        } else {
            0
        }
        val targetW = when (state) {
            IslandVisualState.IDLE -> maxOf(physicalHoleW + dp(72f), dp(96f)).coerceAtMost(minOf(dp(108f), maxW))
            IslandVisualState.ACTIVE_STEP -> maxOf(physicalHoleW + dp(120f), dp(144f)).coerceAtMost(minOf(dp(168f), maxW))
            IslandVisualState.RESULT_TOAST -> maxOf(physicalHoleW + dp(124f), dp(148f)).coerceAtMost(minOf(dp(168f), maxW))
        }
        val statusCap = minOf(maxOf(cutout.safeInsetTop, dp(28f)), dp(34f))
        val targetH = minOf(maxOf(cutout.height + dp(4f), dp(28f)), statusCap)
        val baseX = when {
            state != IslandVisualState.IDLE -> (screenW - targetW) / 2
            cutout.position == CutoutPosition.LEFT -> cutout.rect.left - dp(10f)
            cutout.position == CutoutPosition.RIGHT -> cutout.rect.right - targetW + dp(10f)
            else -> (screenW - targetW) / 2
        }
        // Place cleanly BELOW the physical camera punch-hole / status bar so the island is never occluded
        val cutoutBottom = if (!cutout.rect.isEmpty) cutout.rect.bottom else 0
        val baseY = maxOf(cutout.safeInsetTop, cutoutBottom, dp(28f)) + dp(4f)
        val clampedX = (baseX + offsetX).coerceIn(dp(4f), (screenW - targetW - dp(4f)).coerceAtLeast(dp(4f)))
        val clampedY = (baseY + offsetY).coerceIn(dp(2f), (screenH - targetH - dp(8f)).coerceAtLeast(dp(2f)))
        val anchorY = maxOf(clampedY + targetH + dp(8f), cutout.safeInsetTop + dp(6f))
        return IslandLayoutSpec(
            useIsland = true,
            width = targetW,
            height = targetH,
            x = clampedX,
            y = clampedY,
            cornerRadiusPx = targetH / 2f,
            cutoutGapPx = cutoutGap,
            drawerAnchorY = anchorY
        )
    }

    fun safeTopBelowCutoutPx(
        overlayContext: Context,
        attachedView: View? = null,
        gapDp: Float = 4f
    ): Int {
        val info = detect(overlayContext, attachedView)
        val statusBarH = getStatusBarHeight(overlayContext)
        val cutoutBottom = if (!info.rect.isEmpty) info.rect.bottom else 0
        val density = overlayContext.resources.displayMetrics.density
        return maxOf(info.safeInsetTop, cutoutBottom, statusBarH) + (gapDp * density).toInt()
    }

    /**
     * Centers the Dynamic Island pill vertically over the physical camera punch-hole inside the status bar band
     * (matching HyperOS Super Island / Apple Dynamic Island) so it NEVER drops down onto host app top tab bars.
     * Returns (offsetXFromScreenCenter, topY).
     */
    internal fun computeIslandCenterOffset(
        hasCutoutRect: Boolean,
        cutoutCenterX: Int,
        cutoutCenterY: Int,
        position: CutoutPosition,
        safeInsetTop: Int,
        screenWidth: Int,
        screenHeight: Int,
        islandHeightPx: Int,
        statusBarHeightPx: Int
    ): Pair<Int, Int> {
        val screenW = screenWidth.coerceAtLeast(1)
        val isLandscape = screenWidth > screenHeight
        val isSideCutoutInLandscape = isLandscape &&
            (position == CutoutPosition.LEFT || position == CutoutPosition.RIGHT) &&
            hasCutoutRect &&
            cutoutCenterY > statusBarHeightPx * 2
        if (hasCutoutRect && position != CutoutPosition.NONE && !isSideCutoutInLandscape) {
            val offsetX = cutoutCenterX - (screenW / 2)
            // Allow pill to center cleanly over low-slung punch-holes without clipping the lens bottom
            val maxTopY = maxOf(statusBarHeightPx - islandHeightPx, cutoutCenterY - islandHeightPx / 2 + 4).coerceAtLeast(0)
            val topY = (cutoutCenterY - islandHeightPx / 2).coerceIn(0, maxTopY)
            return offsetX to topY
        }
        val statusH = maxOf(safeInsetTop, statusBarHeightPx)
        val centeredY = ((statusH - islandHeightPx) / 2).coerceAtLeast(0)
        return 0 to centeredY
    }

    internal fun computeIslandCenterOffset(
        info: CutoutInfo,
        islandHeightPx: Int,
        statusBarHeightPx: Int
    ): Pair<Int, Int> = computeIslandCenterOffset(
        hasCutoutRect = !info.rect.isEmpty,
        cutoutCenterX = info.rect.centerX(),
        cutoutCenterY = info.rect.centerY(),
        position = info.position,
        safeInsetTop = info.safeInsetTop,
        screenWidth = info.screenWidth,
        screenHeight = info.screenHeight,
        islandHeightPx = islandHeightPx,
        statusBarHeightPx = statusBarHeightPx
    )

    fun islandCenteredOverCutout(
        overlayContext: Context,
        islandHeightPx: Int,
        attachedView: View? = null
    ): Pair<Int, Int> {
        val info = detect(overlayContext, attachedView)
        return computeIslandCenterOffset(info, islandHeightPx, getStatusBarHeight(overlayContext))
    }

    fun getStatusBarHeight(context: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insetTop = runCatching {
                val wm = context.getSystemService(WindowManager::class.java)
                wm?.currentWindowMetrics?.windowInsets
                    ?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())
                    ?.top ?: 0
            }.getOrDefault(0)
            if (insetTop > 0) return insetTop
        }
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val dimenH = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
        return if (dimenH > 0) dimenH else (28 * context.resources.displayMetrics.density).toInt()
    }
}
