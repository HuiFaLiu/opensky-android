package app.opensky.android.ui

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Sora Minimalist Dual-Theme Design System (v3.6.0):
 * Apple HIG / Nothing OS / Linear monochrome restraint — adaptive Light & Dark surfaces,
 * hairline 0.5dp borders, high-contrast ink, and a single restrained semantic accent.
 */
@Immutable
data class SoraPalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceSolid: Color,
    val well: Color,
    val navBarBg: Color,
    val line: Color,
    val focusedBorder: Color,
    val fill: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textHint: Color,
    val ctaBg: Color,
    val ctaInk: Color,
    val disabledBg: Color,
    val switchUncheckedThumb: Color,
    val switchUncheckedTrack: Color,
    val accent: Color,
    val ok: Color,
    val warn: Color,
    val stop: Color
)

val SoraLightPalette = SoraPalette(
    isDark = false,
    bg = Color(0xFFF5F5F7),
    surface = Color(0xFFFFFFFF),
    surfaceSolid = Color(0xFFEAEAEE),
    well = Color(0xFFECECF0),
    navBarBg = Color(0xF0FFFFFF),
    line = Color(0x14000000),
    focusedBorder = Color(0x44111114),
    fill = Color(0x0D000000),
    textPrimary = Color(0xFF111114),
    textSecondary = Color(0xFF5C5C66),
    textHint = Color(0xFF8A8A93),
    ctaBg = Color(0xFF111114),
    ctaInk = Color(0xFFF5F5F7),
    disabledBg = Color(0xFFE2E2E7),
    switchUncheckedThumb = Color(0xFFFFFFFF),
    switchUncheckedTrack = Color(0xFFDCDCE2),
    accent = Color(0xFF007AFF),
    ok = Color(0xFF248A3D),
    warn = Color(0xFFC99000),
    stop = Color(0xFFD70015)
)

val SoraDarkPalette = SoraPalette(
    isDark = true,
    bg = Color(0xFF0B0B0E),
    surface = Color(0xFF16161A),
    surfaceSolid = Color(0xFF1E1E24),
    well = Color(0xFF1F1F24),
    navBarBg = Color(0xF016161A),
    line = Color(0x1FFFFFFF),
    focusedBorder = Color(0x55F5F5F7),
    fill = Color(0x14FFFFFF),
    textPrimary = Color(0xFFF5F5F7),
    textSecondary = Color(0xFF9898A0),
    textHint = Color(0xFF63636A),
    ctaBg = Color(0xFFF5F5F7),
    ctaInk = Color(0xFF0B0B0E),
    disabledBg = Color(0xFF1C1C20),
    switchUncheckedThumb = Color(0xFF9898A0),
    switchUncheckedTrack = Color(0xFF2C2C32),
    accent = Color(0xFF0A84FF),
    ok = Color(0xFF30D158),
    warn = Color(0xFFFFD60A),
    stop = Color(0xFFFF453A)
)

val LocalSoraPalette = staticCompositionLocalOf { SoraDarkPalette }

@Composable
fun SoraTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val palette = if (darkTheme) SoraDarkPalette else SoraLightPalette
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.ctaBg,
            onPrimary = palette.ctaInk,
            secondary = palette.accent,
            background = palette.bg,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            outline = palette.line
        )
    } else {
        lightColorScheme(
            primary = palette.ctaBg,
            onPrimary = palette.ctaInk,
            secondary = palette.accent,
            background = palette.bg,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            outline = palette.line
        )
    }
    CompositionLocalProvider(LocalSoraPalette provides palette) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}

/**
 * Adaptive Light/Dark Android View color tokens for WindowManager Overlays (L2A / L2B / L3).
 */
data class OverlayPalette(
    val isDark: Boolean,
    val islandBg: Int,
    val islandStroke: Int,
    val islandText: Int,
    val islandStepBg: Int,
    val islandStepText: Int,
    val thumbBgTop: Int,
    val thumbBgBottom: Int,
    val thumbStroke: Int,
    val thumbDivider: Int,
    val sheetBgTop: Int,
    val sheetBgBottom: Int,
    val sheetStroke: Int,
    val inputWellBg: Int,
    val inputWellStroke: Int,
    val chipBg: Int,
    val chipStroke: Int,
    val iconPillBg: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textHint: Int,
    val tentativeText: Int,
    val accent: Int,
    val accentSoftBg: Int,
    val ok: Int,
    val okSoftBg: Int,
    val warn: Int,
    val warnSoftBg: Int,
    val stop: Int,
    val stopSoftBg: Int,
    val onAccent: Int
)

object OpenskyTokens {
    // Legacy Compose Colors (kept for backward compatibility; screens read LocalSoraPalette.current)
    val SkyTop = Color(0xFF0B0B0E)
    val SkyMid = Color(0xFF09090B)
    val SkyHorizon = Color(0xFF16161A)

    val SurfaceTop = Color(0xFF16161A)
    val SurfaceBottom = Color(0xFF16161A)
    val SurfaceSolid = Color(0xFF1E1E24)
    val Well = Color(0xFF1F1F24)
    val Line = Color(0x1FFFFFFF)
    val Fill = Color(0x14FFFFFF)
    val FillHover = Color(0x24FFFFFF)

