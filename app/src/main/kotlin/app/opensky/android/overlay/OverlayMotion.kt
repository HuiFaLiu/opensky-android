package app.opensky.android.overlay

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

/**
 * Shared Material 3 Expressive / Skydive motion curves and reduced-motion accessibility guard.
 */
object OverlayMotion {

    const val ISLAND_EXPAND_MS = 280L
    const val ISLAND_COLLAPSE_MS = 220L
    const val ISLAND_SWIPE_DISMISS_MS = 190L
    const val DELTA_SHIMMER_DURATION_MS = 1200L
    const val DELTA_BANNER_HOLD_MS = 2200L

    /** HyperOS 4 / iOS-style smooth morph curve for Super Island expand/collapse. */
    fun islandMorphSpring(): TimeInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)

    /** Snappy accelerate curve for horizontal swipe-to-hide dismissal. */
    fun swipeDismissAccelerate(): TimeInterpolator = PathInterpolator(0.4f, 0.0f, 1.0f, 1.0f)

    /** Fast spatial spring-like curve for pills, buttons, and island morphs. */
    fun springSpatial(tension: Float = 0.75f): TimeInterpolator = OvershootInterpolator(tension)

    /** Emphasized decelerate curve for sheet/toast entrances and layout settles. */
    fun emphasizedDecelerate(): TimeInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)

    /** Standard effects ease-out curve for color, alpha, and breathing transitions (zero overshoot). */
    fun effectsEaseOut(): TimeInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    /** Smooth symmetric breathing curve for ambient pulse dots. */
    fun breathingCurve(): TimeInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    /**
     * Respects Android's system "Remove animations" / animator duration scale == 0 accessibility setting.
     */
    fun isReducedMotion(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val enabled = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
            if (!enabled) return true
        }
        val scale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
        return scale <= 0f
    }
}
