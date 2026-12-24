package app.opensky.android.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.widget.ImageViewCompat
import app.opensky.android.CutoutDetector
import app.opensky.android.CutoutPosition
import app.opensky.android.R
import app.opensky.android.ui.OpenskyTokens
import app.opensky.android.ui.OverlayPalette
import app.opensky.core.HumanPriorityArbiter
import app.opensky.core.IslandStatusSanitizer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Layer 2 (L2A Top Dynamic Island + L2B 65%-Height Draggable Single-Handed Thumb Capsule).
 *
 * v4.1.0 True Apple Dynamic Island / Xiaomi HyperOS 4 Super Island Cutout Fusion:
 *  - 2-row Live Activity architecture (`islandTopRow` + `islandBottomRow`):
 *    - Row 1 (`islandTopRow`) strictly enforces `leftWing.width == rightWing.width` around the
 *      exact camera cutout bridge so the physical punch-hole ALWAYS sits at exact 50.0% center
 *      (`deltaX == 0px`) regardless of text or step pill length.
 *    - Row 2 (`islandBottomRow`) unfurls strictly BELOW the camera cutout (`y >= cutoutBottom + 5dp`)
 *      with `pivotY = topRowHeightPx / 2f` so active status text NEVER collides with the camera.
 *    - Vertical `WindowManager` anchor `topY` is computed strictly from `topRowHeightPx`, keeping
 *      the top camera wrap locked in place when expanding/collapsing.
 *  - Zero per-frame `WindowManager` relayout during island morphs (pure GPU `.withLayer()`).
 *  - All status text passes through `IslandStatusSanitizer` so internal thoughts/English tokens
 *    never leak onto the island.
 *  - Docked `L2B_THUMB` renders as a sleek translucent HyperOS-style edge handle inside a
 *    transparent touch target (never an empty white rectangle).
 *  - L2A Top Island remains the **SOLE** window with `FLAG_WATCH_OUTSIDE_TOUCH`.
 */
