package app.opensky.android

import app.opensky.android.overlay.CalloutLayoutPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V770CalloutLayoutPolicyTest {

    private val screenWidth = 1080
    private val screenHeight = 2400
    private val cardWidth = 420
    private val cardHeight = 180
    private val marginPx = 24
    private val gapPx = 28

    @Test
    fun centerTargetPlacesCardBelowAndWithinBounds() {
        val box = CalloutLayoutPolicy.resolveCalloutBox(
            xNorm = 500,
            yNorm = 300,
            screenWidthPx = screenWidth,
            screenHeightPx = screenHeight,
            cardWidthPx = cardWidth,
            cardHeightPx = cardHeight,
            marginPx = marginPx,
            gapPx = gapPx,
        )

        assertFalse(box.placedAboveTarget)
        assertEquals(540, box.targetXpx)
        assertEquals(720, box.targetYpx)
        assertTrue(box.topPx >= box.targetYpx)
        assertTrue(box.leftPx >= marginPx)
        assertTrue(box.topPx >= marginPx)
        assertTrue(box.leftPx + box.widthPx <= screenWidth - marginPx)
        assertTrue(box.topPx + box.heightPx <= screenHeight - marginPx)
    }

    @Test
    fun bottomRightCornerFlipsCardAboveAndClampsWithinRightAndTopMargins() {
        val box = CalloutLayoutPolicy.resolveCalloutBox(
            xNorm = 980,
            yNorm = 960,
            screenWidthPx = screenWidth,
            screenHeightPx = screenHeight,
            cardWidthPx = cardWidth,
            cardHeightPx = cardHeight,
            marginPx = marginPx,
            gapPx = gapPx,
        )

        assertTrue(box.placedAboveTarget)
        assertTrue(box.topPx + box.heightPx <= box.targetYpx)
        assertTrue(box.leftPx + box.widthPx <= screenWidth - marginPx)
        assertTrue(box.topPx >= marginPx)
        assertTrue(box.leftPx >= marginPx)
    }

    @Test
    fun topLeftCornerClampsSafelyInsideMarginsWithoutNegativeCoordinates() {
        val box = CalloutLayoutPolicy.resolveCalloutBox(
            xNorm = 0,
            yNorm = 0,
            screenWidthPx = screenWidth,
            screenHeightPx = screenHeight,
            cardWidthPx = cardWidth,
            cardHeightPx = cardHeight,
            marginPx = marginPx,
            gapPx = gapPx,
        )

        assertEquals(0, box.targetXpx)
        assertEquals(0, box.targetYpx)
        assertEquals(marginPx, box.leftPx)
        assertTrue(box.leftPx >= 0)
        assertTrue(box.topPx >= 0)
        assertTrue(box.topPx >= marginPx)
        assertTrue(box.leftPx + box.widthPx <= screenWidth - marginPx)
        assertTrue(box.topPx + box.heightPx <= screenHeight - marginPx)
    }
}
