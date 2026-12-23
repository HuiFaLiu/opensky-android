package app.opensky.android.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.os.Build
import android.os.Handler
import java.util.concurrent.atomic.AtomicInteger
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import app.opensky.core.ActionValidator
import app.opensky.core.NormalizedControl
import kotlin.math.PI
import kotlin.math.sin

/**
 * Layer 1 (L1) Ambient Aurora Canvas Layer (v3.0 polished).
 *
 * - Smooth rotating SweepGradient aurora edge glow (multi-layer feathered halo, GPU-accelerated).
 * - Animated 480ms expanding/fading twin tap ripple ring (auto-clears after completion).
 * - Crisp SoM number pills & floating visual callout labels.
 * - Prefers `TYPE_ACCESSIBILITY_OVERLAY` when AccessibilityService is bound (exempt from Android 12+
 *   untrusted-touch blocking); fallback `TYPE_APPLICATION_OVERLAY` caps `lp.alpha <= 0.78f`.
 */
class AmbientCanvasLayer(
    private val context: Context,
    private val host: OverlayWindowHost,
    private val hasA11yOverlay: () -> Boolean
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleEpoch = AtomicInteger(0)
    private val canvasView = AmbientCanvasView(context)
    @Volatile private var attached = false

    private inline fun runOnMain(crossinline block: () -> Unit) {
        val epoch = lifecycleEpoch.get()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post {
                if (lifecycleEpoch.get() == epoch) block()
            }
        }
    }

    fun show(mood: GlowMood = GlowMood.WORKING, glowEnabled: Boolean = true) = runOnMain {
        canvasView.setGlowState(mood, glowEnabled)
        val preferA11y = hasA11yOverlay()
        val winType = if (preferA11y) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = if (preferA11y) 1.0f else host.maxObscuringOpacity()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        host.attachOrUpdate(OverlayWindowHost.Layer.L1_AMBIENT, canvasView, lp, preferA11yOverlay = preferA11y)
        attached = true
    }

    fun setNumberBadges(controls: List<NormalizedControl>) = runOnMain {
        canvasView.controls = controls
        if (controls.isNotEmpty() && !attached) show(glowEnabled = false)
        canvasView.invalidate()
    }

    fun showPointerRing(nx: Int, ny: Int) = runOnMain {
        if (!attached) show(glowEnabled = false)
        canvasView.triggerPointerRipple(nx, ny)
    }

    fun showVisualLabel(text: String, nx: Int, ny: Int) = runOnMain {
        canvasView.labelText = text
        canvasView.labelNx = nx
        canvasView.labelNy = ny
        if (!attached) show(glowEnabled = false)
        canvasView.invalidate()
    }

    fun clearAnnotations() = runOnMain {
        canvasView.controls = emptyList()
        canvasView.clearPointerAndLabel()
        canvasView.invalidate()
    }

    fun hide() {
        lifecycleEpoch.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        val doHide = {
            canvasView.stopAnimations()
            canvasView.controls = emptyList()
            canvasView.clearPointerAndLabel()
            host.removeLayer(OverlayWindowHost.Layer.L1_AMBIENT)
            attached = false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            doHide()
        } else {
            mainHandler.postAtFrontOfQueue { doHide() }
        }
    }

    private class AmbientCanvasView(context: Context) : View(context) {
        private val dp = resources.displayMetrics.density
        private var glowEnabled: Boolean = false
        private var glowMood: GlowMood = GlowMood.WORKING
        var controls: List<NormalizedControl> = emptyList()
        var labelText: String? = null
        var labelNx: Int = 500
        var labelNy: Int = 500

        private var pointerNx: Int? = null
        private var pointerNy: Int? = null
        private var rippleProgress: Float = 1f
        private var auroraPhaseDeg: Float = 0f

        private var auroraAnimator: ValueAnimator? = null
        private var rippleAnimator: ValueAnimator? = null

        private val shaderMatrix = Matrix()
        private var cachedSweep: SweepGradient? = null
        private var cachedMood: GlowMood? = null
        private var cachedW = 0
        private var cachedH = 0
        private val frameRect = RectF()

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xEB0E1A33.toInt()
            style = Paint.Style.FILL
        }
        private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCC66D7FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * dp
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11f * resources.displayMetrics.scaledDensity
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val rippleOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF66D7FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * dp
        }
        private val rippleInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x55268BFF
            style = Paint.Style.FILL
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        fun setGlowState(mood: GlowMood, enabled: Boolean) {
            glowMood = mood
            glowEnabled = enabled
            if (enabled) {
                startAuroraAnimator()
            } else {
                auroraAnimator?.cancel()
                auroraAnimator = null
            }
            invalidate()
        }

        fun triggerPointerRipple(nx: Int, ny: Int) {
            pointerNx = nx
            pointerNy = ny
            rippleAnimator?.cancel()
            rippleProgress = 0f
            rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 480L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    rippleProgress = it.animatedValue as Float
                    if (rippleProgress >= 0.99f) {
                        pointerNx = null
                        pointerNy = null
                    }
                    invalidate()
                }
                start()
            }
        }

        fun clearPointerAndLabel() {
            rippleAnimator?.cancel()
            rippleAnimator = null
            pointerNx = null
            pointerNy = null
            labelText = null
        }

        fun stopAnimations() {
            auroraAnimator?.cancel()
            auroraAnimator = null
            rippleAnimator?.cancel()
            rippleAnimator = null
            glowEnabled = false
        }

        private fun startAuroraAnimator() {
            if (auroraAnimator?.isRunning == true) return
            auroraAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 6_000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    auroraPhaseDeg = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun moodColors(mood: GlowMood): IntArray = when (mood) {
            GlowMood.WORKING -> intArrayOf(
                0xFF0A84FF.toInt(), 0xFFE5E5EA.toInt(), 0xFF0A84FF.toInt()
            )
            GlowMood.THINKING -> intArrayOf(
                0xFFF5F5F7.toInt(), 0xFF0A84FF.toInt(), 0xFFF5F5F7.toInt()
            )
            GlowMood.WAITING_CONFIRM -> intArrayOf(
                0xFFFFD60A.toInt(), 0xFFFF9F0A.toInt(), 0xFFFFD60A.toInt()
            )
            GlowMood.SUCCESS -> intArrayOf(
                0xFF30D158.toInt(), 0xFFE5E5EA.toInt(), 0xFF30D158.toInt()
            )
            GlowMood.ERROR -> intArrayOf(
                0xFFFF453A.toInt(), 0xFFFF6961.toInt(), 0xFFFF453A.toInt()
            )
        }

        private fun ensureSweep(w: Int, h: Int): SweepGradient {
            val existing = cachedSweep
            if (existing != null && cachedMood == glowMood && cachedW == w && cachedH == h) {
                return existing
            }
            val sg = SweepGradient(w / 2f, h / 2f, moodColors(glowMood), null)
            cachedSweep = sg
            cachedMood = glowMood
            cachedW = w
            cachedH = h
            return sg
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.coerceAtLeast(1)
            val h = height.coerceAtLeast(1)

            if (glowEnabled) {
                val sg = ensureSweep(w, h)
                shaderMatrix.reset()
                shaderMatrix.setRotate(auroraPhaseDeg, w / 2f, h / 2f)
                sg.setLocalMatrix(shaderMatrix)
                glowPaint.shader = sg

                val breathe = 0.78f + 0.22f * sin(auroraPhaseDeg * PI / 180.0).toFloat()
                val corner = 28f * dp
                // Restrained 2-layer soft edge halo (max 8dp outer bloom, zero per-frame allocation)
                val outerInset = 4f * dp
                glowPaint.strokeWidth = 8f * dp
                glowPaint.alpha = (36 * breathe).toInt().coerceIn(0, 255)
                frameRect.set(outerInset, outerInset, w - outerInset, h - outerInset)
                canvas.drawRoundRect(frameRect, corner, corner, glowPaint)

                val coreInset = 1.2f * dp
                glowPaint.strokeWidth = 2f * dp
                glowPaint.alpha = (165 * breathe).toInt().coerceIn(0, 255)
                frameRect.set(coreInset, coreInset, w - coreInset, h - coreInset)
                canvas.drawRoundRect(frameRect, corner, corner, glowPaint)
            }

            controls.forEachIndexed { idx, c ->
                val px = app.opensky.core.ActionValidator.toPixel(c.centerX, w).toFloat().coerceIn(14f * dp, w - 14f * dp)
                val py = app.opensky.core.ActionValidator.toPixel(c.centerY, h).toFloat().coerceIn(14f * dp, h - 14f * dp)
                val r = 11.5f * dp
                canvas.drawCircle(px, py, r, badgeFillPaint)
                canvas.drawCircle(px, py, r, badgeStrokePaint)
                canvas.drawText((idx + 1).toString(), px, py + 4f * dp, badgeTextPaint)
            }

            val pnx = pointerNx
            val pny = pointerNy
            if (pnx != null && pny != null && rippleProgress < 1f) {
                val px = ActionValidator.toPixel(pnx, w).toFloat()
                val py = ActionValidator.toPixel(pny, h).toFloat()
                val fade = (1f - rippleProgress).coerceIn(0f, 1f)
                val radiusOuter = (10f + 26f * rippleProgress) * dp
                val radiusInner = (6f + 10f * rippleProgress) * dp
                rippleOuterPaint.alpha = (fade * 240).toInt()
                rippleInnerPaint.alpha = (fade * 110).toInt()
                canvas.drawCircle(px, py, radiusInner, rippleInnerPaint)
                canvas.drawCircle(px, py, radiusOuter, rippleOuterPaint)
            }

            val lbl = labelText
            if (!lbl.isNullOrBlank()) {
                val lx = ActionValidator.toPixel(labelNx, w).toFloat().coerceIn(60f * dp, w - 60f * dp)
                val ly = ActionValidator.toPixel(labelNy, h).toFloat().coerceIn(36f * dp, h - 36f * dp)
                val tw = badgeTextPaint.measureText(lbl) + 24f * dp
                val rect = RectF(lx - tw / 2f, ly - 15f * dp, lx + tw / 2f, ly + 15f * dp)
                canvas.drawRoundRect(rect, 15f * dp, 15f * dp, badgeFillPaint)
                canvas.drawRoundRect(rect, 15f * dp, 15f * dp, badgeStrokePaint)
                canvas.drawText(lbl, lx, ly + 4f * dp, badgeTextPaint)
            }
        }

        override fun onDetachedFromWindow() {
            stopAnimations()
            super.onDetachedFromWindow()
        }
    }
}
