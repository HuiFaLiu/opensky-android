package app.opensky.android

import app.opensky.android.overlay.ControlAnchorLayer
import app.opensky.android.overlay.OverlayMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v5.1.0 regression tests for L2A Dynamic Island visibility.
 */
class OverlayIslandAndThumbV510Test {

    @Test
    fun shouldSuppressL2AIsland_returnsFalseWhenPreferNativeButNotPromoted() {
        assertFalse(
            "Dynamic Island must show task progress when native island is preferred but not actually promoted",
            ControlAnchorLayer.shouldSuppressL2AIsland(
                systemIslandPromoted = false,
                preferNativeIsland = true,
                hiddenBySwipe = false,
                mode = OverlayMode.ACTING
            )
        )
    }

    @Test
    fun shouldSuppressL2AIsland_returnsTrueWhenSystemIslandPromoted() {
        assertTrue(
            "Dynamic Island must be suppressed when native OEM island is actually promoted",
            ControlAnchorLayer.shouldSuppressL2AIsland(
                systemIslandPromoted = true,
                preferNativeIsland = true,
                hiddenBySwipe = false,
                mode = OverlayMode.ACTING
            )
        )
    }

    @Test
    fun shouldSuppressL2AIsland_returnsFalseWhenSwipedHiddenInClarifyMode() {
        assertFalse(
            "Clarify/Approval prompts must always surface even if previously swiped hidden",
            ControlAnchorLayer.shouldSuppressL2AIsland(
                systemIslandPromoted = false,
                preferNativeIsland = false,
                hiddenBySwipe = true,
                mode = OverlayMode.CLARIFY
            )
        )
    }
}