    val TextPrimary = Color(0xFFF5F5F7)
    val TextSecondary = Color(0xFF9898A0)
    val TextHint = Color(0xFF63636A)
    val OnLight = Color(0xFF0B0B0E)

    val Accent = Color(0xFF0A84FF)
    val Sky = Color(0xFF0A84FF)
    val Ice = Color(0xFFF5F5F7)
    val Indigo = Color(0xFF0A84FF)

    val Ok = Color(0xFF30D158)
    val Warn = Color(0xFFFFD60A)
    val Stop = Color(0xFFFF453A)

    // Android View Int Colors (dark defaults preserved for existing callers)
    const val INT_SURFACE_TOP = 0xEB0B0B0D.toInt()
    const val INT_SURFACE_BOTTOM = 0xF20B0B0D.toInt()
    const val INT_WELL = 0xFF16161A.toInt()
    const val INT_LINE = 0x26FFFFFF
    const val INT_FILL = 0x1AFFFFFF
    const val INT_ACCENT = 0xFF0A84FF.toInt()
    const val INT_SKY = 0xFF0A84FF.toInt()
    const val INT_ICE = 0xFFF5F5F7.toInt()
    const val INT_INDIGO = 0xFF0A84FF.toInt()
    const val INT_ON_LIGHT = 0xFF0A0A0C.toInt()
    const val INT_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
    const val INT_TEXT_SECONDARY = 0xFF9898A0.toInt()
    const val INT_TEXT_HINT = 0xFF63636A.toInt()
    const val INT_OK = 0xFF30D158.toInt()
    const val INT_WARN = 0xFFFFD60A.toInt()
    const val INT_STOP = 0xFFFF453A.toInt()

    val OVERLAY_DARK = OverlayPalette(
        isDark = true,
        islandBg = 0xF00B0B0E.toInt(),
        islandStroke = 0x26FFFFFF,
        islandText = 0xFFF5F5F7.toInt(),
        islandStepBg = 0x24FFFFFF,
        islandStepText = 0xFFF5F5F7.toInt(),
        thumbBgTop = 0xF016161A.toInt(),
        thumbBgBottom = 0xF50B0B0E.toInt(),
        thumbStroke = 0x26FFFFFF,
        thumbDivider = 0x24FFFFFF,
        sheetBgTop = 0xF516161A.toInt(),
        sheetBgBottom = 0xFA0E0E12.toInt(),
        sheetStroke = 0x26FFFFFF,
        inputWellBg = 0xFF1F1F24.toInt(),
        inputWellStroke = 0x24FFFFFF,
        chipBg = 0x1AFFFFFF,
        chipStroke = 0x24FFFFFF,
        iconPillBg = 0x1FFFFFFF,
        textPrimary = 0xFFF5F5F7.toInt(),
        textSecondary = 0xFF9898A0.toInt(),
        textHint = 0xFF63636A.toInt(),
        tentativeText = 0xFF9898A0.toInt(),
        accent = 0xFF0A84FF.toInt(),
        accentSoftBg = 0x260A84FF,
        ok = 0xFF30D158.toInt(),
        okSoftBg = 0x2430D158,
        warn = 0xFFFFD60A.toInt(),
        warnSoftBg = 0x24FFD60A,
        stop = 0xFFFF453A.toInt(),
        stopSoftBg = 0x29FF453A,
        onAccent = 0xFFFFFFFF.toInt()
    )

    val OVERLAY_LIGHT = OverlayPalette(
        isDark = false,
        islandBg = 0xF2FFFFFF.toInt(),
        islandStroke = 0x1A000000,
        islandText = 0xFF111114.toInt(),
        islandStepBg = 0x12000000,
        islandStepText = 0xFF111114.toInt(),
        thumbBgTop = 0xF5FFFFFF.toInt(),
        thumbBgBottom = 0xF5F2F2F7.toInt(),
        thumbStroke = 0x1A000000,
        thumbDivider = 0x1A000000,
        sheetBgTop = 0xF7FFFFFF.toInt(),
        sheetBgBottom = 0xFAF5F5F7.toInt(),
        sheetStroke = 0x1A000000,
        inputWellBg = 0xFFECECF0.toInt(),
        inputWellStroke = 0x18000000,
        chipBg = 0x0F000000,
        chipStroke = 0x18000000,
        iconPillBg = 0x12000000,
        textPrimary = 0xFF111114.toInt(),
        textSecondary = 0xFF5C5C66.toInt(),
        textHint = 0xFF8A8A93.toInt(),
        tentativeText = 0xFF5C5C66.toInt(),
        accent = 0xFF007AFF.toInt(),
        accentSoftBg = 0x1A007AFF,
        ok = 0xFF248A3D.toInt(),
        okSoftBg = 0x1A248A3D,
        warn = 0xFFC99000.toInt(),
        warnSoftBg = 0x1FC99000,
        stop = 0xFFD70015.toInt(),
        stopSoftBg = 0x1AD70015,
        onAccent = 0xFFFFFFFF.toInt()
    )

    fun resolveOverlayPalette(context: Context): OverlayPalette {
        val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (nightMask == Configuration.UI_MODE_NIGHT_NO) OVERLAY_LIGHT else OVERLAY_DARK
    }
}
