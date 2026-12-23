package app.opensky.android.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import app.opensky.android.ui.OpenskyTokens
import app.opensky.core.HumanPriorityArbiter
import kotlin.math.abs

/**
 * Layer 2 (L2A Top Dynamic Island + L2B 65%-Height Draggable Single-Handed Thumb Capsule).
 *
 * Key invariants:
 *  - L2A Top Island is the **SOLE** window with `FLAG_WATCH_OUTSIDE_TOUCH`.
 *  - `ACTION_OUTSIDE` is deferred by 24ms (1+ frame) so own-overlay `ACTION_DOWN` (L2A/L2B/L3)
 *    registers in the 4-slot ring BEFORE outside-touch arbitration evaluates.
 *  - L2A shrinks to an 8dp glowing dot ONLY when Android 16 `FLAG_PROMOTED_ONGOING` is live.
 *  - L2B Thumb Capsule provides 2 crisp tactile actions (Primary: Mic/Pause/Resume;
 *    Secondary: Keyboard/Stop/Close) and supports vertical drag-to-reposition.
 */
class ControlAnchorLayer(
    private val context: Context,
    private val host: OverlayWindowHost,
    private val arbiterProvider: () -> HumanPriorityArbiter,
    private val onIslandTap: () -> Unit,
    private val onThumbPrimaryTap: () -> Unit,
    private val onThumbSecondaryTap: () -> Unit,
    private val onThumbDragEnd: (Float) -> Unit = {}
) {
    private val dp = context.resources.displayMetrics.density
    private var lastThumbSide = "RIGHT"
    private var currentThumbYRatio = 0.65f
    private var pulseAnim: ObjectAnimator? = null

    private val islandDotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private var lastIslandDotColor: Int? = null
    private val islandDot = View(context).apply { background = islandDotDrawable }
    private val islandText = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 12.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = (180 * dp).toInt()
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val islandStepPill = TextView(context).apply {
        setTextColor(OpenskyTokens.INT_ICE)
        textSize = 10.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding((6 * dp).toInt(), (1.5f * dp).toInt(), (6 * dp).toInt(), (1.5f * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(0x2E66D7FF)
        }
        visibility = View.GONE
    }

    private val islandRoot = object : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                arbiterProvider().onOwnOverlayTouchDown(ev.downTime)
            } else if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                val downTime = ev.downTime
                postDelayed({
                    arbiterProvider().onOutsideTouchDetected(downTime, System.currentTimeMillis())
                }, 24L)
            }
            return super.dispatchTouchEvent(ev)
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        elevation = 8f * dp
        setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xF0152445.toInt(), 0xF50B1326.toInt())
        ).apply {
            cornerRadius = 99f * dp
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x5966D7FF)
        }
        addView(islandDot, LinearLayout.LayoutParams((8 * dp).toInt(), (8 * dp).toInt()).apply {
            marginEnd = (7 * dp).toInt()
        })
        addView(islandText)
        addView(islandStepPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (7 * dp).toInt()
        })
        setOnClickListener { onIslandTap() }
    }

    private val thumbPrimaryBtn = TextView(context).apply {
        text = "🎙"
        contentDescription = "语音输入"
        setTextColor(Color.WHITE)
        textSize = 15f
        gravity = Gravity.CENTER
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onThumbPrimaryTap()
        }
    }
    private val thumbDivider = View(context).apply {
        setBackgroundColor(0x2EFFFFFF)
    }
    private val thumbSecondaryBtn = TextView(context).apply {
        text = "⌨"
        contentDescription = "文本输入"
        setTextColor(0xFFD3E3FA.toInt())
        textSize = 14f
        gravity = Gravity.CENTER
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
                arbiterProvider().onOwnOverlayTouchDown(ev.downTime)
                dragStartRawY = ev.rawY
                val screenH = context.resources.displayMetrics.heightPixels.coerceAtLeast(800)
                dragStartY = (screenH * currentThumbYRatio).toInt()
                draggingThumb = false
            } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val dy = ev.rawY - dragStartRawY
                if (abs(dy) > 10 * dp) {
                    draggingThumb = true
                    val screenH = context.resources.displayMetrics.heightPixels.coerceAtLeast(800)
                    val newY = (dragStartY + dy.toInt()).coerceIn((screenH * 0.18f).toInt(), (screenH * 0.82f).toInt())
                    currentThumbYRatio = newY.toFloat() / screenH.toFloat()
                    updateThumbPositionOnly()
                    return true
                }
            } else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (draggingThumb) {
                    draggingThumb = false
                    onThumbDragEnd(currentThumbYRatio)
                    return true
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        elevation = 8f * dp
        setPadding((3 * dp).toInt(), (6 * dp).toInt(), (3 * dp).toInt(), (6 * dp).toInt())
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xEB182A4F.toInt(), 0xF00C162C.toInt())
        ).apply {
            cornerRadius = 21f * dp
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x5966D7FF)
        }
        addView(thumbPrimaryBtn, LinearLayout.LayoutParams((36 * dp).toInt(), (40 * dp).toInt()))
        addView(thumbDivider, LinearLayout.LayoutParams((20 * dp).toInt(), (1 * dp).toInt().coerceAtLeast(1)))
        addView(thumbSecondaryBtn, LinearLayout.LayoutParams((36 * dp).toInt(), (40 * dp).toInt()))
    }

    private fun updateThumbPositionOnly() {
        val screenH = context.resources.displayMetrics.heightPixels.coerceAtLeast(800)
        val thumbLp = buildThumbLp(screenH, lastThumbSide, currentThumbYRatio)
        host.attachOrUpdate(OverlayWindowHost.Layer.L2B_THUMB, thumbRoot, thumbLp, preferA11yOverlay = false)
    }

    private fun buildThumbLp(screenH: Int, thumbSide: String, yRatio: Float): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            (42 * dp).toInt(),
            (94 * dp).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (thumbSide.equals("LEFT", ignoreCase = true)) Gravity.START else Gravity.END
            x = (6 * dp).toInt()
            y = (screenH * yRatio.coerceIn(0.18f, 0.82f)).toInt()
        }

    fun attachOrUpdate(
        snapshot: OverlayUiSnapshot,
        topInsetPx: Int = (36 * dp).toInt(),
        offsetXPx: Int = 0,
        offsetYPx: Int = 0,
        thumbSide: String = "RIGHT",
        thumbYRatio: Float = 0.65f
    ) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                attachOrUpdate(snapshot, topInsetPx, offsetXPx, offsetYPx, thumbSide, thumbYRatio)
            }
            return
        }
        lastThumbSide = thumbSide
        if (!draggingThumb) currentThumbYRatio = thumbYRatio

        val (dotColor, strokeColor) = when (snapshot.mode) {
            OverlayMode.LISTENING -> OpenskyTokens.INT_ICE to 0x8866D7FF.toInt()
            OverlayMode.THINKING, OverlayMode.ACTING -> 0xFF7C6BFF.toInt() to 0x887C6BFF.toInt()
            OverlayMode.CLARIFY, OverlayMode.APPROVAL -> OpenskyTokens.INT_WARN to 0x99FFC861.toInt()
            OverlayMode.HUMAN_YIELDED -> OpenskyTokens.INT_OK to 0x994FE0B0.toInt()
            OverlayMode.IDLE -> OpenskyTokens.INT_SKY to 0x5566D7FF
        }
        if (lastIslandDotColor != dotColor) {
            lastIslandDotColor = dotColor
            islandDotDrawable.setColor(dotColor)
        }
        (islandRoot.background as? GradientDrawable)?.setStroke((1 * dp).toInt().coerceAtLeast(1), strokeColor)
        (thumbRoot.background as? GradientDrawable)?.setStroke((1 * dp).toInt().coerceAtLeast(1), strokeColor)

        val isActiveMode = snapshot.mode == OverlayMode.LISTENING ||
            snapshot.mode == OverlayMode.THINKING ||
            snapshot.mode == OverlayMode.ACTING
        if (isActiveMode) {
            if (pulseAnim == null) {
                pulseAnim = ObjectAnimator.ofFloat(islandDot, View.ALPHA, 1f, 0.35f, 1f).apply {
                    duration = 1_100L
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            pulseAnim?.cancel()
            pulseAnim = null
            islandDot.alpha = 1f
        }

        val shrinkToDot = snapshot.systemIslandPromoted &&
            (snapshot.mode == OverlayMode.THINKING || snapshot.mode == OverlayMode.ACTING)
        if (shrinkToDot) {
            islandText.visibility = View.GONE
            islandStepPill.visibility = View.GONE
            islandRoot.setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
        } else {
            islandText.visibility = View.VISIBLE
            islandRoot.setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            islandText.text = when {
                snapshot.mode == OverlayMode.HUMAN_YIELDED -> "已让权 · 点此恢复"
                snapshot.statusText.isNotBlank() -> snapshot.statusText.take(20)
                else -> "浮光"
            }
            if ((snapshot.mode == OverlayMode.ACTING || snapshot.mode == OverlayMode.THINKING) &&
                snapshot.stepIndex > 0 && snapshot.totalSteps > 0
            ) {
                islandStepPill.text = "${snapshot.stepIndex}/${snapshot.totalSteps}"
                islandStepPill.visibility = View.VISIBLE
            } else {
                islandStepPill.visibility = View.GONE
            }
        }

        val islandLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = offsetXPx
            y = topInsetPx + offsetYPx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        host.attachOrUpdate(OverlayWindowHost.Layer.L2A_ISLAND, islandRoot, islandLp, preferA11yOverlay = false)

        // Update L2B dual-action icons based on mode
        when (snapshot.mode) {
            OverlayMode.THINKING, OverlayMode.ACTING -> {
                thumbPrimaryBtn.text = "⏸"
                thumbPrimaryBtn.setTextColor(OpenskyTokens.INT_WARN)
                thumbSecondaryBtn.text = "■"
                thumbSecondaryBtn.setTextColor(OpenskyTokens.INT_STOP)
            }
            OverlayMode.HUMAN_YIELDED -> {
                thumbPrimaryBtn.text = "▶"
                thumbPrimaryBtn.setTextColor(OpenskyTokens.INT_OK)
                thumbSecondaryBtn.text = "✕"
                thumbSecondaryBtn.setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
            }
            OverlayMode.LISTENING -> {
                thumbPrimaryBtn.text = "⏹"
                thumbPrimaryBtn.setTextColor(OpenskyTokens.INT_ICE)
                thumbSecondaryBtn.text = "✕"
                thumbSecondaryBtn.setTextColor(OpenskyTokens.INT_STOP)
            }
            else -> {
                thumbPrimaryBtn.text = "🎙"
                thumbPrimaryBtn.setTextColor(Color.WHITE)
                thumbSecondaryBtn.text = "⌨"
                thumbSecondaryBtn.setTextColor(OpenskyTokens.INT_ICE)
            }
        }

        val screenH = context.resources.displayMetrics.heightPixels.coerceAtLeast(800)
        host.attachOrUpdate(
            OverlayWindowHost.Layer.L2B_THUMB,
            thumbRoot,
            buildThumbLp(screenH, thumbSide, currentThumbYRatio),
            preferA11yOverlay = false
        )
    }

    fun removeAll() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { removeAll() }
            return
        }
        pulseAnim?.cancel()
        pulseAnim = null
        host.removeLayer(OverlayWindowHost.Layer.L2A_ISLAND)
        host.removeLayer(OverlayWindowHost.Layer.L2B_THUMB)
    }
}
