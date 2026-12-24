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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Layer 2 (L2A Top Dynamic Island + L2B 65%-Height Draggable Single-Handed Thumb Capsule).
 *
 * v4.0.1 Real-Device HyperOS 4 / Dynamic Island Polish:
 *  - Pure obsidian-black cutout-fusing Dynamic Island with a split-wing punch-hole bridge
 *    (`left dot | cutout bridge | right label + step pill`) so the camera hole never swallows
 *    the pill even in idle `MINIMAL` state.
 *  - Zero per-frame `WindowManager` relayout during island morphs: geometry updates once per state
 *    change and transitions animate purely on GPU via `.withLayer()`.
 *  - Docked `L2B_THUMB` renders as a sleek translucent HyperOS-style edge handle inside a
 *    transparent touch target (never an empty white rectangle), gliding smoothly via GPU layers.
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
        val minimalMinWidthPx: Int
    )

    companion object {
        /**
         * Pure testable helper computing split-wing cutout bridge geometry so the Dynamic Island
         * always wraps a centered top punch-hole cleanly without the camera occluding content.
         */
        internal fun computeIslandCutoutMetrics(
            cutoutWidthPx: Int,
            cutoutHeightPx: Int,
            isCenterTopCutout: Boolean,
            density: Float
        ): IslandCutoutMetrics {
            val minHolePx = (26f * density).toInt()
            val effectiveCutoutH = if (cutoutHeightPx > 0) maxOf(cutoutHeightPx, minHolePx) else minHolePx
            val minHeightPx = maxOf(effectiveCutoutH + (10f * density).toInt(), (36f * density).toInt())
            val bridgeWidthPx = if (isCenterTopCutout) {
                maxOf(cutoutWidthPx, minHolePx) + (12f * density).toInt()
            } else {
                0
            }
            val minimalMinWidthPx = if (isCenterTopCutout) {
                bridgeWidthPx + (84f * density).toInt()
            } else {
                (92f * density).toInt()
            }
            return IslandCutoutMetrics(
                bridgeWidthPx = bridgeWidthPx,
                minHeightPx = minHeightPx,
                minimalMinWidthPx = minimalMinWidthPx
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
    private var lastIslandMinHeightPx: Int = (36 * dp).toInt()
    private val redundantStepPrefixRegex = Regex("""^第\s*\d+\s*/\s*\d+\s*步\s*""")

    private val springInterpolator = OverlayMotion.springSpatial(0.55f)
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

    private val islandCutoutBridge = View(context).apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }

    private val islandBgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(currentPalette.islandBgTop, currentPalette.islandBgBottom)
    ).apply {
        cornerRadius = 19f * dp
        setStroke((0.75f * dp).toInt().coerceAtLeast(1), currentPalette.islandStroke)
    }

    private val islandStepPillBg = GradientDrawable().apply {
        cornerRadius = 11f * dp
        setColor(currentPalette.islandStepBg)
    }

    private val islandText = TextView(context).apply {
        setTextColor(currentPalette.islandText)
        textSize = 12.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = (156 * dp).toInt()
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val islandStepPill = TextView(context).apply {
        setTextColor(currentPalette.islandStepText)
        textSize = 10.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding((6 * dp).toInt(), (1.5f * dp).toInt(), (6 * dp).toInt(), (1.5f * dp).toInt())
        background = islandStepPillBg
        visibility = View.GONE
    }

    fun cancelPendingOutsideTouch() {
        pendingOutsideTouchRunnable?.let { islandRoot.removeCallbacks(it) }
        pendingOutsideTouchRunnable = null
    }

    val islandView: View get() = islandRoot

    private fun syncIslandCutoutBridge(view: View? = islandRoot): IslandCutoutMetrics {
        val info = CutoutDetector.detect(context, view)
        val hasCutout = info.position != CutoutPosition.NONE && !info.rect.isEmpty
        val dm = context.resources.displayMetrics
        val isSideHoleInLandscape = hasCutout && dm.widthPixels > dm.heightPixels && info.safeInsetTop == 0
        val isCenterTopCutout = hasCutout && info.position == CutoutPosition.CENTER && !isSideHoleInLandscape
        val metrics = computeIslandCutoutMetrics(
            cutoutWidthPx = if (isCenterTopCutout) info.width else 0,
            cutoutHeightPx = if (hasCutout && !isSideHoleInLandscape) info.height else 0,
            isCenterTopCutout = isCenterTopCutout,
            density = dp
        )
        lastIslandMinHeightPx = metrics.minHeightPx
        if (islandRoot.minimumHeight != metrics.minHeightPx) {
            islandRoot.minimumHeight = metrics.minHeightPx
        }
        if (lastBridgeWidthPx != metrics.bridgeWidthPx) {
            lastBridgeWidthPx = metrics.bridgeWidthPx
            if (metrics.bridgeWidthPx > 0) {
                islandCutoutBridge.visibility = View.VISIBLE
                val lp = (islandCutoutBridge.layoutParams as? LinearLayout.LayoutParams)
                    ?: LinearLayout.LayoutParams(metrics.bridgeWidthPx, 1)
                if (lp.width != metrics.bridgeWidthPx) {
                    lp.width = metrics.bridgeWidthPx
                    islandCutoutBridge.layoutParams = lp
                }
            } else {
                islandCutoutBridge.visibility = View.GONE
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
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        elevation = 8f * dp
        minimumHeight = (36 * dp).toInt()
        layoutAnimation = null
        setPadding((14 * dp).toInt(), (7 * dp).toInt(), (14 * dp).toInt(), (7 * dp).toInt())
        background = islandBgDrawable
        addView(islandDot, LinearLayout.LayoutParams((8.5f * dp).toInt(), (8.5f * dp).toInt()).apply {
            marginEnd = (7 * dp).toInt()
        })
        addView(islandCutoutBridge, LinearLayout.LayoutParams(0, 1))
        addView(islandText)
        addView(islandStepPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (7 * dp).toInt()
        })
        setOnClickListener { onIslandTap() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setOnApplyWindowInsetsListener { v, insets ->
                val metrics = syncIslandCutoutBridge(v)
                val (cxOff, cyTop) = CutoutDetector.islandCenteredOverCutout(
                    context,
                    metrics.minHeightPx,
                    v
                )
                val targetX = cxOff + lastIslandOffsetXPx
                val targetY = (cyTop + lastIslandOffsetYPx).coerceAtLeast(0)
                val curLp = v.layoutParams as? WindowManager.LayoutParams
                if (curLp != null && (curLp.x != targetX || curLp.y != targetY)) {
                    curLp.x = targetX
                    curLp.y = targetY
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
        islandText.setTextColor(p.islandText)
        islandStepPill.setTextColor(p.islandStepText)
        islandStepPillBg.setColor(p.islandStepBg)
        thumbBgDrawable.colors = intArrayOf(p.thumbBgTop, p.thumbBgBottom)
        thumbBgDrawable.setStroke((0.5f * dp).toInt().coerceAtLeast(1), p.thumbStroke)
        thumbDivider.setBackgroundColor(p.thumbDivider)
    }

    private fun resolveIslandState(snapshot: OverlayUiSnapshot): IslandState = when {
        snapshot.mode == OverlayMode.IDLE && idleCollapsed ->
            IslandState.MINIMAL
        snapshot.systemIslandPromoted && (snapshot.mode == OverlayMode.THINKING || snapshot.mode == OverlayMode.ACTING) ->
            IslandState.MINIMAL
        snapshot.mode == OverlayMode.CLARIFY || snapshot.mode == OverlayMode.APPROVAL ||
            ((snapshot.mode == OverlayMode.THINKING || snapshot.mode == OverlayMode.ACTING) &&
                snapshot.stepIndex > 0 && snapshot.totalSteps > 0) ->
            IslandState.EXPANDED
        else -> IslandState.COMPACT
    }

    private fun cancelIslandAnimations(resetScale: Boolean = false) {
        transitionEpoch++
        islandRoot.animate().cancel()
        islandText.animate().cancel()
        islandStepPill.animate().cancel()
        islandDot.animate().cancel()
        if (resetScale) {
            islandRoot.scaleX = 1f
            islandRoot.scaleY = 1f
            islandRoot.alpha = 1f
        }
    }

    private fun metricsFor(state: IslandState): FloatArray = when (state) {
        // [padH_dp, padV_dp, dotMarginEnd_dp, cornerRadius_dp]
        IslandState.MINIMAL -> floatArrayOf(13f, 6f, 6f, 19f)
        IslandState.COMPACT -> floatArrayOf(14f, 7f, 7f, 19f)
        IslandState.EXPANDED -> floatArrayOf(15f, 8f, 7f, 20f)
    }

    private fun applyIslandGeometry(padH: Float, padV: Float, dotMarginEnd: Float, cornerR: Float) {
        val hPx = (padH * dp).toInt()
        val vPx = (padV * dp).toInt()
        if (islandRoot.paddingLeft != hPx || islandRoot.paddingTop != vPx ||
            islandRoot.paddingRight != hPx || islandRoot.paddingBottom != vPx
        ) {
            islandRoot.setPadding(hPx, vPx, hPx, vPx)
        }
        (islandDot.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val targetMargin = if (lastBridgeWidthPx > 0) (4 * dp).toInt() else (dotMarginEnd * dp).toInt()
            if (lp.marginEnd != targetMargin) {
                lp.marginEnd = targetMargin
                islandDot.layoutParams = lp
            }
        }
        islandBgDrawable.cornerRadius = cornerR * dp
    }

    private fun transitionIslandTo(target: IslandState, labelText: String, stepText: String?) {
        val prev = currentIslandState
        val displayLabel = if (target == IslandState.MINIMAL) {
            labelText.ifBlank { "Sora" }
        } else {
            labelText
        }
        if (prev == target) {
            val reduced = OverlayMotion.isReducedMotion(context)
            if (islandText.text?.toString() != displayLabel) {
                islandText.animate().cancel()
                islandText.text = displayLabel
                if (reduced) {
                    islandText.alpha = if (target == IslandState.MINIMAL) 0.9f else 1f
                } else {
                    islandText.alpha = 0.45f
                    islandText.animate()
                        .alpha(if (target == IslandState.MINIMAL) 0.9f else 1f)
                        .setDuration(140L)
                        .setInterpolator(settleInterpolator)
                        .withLayer()
                        .start()
                }
            }
            islandStepPill.animate().cancel()
            if (stepText != null && target != IslandState.MINIMAL) {
                islandStepPill.text = stepText
                if (islandStepPill.visibility != View.VISIBLE) {
                    islandStepPill.visibility = View.VISIBLE
                    if (reduced) {
                        islandStepPill.alpha = 1f
                    } else {
                        islandStepPill.alpha = 0f
                        islandStepPill.animate()
                            .alpha(1f)
                            .setDuration(140L)
                            .setInterpolator(settleInterpolator)
                            .withLayer()
                            .start()
                    }
                }
            } else {
                islandStepPill.visibility = View.GONE
            }
            return
        }

        cancelIslandAnimations(resetScale = false)
        val epoch = transitionEpoch
        val dst = metricsFor(target)
        currentIslandState = target
        applyIslandGeometry(dst[0], dst[1], dst[2], dst[3])

        val reduced = OverlayMotion.isReducedMotion(context)
        val targetTextAlpha = if (target == IslandState.MINIMAL) 0.9f else 1f

        if (prev == null || reduced) {
            islandText.text = displayLabel
            islandText.visibility = View.VISIBLE
            islandText.alpha = targetTextAlpha
            islandText.translationX = 0f
            if (stepText != null && target == IslandState.EXPANDED) {
                islandStepPill.text = stepText
                islandStepPill.visibility = View.VISIBLE
                islandStepPill.alpha = 1f
                islandStepPill.translationX = 0f
            } else {
                islandStepPill.visibility = View.GONE
            }
            if (reduced) {
                islandRoot.scaleX = 1f
                islandRoot.scaleY = 1f
                islandRoot.alpha = 1f
            } else {
                islandRoot.scaleX = 0.92f
                islandRoot.scaleY = 0.92f
                islandRoot.alpha = 0f
                islandRoot.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(210L)
                    .setInterpolator(settleInterpolator)
                    .withLayer()
                    .start()
            }
            return
        }

        // Pure GPU morph — zero per-frame WindowManager relayouts!
        val expanding = target.ordinal > prev.ordinal
        islandRoot.scaleX = if (expanding) 0.94f else 1.03f
        islandRoot.scaleY = if (expanding) 0.96f else 1.01f
        islandRoot.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(if (expanding) 220L else 180L)
            .setInterpolator(if (expanding) springInterpolator else settleInterpolator)
            .withLayer()
            .start()

        islandText.text = displayLabel
        islandText.visibility = View.VISIBLE
        islandText.alpha = 0.35f
        islandText.translationX = if (expanding) (-4f * dp) else (3f * dp)
        islandText.animate()
            .alpha(targetTextAlpha)
            .translationX(0f)
            .setDuration(170L)
            .setInterpolator(settleInterpolator)
            .withLayer()
            .start()

        if (target == IslandState.EXPANDED && stepText != null) {
            islandStepPill.text = stepText
            if (islandStepPill.visibility != View.VISIBLE) {
                islandStepPill.visibility = View.VISIBLE
                islandStepPill.alpha = 0f
                islandStepPill.translationX = -4f * dp
            }
            islandStepPill.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(170L)
                .setInterpolator(settleInterpolator)
                .withLayer()
                .start()
        } else if (islandStepPill.visibility == View.VISIBLE) {
            islandStepPill.animate()
                .alpha(0f)
                .translationX(-3f * dp)
                .setDuration(110L)
                .setInterpolator(settleInterpolator)
                .withLayer()
                .withEndAction {
                    if (epoch == transitionEpoch) {
                        islandStepPill.visibility = View.GONE
                        islandStepPill.translationX = 0f
                    }
                }
                .start()
        }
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

        val metrics = syncIslandCutoutBridge(islandRoot)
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
        val labelText = if (stepText != null) {
            rawLabel.replace(redundantStepPrefixRegex, "").trim().ifBlank { "执行中…" }
        } else {
            rawLabel
        }
        transitionIslandTo(targetState, labelText, stepText)

        lastIslandOffsetXPx = offsetXPx
        lastIslandOffsetYPx = offsetYPx
        val (cutoutCenterOffX, cutoutTopY) = CutoutDetector.islandCenteredOverCutout(
            context,
            metrics.minHeightPx,
            islandRoot
        )
        val effectiveTopY = (cutoutTopY + offsetYPx).coerceAtLeast(0)

        val islandLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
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
            x = cutoutCenterOffX + offsetXPx
            y = effectiveTopY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        host.attachOrUpdate(OverlayWindowHost.Layer.L2A_ISLAND, islandRoot, islandLp, preferA11yOverlay = true)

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
