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
 * Sora Apple Liquid Glass Dual-Theme Design System (v3.7.0):
 * Luminous multi-stop ambient backdrops, frosted translucent gradient glass cards
 * with specular top-edge hairlines, smooth transitions, and adaptive Light & Dark tokens.
 */
@Immutable
data class SoraPalette(
    val isDark: Boolean,
    val bg: Color,
    val bgGradient: List<Color>,
    val orbPrimary: Color,
    val orbSecondary: Color,
    val orbTertiary: Color,
    val surface: Color,
    val surfaceTop: Color,
    val surfaceBottom: Color,
    val surfaceSolid: Color,
    val well: Color,
    val navBarBg: Color,
    val navBarTop: Color,
    val navBarBottom: Color,
    val line: Color,
    val specularTop: Color,
    val specularBottom: Color,
    val focusedBorder: Color,
    val fill: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textHint: Color,
    val ctaBg: Color,
    val ctaTop: Color,
    val ctaBottom: Color,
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
    bg = Color(0xFFF3F6FC),
    bgGradient = listOf(Color(0xFFF5F8FF), Color(0xFFEEF2FA), Color(0xFFF7F4FC)),
    orbPrimary = Color(0x22007AFF),
    orbSecondary = Color(0x1A5E5CE6),
    orbTertiary = Color(0x1634C759),
    surface = Color(0xD9FFFFFF),
    surfaceTop = Color(0xE8FFFFFF),
    surfaceBottom = Color(0xC2F2F5FB),
    surfaceSolid = Color(0xCCEEF1F7),
    well = Color(0xB8E8ECF4),
    navBarBg = Color(0xE6FFFFFF),
    navBarTop = Color(0xF0FFFFFF),
    navBarBottom = Color(0xD9EEF2F8),
    line = Color(0x18000000),
    specularTop = Color(0xE6FFFFFF),
    specularBottom = Color(0x14000000),
    focusedBorder = Color(0x66007AFF),
    fill = Color(0x0F000000),
    textPrimary = Color(0xFF10131A),
    textSecondary = Color(0xFF525866),
    textHint = Color(0xFF5F6673),
    ctaBg = Color(0xFF141824),
    ctaTop = Color(0xFF22283A),
    ctaBottom = Color(0xFF10131C),
    ctaInk = Color(0xFFF7F9FC),
    disabledBg = Color(0xFFE0E4EC),
    switchUncheckedThumb = Color(0xFFFFFFFF),
    switchUncheckedTrack = Color(0xFFD6DBE6),
    accent = Color(0xFF0062CC),
    ok = Color(0xFF1E7634),
    warn = Color(0xFF8F6200),
    stop = Color(0xFFD70015)
)

