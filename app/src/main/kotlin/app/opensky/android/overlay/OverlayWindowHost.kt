package app.opensky.android.overlay

import android.content.Context
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Build
import android.view.View
import android.view.WindowManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Atomic 3-Layer Overlay Window Host (L1 Ambient / L2A Top Island + L2B Thumb Handle / L3 Bottom Sheet).
 *
 * Enforces Android 12–16 & Chinese ROM invariants:
 *  - L1 fallback TYPE_APPLICATION_OVERLAY caps `lp.alpha <= min(0.78f, maximumObscuringOpacityForTouch)`.
 *  - `teardownAllForSecurityBarrier()` atomically invalidates pending attaches and removes ALL layers
 *    on the main thread (`postAtFrontOfQueue` when off-main) so `FLAG_WINDOW_IS_OBSCURED == 0`.
 *  - `withAlphaFadeForCapture()` uses `view.alpha = 0f` (NEVER `View.INVISIBLE`) so hit-testing on
 *    Stop/Pause stays live on API 30–33, and checks both view identity AND per-layer attach generation
 *    before restoring in `finally` (preventing stale restore onto a re-attached singleton view).
 *  - `withTouchPassThroughIfOverlapping()` checks ALL interactive windows (L2A+L2B+L3) and sets both
 *    `FLAG_NOT_TOUCHABLE` and `lp.alpha = 0f` during overlapping synthetic gestures.
 */
