package app.opensky.android

import app.opensky.android.agent.TurnObservationManager
import app.opensky.android.overlay.ControlAnchorLayer
import app.opensky.android.overlay.OverlayMode
import app.opensky.android.overlay.OverlayUiSnapshot
import app.opensky.core.IslandDisplayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v4.4.0 regression tests covering:
 * 1. Xiaomi HyperOS 4.0 Super Island zero-overlap suppression across ALL OverlayModes.
 * 2. API 36/37 Xiaomi Super Island promoted-flag evaluation (no AOSP flag shadowing).
 * 3. Super Island gesture classification (left/right swipe-to-hide & swipe-up-to-collapse).
 * 4. Blank/loading transitional JPEG (<14KB) detection for Douyin search-results settle retry.
 */
class V440HyperOs4AndLatencyTest {

    @Test
    fun xiaomiHyperOs4_autoMode_prefersNativeIslandAndSuppressesFloatingL2AInAllModes() {
        val preferNative = HyperIslandNotifier.isNativeIslandPreferredForCaps(
            hyperIslandEnabled = true,
            displayMode = IslandDisplayMode.AUTO,
            isXiaomi = true,
            supportsXiaomiIsland = true,
            canPostPromoted = false
        )
        assertTrue("Xiaomi HyperOS 4 AUTO mode must prefer native Super Island", preferNative)

        // v5.1.0 real-device fix: HyperOS does not always promote a third-party app's native
        // Super Island even when preferNativeIsland=true. Keep floating L2A_ISLAND visible as a
        // fallback until the system actually confirms promotion (systemIslandPromoted=true).
        for (mode in OverlayMode.values()) {
            assertFalse(
                "Floating L2A_ISLAND must stay visible in $mode when systemIslandPromoted=false even if preferNativeIsland=true",
                ControlAnchorLayer.shouldSuppressL2AIsland(
                    systemIslandPromoted = false,
                    preferNativeIsland = preferNative,
                    hiddenBySwipe = false,
                    mode = mode
                )
            )
            assertTrue(
                "Floating L2A_ISLAND must be suppressed in $mode once systemIslandPromoted=true",
                ControlAnchorLayer.shouldSuppressL2AIsland(
                    systemIslandPromoted = true,
                    preferNativeIsland = preferNative,
                    hiddenBySwipe = false,
                    mode = mode
                )
            )
        }
    }

    @Test
    fun topIslandMode_allowsFloatingCapsuleUntilPromotedOrSwipedAway() {
        val preferNative = HyperIslandNotifier.isNativeIslandPreferredForCaps(
            hyperIslandEnabled = true,
            displayMode = IslandDisplayMode.TOP_ISLAND,
            isXiaomi = true,
            supportsXiaomiIsland = true,
            canPostPromoted = true
        )
        assertFalse("Explicit TOP_ISLAND must allow floating capsule", preferNative)
        assertFalse(
            ControlAnchorLayer.shouldSuppressL2AIsland(
                systemIslandPromoted = false,
                preferNativeIsland = false,
                hiddenBySwipe = false,
                mode = OverlayMode.ACTING
            )
        )
        // Once swiped away, hide in IDLE/ACTING but still allow CLARIFY/APPROVAL urgent prompts
        assertTrue(
            ControlAnchorLayer.shouldSuppressL2AIsland(
                systemIslandPromoted = false,
                preferNativeIsland = false,
                hiddenBySwipe = true,
                mode = OverlayMode.ACTING
            )
        )
        assertFalse(
            ControlAnchorLayer.shouldSuppressL2AIsland(
                systemIslandPromoted = false,
                preferNativeIsland = false,
                hiddenBySwipe = true,
                mode = OverlayMode.APPROVAL
            )
        )
    }

