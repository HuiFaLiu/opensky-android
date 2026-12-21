package app.opensky.android.ui

import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.Color

/**
 * Opensky Night-Sky Design System tokens ported directly from saadkamal/opensky (app/tokens.css & DESIGN.md).
 */
object OpenskyTokens {
    // Compose Colors
    val SkyTop = Color(0xFF050A1C)
    val SkyMid = Color(0xFF0E2554)
    val SkyHorizon = Color(0xFF1A3A73)

    val SurfaceTop = Color(0xF722365F)
    val SurfaceBottom = Color(0xFA101C3A)
    val SurfaceSolid = Color(0xFF1A2A4D)
    val Well = Color(0x9904102C)
    val Line = Color(0x24FFFFFF)
    val Fill = Color(0x1CFFFFFF)
    val FillHover = Color(0x30FFFFFF)

    val TextPrimary = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xD9D3E3FA)
    val TextHint = Color(0xB8C9DCF8)
    val OnLight = Color(0xFF0A2350)

    val Accent = Color(0xFF1763E6)
    val Sky = Color(0xFF268BFF)
    val Ice = Color(0xFF66D7FF)
    val Indigo = Color(0xFF3844DF)

    val Ok = Color(0xFF4FE0B0)
    val Warn = Color(0xFFFFC861)
    val Stop = Color(0xFFFF8D85)

    // Android View Int Colors (for WindowManager Overlays)
    const val INT_SURFACE_TOP = 0xF722365F.toInt()
    const val INT_SURFACE_BOTTOM = 0xFA101C3A.toInt()
    const val INT_WELL = 0xB304102C.toInt()
    const val INT_LINE = 0x33FFFFFF
    const val INT_FILL = 0x24FFFFFF
    const val INT_ACCENT = 0xFF1763E6.toInt()
    const val INT_SKY = 0xFF268BFF.toInt()
    const val INT_ICE = 0xFF66D7FF.toInt()
    const val INT_INDIGO = 0xFF3844DF.toInt()
    const val INT_ON_LIGHT = 0xFF0A2350.toInt()
    const val INT_TEXT_PRIMARY = AndroidColor.WHITE
    const val INT_TEXT_SECONDARY = 0xD9D3E3FA.toInt()
    const val INT_TEXT_HINT = 0xB8C9DCF8.toInt()
    const val INT_OK = 0xFF4FE0B0.toInt()
    const val INT_WARN = 0xFFFFC861.toInt()
    const val INT_STOP = 0xFFFF8D85.toInt()
}
