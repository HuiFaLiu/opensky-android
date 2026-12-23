package app.opensky.android.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Handler
import java.util.concurrent.atomic.AtomicInteger
import android.os.Looper
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Compact hardware-accelerated live audio waveform driven by RMS/VAD amplitude.
 */
class CompactVoiceWaveView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private var phase = 0f
    @Volatile private var targetAmp = 0.15f
    private var smoothAmp = 0.15f
    private var animator: ValueAnimator? = null
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.5f * density
    }

    val currentAmplitude: Float get() = targetAmp

    fun setLiveAmplitude(amp: Float) {
        targetAmp = amp.coerceIn(0.12f, 1.0f)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val waveEpoch = AtomicInteger(0)

    fun startWave() {
        val epoch = waveEpoch.get()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { if (waveEpoch.get() == epoch) startWave() }
            return
        }
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 1_100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                smoothAmp += (targetAmp - smoothAmp) * 0.28f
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
        animator?.cancel()
        animator = null
        targetAmp = 0.15f
        smoothAmp = 0.15f
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            paint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(0xFF42A5F5.toInt(), 0xFF66D7FF.toInt(), 0xFFA78BFA.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
        }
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

    override fun onDetachedFromWindow() {
        stopWave()
        super.onDetachedFromWindow()
    }
}