val SoraDarkPalette = SoraPalette(
    isDark = true,
    bg = Color(0xFF0D111A),
    bgGradient = listOf(Color(0xFF0F1524), Color(0xFF0B0E18), Color(0xFF151022)),
    orbPrimary = Color(0x2E0A84FF),
    orbSecondary = Color(0x225E5CE6),
    orbTertiary = Color(0x1A30D158),
    surface = Color(0xB81B202E),
    surfaceTop = Color(0xCC23293A),
    surfaceBottom = Color(0x9E141824),
    surfaceSolid = Color(0xB8212736),
    well = Color(0x9E181D2B),
    navBarBg = Color(0xD91A1F2D),
    navBarTop = Color(0xE0232938),
    navBarBottom = Color(0xE0131722),
    line = Color(0x24FFFFFF),
    specularTop = Color(0x47FFFFFF),
    specularBottom = Color(0x12FFFFFF),
    focusedBorder = Color(0x880A84FF),
    fill = Color(0x1AFFFFFF),
    textPrimary = Color(0xFFF5F7FB),
    textSecondary = Color(0xFFA0A7B8),
    textHint = Color(0xFF8E96A8),
    ctaBg = Color(0xFFF2F5FA),
    ctaTop = Color(0xFFFFFFFF),
    ctaBottom = Color(0xFFDCE3F0),
    ctaInk = Color(0xFF0D111A),
    disabledBg = Color(0xCC283042),
    switchUncheckedThumb = Color(0xFFA0A7B8),
    switchUncheckedTrack = Color(0xFF2B3244),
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
    val islandBgTop: Int,
    val islandBgBottom: Int,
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
    val SkyTop = Color(0xFF0F1524)
    val SkyMid = Color(0xFF0B0E18)
    val SkyHorizon = Color(0xFF151022)

    val SurfaceTop = Color(0xCC23293A)
    val SurfaceBottom = Color(0x9E141824)
    val SurfaceSolid = Color(0xB8212736)
    val Well = Color(0x9E181D2B)
    val Line = Color(0x24FFFFFF)
    val Fill = Color(0x1AFFFFFF)
    val FillHover = Color(0x26FFFFFF)

    val TextPrimary = Color(0xFFF5F7FB)
    val TextSecondary = Color(0xFFA0A7B8)
    val TextHint = Color(0xFF697082)
    val OnLight = Color(0xFF0D111A)

    val Accent = Color(0xFF0A84FF)
    val Sky = Color(0xFF0A84FF)
    val Ice = Color(0xFFF5F7FB)
    val Indigo = Color(0xFF5E5CE6)

    val Ok = Color(0xFF30D158)
    val Warn = Color(0xFFFFD60A)
    val Stop = Color(0xFFFF453A)

    // Android View Int Colors (dark defaults preserved for existing callers)
    const val INT_SURFACE_TOP = 0xEB1C2130.toInt()
    const val INT_SURFACE_BOTTOM = 0xF210131C.toInt()
    const val INT_WELL = 0xFF1A2030.toInt()
    const val INT_LINE = 0x33FFFFFF
    const val INT_FILL = 0x1EFFFFFF
    const val INT_ACCENT = 0xFF0A84FF.toInt()
    const val INT_SKY = 0xFF0A84FF.toInt()
    const val INT_ICE = 0xFFF5F7FB.toInt()
    const val INT_INDIGO = 0xFF5E5CE6.toInt()
    const val INT_ON_LIGHT = 0xFF0D111A.toInt()
    const val INT_TEXT_PRIMARY = 0xFFF5F7FB.toInt()
    const val INT_TEXT_SECONDARY = 0xFFA0A7B8.toInt()
    const val INT_TEXT_HINT = 0xFF697082.toInt()
    const val INT_OK = 0xFF30D158.toInt()
    const val INT_WARN = 0xFFFFD60A.toInt()
    const val INT_STOP = 0xFFFF453A.toInt()

    val OVERLAY_DARK = OverlayPalette(
        isDark = true,
        islandBg = 0xFF000000.toInt(),
        islandBgTop = 0xFF000000.toInt(),
        islandBgBottom = 0xFF000000.toInt(),
        islandStroke = 0x38FFFFFF,
        islandText = 0xFFF5F7FB.toInt(),
        islandStepBg = 0x29FFFFFF,
        islandStepText = 0xFFF5F7FB.toInt(),
        thumbBgTop = 0xEE1A233A.toInt(),
        thumbBgBottom = 0xEE242E4C.toInt(),
        thumbStroke = 0x736FA8FF.toInt(),
        thumbDivider = 0x26FFFFFF,
        sheetBgTop = 0xFF202636.toInt(),
        sheetBgBottom = 0xFF141926.toInt(),
        sheetStroke = 0x36FFFFFF,
        inputWellBg = 0xE6191F2E.toInt(),
        inputWellStroke = 0x2CFFFFFF,
        chipBg = 0x1AFFFFFF,
        chipStroke = 0x2EFFFFFF,
        iconPillBg = 0x24FFFFFF,
        textPrimary = 0xFFF5F7FB.toInt(),
        textSecondary = 0xFFB8C0D0.toInt(),
        textHint = 0xFFA0A7B8.toInt(),
        tentativeText = 0xFFA0A7B8.toInt(),
        accent = 0xFF4DA3FF.toInt(),
        accentSoftBg = 0x264DA3FF,
        ok = 0xFF30D158.toInt(),
        okSoftBg = 0x2830D158,
        warn = 0xFFFFD60A.toInt(),
        warnSoftBg = 0x28FFD60A,
        stop = 0xFFFF6961.toInt(),
        stopSoftBg = 0x26FF6961,
        onAccent = 0xFF0A0E17.toInt()
    )

    val OVERLAY_LIGHT = OverlayPalette(
        isDark = false,
        islandBg = 0xFF000000.toInt(),
        islandBgTop = 0xFF000000.toInt(),
        islandBgBottom = 0xFF000000.toInt(),
        islandStroke = 0x38FFFFFF,
        islandText = 0xFFF5F7FB.toInt(),
        islandStepBg = 0x2BFFFFFF,
        islandStepText = 0xFFF5F7FB.toInt(),
        thumbBgTop = 0xF5F5F8FF.toInt(),
        thumbBgBottom = 0xF5E8EEFF.toInt(),
        thumbStroke = 0x664DA3FF.toInt(),
        thumbDivider = 0x1A000000,
        sheetBgTop = 0xFFFFFFFF.toInt(),
        sheetBgBottom = 0xFFF2F5FA.toInt(),
        sheetStroke = 0x20000000,
        inputWellBg = 0xFFEAEFF7.toInt(),
        inputWellStroke = 0x1A000000,
        chipBg = 0x12000000,
        chipStroke = 0x1A000000,
        iconPillBg = 0x14000000,
        textPrimary = 0xFF10131A.toInt(),
        textSecondary = 0xFF525866.toInt(),
        textHint = 0xFF5F6673.toInt(),
        tentativeText = 0xFF525866.toInt(),
        accent = 0xFF0062CC.toInt(),
        accentSoftBg = 0x1C0062CC,
        ok = 0xFF1E7634.toInt(),
        okSoftBg = 0x1C1E7634,
        warn = 0xFF8F6200.toInt(),
        warnSoftBg = 0x208F6200,
        stop = 0xFFC40014.toInt(),
        stopSoftBg = 0x1CC40014,
        onAccent = 0xFFFFFFFF.toInt()
    )

    fun resolveOverlayPalette(
        context: Context,
        config: Configuration = context.resources.configuration
    ): OverlayPalette {
        val nightMask = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (nightMask == Configuration.UI_MODE_NIGHT_NO) OVERLAY_LIGHT else OVERLAY_DARK
    }
}
