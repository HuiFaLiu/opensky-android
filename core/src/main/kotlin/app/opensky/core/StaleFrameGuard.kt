package app.opensky.core

import java.util.Locale
import kotlin.math.abs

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
    val reason: String? = null,
    val animationSuppressed: Boolean = false
) {
    val isStale: Boolean get() = status != StaleFrameStatus.FRESH
}

object StaleFrameGuard {
    const val MAX_ANIMATION_PIXEL_DIFF_RATIO = 0.35f
    const val MIN_ANCHOR_OVERLAP_RATIO = 0.65f
    private const val BOUNDS_PROXIMITY_TOLERANCE = 35
    private const val TIGHT_BOUNDS_PROXIMITY_TOLERANCE = 20

    private val TIMESTAMP_REGEX = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
    private val COUNTER_REGEX = Regex("""\d+(?:\.\d+)?(?:[kKmMwW万亿]|(?:\+))?""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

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

    private fun isVolatileProgressControl(control: NormalizedControl): Boolean {
        val role = control.role.trim().lowercase()
        if (role == "seekbar" || role == "slider") return true
        val cls = control.className.trim().lowercase()
        return cls.contains("progressbar") || cls.contains("seekbar")
    }

    private fun normalizeAnchorText(raw: String): String {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) return ""
        val noTimestamps = TIMESTAMP_REGEX.replace(trimmed, "<t>")
        val noCounters = COUNTER_REGEX.replace(noTimestamps, "<n>")
        return WHITESPACE_REGEX.replace(noCounters, " ").trim()
    }

    private fun hasMeaningfulText(normalizedText: String): Boolean {
        if (normalizedText.isEmpty()) return false
        val stripped = normalizedText.replace("<t>", "").replace("<n>", "").trim()
        return stripped.isNotEmpty()
    }

    private fun isWithinBoundsProximity(
        a: NormalizedControl,
        b: NormalizedControl,
        tolerance: Int
    ): Boolean = abs(a.centerX - b.centerX) <= tolerance && abs(a.centerY - b.centerY) <= tolerance

    private fun controlsStructurallyMatch(
        before: NormalizedControl,
        after: NormalizedControl
    ): Boolean {
        val roleBefore = before.role.trim().lowercase()
        val roleAfter = after.role.trim().lowercase()
        if (roleBefore != roleAfter) return false

        val idBefore = before.id.trim()
        val idAfter = after.id.trim()
        if (idBefore.isNotEmpty() && idBefore == idAfter &&
            isWithinBoundsProximity(before, after, BOUNDS_PROXIMITY_TOLERANCE)
        ) {
            return true
        }

        val normBefore = normalizeAnchorText(before.name)
        val normAfter = normalizeAnchorText(after.name)
        if (hasMeaningfulText(normBefore) && normBefore == normAfter &&
            isWithinBoundsProximity(before, after, BOUNDS_PROXIMITY_TOLERANCE)
        ) {
            return true
        }

        if (normBefore == normAfter &&
            isWithinBoundsProximity(before, after, TIGHT_BOUNDS_PROXIMITY_TOLERANCE)
        ) {
            return true
        }

        return false
    }

    /**
     * Pure, deterministic check distinguishing localized busy-screen animations
     * (feed videos, GIFs, live timestamps/counters, progress bars) from genuine page transitions.
     *
     * Note: `:core` defines [NormalizedControl] in `ControlNormalizer.kt` (there is no `UiControl` type).
     */
    fun isLikelyBusyScreenAnimation(
        beforePackage: String,
        afterPackage: String,
        beforeControls: List<NormalizedControl>,
        afterControls: List<NormalizedControl>,
        pixelDiffRatio: Float = 0f,
    ): Boolean {
        if (beforePackage.isBlank() || beforePackage != afterPackage) return false
        if (pixelDiffRatio.isNaN() || pixelDiffRatio > MAX_ANIMATION_PIXEL_DIFF_RATIO) return false
        if (beforeControls.isEmpty() || afterControls.isEmpty()) return false

        val beforeAnchors = beforeControls.filterNot(::isVolatileProgressControl)
        val afterAnchors = afterControls.filterNot(::isVolatileProgressControl)
        if (beforeAnchors.isEmpty() || afterAnchors.isEmpty()) return false

        val usedAfter = BooleanArray(afterAnchors.size)
        var matched = 0
        for (b in beforeAnchors) {
            val matchIndex = afterAnchors.indices.firstOrNull { idx ->
                !usedAfter[idx] && controlsStructurallyMatch(b, afterAnchors[idx])
            }
            if (matchIndex != null) {
                usedAfter[matchIndex] = true
                matched++
            }
        }

        val denominator = maxOf(beforeAnchors.size, afterAnchors.size)
        val overlap = matched.toFloat() / denominator.toFloat()
        return overlap >= MIN_ANCHOR_OVERLAP_RATIO
    }

    private fun containsNormalizedPoint(control: NormalizedControl, x: Int, y: Int): Boolean {
        val left = (control.left * 1000.0).toInt()
        val top = (control.top * 1000.0).toInt()
        val right = ((control.left + control.width) * 1000.0).toInt()
        val bottom = ((control.top + control.height) * 1000.0).toInt()
        return x in left..right && y in top..bottom
    }

    private fun isTargetControlIntact(
        step: ActionStep,
        beforeControls: List<NormalizedControl>,
        afterControls: List<NormalizedControl>
    ): Boolean {
        return when (step.action) {
        MobileAction.CLICK_NUMBER -> {
            val idx = (step.number ?: return false) - 1
            idx in beforeControls.indices &&
                idx in afterControls.indices &&
                controlsStructurallyMatch(beforeControls[idx], afterControls[idx])
        }
        MobileAction.CLICK_CONTROL -> {
            val query = step.text?.trim()?.lowercase().orEmpty()
            if (query.isEmpty()) return false
            val targetBefore = beforeControls.firstOrNull {
                it.id.trim().equals(query, ignoreCase = true) ||
                    it.name.trim().lowercase() == query ||
                    it.name.trim().lowercase().contains(query)
            } ?: return false
            afterControls.any { controlsStructurallyMatch(targetBefore, it) }
        }
        MobileAction.TAP, MobileAction.LONG_PRESS -> {
            val x = step.x ?: return false
            val y = step.y ?: return false
            val targetBefore = beforeControls.firstOrNull { containsNormalizedPoint(it, x, y) }
                ?: beforeControls.minByOrNull { abs(it.centerX - x) + abs(it.centerY - y) }
                    ?.takeIf { abs(it.centerX - x) <= BOUNDS_PROXIMITY_TOLERANCE && abs(it.centerY - y) <= BOUNDS_PROXIMITY_TOLERANCE }
            if (targetBefore == null) {
                true
            } else {
                afterControls.any {
                    controlsStructurallyMatch(targetBefore, it) &&
                        (containsNormalizedPoint(it, x, y) ||
                            (abs(it.centerX - x) <= BOUNDS_PROXIMITY_TOLERANCE &&
                                abs(it.centerY - y) <= BOUNDS_PROXIMITY_TOLERANCE))
                }
            }
        }
        else -> true
        }
    }

    fun requiresFreshFrame(steps: List<ActionStep>): Boolean =
        steps.any { it.action in UI_DEPENDENT_ACTIONS }

    @JvmOverloads
    fun check(
        plannedPkg: String,
        plannedUiFp: Long,
        livePkg: String,
        liveUiFp: Long,
        steps: List<ActionStep>,
        isBlockingSystemDialog: Boolean = false,
        beforeControls: List<NormalizedControl> = emptyList(),
        afterControls: List<NormalizedControl> = emptyList(),
        pixelDiffRatio: Float = 0f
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
        val stableSteps = steps.filter {
            it.action in UI_DEPENDENT_ACTIONS &&
                it.action != MobileAction.TYPE &&
                it.action != MobileAction.PINCH
        }
        if (stableSteps.isNotEmpty() && plannedUiFp != 0L && liveUiFp != 0L && plannedUiFp != liveUiFp) {
            val animationSuppressed = isLikelyBusyScreenAnimation(
                beforePackage = plannedPkg,
                afterPackage = livePkg,
                beforeControls = beforeControls,
                afterControls = afterControls,
                pixelDiffRatio = pixelDiffRatio
            ) && stableSteps.all { step -> isTargetControlIntact(step, beforeControls, afterControls) }
            if (animationSuppressed) {
                return StaleFrameVerdict(
                    status = StaleFrameStatus.FRESH,
                    reason = "ANIMATION_SUPPRESSED: UI fingerprint changed within $plannedPkg, but structural anchors remain stable and target controls are intact (pixelDiff=${String.format(Locale.US, "%.2f", pixelDiffRatio)}).",
                    animationSuppressed = true
                )
            }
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
    @JvmOverloads
    fun checkMidBatch(
        prevPkg: String,
        prevUiFp: Long,
        livePkg: String,
        liveUiFp: Long,
        lastExecuted: ActionStep,
        nextStep: ActionStep,
        isBlockingSystemDialog: Boolean = false,
        beforeControls: List<NormalizedControl> = emptyList(),
        afterControls: List<NormalizedControl> = emptyList(),
        pixelDiffRatio: Float = 0f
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
            val animationSuppressed = isLikelyBusyScreenAnimation(
                beforePackage = prevPkg,
                afterPackage = livePkg,
                beforeControls = beforeControls,
                afterControls = afterControls,
                pixelDiffRatio = pixelDiffRatio
            ) && isTargetControlIntact(nextStep, beforeControls, afterControls)
            if (animationSuppressed) {
                return StaleFrameVerdict(
                    status = StaleFrameStatus.FRESH,
                    reason = "ANIMATION_SUPPRESSED: UI fingerprint changed within $prevPkg after ${lastExecuted.action.wire}, but structural anchors remain stable and ${nextStep.action.wire} target is intact.",
                    animationSuppressed = true
                )
            }
            return StaleFrameVerdict(
                status = StaleFrameStatus.STALE_UI_MUTATED,
                reason = "MID_BATCH_ABORT: UI changed unexpectedly after ${lastExecuted.action.wire} before ${nextStep.action.wire}. Skipped remaining batch steps to avoid blind tap; re-observe."
            )
        }
        return StaleFrameVerdict(StaleFrameStatus.FRESH)
    }
}
