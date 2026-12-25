package app.opensky.core

data class PinchStrokePair(
    val f1StartX: Float,
    val f1StartY: Float,
    val f1EndX: Float,
    val f1EndY: Float,
    val f2StartX: Float,
    val f2StartY: Float,
    val f2EndX: Float,
    val f2EndY: Float
)

object MultiTouchGeometry {
    private const val COS_45 = 0.70710677f
    private const val EDGE_PAD_PX = 16f

    // Fast, crisp multi-touch gesture within Android ScaleGestureDetector's reliable 240-340ms window
    const val DEFAULT_PINCH_DURATION_MS: Long = 280L
    const val MIN_PINCH_DURATION_MS: Long = 200L
    const val MAX_PINCH_DURATION_MS: Long = 500L

    fun clampPinchDurationMs(requestedMs: Long): Long =
        requestedMs.coerceIn(MIN_PINCH_DURATION_MS, MAX_PINCH_DURATION_MS)

    fun computePinch(
        cxNorm: Int,
        cyNorm: Int,
        scale: Float,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): PinchStrokePair? {
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return null

        val clampedScale = (if (scale.isNaN()) 1.0f else scale).coerceIn(0.25f, 4.0f)
        val minDim = minOf(screenWidthPx, screenHeightPx).toFloat()
        val margin = (minDim * 0.12f).coerceAtLeast(48f)

        val maxCx = (screenWidthPx - margin).coerceAtLeast(margin)
        val maxCy = (screenHeightPx - margin).coerceAtLeast(margin)
        val cx = ((cxNorm.coerceIn(0, 1000) / 1000f) * screenWidthPx).coerceIn(margin, maxCx)
        val cy = ((cyNorm.coerceIn(0, 1000) / 1000f) * screenHeightPx).coerceIn(margin, maxCy)

        // Android ScaleGestureDetector requires span >= ~27mm (~446px at 1080p)
        val minHalfSpan = (minDim * 0.18f).coerceAtLeast(90f)
        val maxHalfSpan = (minDim * 0.42f).coerceAtLeast(minHalfSpan + 60f)

        val startHalf: Float
        val endHalf: Float
        if (clampedScale >= 1.0f) {
            startHalf = minHalfSpan
            endHalf = (minHalfSpan * clampedScale).coerceIn(minHalfSpan + 60f, maxHalfSpan)
        } else {
            startHalf = (minHalfSpan / clampedScale).coerceIn(minHalfSpan + 60f, maxHalfSpan)
            endHalf = minHalfSpan
        }

        val startDx = startHalf * COS_45
        val startDy = startHalf * COS_45
        val endDx = endHalf * COS_45
        val endDy = endHalf * COS_45

        val maxX = (screenWidthPx - EDGE_PAD_PX).coerceAtLeast(EDGE_PAD_PX)
        val maxY = (screenHeightPx - EDGE_PAD_PX).coerceAtLeast(EDGE_PAD_PX)

        return PinchStrokePair(
            f1StartX = (cx - startDx).coerceIn(EDGE_PAD_PX, maxX),
            f1StartY = (cy - startDy).coerceIn(EDGE_PAD_PX, maxY),
            f1EndX = (cx - endDx).coerceIn(EDGE_PAD_PX, maxX),
            f1EndY = (cy - endDy).coerceIn(EDGE_PAD_PX, maxY),
            f2StartX = (cx + startDx).coerceIn(EDGE_PAD_PX, maxX),
            f2StartY = (cy + startDy).coerceIn(EDGE_PAD_PX, maxY),
            f2EndX = (cx + endDx).coerceIn(EDGE_PAD_PX, maxX),
            f2EndY = (cy + endDy).coerceIn(EDGE_PAD_PX, maxY)
        )
    }
}
