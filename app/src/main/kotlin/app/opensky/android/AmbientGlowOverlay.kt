package app.opensky.android

import android.animation.ValueAnimator
import android.content.Context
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
 * Full-screen outer-edge ambient glow overlay ("手机最外圈氛围光") — v2.6.0 GPU-friendly edition.
 *
 * - Replaces heavy full-screen BlurMaskFilter with 4 concentric alpha-layered strokes for smooth GPU rendering.
 * - Supports semantic GlowMood palettes (WORKING / WAITING_CONFIRM / SUCCESS / ERROR).
 * - 100% touch pass-through & instant capture-hide (0 animation delay) so 0 ghost frames leak into screenshots.
 */
class AmbientGlowOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {
    enum class GlowMood { WORKING, WAITING_CONFIRM, SUCCESS, ERROR }

    private var glowView: EdgeGlowView? = null
    private var attached = false
    private var activeRequested = false
    private var tempHiddenForCapture = false

    fun isVisibleForCapture(): Boolean = attached && activeRequested && glowView?.visibility == View.VISIBLE

    fun show(mood: GlowMood = GlowMood.WORKING) {
        activeRequested = true
        ensureAttached()
        val view = glowView ?: return
        view.setMood(mood)
        if (!tempHiddenForCapture) {
            view.animate().cancel()
            if (view.visibility == View.VISIBLE && view.alpha >= 0.9f) {
                view.alpha = 1f
                view.startFlow()
            } else {
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.startFlow()
                view.animate().alpha(1f).setDuration(180L).start()
            }
        }
    }

    fun hide() {
        activeRequested = false
        val view = glowView ?: return
        view.animate().cancel()
        view.stopFlow()
        view.visibility = View.GONE
    }

    fun setTemporarilyHiddenForCapture(hidden: Boolean) {
        tempHiddenForCapture = hidden
        val view = glowView ?: return
        view.animate().cancel()
        if (hidden) {
            view.pauseFlow()
            view.visibility = View.INVISIBLE
        } else if (activeRequested) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
            view.startFlow()
        }
    }

    fun destroy() {
        activeRequested = false
        val view = glowView ?: return
        view.animate().cancel()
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
        private var currentMood = GlowMood.WORKING

        private val workingColors = intArrayOf(
            Color.parseColor("#38BDF8"),
            Color.parseColor("#818CF8"),
            Color.parseColor("#C084FC"),
            Color.parseColor("#F472B6"),
            Color.parseColor("#60A5FA"),
            Color.parseColor("#2DD4BF"),
            Color.parseColor("#38BDF8")
        )
        private val confirmColors = intArrayOf(
            Color.parseColor("#FFC861"),
            Color.parseColor("#66D7FF"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#38BDF8"),
            Color.parseColor("#FFC861")
        )
        private val successColors = intArrayOf(
            Color.parseColor("#4FE0B0"),
            Color.parseColor("#2DD4BF"),
            Color.parseColor("#38BDF8"),
            Color.parseColor("#4FE0B0")
        )
        private val errorColors = intArrayOf(
            Color.parseColor("#FF8D85"),
            Color.parseColor("#F43F5E"),
            Color.parseColor("#FB923C"),
            Color.parseColor("#FF8D85")
        )

        // 4 concentric alpha-layered strokes — smooth hardware-accelerated rendering without BlurMaskFilter overhead
        private val layerSpecs = listOf(
            Pair(22f * density, 28),
            Pair(13f * density, 62),
            Pair(6.5f * density, 128),
            Pair(2.4f * density, 235)
        )
        private val layerPaints = layerSpecs.map { (sw, _) ->
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = sw
            }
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

        fun setMood(mood: GlowMood) {
            if (currentMood == mood && sweepShader != null) return
            currentMood = mood
            if (width > 0 && height > 0) {
                rebuildShader(width, height)
                invalidate()
            }
        }

        private fun activeColors(): IntArray = when (currentMood) {
            GlowMood.WORKING -> workingColors
            GlowMood.WAITING_CONFIRM -> confirmColors
            GlowMood.SUCCESS -> successColors
            GlowMood.ERROR -> errorColors
        }

        private fun rebuildShader(w: Int, h: Int) {
            val shader = SweepGradient(w / 2f, h / 2f, activeColors(), null)
            sweepShader = shader
            layerPaints.forEach { it.shader = shader }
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
            rebuildShader(w, h)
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
            if (width <= 0 || height <= 0) return

            gradientMatrix.setRotate(phaseDeg, width / 2f, height / 2f)
            shader.setLocalMatrix(gradientMatrix)

            val breath = 0.80f + 0.20f * sin(pulsePhase.toDouble()).toFloat()
            layerPaints.forEachIndexed { idx, paint ->
                val baseAlpha = layerSpecs[idx].second
                paint.alpha = (baseAlpha * breath).toInt().coerceIn(0, 255)
                canvas.drawPath(borderPath, paint)
            }
        }
    }
}
