package app.opensky.android.ui

import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.Color

/**
 * Restrained Monochrome Design System (v3.2.0):
 * Pure obsidian canvas + neutral tonal surfaces + hairline dividers + single semantic accent.
 */
object OpenskyTokens {
    // Compose Colors
    val SkyTop = Color(0xFF000000)
    val SkyMid = Color(0xFF09090B)
    val SkyHorizon = Color(0xFF111113)

    val SurfaceTop = Color(0xFF111113)
    val SurfaceBottom = Color(0xFF111113)
    val SurfaceSolid = Color(0xFF1A1A1E)
    val Well = Color(0xFF16161A)
    val Line = Color(0x1FFFFFFF)
    val Fill = Color(0x14FFFFFF)
    val FillHover = Color(0x24FFFFFF)

    val TextPrimary = Color(0xFFF5F5F7)
    val TextSecondary = Color(0xFF9898A0)
    val TextHint = Color(0xFF63636A)
    val OnLight = Color(0xFF0A0A0C)

    // Single restrained semantic accent (Apple iOS system blue)
    val Accent = Color(0xFF0A84FF)
    val Sky = Color(0xFF0A84FF)
    val Ice = Color(0xFFF5F5F7)
    val Indigo = Color(0xFF0A84FF)

    val Ok = Color(0xFF30D158)
    val Warn = Color(0xFFFFD60A)
    val Stop = Color(0xFFFF453A)

    // Android View Int Colors (for WindowManager Overlays — obsidian glass + monochrome restraint)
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
}
