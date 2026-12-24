package app.opensky.android

import android.content.res.Configuration
import androidx.compose.ui.graphics.toArgb
import app.opensky.android.overlay.OverlayMotion
import app.opensky.android.ui.OpenskyTokens
import app.opensky.android.ui.SoraDarkPalette
import app.opensky.android.ui.SoraLightPalette
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Round 7 regression tests verifying WCAG 2.1 AA contrast across Dark & Light overlay/app palettes
 * (alpha-composited over worst-case white/black backdrops) and Material 3/Skydive motion curves.
 */
@RunWith(RobolectricTestRunner::class)
class OverlayThemeAndMotionTest {

    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun relativeLuminance(argbOpaque: Int): Double {
        val r = ((argbOpaque shr 16) and 0xFF) / 255.0
        val g = ((argbOpaque shr 8) and 0xFF) / 255.0
        val b = (argbOpaque and 0xFF) / 255.0
        return 0.2126 * srgbToLinear(r) + 0.7152 * srgbToLinear(g) + 0.0722 * srgbToLinear(b)
    }

    private fun compositeOver(fgArgb: Int, bgOpaque: Int): Int {
        val a = ((fgArgb ushr 24) and 0xFF) / 255.0
        val fr = (fgArgb shr 16) and 0xFF
        val fg = (fgArgb shr 8) and 0xFF
        val fb = fgArgb and 0xFF
        val br = (bgOpaque shr 16) and 0xFF
        val bg = (bgOpaque shr 8) and 0xFF
        val bb = bgOpaque and 0xFF
        val r = (fr * a + br * (1.0 - a)).toInt().coerceIn(0, 255)
        val g = (fg * a + bg * (1.0 - a)).toInt().coerceIn(0, 255)
        val b = (fb * a + bb * (1.0 - a)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun contrastRatio(fgArgb: Int, bgArgb: Int, backdropOpaque: Int): Double {
        val effBg = compositeOver(bgArgb, backdropOpaque)
        val effFg = compositeOver(fgArgb, effBg)
        val l1 = relativeLuminance(effFg)
        val l2 = relativeLuminance(effBg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun `R7-01 OVERLAY_LIGHT passes WCAG AA contrast over white and black backdrops`() {
        val p = OpenskyTokens.OVERLAY_LIGHT
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()

        assertTrue("light textPrimary on sheetTop", contrastRatio(p.textPrimary, p.sheetBgTop, white) >= 4.5)
        assertTrue("light textSecondary on sheetTop", contrastRatio(p.textSecondary, p.sheetBgTop, white) >= 4.5)
        assertTrue("light textHint on inputWellBg", contrastRatio(p.textHint, p.inputWellBg, white) >= 4.5)
        assertTrue("light accent on sheetTop/white", contrastRatio(p.accent, p.sheetBgTop, white) >= 4.5)
        assertTrue("light accent on sheetBot/black", contrastRatio(p.accent, p.sheetBgBottom, black) >= 4.5)
        assertTrue("light onAccent on accent pill", contrastRatio(p.onAccent, p.accent, white) >= 4.5)
        assertTrue("light ok on sheetTop/white", contrastRatio(p.ok, p.sheetBgTop, white) >= 4.5)
        assertTrue("light warn on sheetTop/white", contrastRatio(p.warn, p.sheetBgTop, white) >= 4.5)
        assertTrue("light warn icon on thumbBot/black >= 3.0", contrastRatio(p.warn, p.thumbBgBottom, black) >= 3.0)
        assertTrue("light stop on stopSoftBg/black", contrastRatio(p.stop, compositeOver(p.stopSoftBg, compositeOver(p.sheetBgTop, black)), black) >= 4.5)
    }

    @Test
    fun `R7-02 OVERLAY_DARK passes WCAG AA contrast over black and white backdrops`() {
        val p = OpenskyTokens.OVERLAY_DARK
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()

        assertTrue("dark textPrimary on sheetTop/white", contrastRatio(p.textPrimary, p.sheetBgTop, white) >= 4.5)
        assertTrue("dark textSecondary on chipBg/white", contrastRatio(p.textSecondary, compositeOver(p.chipBg, compositeOver(p.sheetBgTop, white)), white) >= 4.5)
        assertTrue("dark textHint on inputWellBg/white", contrastRatio(p.textHint, p.inputWellBg, white) >= 4.5)
        assertTrue("dark accent on sheetTop/white", contrastRatio(p.accent, p.sheetBgTop, white) >= 4.5)
        assertTrue("dark onAccent on accent pill", contrastRatio(p.onAccent, p.accent, black) >= 4.5)
        assertTrue("dark onAccent on stop pill", contrastRatio(p.onAccent, p.stop, black) >= 4.5)
        assertTrue("dark ok on sheetTop/white", contrastRatio(p.ok, p.sheetBgTop, white) >= 4.5)
        assertTrue("dark warn on sheetTop/white", contrastRatio(p.warn, p.sheetBgTop, white) >= 4.5)
    }

    @Test
    fun `R7-03 Compose SoraLight and SoraDark palettes meet WCAG AA text contrast`() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()

        assertTrue("SoraLight textHint on well", contrastRatio(SoraLightPalette.textHint.toArgb(), SoraLightPalette.well.toArgb(), white) >= 4.5)
        assertTrue("SoraLight ok on surfaceTop", contrastRatio(SoraLightPalette.ok.toArgb(), SoraLightPalette.surfaceTop.toArgb(), white) >= 4.5)
        assertTrue("SoraLight warn on surfaceTop", contrastRatio(SoraLightPalette.warn.toArgb(), SoraLightPalette.surfaceTop.toArgb(), white) >= 4.5)
        assertTrue("SoraDark textHint on surfaceTop", contrastRatio(SoraDarkPalette.textHint.toArgb(), SoraDarkPalette.surfaceTop.toArgb(), black) >= 4.5)
        assertTrue("Danger button top white contrast", contrastRatio(0xFFFFFFFF.toInt(), 0xFFD70015.toInt(), black) >= 4.5)
        assertTrue("Danger button bottom white contrast", contrastRatio(0xFFFFFFFF.toInt(), 0xFFB80012.toInt(), black) >= 4.5)
    }

    @Test
    fun `R7-04 OverlayMotion spring and effects curves satisfy physical invariants`() {
        val spring = OverlayMotion.springSpatial(0.75f)
        val effects = OverlayMotion.effectsEaseOut()
        val emphasized = OverlayMotion.emphasizedDecelerate()

        assertEquals(0f, spring.getInterpolation(0f), 1e-4f)
        assertEquals(1f, spring.getInterpolation(1f), 1e-4f)
        assertTrue("spatial spring should gently overshoot", spring.getInterpolation(0.65f) > 1.0f)

        assertEquals(0f, effects.getInterpolation(0f), 1e-4f)
        assertEquals(1f, effects.getInterpolation(1f), 1e-4f)
        assertFalse("effects curve must not overshoot", effects.getInterpolation(0.7f) > 1.001f)

        assertEquals(0f, emphasized.getInterpolation(0f), 1e-4f)
        assertEquals(1f, emphasized.getInterpolation(1f), 1e-4f)
        assertTrue("emphasized decelerate accelerates quickly early", emphasized.getInterpolation(0.3f) > 0.5f)
    }

    @Test
    fun `R7-05 Configuration night mask selects matching overlay palette`() {
        val lightCfg = Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_NO }
        val darkCfg = Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_YES }
        val ctx = RuntimeEnvironment.getApplication()
        assertFalse(OpenskyTokens.resolveOverlayPalette(ctx, lightCfg).isDark)
        assertTrue(OpenskyTokens.resolveOverlayPalette(ctx, darkCfg).isDark)
    }
}
