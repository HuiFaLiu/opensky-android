package app.opensky.android.overlay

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
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import app.opensky.android.ui.OpenskyTokens
import app.opensky.core.ActionValidator
import app.opensky.core.NormalizedControl
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

/**
 * Layer 1: Full-screen non-touchable ambient canvas overlay (v3.9.0 Skydive-aligned edition).
 * Renders:
 *  1) Optional restrained Apple-style ambient edge glow during agent execution
 *  2) Set-of-Marks (SoM) control badges
 *  3) Skydive-style AI Target Reticle (4 contracting corner L-brackets + center lock dot + shock ring)
 *  4) Smooth gliding AI Cursor pointer anchored at its exact tip (auto-fades after 1.6s idle)
 *  5) Batch step sequence badge (`1`, `2`, `3`) & target label chip (520ms clean fade)
 *  6) Swipe trajectory trail for drag/swipe verification
 *
 * Uses `getLocationOnScreen` + `maximumWindowMetrics` so visual coordinates align 1:1 with
 * `AccessibilityService.dispatchGesture` physical screen pixels even on first frame or fallback windows.
 */
class AmbientCanvasLayer(
    private val context: Context,
    private val host: OverlayWindowHost,
    private val preferA11yOverlay: () -> Boolean = { true }
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleEpoch = AtomicLong(0L)
    private val canvasView = AmbientCanvasView(context)

    private fun runOnMain(block: () -> Unit) {
        val epoch = lifecycleEpoch.get()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (lifecycleEpoch.get() == epoch) block()
        } else {
            mainHandler.post {
                if (lifecycleEpoch.get() == epoch) block()
            }
        }
    }

    fun show(mood: GlowMood = GlowMood.WORKING, glowEnabled: Boolean = true) = runOnMain {
        canvasView.setGlowState(mood, glowEnabled)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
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
        canvasView.applyTheme(OpenskyTokens.resolveOverlayPalette(context).isDark)
        host.attachOrUpdate(OverlayWindowHost.Layer.L1_AMBIENT, canvasView, lp, preferA11yOverlay = preferA11yOverlay())
    }

    fun setNumberBadges(controls: List<NormalizedControl>) = runOnMain {
        canvasView.controls = controls
        if (controls.isNotEmpty() && !host.isAttached(OverlayWindowHost.Layer.L1_AMBIENT)) show(glowEnabled = false)
        canvasView.invalidate()
    }

    fun showPointerRing(nx: Int, ny: Int) = showActionFeedback(nx, ny, label = null, batchIndex = null)

    fun showActionFeedback(nx: Int, ny: Int, label: String? = null, batchIndex: Int? = null) = runOnMain {
        if (!host.isAttached(OverlayWindowHost.Layer.L1_AMBIENT)) show(glowEnabled = false)
        canvasView.triggerActionFeedback(nx, ny, label, batchIndex)
    }

    fun showSwipeFeedback(x1: Int, y1: Int, x2: Int, y2: Int) = runOnMain {
        if (!host.isAttached(OverlayWindowHost.Layer.L1_AMBIENT)) show(glowEnabled = false)
        canvasView.triggerSwipeFeedback(x1, y1, x2, y2)
    }

    fun showVisualLabel(text: String, nx: Int, ny: Int) = runOnMain {
        canvasView.setVisualLabel(text, nx, ny)
        if (!host.isAttached(OverlayWindowHost.Layer.L1_AMBIENT)) show(glowEnabled = false)
        canvasView.invalidate()
    }

    fun clearAnnotations() = runOnMain {
        canvasView.controls = emptyList()
        canvasView.clearPointerAndLabel()
        canvasView.invalidate()
    }

    fun onConfigurationChanged(config: android.content.res.Configuration = context.resources.configuration) {
        runOnMain {
            canvasView.applyTheme(OpenskyTokens.resolveOverlayPalette(context, config).isDark)
            canvasView.refreshDisplayMetrics()
            canvasView.requestLayout()
            canvasView.invalidate()
        }
    }

    fun hide() {
        val epoch = lifecycleEpoch.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        val doHide = {
            if (lifecycleEpoch.get() == epoch) {
                canvasView.stopAnimations()
                canvasView.controls = emptyList()
                canvasView.clearPointerAndLabel()
                host.removeLayer(OverlayWindowHost.Layer.L1_AMBIENT)
            }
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

        private var labelText: String? = null
        private var labelNx: Int = 500
        private var labelNy: Int = 500
        private var labelExpireAtMs: Long = 0L

        private var auroraPhaseDeg: Float = 0f
        private var auroraAnimator: ValueAnimator? = null
        private var feedbackAnimator: ValueAnimator? = null

        private val shaderMatrix = Matrix()
        private var cachedSweep: SweepGradient? = null
        private var cachedMood: GlowMood? = null
        private var cachedW = 0
        private var cachedH = 0
        private val frameRect = RectF()
        private val scratchRect = RectF()
        private val cursorPath = Path()
        private val viewOrigin = IntArray(2)

        // Smooth gliding AI Cursor state (normalized 0..1000 coords — rotation invariant)
        private var cursorVisible: Boolean = false
        private var cursorStartNx: Float = 500f
        private var cursorStartNy: Float = 500f
        private var cursorTargetNx: Float = 500f
        private var cursorTargetNy: Float = 500f
        private var cursorMoveStartMs: Long = 0L
        private var cursorLastActiveMs: Long = 0L

        private data class ActionFeedbackEvent(
            val nx: Int,
            val ny: Int,
            val startedAtMs: Long,
            val durationMs: Long = 520L,
            val label: String? = null,
            val batchIndex: Int? = null
        )

        private data class SwipeTrailEvent(
            val x1: Int,
            val y1: Int,
            val x2: Int,
            val y2: Int,
            val startedAtMs: Long,
            val durationMs: Long = 560L
        )

        private val activeEvents = ArrayList<ActionFeedbackEvent>()
        private val activeSwipes = ArrayList<SwipeTrailEvent>()
        private val indexLabels = Array(64) { it.toString() }
        private val scratchPt = FloatArray(2)
        private val reducedMotionHandler = Handler(Looper.getMainLooper())
        private var reducedMotionCleanupRunnable: Runnable? = null
        private var cachedScreenW = 0
        private var cachedScreenH = 0
        private var isDarkPalette = true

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
            textSize = 11f * dp
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF66D7FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val reticleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val rippleOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF66D7FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * dp
        }
        private val rippleInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44268BFF
            style = Paint.Style.FILL
        }
        private val swipeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF66D7FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 4.5f * dp
            strokeCap = Paint.Cap.ROUND
        }
        private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF00E1A33.toInt()
            style = Paint.Style.FILL
        }
        private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF66D7FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * dp
            strokeJoin = Paint.Join.ROUND
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        fun applyTheme(isDark: Boolean) {
            if (isDarkPalette == isDark && cachedSweep != null) return
            isDarkPalette = isDark
            cachedSweep = null
            if (isDark) {
                badgeFillPaint.color = 0xEB0E1A33.toInt()
                badgeStrokePaint.color = 0xCC66D7FF.toInt()
                reticlePaint.color = 0xFF66D7FF.toInt()
                reticleDotPaint.color = Color.WHITE
                rippleOuterPaint.color = 0xFF66D7FF.toInt()
                rippleInnerPaint.color = 0x44268BFF
                swipeLinePaint.color = 0xFF66D7FF.toInt()
                cursorFillPaint.color = 0xF00E1A33.toInt()
                cursorStrokePaint.color = 0xFF66D7FF.toInt()
            } else {
                badgeFillPaint.color = 0xF00E1A33.toInt()
                badgeStrokePaint.color = 0xFF0062CC.toInt()
                reticlePaint.color = 0xFF0062CC.toInt()
                reticleDotPaint.color = 0xFF0E1A33.toInt()
                rippleOuterPaint.color = 0xFF0062CC.toInt()
                rippleInnerPaint.color = 0x330062CC
                swipeLinePaint.color = 0xFF0062CC.toInt()
                cursorFillPaint.color = 0xF20E1A33.toInt()
                cursorStrokePaint.color = 0xFF0062CC.toInt()
            }
        }

        fun refreshDisplayMetrics() {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.maximumWindowMetrics.bounds
                    if (b.width() > 1 && b.height() > 1) {
                        cachedScreenW = b.width()
                        cachedScreenH = b.height()
                        return
                    }
                } else {
                    val dm = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay?.getRealMetrics(dm)
                    if (dm.widthPixels > 1 && dm.heightPixels > 1) {
                        cachedScreenW = dm.widthPixels
                        cachedScreenH = dm.heightPixels
                        return
                    }
                }
            }
            cachedScreenW = width.coerceAtLeast(resources.displayMetrics.widthPixels.coerceAtLeast(1))
            cachedScreenH = height.coerceAtLeast(resources.displayMetrics.heightPixels.coerceAtLeast(1))
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            refreshDisplayMetrics()
            getLocationOnScreen(viewOrigin)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            refreshDisplayMetrics()
        }

        private fun mapToCanvasX(nx: Int, screenW: Int): Float =
            ActionValidator.toPixel(nx, screenW).toFloat() - viewOrigin[0]

        private fun mapToCanvasY(ny: Int, screenH: Int): Float =
            ActionValidator.toPixel(ny, screenH).toFloat() - viewOrigin[1]

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (isAttachedToWindow) {
                getLocationOnScreen(viewOrigin)
            }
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

        fun setVisualLabel(text: String, nx: Int, ny: Int, ttlMs: Long = 1_800L) {
            labelText = text
            labelNx = nx
            labelNy = ny
            labelExpireAtMs = SystemClock.uptimeMillis() + ttlMs
            ensureFeedbackAnimatorRunning()
            invalidate()
        }

        fun triggerActionFeedback(nx: Int, ny: Int, label: String?, batchIndex: Int?) {
            val now = SystemClock.uptimeMillis()
            while (activeEvents.size >= 4) activeEvents.removeAt(0)
            activeEvents.add(ActionFeedbackEvent(nx, ny, now, 520L, label?.take(14), batchIndex))

            val tnx = nx.coerceIn(0, 1000).toFloat()
            val tny = ny.coerceIn(0, 1000).toFloat()
            if (!cursorVisible) {
                cursorStartNx = tnx
                cursorStartNy = tny
            } else {
                val (cnx, cny) = currentCursorNormPos(now)
                cursorStartNx = cnx
                cursorStartNy = cny
            }
            cursorTargetNx = tnx
            cursorTargetNy = tny
            cursorMoveStartMs = now
            cursorLastActiveMs = now
            cursorVisible = true

            ensureFeedbackAnimatorRunning()
            invalidate()
        }

        fun triggerSwipeFeedback(x1: Int, y1: Int, x2: Int, y2: Int) {
            val now = SystemClock.uptimeMillis()
            while (activeSwipes.size >= 2) activeSwipes.removeAt(0)
            activeSwipes.add(SwipeTrailEvent(x1, y1, x2, y2, now, 560L))

            cursorStartNx = x1.coerceIn(0, 1000).toFloat()
            cursorStartNy = y1.coerceIn(0, 1000).toFloat()
            cursorTargetNx = x2.coerceIn(0, 1000).toFloat()
            cursorTargetNy = y2.coerceIn(0, 1000).toFloat()
            cursorMoveStartMs = now
            cursorLastActiveMs = now
            cursorVisible = true

            ensureFeedbackAnimatorRunning()
            invalidate()
        }

        private fun currentCursorNormPos(now: Long): Pair<Float, Float> {
            val t = ((now - cursorMoveStartMs).toFloat() / 180f).coerceIn(0f, 1f)
            // Cubic ease-out
            val inv = 1f - t
            val eased = 1f - inv * inv * inv
            return (cursorStartNx + (cursorTargetNx - cursorStartNx) * eased) to
                (cursorStartNy + (cursorTargetNy - cursorStartNy) * eased)
        }

        private fun pruneExpiredFeedback(now: Long) {
            for (i in activeEvents.lastIndex downTo 0) {
                if (now - activeEvents[i].startedAtMs >= activeEvents[i].durationMs) activeEvents.removeAt(i)
            }
            for (i in activeSwipes.lastIndex downTo 0) {
                if (now - activeSwipes[i].startedAtMs >= activeSwipes[i].durationMs) activeSwipes.removeAt(i)
            }
            if (labelText != null && labelExpireAtMs > 0L && now >= labelExpireAtMs) {
                labelText = null
                labelExpireAtMs = 0L
            }
            if (cursorVisible && now - cursorLastActiveMs >= 1_650L) {
                cursorVisible = false
            }
        }

        private fun ensureFeedbackAnimatorRunning() {
            if (OverlayMotion.isReducedMotion(context)) {
                feedbackAnimator?.cancel()
                feedbackAnimator = null
                reducedMotionCleanupRunnable?.let { reducedMotionHandler.removeCallbacks(it) }
                val r = Runnable {
                    pruneExpiredFeedback(SystemClock.uptimeMillis())
                    invalidate()
                }
                reducedMotionCleanupRunnable = r
                reducedMotionHandler.postDelayed(r, 1_700L)
                return
            }
            if (feedbackAnimator?.isRunning == true) return
            feedbackAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1_000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val now = SystemClock.uptimeMillis()
                    pruneExpiredFeedback(now)
                    if (activeEvents.isEmpty() && activeSwipes.isEmpty() && !cursorVisible && labelText == null) {
                        cancel()
                        feedbackAnimator = null
                    }
                    invalidate()
                }
                start()
            }
        }

        fun clearPointerAndLabel() {
            feedbackAnimator?.cancel()
            feedbackAnimator = null
            reducedMotionCleanupRunnable?.let { reducedMotionHandler.removeCallbacks(it) }
            reducedMotionCleanupRunnable = null
            activeEvents.clear()
            activeSwipes.clear()
            cursorVisible = false
            labelText = null
            labelExpireAtMs = 0L
        }

        fun stopAnimations() {
            auroraAnimator?.cancel()
            auroraAnimator = null
            feedbackAnimator?.cancel()
            feedbackAnimator = null
            reducedMotionCleanupRunnable?.let { reducedMotionHandler.removeCallbacks(it) }
            reducedMotionCleanupRunnable = null
            glowEnabled = false
        }

        private fun startAuroraAnimator() {
            if (OverlayMotion.isReducedMotion(context)) {
                auroraAnimator?.cancel()
                auroraAnimator = null
                auroraPhaseDeg = 0f
                invalidate()
                return
            }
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
            GlowMood.WORKING -> if (isDarkPalette) intArrayOf(
                0xFF4DA3FF.toInt(), 0xFFE5E5EA.toInt(), 0xFF4DA3FF.toInt()
            ) else intArrayOf(
                0xFF0062CC.toInt(), 0xFF5B4CE6.toInt(), 0xFF0062CC.toInt()
            )
            GlowMood.THINKING -> if (isDarkPalette) intArrayOf(
                0xFFF5F5F7.toInt(), 0xFF4DA3FF.toInt(), 0xFFF5F5F7.toInt()
            ) else intArrayOf(
                0xFF5B4CE6.toInt(), 0xFF0062CC.toInt(), 0xFF5B4CE6.toInt()
            )
            GlowMood.WAITING_CONFIRM -> if (isDarkPalette) intArrayOf(
                0xFFFFD60A.toInt(), 0xFFFF9F0A.toInt(), 0xFFFFD60A.toInt()
            ) else intArrayOf(
                0xFF8F6200.toInt(), 0xFFC27800.toInt(), 0xFF8F6200.toInt()
            )
            GlowMood.SUCCESS -> if (isDarkPalette) intArrayOf(
                0xFF30D158.toInt(), 0xFFE5E5EA.toInt(), 0xFF30D158.toInt()
            ) else intArrayOf(
                0xFF1E7634.toInt(), 0xFF0062CC.toInt(), 0xFF1E7634.toInt()
            )
            GlowMood.ERROR -> if (isDarkPalette) intArrayOf(
                0xFFFF453A.toInt(), 0xFFFF6961.toInt(), 0xFFFF453A.toInt()
            ) else intArrayOf(
                0xFFC40014.toInt(), 0xFFE03A3E.toInt(), 0xFFC40014.toInt()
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

        private fun drawTargetReticle(canvas: Canvas, px: Float, py: Float, prog: Float) {
            val lockPhase = (prog / 0.25f).coerceIn(0f, 1f)
            val lockEase = 1f - (1f - lockPhase) * (1f - lockPhase)
            val fadePhase = ((prog - 0.25f) / 0.75f).coerceIn(0f, 1f)
            val alpha = ((1f - fadePhase) * (1f - fadePhase) * 245f).toInt().coerceIn(0, 255)

            // 1. Soft expanding shock ring
            val shockEase = 1f - (1f - prog) * (1f - prog)
            val invProg = 1f - prog
            val easeOutAlpha = invProg * invProg
            rippleOuterPaint.alpha = (easeOutAlpha * 190f).toInt().coerceIn(0, 255)
            rippleInnerPaint.alpha = (easeOutAlpha * 90f).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, py, (6f + 8f * shockEase) * dp, rippleInnerPaint)
            canvas.drawCircle(px, py, (12f + 22f * shockEase) * dp, rippleOuterPaint)

            // 2. 4-corner contracting L-bracket reticle (24dp -> 13dp)
            val half = (24f - 11f * lockEase) * dp
            val arm = 6.5f * dp
            reticlePaint.alpha = alpha
            // Top-left
            canvas.drawLine(px - half, py - half + arm, px - half, py - half, reticlePaint)
            canvas.drawLine(px - half, py - half, px - half + arm, py - half, reticlePaint)
            // Top-right
            canvas.drawLine(px + half - arm, py - half, px + half, py - half, reticlePaint)
            canvas.drawLine(px + half, py - half, px + half, py - half + arm, reticlePaint)
            // Bottom-left
            canvas.drawLine(px - half, py + half - arm, px - half, py + half, reticlePaint)
            canvas.drawLine(px - half, py + half, px - half + arm, py + half, reticlePaint)
            // Bottom-right
            canvas.drawLine(px + half - arm, py + half, px + half, py + half, reticlePaint)
            canvas.drawLine(px + half, py + half, px + half, py + half - arm, reticlePaint)

            // 3. Crisp 2.4dp center lock dot
            reticleDotPaint.alpha = alpha
            canvas.drawCircle(px, py, 2.4f * dp, reticleDotPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (cachedScreenW <= 1 || cachedScreenH <= 1) refreshDisplayMetrics()
            val screenW = cachedScreenW.coerceAtLeast(1)
            val screenH = cachedScreenH.coerceAtLeast(1)
            val w = if (width > 1) width else screenW
            val h = if (height > 1) height else screenH

            if (glowEnabled) {
                val sg = ensureSweep(w, h)
                shaderMatrix.reset()
                shaderMatrix.setRotate(auroraPhaseDeg, w / 2f, h / 2f)
                sg.setLocalMatrix(shaderMatrix)
                glowPaint.shader = sg

                val breathe = 0.78f + 0.22f * sin(auroraPhaseDeg * PI / 180.0).toFloat()
                val corner = 28f * dp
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

            // SoM number badges
            badgeFillPaint.alpha = 235
            badgeStrokePaint.alpha = 204
            badgeTextPaint.alpha = 255
            controls.forEachIndexed { idx, c ->
                val rawPx = mapToCanvasX(c.centerX, screenW)
                val rawPy = mapToCanvasY(c.centerY, screenH)
                val px = rawPx.coerceIn(14f * dp, w - 14f * dp)
                val py = rawPy.coerceIn(14f * dp, h - 14f * dp)
                val r = 11.5f * dp
                canvas.drawCircle(px, py, r, badgeFillPaint)
                canvas.drawCircle(px, py, r, badgeStrokePaint)
                val idxText = if (idx + 1 < indexLabels.size) indexLabels[idx + 1] else (idx + 1).toString()
                canvas.drawText(idxText, px, py + 4f * dp, badgeTextPaint)
            }

            val now = SystemClock.uptimeMillis()

            // Swipe trails
            if (activeSwipes.isNotEmpty()) {
                for (swEv in activeSwipes) {
                    val prog = ((now - swEv.startedAtMs).toFloat() / swEv.durationMs).coerceIn(0f, 1f)
                    if (prog >= 1f) continue
                    val sx1 = mapToCanvasX(swEv.x1, screenW)
                    val sy1 = mapToCanvasY(swEv.y1, screenH)
                    val sx2 = mapToCanvasX(swEv.x2, screenW)
                    val sy2 = mapToCanvasY(swEv.y2, screenH)
                    val inv = 1f - prog
                    val alpha = (inv * inv * 210f).toInt().coerceIn(0, 255)
                    swipeLinePaint.alpha = alpha
                    canvas.drawLine(sx1, sy1, sx2, sy2, swipeLinePaint)
                    reticleDotPaint.alpha = alpha
                    canvas.drawCircle(sx2, sy2, 4.5f * dp, reticleDotPaint)
                }
            }

            // Skydive-style Action Reticles + Batch Step Badges + Target Label Chips
            if (activeEvents.isNotEmpty()) {
                for (ev in activeEvents) {
                    val prog = ((now - ev.startedAtMs).toFloat() / ev.durationMs).coerceIn(0f, 1f)
                    if (prog >= 1f) continue
                    val px = mapToCanvasX(ev.nx, screenW)
                    val py = mapToCanvasY(ev.ny, screenH)
                    drawTargetReticle(canvas, px, py, prog)

                    val fadePhase = ((prog - 0.25f) / 0.75f).coerceIn(0f, 1f)
                    val elemAlpha = ((1f - fadePhase) * (1f - fadePhase) * 245f).toInt().coerceIn(0, 255)

                    // Optional Batch Step Badge (1, 2, 3...)
                    ev.batchIndex?.let { bIdx ->
                        val bx = (px + 18f * dp).coerceIn(14f * dp, w - 14f * dp)
                        val by = (py - 18f * dp).coerceIn(14f * dp, h - 14f * dp)
                        val br = 8.5f * dp
                        badgeFillPaint.alpha = elemAlpha
                        badgeStrokePaint.alpha = elemAlpha
                        badgeTextPaint.alpha = elemAlpha
                        canvas.drawCircle(bx, by, br, badgeFillPaint)
                        canvas.drawCircle(bx, by, br, badgeStrokePaint)
                        val bText = if (bIdx in indexLabels.indices) indexLabels[bIdx] else bIdx.toString()
                        canvas.drawText(bText, bx, by + 3.6f * dp, badgeTextPaint)
                    }

                    // Target Label Chip (positioned above tap, flipped below near top Dynamic Island)
                    val lbl = ev.label
                    if (!lbl.isNullOrBlank()) {
                        val tw = badgeTextPaint.measureText(lbl) + 18f * dp
                        val chipH = 22f * dp
                        val cx = px.coerceIn(tw / 2f + 8f * dp, (w - tw / 2f - 8f * dp).coerceAtLeast(tw / 2f + 8f * dp))
                        val cy = if (py < 96f * dp) py + 30f * dp else py - 30f * dp
                        scratchRect.set(cx - tw / 2f, cy - chipH / 2f, cx + tw / 2f, cy + chipH / 2f)
                        badgeFillPaint.alpha = (elemAlpha * 0.92f).toInt()
                        badgeStrokePaint.alpha = elemAlpha
                        badgeTextPaint.alpha = elemAlpha
                        canvas.drawRoundRect(scratchRect, chipH / 2f, chipH / 2f, badgeFillPaint)
                        canvas.drawRoundRect(scratchRect, chipH / 2f, chipH / 2f, badgeStrokePaint)
                        canvas.drawText(lbl, cx, cy + 3.8f * dp, badgeTextPaint)
                    }
                }
            }

            // Smooth gliding AI Cursor (tip anchored at exact physical coordinate)
            if (cursorVisible) {
                val idleMs = now - cursorLastActiveMs
                val cursorFade = if (idleMs > 1_200L) {
                    val lin = (1f - (idleMs - 1_200f) / 450f).coerceIn(0f, 1f)
                    lin * lin
                } else 1f
                if (cursorFade > 0.01f) {
                    val (cnx, cny) = currentCursorNormPos(now)
                    val cx = (cnx / 1000f) * (screenW - 1) - viewOrigin[0]
                    val cy = (cny / 1000f) * (screenH - 1) - viewOrigin[1]
                    cursorPath.reset()
                    cursorPath.moveTo(cx, cy)
                    cursorPath.lineTo(cx, cy + 16f * dp)
                    cursorPath.lineTo(cx + 4.8f * dp, cy + 12.2f * dp)
                    cursorPath.lineTo(cx + 11.5f * dp, cy + 12.2f * dp)
                    cursorPath.close()
                    cursorFillPaint.alpha = (cursorFade * 238f).toInt()
                    cursorStrokePaint.alpha = (cursorFade * 255f).toInt()
                    canvas.drawPath(cursorPath, cursorFillPaint)
                    canvas.drawPath(cursorPath, cursorStrokePaint)
                }
            }

            // Static / TTL Visual Label
            val lbl = labelText
            if (!lbl.isNullOrBlank()) {
                badgeFillPaint.alpha = 235
                badgeStrokePaint.alpha = 204
                badgeTextPaint.alpha = 255
                val rawLx = mapToCanvasX(labelNx, screenW)
                val rawLy = mapToCanvasY(labelNy, screenH)
                val tw = badgeTextPaint.measureText(lbl) + 24f * dp
                val lx = rawLx.coerceIn(tw / 2f + 8f * dp, (w - tw / 2f - 8f * dp).coerceAtLeast(tw / 2f + 8f * dp))
                val ly = rawLy.coerceIn(36f * dp, h - 36f * dp)
                scratchRect.set(lx - tw / 2f, ly - 15f * dp, lx + tw / 2f, ly + 15f * dp)
                canvas.drawRoundRect(scratchRect, 15f * dp, 15f * dp, badgeFillPaint)
                canvas.drawRoundRect(scratchRect, 15f * dp, 15f * dp, badgeStrokePaint)
                canvas.drawText(lbl, lx, ly + 4f * dp, badgeTextPaint)
            }
        }

        override fun onDetachedFromWindow() {
            stopAnimations()
            super.onDetachedFromWindow()
        }
    }
}
