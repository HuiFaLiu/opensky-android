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
        MobileAction.SWIPE,
        MobileAction.SCROLL,
        MobileAction.PINCH,
        MobileAction.TYPE
    )

    private val TRANSIENT_EXACT_PACKAGES = setOf(
        "com.android.systemui",
        "com.xiaomi.xmsf",
        "com.miui.screenrecorder",
        "com.miui.securitycenter"
    )

    private val TRANSIENT_PREFIX_PACKAGES = listOf(
        "miui.systemui",
        "com.miui.systemui",
        "com.sohu.inputmethod",
        "com.baidu.input",
        "com.iflytek.inputmethod",
        "com.google.android.inputmethod",
        "com.tencent.wetype"
    )

    internal fun isTransientOverlayPackage(pkg: String): Boolean {
        val normalized = pkg.trim().lowercase()
        if (normalized.isEmpty()) return false
        return normalized in TRANSIENT_EXACT_PACKAGES ||
            TRANSIENT_PREFIX_PACKAGES.any { normalized.startsWith(it) }
    }

    private fun isRealPackageChange(
        beforePkg: String,
        currentPkg: String,
        isBlockingSystemDialog: Boolean = false
    ): Boolean {
        if (beforePkg.isBlank() || currentPkg.isBlank() || beforePkg == currentPkg) return false
        if (isBlockingSystemDialog && (
                currentPkg.trim().equals("com.miui.securitycenter", ignoreCase = true) ||
                    beforePkg.trim().equals("com.miui.securitycenter", ignoreCase = true)
                )
        ) {
            return true
        }
        return !isTransientOverlayPackage(beforePkg) &&
            !isTransientOverlayPackage(currentPkg)
    }

    fun requiresFreshFrame(steps: List<ActionStep>): Boolean =
        steps.any { it.action in UI_DEPENDENT_ACTIONS }

    fun check(
        plannedPkg: String,
        plannedUiFp: Long,
        livePkg: String,
        liveUiFp: Long,
        steps: List<ActionStep>,
        isBlockingSystemDialog: Boolean = false
    ): StaleFrameVerdict {
        if (!requiresFreshFrame(steps)) {
            return StaleFrameVerdict(StaleFrameStatus.FRESH)
        }
        if (isRealPackageChange(plannedPkg, livePkg, isBlockingSystemDialog)) {
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_PACKAGE_CHANGED,
                reason = "STALE_FRAME: Foreground app switched from $plannedPkg to $livePkg during model thinking. Aborted stale click; re-observe the current screen."
            )
        }
        // PINCH is a coordinate-based multi-touch canvas gesture (e.g. map zoom) and should not abort
        // on minor live A11y fingerprint mutations as long as the foreground package did not change.
        val needsPixelStableUi = steps.any {
            it.action in UI_DEPENDENT_ACTIONS &&
                it.action != MobileAction.TYPE &&
                it.action != MobileAction.PINCH
        }
        if (needsPixelStableUi && plannedUiFp != 0L && liveUiFp != 0L && plannedUiFp != liveUiFp) {
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_UI_MUTATED,
                reason = "STALE_FRAME: Screen UI changed while the model was thinking (async popup or transition). Aborted stale click; re-observe the updated screen."
            )
        }
        return StaleFrameVerdict(StaleFrameStatus.FRESH)
    }

    /**
     * Mid-batch safety check executed between step i and step i+1 in a Skydive-style multi-action batch.
     * Allows deterministic same-screen combos (e.g. tap search box -> type -> submit), while immediately
     * aborting coordinate/SoM follow-up taps (and trailing non-OPEN_APP/DONE actions such as WAIT or
     * SYSTEM_ACTION("back")) if an earlier action unexpectedly switched apps or mutated UI.
     */
    fun checkMidBatch(
        prevPkg: String,
        prevUiFp: Long,
        livePkg: String,
        liveUiFp: Long,
        lastExecuted: ActionStep,
        nextStep: ActionStep,
        isBlockingSystemDialog: Boolean = false
    ): StaleFrameVerdict {
        if (nextStep.abortPolicy == BatchGuardPolicy.CONTINUE) {
            return StaleFrameVerdict(StaleFrameStatus.FRESH)
        }
        if (nextStep.action != MobileAction.OPEN_APP &&
            nextStep.action != MobileAction.DONE &&
            isRealPackageChange(prevPkg, livePkg, isBlockingSystemDialog)
        ) {
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_PACKAGE_CHANGED,
                reason = "MID_BATCH_ABORT: Foreground app switched from $prevPkg to $livePkg after ${lastExecuted.action.wire}. Skipped remaining batch steps; re-observe."
            )
        }
        if (nextStep.action !in UI_DEPENDENT_ACTIONS) {
            return StaleFrameVerdict(StaleFrameStatus.FRESH)
        }
        // Typing into a newly focused input box, scrolling, or dynamically re-resolved CLICK_CONTROL
        // on the same package is expected to follow a prior action without stale-coordinate risk.
        if (nextStep.action == MobileAction.TYPE ||
            nextStep.abortPolicy == BatchGuardPolicy.ABORT_ON_PKG_CHANGE
        ) {
            return StaleFrameVerdict(StaleFrameStatus.FRESH)
        }
        val prevMutatedScreen = lastExecuted.action in setOf(
            MobileAction.TAP,
            MobileAction.LONG_PRESS,
            MobileAction.CLICK_NUMBER,
            MobileAction.CLICK_CONTROL,
            MobileAction.SWIPE,
            MobileAction.OPEN_APP
        )
        // PINCH is a coordinate-based canvas gesture and remains immune to STALE_UI_MUTATED on the same package.
        val nextNeedsStableCoords = nextStep.action in setOf(
            MobileAction.TAP,
            MobileAction.LONG_PRESS,
            MobileAction.CLICK_NUMBER,
            MobileAction.CLICK_CONTROL
        )
        if (prevMutatedScreen && nextNeedsStableCoords && prevUiFp != 0L && liveUiFp != 0L && prevUiFp != liveUiFp) {
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_UI_MUTATED,
                reason = "MID_BATCH_ABORT: UI changed unexpectedly after ${lastExecuted.action.wire} before ${nextStep.action.wire}. Skipped remaining batch steps to avoid blind tap; re-observe."
            )
        }
        return StaleFrameVerdict(StaleFrameStatus.FRESH)
    }
}
