package app.opensky.core

/**
 * Port of opensky/app/zoom.js:
 * Validates close-up zoom regions on the 0..1000 normalized screen, enforces max 3 close-ups per request,
 * and maps coordinates returned from a close-up image (0..1000 inside crop) back to full-screen 0..1000.
 */
object ZoomMapper {
    const val MAX_ZOOM_PER_REQUEST = 3

    const val DETAIL_PROMPT =
        "Close-up only. Use 0 to 1000 across this close-up image, starting at its top left. " +
        "Ignore earlier coordinates. Answer, give ONE action at a point in this image, or wait to return to the full screen. Never guess."

    const val FULL_PROMPT = "Full screen again. Use full-screen 0..1000 coordinates."

    fun isValidRegion(region: ZoomRegion?): Boolean {
        if (region == null) return false
        return region.x in 0..990 &&
            region.y in 0..990 &&
            region.w in 10..500 &&
            region.h in 10..500 &&
            region.x + region.w <= 1000 &&
            region.y + region.h <= 1000
    }

    fun fromStep(step: ActionStep): ZoomRegion? {
        if (step.action != MobileAction.ZOOM) return null
        val x = step.x ?: return null
        val y = step.y ?: return null
        val w = step.w ?: return null
        val h = step.h ?: return null
        val r = ZoomRegion(x, y, w, h)
        return if (isValidRegion(r)) r else null
    }

    /**
     * Maps a normalized (0..1000) point inside [crop] back to full-screen normalized (0..1000) coordinates.
     * Matches opensky/app/zoom.js: keep point strictly inside the cropped region.
     */
    fun mapPointToFullScreen(nxInCrop: Int, nyInCrop: Int, crop: ZoomRegion): Pair<Int, Int> {
        val cx = nxInCrop.coerceIn(0, 1000)
        val cy = nyInCrop.coerceIn(0, 1000)
        val fullX = kotlin.math.round(crop.x + (cx / 1000.0) * crop.w).toInt().coerceIn(crop.x, (crop.x + crop.w).coerceAtMost(1000))
        val fullY = kotlin.math.round(crop.y + (cy / 1000.0) * crop.h).toInt().coerceIn(crop.y, (crop.y + crop.h).coerceAtMost(1000))
        return fullX.coerceIn(0, 1000) to fullY.coerceIn(0, 1000)
    }

    /**
     * Translates a step whose coordinates were chosen on a close-up image back to full-screen coordinates.
     */
    fun mapStepToFullScreen(step: ActionStep, crop: ZoomRegion): ActionStep {
        val mapped1 = if (step.x != null && step.y != null) {
            mapPointToFullScreen(step.x, step.y, crop)
        } else null
        val mapped2 = if (step.x2 != null && step.y2 != null) {
            mapPointToFullScreen(step.x2, step.y2, crop)
        } else null
        val mappedX = mapped1?.first ?: step.x
        val mappedY = mapped1?.second ?: step.y
        val mappedW = if (step.action == MobileAction.ZOOM && step.w != null && mappedX != null) {
            kotlin.math.round((step.w / 1000.0) * crop.w).toInt().coerceIn(10, (1000 - mappedX).coerceAtLeast(10))
        } else step.w
        val mappedH = if (step.action == MobileAction.ZOOM && step.h != null && mappedY != null) {
            kotlin.math.round((step.h / 1000.0) * crop.h).toInt().coerceIn(10, (1000 - mappedY).coerceAtLeast(10))
        } else step.h
        return step.copy(
            x = mappedX,
            y = mappedY,
            x2 = mapped2?.first ?: step.x2,
            y2 = mapped2?.second ?: step.y2,
            w = mappedW,
            h = mappedH
        )
    }
}