class ControlAnchorLayer(
    private val context: Context,
    private val host: OverlayWindowHost,
    private val arbiterProvider: () -> HumanPriorityArbiter,
    private val onIslandTap: () -> Unit,
    private val onThumbPrimaryTap: () -> Unit,
    private val onThumbSecondaryTap: () -> Unit,
    private val onThumbDragEnd: (Float) -> Unit = {},
    private val touchYieldEnabledProvider: () -> Boolean = { true }
) {
    private enum class IslandState { MINIMAL, COMPACT, EXPANDED }

    internal data class IslandCutoutMetrics(
        val bridgeWidthPx: Int,
        val minHeightPx: Int,
        val minimalMinWidthPx: Int,
        val leftWingWidthPx: Int,
        val rightWingWidthPx: Int,
        val totalWidthPx: Int,
        val xBiasPx: Int,
        val isCenterTopCutout: Boolean
    ) {
        val wingWidthPx: Int get() = maxOf(leftWingWidthPx, rightWingWidthPx)
    }

    companion object {
        /**
         * Pure testable helper computing ultra-compact, strictly single-row, status-bar-confined
         * Dynamic Island geometry (`height <= min(statusBarH, 34dp)`, width `<= 108dp` idle / `<= 168dp` active).
         * Keeps the physical punch-hole bridge centered at exact `Δx = 0px` via `xBiasPx = (rightW - leftW) / 2`.
         */
        internal fun computeIslandCutoutMetrics(
            cutoutWidthPx: Int,
            cutoutHeightPx: Int,
            isCenterTopCutout: Boolean,
            density: Float,
            leftContentWidthPx: Int = 0,
            rightContentWidthPx: Int = 0,
            isExpandedCard: Boolean = false,
            statusBarHeightPx: Int = (34f * density).toInt()
        ): IslandCutoutMetrics {
            val minHolePx = (24f * density).toInt()
            val effCutoutH = if (cutoutHeightPx > 0) cutoutHeightPx else minHolePx
            val statusCapPx = statusBarHeightPx.coerceAtLeast((28f * density).toInt())
            val rowHeightPx = minOf(
                maxOf(effCutoutH + (4f * density).toInt(), (28f * density).toInt()),
                statusCapPx,
                (34f * density).toInt()
            )
            val hPadPx = (6f * density).toInt()
            val maxTotalW = if (isExpandedCard) (188f * density).toInt() else (108f * density).toInt()
            if (!isCenterTopCutout) {
                val contentW = leftContentWidthPx + rightContentWidthPx + (6f * density).toInt() + hPadPx * 2
                val totalW = contentW.coerceIn((88f * density).toInt(), maxTotalW)
                return IslandCutoutMetrics(
                    bridgeWidthPx = 0,
                    minHeightPx = rowHeightPx,
                    minimalMinWidthPx = totalW,
                    leftWingWidthPx = 0,
                    rightWingWidthPx = 0,
                    totalWidthPx = totalW,
                    xBiasPx = 0,
                    isCenterTopCutout = false
                )
            }
            val bridgeWidthPx = maxOf(cutoutWidthPx, minHolePx) + (4f * density).toInt()
            val availForWings = (maxTotalW - bridgeWidthPx - hPadPx * 2).coerceAtLeast((44f * density).toInt())
            val leftMin = if (isExpandedCard) (28f * density).toInt() else (26f * density).toInt()
            val leftMax = if (isExpandedCard) (44f * density).toInt() else (availForWings / 2).coerceAtLeast(leftMin)
            val leftWingW = if (isExpandedCard) {
                leftContentWidthPx.coerceIn(leftMin, leftMax)
            } else {
                (availForWings / 2).coerceAtLeast(leftMin)
            }
            val rightMin = if (isExpandedCard) (36f * density).toInt() else leftWingW
            val rightMax = (availForWings - leftWingW).coerceAtLeast(rightMin)
            val rightWingW = if (isExpandedCard) {
                rightContentWidthPx.coerceIn(rightMin, minOf(rightMax, (68f * density).toInt()))
            } else {
                leftWingW
            }
            val totalW = (bridgeWidthPx + leftWingW + rightWingW + hPadPx * 2).coerceAtMost(maxTotalW)
            val xBiasPx = (rightWingW - leftWingW) / 2
            return IslandCutoutMetrics(
                bridgeWidthPx = bridgeWidthPx,
                minHeightPx = rowHeightPx,
                minimalMinWidthPx = totalW,
                leftWingWidthPx = leftWingW,
                rightWingWidthPx = rightWingW,
                totalWidthPx = totalW,
                xBiasPx = xBiasPx,
                isCenterTopCutout = true
            )
        }
    }

    private val dp = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleEpoch = AtomicInteger(0)
    private var transitionEpoch = 0
    private var lastThumbSide = "RIGHT"
    private var currentThumbYRatio = 0.65f
    private var currentIslandState: IslandState? = null
    private var currentPalette: OverlayPalette = OpenskyTokens.resolveOverlayPalette(context)

    private var pulseAnim: ObjectAnimator? = null
    private var pendingOutsideTouchRunnable: Runnable? = null
    private var lastIslandOffsetXPx: Int = 0
    private var lastIslandOffsetYPx: Int = 0
    private var lastIdleStatusText: String = ""
    private var lastBridgeWidthPx: Int = -1
    private var lastTopRowHeightPx: Int = (36 * dp).toInt()
    private var lastIsCenterTopCutout: Boolean = false

    private val springInterpolator = OverlayMotion.springSpatial(0.45f)
    private val settleInterpolator = OverlayMotion.emphasizedDecelerate()
    private val breathingInterpolator = OverlayMotion.breathingCurve()

    private val islandDotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private var lastIslandDotColor: Int? = null
    private var idleCollapsed: Boolean = false
    private var lastModeForCollapse: OverlayMode? = null
    private var idleCollapseEpoch: Int = 0
    private val idleCollapseRunnable = Runnable {
        if (idleCollapseEpoch == lifecycleEpoch.get() &&
            lastModeForCollapse == OverlayMode.IDLE &&
            host.isAttached(OverlayWindowHost.Layer.L2A_ISLAND)
        ) {
            idleCollapsed = true
            transitionIslandTo(IslandState.MINIMAL, "Sora", null)
        }
    }
    private var thumbDocked: Boolean = false
    private var thumbDockEpoch: Int = 0
    private val thumbDockRunnable = Runnable {
        if (thumbDockEpoch == lifecycleEpoch.get() &&
            !draggingThumb &&
            host.isAttached(OverlayWindowHost.Layer.L2B_THUMB)
        ) {
            setThumbDocked(true)
        }
    }

    private fun currentWindowHeightPx(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val h = runCatching { wm.currentWindowMetrics.bounds.height() }.getOrDefault(0)
            if (h > 100) return h
        }
        return context.resources.displayMetrics.heightPixels.coerceAtLeast(320)
    }

    private fun currentWindowWidthPx(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val w = runCatching { wm.currentWindowMetrics.bounds.width() }.getOrDefault(0)
            if (w > 100) return w
        }
        return context.resources.displayMetrics.widthPixels.coerceAtLeast(320)
    }

    private fun applyThumbChromeForDockState(docked: Boolean) {
        val isLeft = lastThumbSide.equals("LEFT", ignoreCase = true)
        if (docked) {
            thumbRoot.background = null
            thumbRoot.elevation = 0f
            thumbRoot.gravity = Gravity.CENTER_VERTICAL or if (isLeft) Gravity.START else Gravity.END
            thumbRoot.setPadding(
                if (isLeft) (2 * dp).toInt() else 0,
                0,
                if (isLeft) 0 else (2 * dp).toInt(),
                0
            )
            thumbEdgeHandle.visibility = View.VISIBLE
            thumbPrimaryBtn.visibility = View.GONE
            thumbDivider.visibility = View.GONE
            thumbSecondaryBtn.visibility = View.GONE
        } else {
            thumbRoot.background = thumbBgDrawable
            thumbRoot.elevation = 8f * dp
            thumbRoot.gravity = Gravity.CENTER
            thumbRoot.setPadding((3 * dp).toInt(), (6 * dp).toInt(), (3 * dp).toInt(), (6 * dp).toInt())
            thumbEdgeHandle.visibility = View.GONE
            thumbPrimaryBtn.visibility = View.VISIBLE
            thumbDivider.visibility = View.VISIBLE
            thumbSecondaryBtn.visibility = View.VISIBLE
            thumbPrimaryBtn.alpha = 1f
            thumbSecondaryBtn.alpha = 1f
        }
    }

    private fun setThumbDocked(docked: Boolean) {
        if (thumbDocked == docked) return
        thumbDocked = docked
        thumbRoot.animate().cancel()
        applyThumbChromeForDockState(docked)
        val screenH = currentWindowHeightPx()
        if (host.isAttached(OverlayWindowHost.Layer.L2B_THUMB)) {
            host.attachOrUpdate(
                OverlayWindowHost.Layer.L2B_THUMB,
                thumbRoot,
                buildThumbLp(screenH, lastThumbSide, currentThumbYRatio),
                preferA11yOverlay = true
            )
        }
        if (OverlayMotion.isReducedMotion(context)) {
            thumbRoot.alpha = 1f
            thumbRoot.translationX = 0f
        } else {
            val isLeft = lastThumbSide.equals("LEFT", ignoreCase = true)
            val slideFrom = if (docked) {
                if (isLeft) (-6f * dp) else (6f * dp)
            } else {
                if (isLeft) (-14f * dp) else (14f * dp)
            }
            thumbRoot.alpha = if (docked) 0.72f else 0.35f
            thumbRoot.translationX = slideFrom
            thumbRoot.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(190L)
                .setInterpolator(settleInterpolator)
                .withLayer()
                .start()
        }
    }

    private fun scheduleThumbAutoDock(delayMs: Long = 3_000L) {
        mainHandler.removeCallbacks(thumbDockRunnable)
        thumbDockEpoch = lifecycleEpoch.get()
        mainHandler.postDelayed(thumbDockRunnable, delayMs)
    }

    private val islandDot = View(context).apply { background = islandDotDrawable }

    private val islandStepPillBg = GradientDrawable().apply {
        cornerRadius = 8f * dp
        setColor(currentPalette.islandStepBg)
    }

    private val islandStepPill = TextView(context).apply {
        setTextColor(currentPalette.islandStepText)
        textSize = 9.5f
        maxLines = 1
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding((3 * dp).toInt(), 0, (3 * dp).toInt(), 0)
        visibility = View.GONE
    }

    private val islandLeftWing = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        addView(islandDot, LinearLayout.LayoutParams((7f * dp).toInt(), (7f * dp).toInt()).apply {
            marginStart = (1 * dp).toInt()
        })
        addView(islandStepPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (3 * dp).toInt()
        })
    }

    private val islandCutoutBridge = View(context).apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }

    private val islandBgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(currentPalette.islandBgTop, currentPalette.islandBgBottom)
    ).apply {
        cornerRadius = 15f * dp
        setStroke((0.5f * dp).toInt().coerceAtLeast(1), currentPalette.islandStroke)
    }

    private val islandBrandLabel = TextView(context).apply {
        text = "Sora"
        setTextColor(0xE8FFFFFF.toInt())
        textSize = 10f
        maxLines = 1
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val islandText = TextView(context).apply {
        setTextColor(0xF2FFFFFF.toInt())
        textSize = 10.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        visibility = View.GONE
    }

    private val islandRightWing = FrameLayout(context).apply {
        addView(islandBrandLabel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            marginEnd = (1 * dp).toInt()
        })
        addView(islandText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            marginEnd = (1 * dp).toInt()
        })
    }

    private val islandTopRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(islandLeftWing, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        ))
        addView(islandCutoutBridge, LinearLayout.LayoutParams(0, 1))
        addView(islandRightWing, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        ))
    }

    // Kept GONE permanently in v4.2.0: Dynamic Island stays strictly single-row inside the status bar
    private val islandBottomRow = FrameLayout(context).apply {
        visibility = View.GONE
    }
    private var lastIslandMetrics: IslandCutoutMetrics? = null

    fun cancelPendingOutsideTouch() {
        pendingOutsideTouchRunnable?.let { islandRoot.removeCallbacks(it) }
        pendingOutsideTouchRunnable = null
    }

    val islandView: View get() = islandRoot

    private fun measureViewWidth(v: View): Int {
        v.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return v.measuredWidth
    }

    private fun syncIslandCutoutBridge(
        view: View? = islandRoot,
        state: IslandState = currentIslandState ?: IslandState.MINIMAL,
        hasStepPill: Boolean = islandStepPill.visibility == View.VISIBLE
    ): IslandCutoutMetrics {
        val info = CutoutDetector.detect(context, view)
        val hasCutout = info.position != CutoutPosition.NONE && !info.rect.isEmpty
        val dm = context.resources.displayMetrics
        val isSideHoleInLandscape = hasCutout && dm.widthPixels > dm.heightPixels && info.safeInsetTop == 0
        val isCenterTopCutout = hasCutout && info.position == CutoutPosition.CENTER && !isSideHoleInLandscape
        lastIsCenterTopCutout = isCenterTopCutout

        val isActive = state != IslandState.MINIMAL
        val leftContentW = (7f * dp).toInt() + (4 * dp).toInt() +
            if (isActive && hasStepPill) measureViewWidth(islandStepPill) + (3 * dp).toInt() else 0
        val rightContentW = if (isActive && islandText.visibility == View.VISIBLE) {
            measureViewWidth(islandText) + (4 * dp).toInt()
        } else {
            measureViewWidth(islandBrandLabel) + (4 * dp).toInt()
        }
        val statusBarH = CutoutDetector.getStatusBarHeight(context)
        val metrics = computeIslandCutoutMetrics(
            cutoutWidthPx = if (isCenterTopCutout) info.width else 0,
            cutoutHeightPx = if (hasCutout && !isSideHoleInLandscape) info.height else 0,
            isCenterTopCutout = isCenterTopCutout,
            density = dp,
            leftContentWidthPx = leftContentW,
            rightContentWidthPx = rightContentW,
            isExpandedCard = isActive,
            statusBarHeightPx = statusBarH
        )
        lastIslandMetrics = metrics
        lastTopRowHeightPx = metrics.minHeightPx
        if (islandRoot.minimumHeight != metrics.minHeightPx) {
            islandRoot.minimumHeight = metrics.minHeightPx
        }
        (islandTopRow.layoutParams as? LinearLayout.LayoutParams)?.let { topLp ->
            if (topLp.height != metrics.minHeightPx) {
                topLp.height = metrics.minHeightPx
                islandTopRow.layoutParams = topLp
            }
        }
        if (isCenterTopCutout) {
            if (lastBridgeWidthPx != metrics.bridgeWidthPx || islandCutoutBridge.visibility != View.VISIBLE) {
                lastBridgeWidthPx = metrics.bridgeWidthPx
                islandCutoutBridge.visibility = View.VISIBLE
                val bLp = (islandCutoutBridge.layoutParams as? LinearLayout.LayoutParams)
                    ?: LinearLayout.LayoutParams(metrics.bridgeWidthPx, 1)
                if (bLp.width != metrics.bridgeWidthPx) {
                    bLp.width = metrics.bridgeWidthPx
                    islandCutoutBridge.layoutParams = bLp
                }
            }
            (islandLeftWing.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != metrics.leftWingWidthPx || lp.marginEnd != 0) {
                    lp.width = metrics.leftWingWidthPx
                    lp.marginEnd = 0
                    islandLeftWing.layoutParams = lp
                }
            }
            (islandRightWing.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != metrics.rightWingWidthPx || lp.marginStart != 0) {
                    lp.width = metrics.rightWingWidthPx
                    lp.marginStart = 0
                    islandRightWing.layoutParams = lp
                }
            }
            val maxRightTextW = (metrics.rightWingWidthPx - (2 * dp).toInt()).coerceAtLeast((28 * dp).toInt())
            if (islandText.maxWidth != maxRightTextW) {
                islandText.maxWidth = maxRightTextW
            }
        } else {
            lastBridgeWidthPx = 0
            islandCutoutBridge.visibility = View.GONE
            val gap = (6 * dp).toInt()
            (islandLeftWing.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != LinearLayout.LayoutParams.WRAP_CONTENT || lp.marginEnd != gap) {
                    lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                    lp.marginEnd = gap
                    islandLeftWing.layoutParams = lp
                }
            }
            (islandRightWing.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != LinearLayout.LayoutParams.WRAP_CONTENT || lp.marginStart != 0) {
                    lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                    lp.marginStart = 0
                    islandRightWing.layoutParams = lp
                }
            }
            val maxNoCutoutW = (76 * dp).toInt()
            if (islandText.maxWidth != maxNoCutoutW) {
                islandText.maxWidth = maxNoCutoutW
            }
        }
        return metrics
    }

    private val islandRoot = object : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                cancelPendingOutsideTouch()
                arbiterProvider().onOwnOverlayTouchDown(ev.downTime)
                animate().cancel()
                if (!OverlayMotion.isReducedMotion(context)) {
                    pivotY = lastTopRowHeightPx / 2f
                    animate()
                        .scaleX(0.96f)
                        .scaleY(0.96f)
                        .setDuration(85L)
                        .setInterpolator(settleInterpolator)
                        .withLayer()
                        .start()
                }
            } else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                animate().cancel()
                if (OverlayMotion.isReducedMotion(context)) {
                    scaleX = 1f; scaleY = 1f
                } else {
                    pivotY = lastTopRowHeightPx / 2f
                    animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(150L)
                        .setInterpolator(springInterpolator)
                        .withLayer()
                        .start()
                }
            } else if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (touchYieldEnabledProvider() && pendingOutsideTouchRunnable == null) {
                    val downTime = ev.downTime
                    val eventWallMs = System.currentTimeMillis()
                    val r = Runnable {
                        pendingOutsideTouchRunnable = null
                        if (touchYieldEnabledProvider()) {
                            arbiterProvider().onOutsideTouchDetected(downTime, eventWallMs)
                        }
                    }
                    pendingOutsideTouchRunnable = r
                    postDelayed(r, 24L)
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onDetachedFromWindow() {
            mainHandler.removeCallbacks(idleCollapseRunnable)
            pendingOutsideTouchRunnable?.let { removeCallbacks(it) }
            pendingOutsideTouchRunnable = null
            cancelIslandAnimations(resetScale = true)
            pulseAnim?.cancel()
            pulseAnim = null
            islandDot.alpha = 1f
            currentIslandState = null
            super.onDetachedFromWindow()
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        elevation = 10f * dp
        minimumHeight = (36 * dp).toInt()
        clipChildren = false
        clipToPadding = false
        layoutAnimation = null
        setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
        background = islandBgDrawable
        addView(islandTopRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            (30 * dp).toInt()
        ))
        setOnClickListener { onIslandTap() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setOnApplyWindowInsetsListener { v, insets ->
                val metrics = syncIslandCutoutBridge(v)
                val (cxOff, cyTop) = CutoutDetector.islandCenteredOverCutout(
                    context,
                    metrics.minHeightPx,
                    v
                )
                val targetX = cxOff + metrics.xBiasPx + lastIslandOffsetXPx
                val targetY = (cyTop + lastIslandOffsetYPx).coerceAtLeast(0)
                val curLp = v.layoutParams as? WindowManager.LayoutParams
                if (curLp != null && (curLp.x != targetX || curLp.y != targetY || curLp.width != metrics.totalWidthPx || curLp.height != metrics.minHeightPx)) {
                    curLp.x = targetX
                    curLp.y = targetY
                    curLp.width = metrics.totalWidthPx
                    curLp.height = metrics.minHeightPx
                    val postEpoch = lifecycleEpoch.get()
                    v.post {
                        if (postEpoch == lifecycleEpoch.get() && v.isAttachedToWindow) {
                            host.attachOrUpdate(OverlayWindowHost.Layer.L2A_ISLAND, v, curLp, preferA11yOverlay = true)
                        }
                    }
                }
                insets
            }
        }
    }

    private val thumbBgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(currentPalette.thumbBgTop, currentPalette.thumbBgBottom)
    ).apply {
        cornerRadius = 21f * dp
        setStroke((0.5f * dp).toInt().coerceAtLeast(1), currentPalette.thumbStroke)
    }

    private val thumbEdgeHandleDrawable = GradientDrawable().apply {
        cornerRadius = 999f * dp
        setColor(0xCC181D29.toInt())
        setStroke((0.75f * dp).toInt().coerceAtLeast(1), 0x59FFFFFF)
    }

    private val thumbEdgeHandle = View(context).apply {
        background = thumbEdgeHandleDrawable
        visibility = View.GONE
        contentDescription = "展开 Sora 快捷悬浮栏"
    }

    private val thumbPrimaryBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = (12 * dp).toInt()
        setPadding(pad, pad, pad, pad)
        setImageResource(R.drawable.ic_sora_mic)
        ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(currentPalette.textPrimary))
        contentDescription = "语音输入"
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onThumbPrimaryTap()
        }
    }

    private val thumbDivider = View(context).apply {
        setBackgroundColor(currentPalette.thumbDivider)
    }

    private val thumbSecondaryBtn = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = (12 * dp).toInt()
        setPadding(pad, pad, pad, pad)
        setImageResource(R.drawable.ic_sora_keyboard)
        ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(currentPalette.textSecondary))
        contentDescription = "文本输入"
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onThumbSecondaryTap()
        }
    }

    private var dragStartRawY = 0f
    private var dragStartY = 0
    private var draggingThumb = false

    private val thumbRoot = object : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                cancelPendingOutsideTouch()
                mainHandler.removeCallbacks(thumbDockRunnable)
                arbiterProvider().onOwnOverlayTouchDown(ev.downTime)
                dragStartRawY = ev.rawY
                val screenH = currentWindowHeightPx()
                dragStartY = (screenH * currentThumbYRatio).toInt()
                draggingThumb = false
                animate().cancel()
                if (!OverlayMotion.isReducedMotion(context)) {
                    animate()
                        .scaleX(0.94f)
                        .scaleY(0.94f)
                        .setDuration(85L)
                        .setInterpolator(settleInterpolator)
                        .withLayer()
                        .start()
                }
                if (thumbDocked) return true
            } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val dy = ev.rawY - dragStartRawY
                if (abs(dy) > 10 * dp) {
                    if (!draggingThumb) {
                        draggingThumb = true
                        if (thumbDocked) setThumbDocked(false)
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        elevation = 12f * dp
                        animate().cancel()
                        if (!OverlayMotion.isReducedMotion(context)) {
                            animate()
                                .scaleX(1.05f)
                                .scaleY(1.05f)
                                .setDuration(110L)
                                .setInterpolator(springInterpolator)
                                .withLayer()
                                .start()
                        }
                    }
                    val screenH = currentWindowHeightPx()
                    val h = (110 * dp).toInt()
                    val minY = (screenH * 0.12f).toInt().coerceAtLeast((24 * dp).toInt())
                    val maxY = (screenH - h - (16 * dp).toInt()).coerceAtLeast(minY)
                    val newY = (dragStartY + dy.toInt()).coerceIn(minY, maxY)
                    currentThumbYRatio = newY.toFloat() / screenH.toFloat()
                    updateThumbPositionOnly()
                    return true
                }
            } else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (!thumbDocked) elevation = 8f * dp
                animate().cancel()
                if (OverlayMotion.isReducedMotion(context)) {
                    scaleX = 1f; scaleY = 1f
                } else {
                    animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(160L)
                        .setInterpolator(springInterpolator)
                        .withLayer()
                        .start()
                }
                if (draggingThumb) {
                    draggingThumb = false
                    onThumbDragEnd(currentThumbYRatio)
                    scheduleThumbAutoDock(3_000L)
                    return true
                }
                if (thumbDocked && ev.actionMasked == MotionEvent.ACTION_UP) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    setThumbDocked(false)
                    scheduleThumbAutoDock(3_000L)
                    return true
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onDetachedFromWindow() {
            mainHandler.removeCallbacks(thumbDockRunnable)
            animate().cancel()
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            elevation = 8f * dp
            alpha = 1f
            draggingThumb = false
            thumbDocked = false
            applyThumbChromeForDockState(false)
            super.onDetachedFromWindow()
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        elevation = 8f * dp
        setPadding((3 * dp).toInt(), (6 * dp).toInt(), (3 * dp).toInt(), (6 * dp).toInt())
        background = thumbBgDrawable
        addView(thumbEdgeHandle, LinearLayout.LayoutParams((5 * dp).toInt(), (48 * dp).toInt()))
        addView(thumbPrimaryBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
        addView(thumbDivider, LinearLayout.LayoutParams((22 * dp).toInt(), (0.5f * dp).toInt().coerceAtLeast(1)))
        addView(thumbSecondaryBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
    }

    private fun setThumbIcon(btn: ImageView, @DrawableRes iconRes: Int, tintColor: Int, desc: String) {
        btn.setImageResource(iconRes)
        ImageViewCompat.setImageTintList(btn, ColorStateList.valueOf(tintColor))
        btn.contentDescription = desc
    }

    private fun applyPalette(p: OverlayPalette, strokeColor: Int) {
        currentPalette = p
        islandBgDrawable.colors = intArrayOf(p.islandBgTop, p.islandBgBottom)
        islandBgDrawable.setStroke((0.75f * dp).toInt().coerceAtLeast(1), strokeColor)
        islandBrandLabel.setTextColor(p.islandText)
        islandText.setTextColor(p.islandText)
        islandStepPill.setTextColor(p.islandStepText)
        islandStepPillBg.setColor(p.islandStepBg)
        thumbBgDrawable.colors = intArrayOf(p.thumbBgTop, p.thumbBgBottom)
        thumbBgDrawable.setStroke((0.5f * dp).toInt().coerceAtLeast(1), p.thumbStroke)
        thumbEdgeHandleDrawable.setColor(if (p.isDark) 0xCC181D29.toInt() else 0xD9D0D7E5.toInt())
        thumbEdgeHandleDrawable.setStroke((0.5f * dp).toInt().coerceAtLeast(1), p.thumbStroke)
        thumbDivider.setBackgroundColor(p.thumbDivider)
    }

    private fun resolveIslandState(snapshot: OverlayUiSnapshot): IslandState = when {
        snapshot.mode == OverlayMode.IDLE && idleCollapsed ->
            IslandState.MINIMAL
        snapshot.systemIslandPromoted && (snapshot.mode == OverlayMode.THINKING || snapshot.mode == OverlayMode.ACTING) ->
            IslandState.MINIMAL
        snapshot.mode == OverlayMode.IDLE && (snapshot.statusText.isBlank() || snapshot.statusText == "Sora") ->
            IslandState.MINIMAL
        else -> IslandState.COMPACT
    }

    private fun cancelIslandAnimations(resetScale: Boolean = false) {
        transitionEpoch++
        islandRoot.animate().cancel()
        islandBottomRow.animate().cancel()
        islandText.animate().cancel()
        islandStepPill.animate().cancel()
        islandBrandLabel.animate().cancel()
        islandDot.animate().cancel()
        if (resetScale) {
            islandRoot.scaleX = 1f
            islandRoot.scaleY = 1f
            islandRoot.alpha = 1f
            islandBottomRow.translationY = 0f
        }
    }

    private fun applyIslandChromeForState() {
        val hPad = (6 * dp).toInt()
        if (islandRoot.paddingLeft != hPad || islandRoot.paddingTop != 0 ||
            islandRoot.paddingRight != hPad || islandRoot.paddingBottom != 0
        ) {
            islandRoot.setPadding(hPad, 0, hPad, 0)
        }
        islandBgDrawable.cornerRadius = lastTopRowHeightPx / 2f
    }

    private fun transitionIslandTo(target: IslandState, labelText: String, stepText: String?) {
        val prev = currentIslandState
        val isActive = target != IslandState.MINIMAL && labelText.isNotBlank() && labelText != "Sora"
        val showStepPill = isActive && !stepText.isNullOrBlank()

        if (showStepPill) {
            islandStepPill.text = stepText
            islandStepPill.visibility = View.VISIBLE
        } else {
            islandStepPill.visibility = View.GONE
        }
        if (isActive) {
            islandBrandLabel.visibility = View.GONE
            islandText.visibility = View.VISIBLE
            if (islandText.text?.toString() != labelText) {
                islandText.text = labelText
            }
        } else {
            islandText.visibility = View.GONE
            islandBrandLabel.visibility = View.VISIBLE
        }

        // Re-sync compact single-row wings AFTER updating stepPill & right-wing label
        syncIslandCutoutBridge(islandRoot, target, showStepPill)
        applyIslandChromeForState()

        if (prev == target) {
            if (isActive && !OverlayMotion.isReducedMotion(context)) {
                islandText.animate().cancel()
                islandText.alpha = 0.55f
                islandText.animate()
                    .alpha(1f)
                    .setDuration(120L)
                    .setInterpolator(settleInterpolator)
                    .withLayer()
                    .start()
            } else {
                islandText.alpha = 1f
            }
            return
        }

        cancelIslandAnimations(resetScale = false)
        currentIslandState = target
        islandRoot.pivotY = lastTopRowHeightPx / 2f

        val reduced = OverlayMotion.isReducedMotion(context)
        if (prev == null || reduced) {
            islandText.alpha = 1f
            islandRoot.scaleX = 1f
            islandRoot.scaleY = 1f
            islandRoot.alpha = 1f
            return
        }

        islandRoot.scaleX = if (isActive) 0.96f else 1.03f
        islandRoot.scaleY = 0.96f
        islandRoot.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(if (isActive) springInterpolator else settleInterpolator)
            .withLayer()
            .start()
    }

    private fun updateThumbPositionOnly() {
        val screenH = currentWindowHeightPx()
        val thumbLp = buildThumbLp(screenH, lastThumbSide, currentThumbYRatio)
        host.attachOrUpdate(OverlayWindowHost.Layer.L2B_THUMB, thumbRoot, thumbLp, preferA11yOverlay = true)
    }

    private fun buildThumbLp(screenH: Int, thumbSide: String, yRatio: Float): WindowManager.LayoutParams {
        val w = if (thumbDocked) (22 * dp).toInt() else (54 * dp).toInt()
        val h = if (thumbDocked) (64 * dp).toInt() else (110 * dp).toInt()
        val minY = (screenH * 0.12f).toInt().coerceAtLeast((24 * dp).toInt())
        val maxY = (screenH - h - (16 * dp).toInt()).coerceAtLeast(minY)
        val clampedY = (screenH * yRatio).toInt().coerceIn(minY, maxY)
        val isLeft = thumbSide.equals("LEFT", ignoreCase = true)
        var edgeInset = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val ins = runCatching {
                wm?.currentWindowMetrics?.windowInsets?.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.navigationBars()
                )
            }.getOrNull()
            if (ins != null) {
                edgeInset = if (isLeft) ins.left else ins.right
            }
        }
        return WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (isLeft) Gravity.START else Gravity.END
            x = edgeInset + if (thumbDocked) 0 else (6 * dp).toInt()
            y = clampedY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    fun attachOrUpdate(
        snapshot: OverlayUiSnapshot,
        topInsetPx: Int = (36 * dp).toInt(),
        offsetXPx: Int = 0,
        offsetYPx: Int = 0,
        thumbSide: String = "RIGHT",
        thumbYRatio: Float = 0.65f,
        config: android.content.res.Configuration = context.resources.configuration
    ) {
        val epoch = lifecycleEpoch.get()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (epoch == lifecycleEpoch.get()) {
                    attachOrUpdate(snapshot, topInsetPx, offsetXPx, offsetYPx, thumbSide, thumbYRatio, config)
                }
            }
            return
        }
        lastThumbSide = thumbSide
        if (!draggingThumb) currentThumbYRatio = thumbYRatio

        val p = OpenskyTokens.resolveOverlayPalette(context, config)
        val (dotColor, strokeColor) = when (snapshot.mode) {
            OverlayMode.LISTENING -> 0xFF4DA3FF.toInt() to 0x994DA3FF.toInt()
            OverlayMode.THINKING, OverlayMode.ACTING -> 0xFF4DA3FF.toInt() to p.islandStroke
            OverlayMode.CLARIFY, OverlayMode.APPROVAL -> 0xFFFFD60A.toInt() to 0x99FFD60A.toInt()
            OverlayMode.HUMAN_YIELDED -> 0xFF30D158.toInt() to 0x9930D158.toInt()
            OverlayMode.STALL_PAUSED -> 0xFFFFD60A.toInt() to 0x99FFD60A.toInt()
            OverlayMode.IDLE -> 0xFF64D2FF.toInt() to p.islandStroke
        }
        if (lastIslandDotColor != dotColor) {
            lastIslandDotColor = dotColor
            islandDotDrawable.setColor(dotColor)
        }
        applyPalette(p, strokeColor)

        val isActiveMode = snapshot.mode == OverlayMode.LISTENING ||
            snapshot.mode == OverlayMode.THINKING ||
            snapshot.mode == OverlayMode.ACTING
        if (isActiveMode && !OverlayMotion.isReducedMotion(context)) {
            if (pulseAnim?.isRunning != true) {
                pulseAnim?.cancel()
                pulseAnim = ObjectAnimator.ofFloat(islandDot, View.ALPHA, 1f, 0.35f, 1f).apply {
                    duration = 1_100L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = breathingInterpolator
                    start()
                }
            }
        } else {
            pulseAnim?.cancel()
            pulseAnim = null
            islandDot.alpha = 1f
        }

        if (snapshot.mode == OverlayMode.IDLE) {
            val statusChangedInIdle = snapshot.statusText != lastIdleStatusText
            if (lastModeForCollapse != OverlayMode.IDLE || statusChangedInIdle) {
                idleCollapsed = false
                lastIdleStatusText = snapshot.statusText
                mainHandler.removeCallbacks(idleCollapseRunnable)
                idleCollapseEpoch = lifecycleEpoch.get()
                mainHandler.postDelayed(idleCollapseRunnable, 4_000L)
            }
        } else {
            idleCollapsed = false
            lastIdleStatusText = ""
            mainHandler.removeCallbacks(idleCollapseRunnable)
        }
        lastModeForCollapse = snapshot.mode

        val targetState = resolveIslandState(snapshot)
        val stepText = if ((snapshot.mode == OverlayMode.ACTING || snapshot.mode == OverlayMode.THINKING) &&
            snapshot.stepIndex > 0 && snapshot.totalSteps > 0
        ) {
            "${snapshot.stepIndex}/${snapshot.totalSteps}"
        } else {
            null
        }
        val rawLabel = when {
            targetState == IslandState.MINIMAL -> "Sora"
            snapshot.mode == OverlayMode.HUMAN_YIELDED -> "点击恢复"
            snapshot.mode == OverlayMode.STALL_PAUSED -> "无响应 · 重试"
            snapshot.statusText.isNotBlank() -> snapshot.statusText
            else -> "Sora"
        }
        // Zero-collision OEM de-duplication: when the native OEM island (HyperOS Super Island /
        // Android 16 Live Updates / ColorOS Fluid Cloud / One UI Now Bar) is promoted during active
        // execution, hide the floating overlay pill so two islands never overlap in the status bar.
        val suppressForNativeIsland = snapshot.systemIslandPromoted &&
            (snapshot.mode == OverlayMode.THINKING || snapshot.mode == OverlayMode.ACTING)
        if (suppressForNativeIsland) {
            cancelIslandAnimations(resetScale = true)
            host.removeLayer(OverlayWindowHost.Layer.L2A_ISLAND)
        } else {
            val labelText = if (targetState == IslandState.MINIMAL) {
                "Sora"
            } else {
                IslandStatusSanitizer.sanitize(rawLabel, isWorking = isActiveMode, maxChars = 8)
            }
            transitionIslandTo(targetState, labelText, stepText)

            lastIslandOffsetXPx = offsetXPx
            lastIslandOffsetYPx = offsetYPx
            val metrics = lastIslandMetrics ?: syncIslandCutoutBridge(islandRoot, targetState, !stepText.isNullOrBlank())
            val (cutoutCenterOffX, cutoutTopY) = CutoutDetector.islandCenteredOverCutout(
                context,
                metrics.minHeightPx,
                islandRoot
            )
            val effectiveTopY = (cutoutTopY + offsetYPx).coerceAtLeast(0)

            val islandLp = WindowManager.LayoutParams(
                metrics.totalWidthPx,
                metrics.minHeightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = cutoutCenterOffX + metrics.xBiasPx + offsetXPx
                y = effectiveTopY
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    fitInsetsTypes = 0
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            host.attachOrUpdate(OverlayWindowHost.Layer.L2A_ISLAND, islandRoot, islandLp, preferA11yOverlay = true)
        }

        // Update L2B dual-action vector icons & accessibility labels based on mode
        when (snapshot.mode) {
            OverlayMode.THINKING, OverlayMode.ACTING -> {
                setThumbIcon(thumbPrimaryBtn, R.drawable.ic_sora_pause, p.warn, "暂停任务")
                setThumbIcon(thumbSecondaryBtn, R.drawable.ic_sora_stop, p.stop, "停止任务")
            }
            OverlayMode.HUMAN_YIELDED -> {
                setThumbIcon(thumbPrimaryBtn, R.drawable.ic_sora_play, p.ok, "恢复任务")
                setThumbIcon(thumbSecondaryBtn, R.drawable.ic_sora_close, p.textSecondary, "结束任务")
            }
            OverlayMode.STALL_PAUSED -> {
                setThumbIcon(thumbPrimaryBtn, R.drawable.ic_sora_play, p.warn, "重试任务")
                setThumbIcon(thumbSecondaryBtn, R.drawable.ic_sora_close, p.textSecondary, "结束任务")
            }
            OverlayMode.LISTENING -> {
                setThumbIcon(thumbPrimaryBtn, R.drawable.ic_sora_stop, p.accent, "停止聆听")
                setThumbIcon(thumbSecondaryBtn, R.drawable.ic_sora_close, p.stop, "取消语音")
            }
            else -> {
                setThumbIcon(thumbPrimaryBtn, R.drawable.ic_sora_mic, p.textPrimary, "语音输入")
                setThumbIcon(thumbSecondaryBtn, R.drawable.ic_sora_keyboard, p.textSecondary, "文本输入")
            }
        }

        if (snapshot.ownAppForeground && snapshot.mode == OverlayMode.IDLE) {
            mainHandler.removeCallbacks(thumbDockRunnable)
            thumbDocked = false
            draggingThumb = false
            applyThumbChromeForDockState(false)
            host.removeLayer(OverlayWindowHost.Layer.L2B_THUMB)
            return
        }
        if (snapshot.mode == OverlayMode.LISTENING || snapshot.mode == OverlayMode.HUMAN_YIELDED || snapshot.mode == OverlayMode.STALL_PAUSED) {
            mainHandler.removeCallbacks(thumbDockRunnable)
            if (thumbDocked) setThumbDocked(false)
        } else if (!draggingThumb && !thumbDocked) {
            scheduleThumbAutoDock(3_000L)
        }
        applyThumbChromeForDockState(thumbDocked)

        val screenH = currentWindowHeightPx()
        host.attachOrUpdate(
            OverlayWindowHost.Layer.L2B_THUMB,
            thumbRoot,
            buildThumbLp(screenH, thumbSide, currentThumbYRatio),
            preferA11yOverlay = true
        )
    }

    fun removeAll() {
        lifecycleEpoch.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { removeAllImmediate() }
            return
        }
        removeAllImmediate()
    }

    private fun removeAllImmediate() {
        pendingOutsideTouchRunnable?.let { islandRoot.removeCallbacks(it) }
        pendingOutsideTouchRunnable = null
        cancelIslandAnimations(resetScale = true)
        currentIslandState = null
        idleCollapsed = false
        lastModeForCollapse = null
        lastIdleStatusText = ""
        thumbDocked = false
        draggingThumb = false
        thumbRoot.animate().cancel()
        thumbRoot.scaleX = 1f
        thumbRoot.scaleY = 1f
        thumbRoot.translationX = 0f
        thumbRoot.elevation = 8f * dp
        thumbRoot.alpha = 1f
        applyThumbChromeForDockState(false)
        pulseAnim?.cancel()
        pulseAnim = null
        islandDot.alpha = 1f
        host.removeLayer(OverlayWindowHost.Layer.L2A_ISLAND)
        host.removeLayer(OverlayWindowHost.Layer.L2B_THUMB)
    }
}
