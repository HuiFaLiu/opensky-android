package app.opensky.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * Full-screen outer-edge ambient glow overlay ("手机最外圈氛围光") inspired by
 * Xiaomi Super XiaoAi / Apple Intelligence / Google Gemini.
 *
 * - 100% touch pass-through (FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE).
 * - Hugs exact physical screen bezel including cutout & nav bar (LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS + fitInsetsTypes = 0).
 * - Reads real hardware display corner radii via Display/WindowInsets.getRoundedCorner (API 31+).
 * - Pauses animator & hides instantly during VLM screenshot captures so 0 ghost frames leak.
 */
class AmbientGlowOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {
    private var glowView: EdgeGlowView? = null
    private var attached = false
    private var activeRequested = false
    private var tempHiddenForCapture = false

    fun isVisibleForCapture(): Boolean = attached && activeRequested && glowView?.visibility == View.VISIBLE

    fun show() {
        activeRequested = true
        ensureAttached()
        val view = glowView ?: return
        if (!tempHiddenForCapture) {
            view.visibility = View.VISIBLE
            view.startFlow()
        }
    }

    fun hide() {
        activeRequested = false
        val view = glowView ?: return
        view.stopFlow()
        view.visibility = View.GONE
    }

    fun setTemporarilyHiddenForCapture(hidden: Boolean) {
        tempHiddenForCapture = hidden
        val view = glowView ?: return
        if (hidden) {
            view.pauseFlow()
            view.visibility = View.INVISIBLE
        } else if (activeRequested) {
            view.visibility = View.VISIBLE
            view.startFlow()
        }
    }

    fun destroy() {
        activeRequested = false
        val view = glowView ?: return
        view.stopFlow()
        if (attached) {
            runCatching { windowManager.removeView(view) }
            attached = false
        }
        glowView = null
    }

    private fun ensureAttached() {
        if (attached && glowView != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) return
        val view = EdgeGlowView(context).apply {
            visibility = View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching {
            windowManager.addView(view, lp)
            glowView = view
            attached = true
        }
    }

    private class EdgeGlowView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val gradientMatrix = Matrix()
        private var sweepShader: SweepGradient? = null
        private val borderPath = Path()
        private val rect = RectF()
        private var cornerRadii = FloatArray(8) { 42f * density }
        private var phaseDeg = 0f
        private var pulsePhase = 0f

        private val colors = intArrayOf(
            Color.parseColor("#38BDF8"), // Sky Cyan
            Color.parseColor("#818CF8"), // Indigo
            Color.parseColor("#C084FC"), // Violet
            Color.parseColor("#F472B6"), // Rose Glow
            Color.parseColor("#60A5FA"), // Azure
            Color.parseColor("#2DD4BF"), // Teal Aurora
            Color.parseColor("#38BDF8")  // Seamless wrap
        )

        private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 18f * density
            maskFilter = BlurMaskFilter(14f * density, BlurMaskFilter.Blur.NORMAL)
        }

        private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7.5f * density
            maskFilter = BlurMaskFilter(5f * density, BlurMaskFilter.Blur.NORMAL)
        }

        private val crispRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
        }

        private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phaseDeg = it.animatedValue as Float
                pulsePhase = (phaseDeg / 360f) * (Math.PI * 2.0).toFloat()
                invalidate()
            }
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun startFlow() {
            if (!animator.isStarted) animator.start()
            else if (animator.isPaused) animator.resume()
        }

        fun pauseFlow() {
            if (animator.isRunning && !animator.isPaused) animator.pause()
        }

        fun stopFlow() {
            if (animator.isRunning || animator.isPaused) animator.cancel()
        }

        override fun onDetachedFromWindow() {
            stopFlow()
            super.onDetachedFromWindow()
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            updateHardwareCorners(insets)
            rebuildPath(width, height)
            return super.onApplyWindowInsets(insets)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            sweepShader = SweepGradient(w / 2f, h / 2f, colors, null)
            outerHaloPaint.shader = sweepShader
            midGlowPaint.shader = sweepShader
            crispRimPaint.shader = sweepShader
            updateHardwareCorners(rootWindowInsets)
            rebuildPath(w, h)
        }

        private fun updateHardwareCorners(insets: WindowInsets?) {
            val fallback = 42f * density
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val d = display
                fun r(pos: Int): Float {
                    val px = insets?.getRoundedCorner(pos)?.radius
                        ?: d?.getRoundedCorner(pos)?.radius
                        ?: 0
                    return if (px > 0) px.toFloat() else fallback
                }
                val tl = r(RoundedCorner.POSITION_TOP_LEFT)
                val tr = r(RoundedCorner.POSITION_TOP_RIGHT)
                val br = r(RoundedCorner.POSITION_BOTTOM_RIGHT)
                val bl = r(RoundedCorner.POSITION_BOTTOM_LEFT)
                cornerRadii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
            } else {
                cornerRadii = FloatArray(8) { fallback }
            }
        }

        private fun rebuildPath(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            val inset = 1.5f * density
            rect.set(inset, inset, w - inset, h - inset)
            borderPath.reset()
            borderPath.addRoundRect(rect, cornerRadii, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val shader = sweepShader ?: return
            gradientMatrix.setRotate(phaseDeg, width / 2f, height / 2f)
            shader.setLocalMatrix(gradientMatrix)

            val breath = 0.84f + 0.16f * sin(pulsePhase.toDouble()).toFloat()
            outerHaloPaint.alpha = (115 * breath).toInt().coerceIn(40, 160)
            midGlowPaint.alpha = (185 * breath).toInt().coerceIn(80, 220)
            crispRimPaint.alpha = (230 * breath).toInt().coerceIn(130, 255)

            canvas.drawPath(borderPath, outerHaloPaint)
            canvas.drawPath(borderPath, midGlowPaint)
            canvas.drawPath(borderPath, crispRimPaint)
        }
    }
}
