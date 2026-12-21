package app.opensky.core

/**
 * Zero-token pre-execution Stale-Frame Guard inspired by MiniSkydive's thinking-period frame monitoring.
 *
 * Prevents blind-clicking outdated coordinates/control numbers when an async popup, splash dismissal,
 * or foreground app switch occurs while the VLM was thinking.
 */
enum class StaleFrameStatus {
    FRESH,
    STALE_PACKAGE_CHANGED,
    STALE_UI_MUTATED
}

data class StaleFrameVerdict(
    val status: StaleFrameStatus,
    val reason: String? = null
) {
    val isStale: Boolean get() = status != StaleFrameStatus.FRESH
}

object StaleFrameGuard {
    private val UI_DEPENDENT_ACTIONS = setOf(
        MobileAction.TAP,
        MobileAction.LONG_PRESS,
        MobileAction.CLICK_NUMBER,
        MobileAction.CLICK_CONTROL,
        MobileAction.SWIPE
    )

    fun requiresFreshFrame(steps: List<ActionStep>): Boolean =
        steps.any { it.action in UI_DEPENDENT_ACTIONS }

    fun check(
        plannedPkg: String,
        plannedUiFp: Long,
        livePkg: String,
        liveUiFp: Long,
        steps: List<ActionStep>
    ): StaleFrameVerdict {
        if (!requiresFreshFrame(steps)) {
            return StaleFrameVerdict(StaleFrameStatus.FRESH)
        }
        if (plannedPkg.isNotBlank() && livePkg.isNotBlank() && plannedPkg != livePkg) {
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_PACKAGE_CHANGED,
                reason = "STALE_FRAME: Foreground app switched from $plannedPkg to $livePkg during model thinking. Aborted stale click; re-observe the current screen."
            )
        }
        if (plannedUiFp != 0L && liveUiFp != 0L && plannedUiFp != liveUiFp) {
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_UI_MUTATED,
                reason = "STALE_FRAME: Screen UI changed while the model was thinking (async popup or transition). Aborted stale click; re-observe the updated screen."
            )
        }
        return StaleFrameVerdict(StaleFrameStatus.FRESH)
    }
}