    @Test
    fun api37XiaomiHyperOs4_evaluatePromotedActive_recognizesXiaomiExtrasWithoutAospFlag() {
        // HyperOS 4 (Android 17 / API 37) may promote via miui.focus.param or requestPromotedOngoing without FLAG_PROMOTED_ONGOING
        assertTrue(
            HyperIslandNotifier.evaluatePromotedActive(
                sdkInt = 37,
                hasNotification = true,
                flags = 0,
                hasRequestedPromotedExtra = true,
                hasXiaomiFocusParam = true,
                isXiaomiSuperIslandCapable = true
            )
        )
        // AOSP API 36+ device with FLAG_PROMOTED_ONGOING set
        assertTrue(
            HyperIslandNotifier.evaluatePromotedActive(
                sdkInt = 36,
                hasNotification = true,
                flags = 0x00008000,
                hasRequestedPromotedExtra = false,
                hasXiaomiFocusParam = false,
                isXiaomiSuperIslandCapable = false
            )
        )
        // Missing notification always returns false
        assertFalse(
            HyperIslandNotifier.evaluatePromotedActive(
                sdkInt = 37,
                hasNotification = false,
                flags = 0x00008000,
                hasRequestedPromotedExtra = true,
                hasXiaomiFocusParam = true,
                isXiaomiSuperIslandCapable = true
            )
        )
    }

    @Test
    fun islandSwipeClassifier_handlesLeftRightDismissAndSwipeUpCollapse() {
        val density = 3f // xxhdpi (Xiaomi 15 / 17 class)
        val minFling = 150f

        assertEquals(
            ControlAnchorLayer.Companion.IslandGestureDecision.SWIPE_DISMISS_LEFT,
            ControlAnchorLayer.classifyIslandSwipe(-70f * density, 5f * density, -100f, false, density, minFling)
        )
        assertEquals(
            ControlAnchorLayer.Companion.IslandGestureDecision.SWIPE_DISMISS_RIGHT,
            ControlAnchorLayer.classifyIslandSwipe(65f * density, -4f * density, 120f, false, density, minFling)
        )
        assertEquals(
            ControlAnchorLayer.Companion.IslandGestureDecision.NONE,
            ControlAnchorLayer.classifyIslandSwipe(20f * density, 2f * density, 50f, false, density, minFling)
        )
        assertEquals(
            ControlAnchorLayer.Companion.IslandGestureDecision.SWIPE_COLLAPSE_UP,
            ControlAnchorLayer.classifyIslandSwipe(4f * density, -48f * density, 0f, true, density, minFling)
        )
        assertEquals(
            ControlAnchorLayer.Companion.IslandGestureDecision.NONE,
            ControlAnchorLayer.classifyIslandSwipe(-80f * density, 0f, -600f, true, density, minFling)
        )
    }

    @Test
    fun blankTransitionalFrame_detects9KbSkeletonButSkipsNormalAndSecureFrames() {
        // 9KB JPEG (~12,288 base64 chars) -> triggers single settle retry
        assertTrue(
            TurnObservationManager.isLikelyBlankTransitionalFrame(
                base64Length = 12_288,
                skippedUnchanged = false,
                isLikelySecureBlack = false,
                hasZoomRegion = false
            )
        )
        // Normal 45KB JPEG (~61,440 base64 chars) -> no retry
        assertFalse(
            TurnObservationManager.isLikelyBlankTransitionalFrame(
                base64Length = 61_440,
                skippedUnchanged = false,
                isLikelySecureBlack = false,
                hasZoomRegion = false
            )
        )
        // Secure FLAG_SECURE black frame -> never retry (let RiskDegradationPolicy yield)
        assertFalse(
            TurnObservationManager.isLikelyBlankTransitionalFrame(
                base64Length = 8_000,
                skippedUnchanged = false,
                isLikelySecureBlack = true,
                hasZoomRegion = false
            )
        )
        // Snapshot carries preferNativeIsland cleanly
        val snap = OverlayUiSnapshot(preferNativeIsland = true)
        assertTrue(snap.preferNativeIsland)
    }

    @Test
    fun shortCriticalText_prefersActionLabelAndFallsBackToStepFraction() {
        val withAction = HyperIslandNotifier.buildShortCriticalText(3, 10, "正在点击搜索")
        assertTrue(
            "Expected concise action text (<= 7 chars), got '$withAction'",
            withAction.length <= 7 && withAction.contains("点击搜索")
        )
        assertEquals("3·点击搜索", withAction)
        assertEquals("3/10", HyperIslandNotifier.buildShortCriticalText(3, 10, ""))
        assertEquals("3/10", HyperIslandNotifier.buildShortCriticalText(3, 10, "   "))
    }
}
