package app.opensky.android.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.animation.LinearInterpolator
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Compact hardware-accelerated live audio waveform driven by RMS/VAD amplitude.
 * Adapts gradient colors for Dark/Light WCAG contrast, uses dt-independent smoothing
 * across 60Hz/120Hz displays, and respects reduced-motion accessibility.
 */
class CompactVoiceWaveView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private var phase = 0f
    @Volatile private var targetAmp = 0.15f
    private var smoothAmp = 0.15f
    private var lastFrameMs = 0L
    private var isDarkPalette = true
    private var shouldAnimate = false
    private var animator: ValueAnimator? = null
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.5f * density
    }

    val currentAmplitude: Float get() = targetAmp

    fun applyTheme(isDark: Boolean) {
        if (isDarkPalette == isDark && paint.shader != null) return
        isDarkPalette = isDark
        rebuildShader(width)
        invalidate()
    }

    fun setLiveAmplitude(amp: Float) {
        targetAmp = amp.coerceIn(0.12f, 1.0f)
        if (shouldAnimate && animator == null && isAttachedToWindow) {
            smoothAmp = targetAmp
            postInvalidateOnAnimation()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val waveEpoch = AtomicInteger(0)

    fun startWave() {
        val epoch = waveEpoch.get()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (waveEpoch.get() == epoch) startWave() }
            return
        }
        shouldAnimate = true
        if (!isAttachedToWindow) return
        if (OverlayMotion.isReducedMotion(context)) {
            animator?.cancel()
            animator = null
            smoothAmp = targetAmp
            invalidate()
            return
        }
        if (animator?.isRunning == true) return
        lastFrameMs = SystemClock.uptimeMillis()
        animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 1_100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                val dtSec = ((now - lastFrameMs).coerceIn(0L, 50L)) / 1000f
                lastFrameMs = now
                phase = it.animatedValue as Float
                val alpha = 1f - exp(-16f * dtSec)
                smoothAmp += (targetAmp - smoothAmp) * alpha
                invalidate()
            }
            start()
        }
    }

    fun stopWave() {
        waveEpoch.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.postAtFrontOfQueue { stopWave() }
            return
        }
        shouldAnimate = false
        animator?.cancel()
        animator = null
        targetAmp = 0.15f
        smoothAmp = 0.15f
        invalidate()
    }

    private fun rebuildShader(w: Int) {
        if (w <= 0) return
        val colors = if (isDarkPalette) {
            intArrayOf(0xFF4DA3FF.toInt(), 0xFF66D7FF.toInt(), 0xFFA78BFA.toInt())
        } else {
            intArrayOf(0xFF0062CC.toInt(), 0xFF007B9E.toInt(), 0xFF5B4CE6.toInt())
        }
        paint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            colors,
            null,
            Shader.TileMode.CLAMP
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShader(w)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val midY = h / 2f
        val maxAmpPx = (h * 0.38f) * smoothAmp
        path.reset()
        val steps = 36
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = t * w
            val envelope = sin(t * PI).toFloat()
            val y = midY + sin(t * 4.5f * PI.toFloat() + phase) * maxAmpPx * envelope
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (shouldAnimate && animator == null) {
            startWave()
        }
    }

    override fun onDetachedFromWindow() {
        val resumeOnReattach = shouldAnimate
        stopWave()
        shouldAnimate = resumeOnReattach
        super.onDetachedFromWindow()
    }
}