class OverlayWindowHost(
    private val context: Context,
    private val appWindowManager: WindowManager,
    private val a11yWindowManagerProvider: () -> WindowManager? = { null }
) {
    enum class Layer { L1_AMBIENT, L2A_ISLAND, L2B_THUMB, L3_SHEET }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val teardownEpoch = AtomicInteger(0)
    private val collapseEpoch = AtomicInteger(0)
    private val generationCounter = AtomicLong(0L)
    private val attachGeneration = ConcurrentHashMap<Layer, Long>()
    private val views = ConcurrentHashMap<Layer, View>()
    private val params = ConcurrentHashMap<Layer, WindowManager.LayoutParams>()
    private val owners = ConcurrentHashMap<Layer, WindowManager>()

    private inline fun runOnMain(frontOfQueue: Boolean = false, crossinline block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
        } else if (frontOfQueue) {
            mainHandler.postAtFrontOfQueue { block() }
        } else {
            mainHandler.post { block() }
        }
    }

    fun maxObscuringOpacity(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val im = context.getSystemService(InputManager::class.java)
            val sysMax = runCatching { im?.maximumObscuringOpacityForTouch }.getOrNull()
            if (sysMax != null && sysMax > 0f) {
                return minOf(0.78f, sysMax)
            }
        }
        return 0.78f
    }

    fun isAttached(layer: Layer): Boolean = views.containsKey(layer)

    fun currentAttachGeneration(layer: Layer): Long = attachGeneration[layer] ?: 0L

    fun attachOrUpdate(
        layer: Layer,
        view: View,
        lp: WindowManager.LayoutParams,
        preferA11yOverlay: Boolean = true
    ) {
        val isNonFocusableStatusLayer = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0 &&
            layer != Layer.L3_SHEET
        val a11yWm = if (preferA11yOverlay || isNonFocusableStatusLayer) a11yWindowManagerProvider() else null
        val targetWm = a11yWm ?: appWindowManager
        lp.type = if (a11yWm != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

        // Enforce Android 12+ untrusted-touch opacity ceiling (<= 0.78f) on ANY fallback TYPE_APPLICATION_OVERLAY
        if (a11yWm == null) {
            lp.alpha = minOf(lp.alpha.coerceIn(0f, 1f), maxObscuringOpacity())
        }

        val epoch = teardownEpoch.get()
        val cEpoch = collapseEpoch.get()
        runOnMain {
            if (epoch != teardownEpoch.get()) return@runOnMain
            if ((layer == Layer.L1_AMBIENT || layer == Layer.L3_SHEET) && cEpoch != collapseEpoch.get()) return@runOnMain
            val existingView = views[layer]
            val existingOwner = owners[layer]
            if (existingView === view && existingOwner === targetWm) {
                val prevLp = params[layer]
                if (!layoutParamsEqual(prevLp, lp)) {
                    params[layer] = lp
                    runCatching { targetWm.updateViewLayout(view, lp) }
                }
                return@runOnMain
            }
            if (existingView != null) {
                removeLayerImmediate(layer)
            }
            val added = runCatching {
                targetWm.addView(view, lp)
                views[layer] = view
                params[layer] = lp
                owners[layer] = targetWm
                attachGeneration[layer] = generationCounter.incrementAndGet()
                true
            }.getOrDefault(false)
            // Fallback to TYPE_APPLICATION_OVERLAY if AccessibilityService disconnected mid-attach (BadTokenException)
            if (!added && a11yWm != null) {
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                lp.alpha = minOf(lp.alpha.coerceIn(0f, 1f), maxObscuringOpacity())
                runCatching {
                    appWindowManager.addView(view, lp)
                    views[layer] = view
                    params[layer] = lp
                    owners[layer] = appWindowManager
                    attachGeneration[layer] = generationCounter.incrementAndGet()
                }
            }
        }
    }


    internal fun layoutParamsEqual(a: WindowManager.LayoutParams?, b: WindowManager.LayoutParams): Boolean {
        if (a == null) return false
        if (a.x != b.x || a.y != b.y || a.width != b.width || a.height != b.height ||
            a.flags != b.flags || a.alpha != b.alpha || a.gravity != b.gravity ||
            a.type != b.type || a.softInputMode != b.softInputMode || a.format != b.format
        ) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            a.layoutInDisplayCutoutMode != b.layoutInDisplayCutoutMode
        ) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && a.fitInsetsTypes != b.fitInsetsTypes) {
            return false
        }
        return true
    }

    private fun removeLayerImmediate(layer: Layer) {
        val v = views.remove(layer) ?: return
        val wm = owners.remove(layer)
        params.remove(layer)
        attachGeneration[layer] = generationCounter.incrementAndGet()
        runCatching { wm?.removeViewImmediate(v) }
            .onFailure { runCatching { wm?.removeView(v) } }
    }

    fun removeLayer(layer: Layer) {
        val genAtCall = attachGeneration[layer] ?: 0L
        runOnMain {
            val currentGen = attachGeneration[layer] ?: 0L
            if (genAtCall != 0L && currentGen != genAtCall) return@runOnMain
            removeLayerImmediate(layer)
        }
    }

    fun setLayerAlpha(layer: Layer, alpha: Float) {
        val requested = alpha.coerceIn(0f, 1f)
        val epoch = teardownEpoch.get()
        runOnMain {
            if (epoch != teardownEpoch.get()) return@runOnMain
            val clamped = if (owners[layer] === appWindowManager) {
                minOf(requested, maxObscuringOpacity())
            } else {
                requested
            }
            views[layer]?.alpha = clamped
        }
    }

    /** 0ms full-layer atomic teardown on SECURITY_OR_PRIVACY_BARRIER (FLAG_WINDOW_IS_OBSCURED == 0). */
    fun teardownAllForSecurityBarrier() {
        teardownEpoch.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        runOnMain(frontOfQueue = true) {
            Layer.values().forEach { removeLayerImmediate(it) }
        }
    }

    /** Plain HUMAN_YIELDED: remove L1 and L3 immediately; keep compact L2A/L2B resume anchor. */
    fun collapseForHumanYield() {
        collapseEpoch.incrementAndGet()
        runOnMain(frontOfQueue = true) {
            removeLayerImmediate(Layer.L1_AMBIENT)
            removeLayerImmediate(Layer.L3_SHEET)
        }
    }

    fun windowRect(layer: Layer): Rect? {
        val v = views[layer] ?: return null
        if (v.visibility != View.VISIBLE || v.width <= 0 || v.height <= 0 || !v.isAttachedToWindow) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /**
     * API 30-33 zero-flicker capture fade: uses `view.alpha = 0f` (never `View.INVISIBLE`)
     * so Pause/Stop buttons remain touchable during screenshot capture.
     */
    suspend fun <T> withAlphaFadeForCapture(
        fadeLayers: Set<Layer> = setOf(Layer.L1_AMBIENT, Layer.L2A_ISLAND, Layer.L2B_THUMB, Layer.L3_SHEET),
        block: suspend () -> T
    ): T {
        data class SavedAlpha(val view: View, val alpha: Float, val generation: Long)
        val savedAlphas = mutableMapOf<Layer, SavedAlpha>()
        withContext(Dispatchers.Main) {
            for (layer in fadeLayers) {
                val v = views[layer] ?: continue
                savedAlphas[layer] = SavedAlpha(v, v.alpha, attachGeneration[layer] ?: 0L)
                v.alpha = 0f
            }
        }
        if (savedAlphas.isNotEmpty()) delay(56L)
        return try {
            block()
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                for ((layer, saved) in savedAlphas) {
                    if (views[layer] === saved.view &&
                        saved.view.isAttachedToWindow &&
                        (attachGeneration[layer] ?: 0L) == saved.generation
                    ) {
                        saved.view.alpha = saved.alpha
                    }
                }
            }
        }
    }

    /**
     * Checks all interactive windows (L2A + L2B + L3) and sets FLAG_NOT_TOUCHABLE + lp.alpha = 0f
     * only on windows whose screen Rect overlaps (px, py), restoring cleanly in finally.
     */
    suspend fun <T> withTouchPassThroughIfOverlapping(px: Int, py: Int, block: suspend () -> T): T {
        data class SavedWindowState(val view: View, val flags: Int, val alpha: Float, val generation: Long)
        val overlapping = mutableMapOf<Layer, SavedWindowState>()
        withContext(Dispatchers.Main) {
            for (layer in listOf(Layer.L2A_ISLAND, Layer.L2B_THUMB, Layer.L3_SHEET)) {
                val r = windowRect(layer) ?: continue
                if (r.contains(px, py)) {
                    val lp = params[layer] ?: continue
                    val v = views[layer] ?: continue
                    val wm = owners[layer] ?: continue
                    overlapping[layer] = SavedWindowState(v, lp.flags, lp.alpha, attachGeneration[layer] ?: 0L)
                    lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    lp.alpha = 0f
                    runCatching { wm.updateViewLayout(v, lp) }
                }
            }
        }
        if (overlapping.isNotEmpty()) delay(34L)
        return try {
            block()
        } finally {
            if (overlapping.isNotEmpty()) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                    for ((layer, saved) in overlapping) {
                        val lp = params[layer] ?: continue
                        val v = views[layer] ?: continue
                        val wm = owners[layer] ?: continue
                        if (v === saved.view &&
                            v.isAttachedToWindow &&
                            (attachGeneration[layer] ?: 0L) == saved.generation
                        ) {
                            lp.flags = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()) or
                                (saved.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                            lp.alpha = if (wm === appWindowManager) {
                                minOf(saved.alpha.coerceIn(0f, 1f), maxObscuringOpacity())
                            } else {
                                saved.alpha
                            }
                            runCatching { wm.updateViewLayout(v, lp) }
                        }
                    }
                }
            }
        }
    }

    fun destroyAll() {
        teardownAllForSecurityBarrier()
    }
}
