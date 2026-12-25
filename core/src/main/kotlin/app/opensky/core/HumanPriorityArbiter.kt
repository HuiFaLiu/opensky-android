package app.opensky.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

enum class ArbiterState {
    IDLE,
    AGENT_ACTIVE,
    HUMAN_YIELDED,
    PAUSED_BY_USER,
    STALL_PAUSED
}

enum class ActionLeaseKind(
    val touchPadMs: Long,
    val eventPadMs: Long,
    val usesRawTouch: Boolean
) {
    TAP(touchPadMs = 180L, eventPadMs = 1_200L, usesRawTouch = true),
    LONG_PRESS(touchPadMs = 200L, eventPadMs = 1_200L, usesRawTouch = true),
    SWIPE(touchPadMs = 220L, eventPadMs = 1_200L, usesRawTouch = true),
    NODE_CLICK(touchPadMs = 120L, eventPadMs = 1_200L, usesRawTouch = true),
    TYPE_TEXT(touchPadMs = 120L, eventPadMs = 1_200L, usesRawTouch = true),
    OPEN_APP(touchPadMs = 180L, eventPadMs = 2_200L, usesRawTouch = true),
    SYSTEM_ACTION(touchPadMs = 150L, eventPadMs = 1_400L, usesRawTouch = true)
}

enum class TakeoverReason {
    OUTSIDE_PHYSICAL_TOUCH,      // Signal 1: Single-sentinel ACTION_OUTSIDE + 4-slot self-touch ring check
    GESTURE_CANCELLED_BY_HUMAN,  // Signal 2: GestureResultCallback.onCancelled()
    UNEXPECTED_A11Y_INTERACTION, // Signal 3: Non-lease Click/LongClick/Scroll/TextChanged
    FOREGROUND_APP_ESCAPE,       // Signal 4a: User switched to launcher/SystemUI/unrelated/denylisted app
    HARDWARE_KEY_STOP,           // Signal 4b: Scoped Volume-Down onKeyEvent while AGENT_ACTIVE
    SECURITY_OR_PRIVACY_BARRIER, // FLAG_SECURE / accessibilityDataSensitive / isPassword / 2x no-op click
    MANUAL_PAUSE_BUTTON,         // User tapped Pause handle/drawer button
    NO_OP_STALL                  // Repeated no-op taps / unresponsive screen
}

data class AgentActionLease(
    val leaseId: Long,
    val touchLeaseUntilMs: Long,
    val eventLeaseUntilMs: Long,
    val expectedTargetPkg: String? = null,
    val allowSystemUi: Boolean = false
)

data class PreYieldSnapshot(
    val yieldedAtMs: Long,
    val reason: TakeoverReason,
    val beforePkg: String,
    val beforeActivity: String,
    val beforeTreeHash: String,
    val activeEpochId: Long,
    val isSecurityBarrier: Boolean,
    val detail: String = ""
)

/**
 * Callback hooks wired by OverlayService / AgentOrchestrator for <50ms takeover reactions.
 * Must be non-blocking.
 */
interface HumanYieldListener {
    /**
     * @param removeAllOverlays True for SECURITY_OR_PRIVACY_BARRIER (0ms removal of L1+L2A+L2B+L3
     *                          so FLAG_WINDOW_IS_OBSCURED == 0 and FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0).
     */
    fun onYielded(snapshot: PreYieldSnapshot, removeAllOverlays: Boolean)
}

/**
 * Pure-JVM Human-First Priority Arbiter (人机抢占最高优先级仲裁器, v3.0 H-03 hardened).
 *
 * Enforces the core v3.0 invariant:
 *  - CAS-atomic state transitions in triggerYield() & pauseByUser() (zero IDLE clobber race).
 *  - 4-slot own-overlay downTimeMs ring buffer (no rapid multi-tap clobber).
 *  - Independent outside-touch timestamp tracking for Signal 3 scroll confirmation without dead-zone.
 *  - Immediately increments monotonic [epochId], invalidates in-flight leases, and atomically sets
 *    [isScreenshotAllowed] = false so zero screenshots or UI dumps occur while human is in control.
 *  - On SECURITY_OR_PRIVACY_BARRIER, requests synchronous 0ms removal of ALL overlay layers.
 */
class HumanPriorityArbiter(
    private val ownPackageName: String = "app.opensky.android",
    @Volatile var listener: HumanYieldListener? = null
) {
    private val _epochId = AtomicLong(0L)
    private val _leaseSeq = AtomicLong(0L)
    private val transitionLock = Any()
    private val _state = AtomicReference(ArbiterState.IDLE)
    private val _screenshotAllowed = AtomicBoolean(false)
    private val _activeLease = AtomicReference<AgentActionLease?>(null)
    private val ownOverlayDownTimesMs = java.util.concurrent.atomic.AtomicLongArray(4).apply {
        for (i in 0 until 4) set(i, -1L)
    }
    private val ownOverlayDownIdx = AtomicInteger(0)
    private val _lastOwnOverlayTouchWallMs = AtomicLong(-1L)
    private val _lastOutsideTouchAtMs = AtomicLong(-1L)
    private val _preYieldSnapshot = AtomicReference<PreYieldSnapshot?>(null)
    @Volatile var touchYieldEnabled: Boolean = true
    var humanFirstEnabled: Boolean
        get() = touchYieldEnabled
        set(value) {
            touchYieldEnabled = value
        }
    @Volatile private var selfCancellingGesture: Boolean = false
    @Volatile private var _lastLeaseAcquiredAtMs: Long = -1L
    @Volatile private var _lastLeaseIsAction: Boolean = false
    @Volatile private var _lastRapidLeaseOverlapAtMs: Long = -1L
    @Volatile private var _lastGestureCompletedAtMs: Long = -1L
    @Volatile private var currentForegroundPkg: String = ""
    @Volatile private var currentForegroundActivity: String = ""
    @Volatile private var currentTreeHash: String = ""

    val currentEpochId: Long get() = _epochId.get()
    val state: ArbiterState get() = _state.get()
    val isScreenshotAllowed: Boolean get() = _screenshotAllowed.get()
    val lastSnapshot: PreYieldSnapshot? get() = _preYieldSnapshot.get()
    val activeLease: AgentActionLease? get() = _activeLease.get()

    fun beginAgentTurn(
        foregroundPkg: String = currentForegroundPkg,
        activity: String = currentForegroundActivity,
        treeHash: String = currentTreeHash,
        launchGraceMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Long = synchronized(transitionLock) {
        val next = _epochId.incrementAndGet()
        currentForegroundPkg = if (foregroundPkg == ownPackageName) "" else foregroundPkg
        currentForegroundActivity = activity
        currentTreeHash = treeHash
        _lastOutsideTouchAtMs.set(-1L)
        _lastLeaseAcquiredAtMs = -1L
        _lastLeaseIsAction = false
        _lastRapidLeaseOverlapAtMs = -1L
        _lastGestureCompletedAtMs = -1L
        if (launchGraceMs > 0L) {
            val id = _leaseSeq.incrementAndGet()
            _activeLease.set(
                AgentActionLease(
                    leaseId = id,
                    touchLeaseUntilMs = nowMs + launchGraceMs,
                    eventLeaseUntilMs = nowMs + launchGraceMs + 250L,
                    expectedTargetPkg = null
                )
            )
        } else {
            _activeLease.set(null)
        }
        _state.set(ArbiterState.AGENT_ACTIVE)
        _screenshotAllowed.set(true)
        next
    }

    fun isEpochCurrent(epochId: Long): Boolean =
        _epochId.get() == epochId && _state.get() == ArbiterState.AGENT_ACTIVE

    fun updateObservationContext(pkg: String, activity: String = "", treeHash: String = "") {
        synchronized(transitionLock) {
            if (pkg.isNotBlank()) currentForegroundPkg = pkg
            if (activity.isNotBlank()) currentForegroundActivity = activity
            if (treeHash.isNotBlank()) currentTreeHash = treeHash
        }
    }

    fun forceIdle() {
        synchronized(transitionLock) {
            _epochId.incrementAndGet()
            _screenshotAllowed.set(false)
            _activeLease.set(null)
            _lastOutsideTouchAtMs.set(-1L)
            _lastLeaseAcquiredAtMs = -1L
            _lastLeaseIsAction = false
            _lastRapidLeaseOverlapAtMs = -1L
            _lastGestureCompletedAtMs = -1L
            _state.set(ArbiterState.IDLE)
        }
    }

    fun pauseByUser(nowMs: Long = System.currentTimeMillis()): Boolean {
        val snap = synchronized(transitionLock) {
            if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
            val newEpoch = _epochId.incrementAndGet()
            _screenshotAllowed.set(false)
            _activeLease.set(null)
            _lastLeaseAcquiredAtMs = -1L
            _lastLeaseIsAction = false
            _lastRapidLeaseOverlapAtMs = -1L
            _lastGestureCompletedAtMs = -1L
            val s = PreYieldSnapshot(
                yieldedAtMs = nowMs,
                reason = TakeoverReason.MANUAL_PAUSE_BUTTON,
                beforePkg = currentForegroundPkg,
                beforeActivity = currentForegroundActivity,
                beforeTreeHash = currentTreeHash,
                activeEpochId = newEpoch,
                isSecurityBarrier = false,
                detail = "user_manual_pause"
            )
            _preYieldSnapshot.set(s)
            _state.set(ArbiterState.PAUSED_BY_USER)
            s
        }
        listener?.onYielded(snap, false)
        return true
    }

    fun pauseForNoOpStall(detail: String = "consecutive_no_op_taps", nowMs: Long = System.currentTimeMillis()): Boolean {
        val snap = synchronized(transitionLock) {
            if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
            val newEpoch = _epochId.incrementAndGet()
            _screenshotAllowed.set(false)
            _activeLease.set(null)
            _lastLeaseAcquiredAtMs = -1L
            _lastLeaseIsAction = false
            _lastRapidLeaseOverlapAtMs = -1L
            _lastGestureCompletedAtMs = -1L
            val s = PreYieldSnapshot(
                yieldedAtMs = nowMs,
                reason = TakeoverReason.NO_OP_STALL,
                beforePkg = currentForegroundPkg,
                beforeActivity = currentForegroundActivity,
                beforeTreeHash = currentTreeHash,
                activeEpochId = newEpoch,
                isSecurityBarrier = false,
                detail = detail
            )
            _preYieldSnapshot.set(s)
            _state.set(ArbiterState.STALL_PAUSED)
            s
        }
        listener?.onYielded(snap, false)
        return true
    }

    fun acquireActionLease(
        kind: ActionLeaseKind,
        durationMs: Long,
        targetPkg: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): AgentActionLease {
        val id = _leaseSeq.incrementAndGet()
        val safeDur = durationMs.coerceAtLeast(0L)
        val touchUntil = if (kind.usesRawTouch) nowMs + safeDur + kind.touchPadMs else 0L
        val eventUntil = nowMs + safeDur + kind.eventPadMs
        val allowSystemUi = kind == ActionLeaseKind.OPEN_APP || kind == ActionLeaseKind.SYSTEM_ACTION
        val lease = AgentActionLease(id, touchUntil, eventUntil, targetPkg, allowSystemUi)
        synchronized(transitionLock) {
            if (_state.get() == ArbiterState.AGENT_ACTIVE) {
                val prev = _activeLease.get()
                if (prev != null && _lastLeaseIsAction && nowMs <= prev.touchLeaseUntilMs) {
                    _lastRapidLeaseOverlapAtMs = nowMs
                }
                _lastLeaseAcquiredAtMs = nowMs
                _lastLeaseIsAction = true
                _activeLease.set(lease)
            }
        }
        return lease
    }

    /** Called immediately inside GestureResultCallback.onCompleted() to close trailing touch window. */
    fun shortenTouchLeaseAfterGestureComplete(leaseId: Long, nowMs: Long = System.currentTimeMillis()) {
        while (true) {
            val cur = _activeLease.get() ?: return
            if (cur.leaseId != leaseId) return
            val shortened = cur.copy(
                touchLeaseUntilMs = minOf(cur.touchLeaseUntilMs, nowMs + 120L),
                eventLeaseUntilMs = minOf(cur.eventLeaseUntilMs, nowMs + 250L)
            )
            if (_activeLease.compareAndSet(cur, shortened)) {
                _lastGestureCompletedAtMs = nowMs
                return
            }
        }
    }

    fun clearLeaseIfMatches(leaseId: Long) {
        val cur = _activeLease.get() ?: return
        if (cur.leaseId == leaseId) {
            _activeLease.compareAndSet(cur, null)
        }
    }

    fun markSelfCancellingGesture(active: Boolean) {
        selfCancellingGesture = active
    }

    // --- Signal 1: Single-sentinel ACTION_OUTSIDE + 4-slot self-overlay ring buffer ---
    fun onOwnOverlayTouchDown(downTimeMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (downTimeMs > 0L) {
            val slot = ownOverlayDownIdx.getAndIncrement() and 3
            ownOverlayDownTimesMs.set(slot, downTimeMs)
        }
        _lastOwnOverlayTouchWallMs.set(nowMs)
    }

    private fun isOwnOverlayDownTime(downTimeMs: Long): Boolean {
        if (downTimeMs <= 0L) return false
        for (i in 0 until 4) {
            if (ownOverlayDownTimesMs.get(i) == downTimeMs) return true
        }
        return false
    }

    /** Records an outside physical touch timestamp independently of yield state (used by Signal 3 scroll confirmation). */
    fun noteOutsideTouchTimestamp(nowMs: Long = System.currentTimeMillis()) {
        _lastOutsideTouchAtMs.set(nowMs)
    }

    fun hasRecentOutsideTouch(withinMs: Long = 1_200L, nowMs: Long = System.currentTimeMillis()): Boolean {
        val t = _lastOutsideTouchAtMs.get()
        return t >= 0L && (nowMs - t) in 0L..withinMs
    }

    fun onOutsideTouchDetected(downTimeMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (isOwnOverlayDownTime(downTimeMs)) return false
        val ownWall = _lastOwnOverlayTouchWallMs.get()
        if (ownWall >= 0L && (nowMs - ownWall) in 0L..350L) return false
        if (!touchYieldEnabled) return false
        val lease = _activeLease.get()
        if (lease != null && nowMs <= lease.touchLeaseUntilMs) return false
        _lastOutsideTouchAtMs.set(nowMs)
        if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
        return triggerYield(TakeoverReason.OUTSIDE_PHYSICAL_TOUCH, nowMs, removeAllOverlays = false)
    }

    // --- Signal 2: GestureResultCallback.onCancelled() ---
    fun onGestureCancelledBySystem(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (selfCancellingGesture || !touchYieldEnabled) return false
        if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
        // Suppress self-induced cancellations during rapid batch clicks (e.g. calculator digits/operators)
        // when no real outside physical touch has corroborated a human takeover.
        if (!hasRecentOutsideTouch(withinMs = 600L, nowMs = nowMs)) {
            val overlapAt = _lastRapidLeaseOverlapAtMs
            if (overlapAt >= 0L && (nowMs - overlapAt) in 0L..400L) return false
            val completedAt = _lastGestureCompletedAtMs
            if (completedAt >= 0L && (nowMs - completedAt) in 0L..250L) return false
            val acquiredAt = _lastLeaseAcquiredAtMs
            if (_lastLeaseIsAction && acquiredAt >= 0L && (nowMs - acquiredAt) in 0L..320L) return false
        }
        return triggerYield(TakeoverReason.GESTURE_CANCELLED_BY_HUMAN, nowMs, removeAllOverlays = false)
    }

    // --- Signal 3: Accessibility user interaction events ---
    // Matches android.view.accessibility.AccessibilityEvent constants:
    //   TYPE_VIEW_CLICKED = 0x01, TYPE_VIEW_LONG_CLICKED = 0x02,
    //   TYPE_VIEW_TEXT_CHANGED = 0x10, TYPE_VIEW_SCROLLED = 0x1000
    fun onAccessibilityUserEvent(
        eventType: Int,
        pkg: String,
        scrollDelta: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!touchYieldEnabled) return false
        if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
        if (pkg.isEmpty() || pkg == ownPackageName) return false
        val lease = _activeLease.get()
        if (lease != null && nowMs <= lease.eventLeaseUntilMs) return false

        val isScroll = (eventType == 0x1000)
        if (isScroll) {
            val lastTouch = _lastOutsideTouchAtMs.get()
            val recentTouch = lastTouch >= 0L && (nowMs - lastTouch) in 0L..600L
            if (!recentTouch && abs(scrollDelta) < 120) return false
        }
        val isUserEvent = eventType == 0x01 || eventType == 0x02 || eventType == 0x10 || isScroll
        if (!isUserEvent) return false
        return triggerYield(TakeoverReason.UNEXPECTED_A11Y_INTERACTION, nowMs, removeAllOverlays = false)
    }

    // --- Signal 4a: Foreground escape ---
    fun onWindowChanged(
        newPkg: String,
        newActivity: String = "",
        isSystemLauncherOrUi: Boolean = false,
        isPrivacyDenylisted: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
        if (newPkg.isEmpty() || newPkg == ownPackageName) return false
        if (isPrivacyDenylisted) {
            return triggerYield(
                reason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER,
                nowMs = nowMs,
                removeAllOverlays = true,
                detail = "privacy_denylist:$newPkg"
            )
        }
        val lease = _activeLease.get()
        if (lease != null && nowMs <= lease.eventLeaseUntilMs) {
            val allowedByLease = (!isSystemLauncherOrUi || lease.allowSystemUi) &&
                (lease.expectedTargetPkg == null || lease.expectedTargetPkg == newPkg)
            if (allowedByLease) {
                synchronized(transitionLock) {
                    if (!isSystemLauncherOrUi) currentForegroundPkg = newPkg
                    if (newActivity.isNotBlank()) currentForegroundActivity = newActivity
                }
                return false
            }
        }
        if (!touchYieldEnabled) return false
        if (isSystemLauncherOrUi || (currentForegroundPkg.isNotBlank() && newPkg != currentForegroundPkg)) {
            return triggerYield(
                reason = TakeoverReason.FOREGROUND_APP_ESCAPE,
                nowMs = nowMs,
                removeAllOverlays = false,
                detail = "$currentForegroundPkg->$newPkg"
            )
        }
        return false
    }

    // --- Signal 4b: Scoped hardware key stop (Volume-Down only when AGENT_ACTIVE) ---
    fun onHardwareStopKey(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (_state.get() != ArbiterState.AGENT_ACTIVE) return false
        return triggerYield(TakeoverReason.HARDWARE_KEY_STOP, nowMs, removeAllOverlays = false)
    }

    // --- Security / Privacy Barrier (0ms full overlay teardown + screenshot block) ---
    fun onSecurityBarrierDetected(reason: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (_state.get() == ArbiterState.IDLE) return false
        return triggerYield(
            reason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER,
            nowMs = nowMs,
            removeAllOverlays = true,
            detail = reason
        )
    }

    /**
     * Resumes from HUMAN_YIELDED / PAUSED_BY_USER and synthesizes the [HUMAN_INTERVENED_RESUME]
     * prompt context header so the VLM re-anchors on the new screen state without repeating
     * already-completed manual steps.
     */
    fun resumeFromYield(
        afterPkg: String,
        afterActivity: String = "",
        afterTreeHash: String = "",
        userNote: String? = null
    ): String {
        val snap = synchronized(transitionLock) {
            val s = _preYieldSnapshot.getAndSet(null)
            beginAgentTurn(foregroundPkg = afterPkg, activity = afterActivity, treeHash = afterTreeHash, launchGraceMs = 900L)
            s
        }
        val pkgChanged = snap != null && snap.beforePkg.isNotBlank() && snap.beforePkg != afterPkg
        val treeChanged = snap != null && snap.beforeTreeHash.isNotBlank() && snap.beforeTreeHash != afterTreeHash
        val reasonTag = snap?.reason?.name ?: "MANUAL_RESUME"
        val notePart = if (!userNote.isNullOrBlank()) " user_note=\"${userNote.trim().take(120)}\"" else ""
        return "[HUMAN_INTERVENED_RESUME reason=$reasonTag before_pkg=${snap?.beforePkg.orEmpty()} " +
            "after_pkg=$afterPkg pkg_changed=$pkgChanged tree_changed=$treeChanged$notePart] " +
            "The user manually took over and now handed control back. Re-inspect the fresh screen and continue from the current state without repeating steps the user already completed."
    }

    private fun triggerYield(
        reason: TakeoverReason,
        nowMs: Long,
        removeAllOverlays: Boolean,
        detail: String = ""
    ): Boolean {
        val isSecurity = removeAllOverlays || reason == TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
        val isAlwaysAllowedOverride = isSecurity ||
            reason == TakeoverReason.HARDWARE_KEY_STOP ||
            reason == TakeoverReason.MANUAL_PAUSE_BUTTON ||
            reason == TakeoverReason.NO_OP_STALL
        if (!touchYieldEnabled && !isAlwaysAllowedOverride) return false
        val snapAndSec = synchronized(transitionLock) {
            val currentState: ArbiterState = _state.get() ?: return false
            when (currentState) {
                ArbiterState.IDLE -> return false
                ArbiterState.AGENT_ACTIVE -> {
                    val newEpoch = _epochId.incrementAndGet()
                    _screenshotAllowed.set(false)
                    _activeLease.set(null)
                    val s = PreYieldSnapshot(
                        yieldedAtMs = nowMs,
                        reason = reason,
                        beforePkg = currentForegroundPkg,
                        beforeActivity = currentForegroundActivity,
                        beforeTreeHash = currentTreeHash,
                        activeEpochId = newEpoch,
                        isSecurityBarrier = isSecurity,
                        detail = detail
                    )
                    _preYieldSnapshot.set(s)
                    _state.set(ArbiterState.HUMAN_YIELDED)
                    s to isSecurity
                }
                ArbiterState.HUMAN_YIELDED, ArbiterState.PAUSED_BY_USER, ArbiterState.STALL_PAUSED -> {
                    if (!isSecurity) return false
                    val newEpoch = _epochId.incrementAndGet()
                    _screenshotAllowed.set(false)
                    _activeLease.set(null)
                    val s = PreYieldSnapshot(
                        yieldedAtMs = nowMs,
                        reason = reason,
                        beforePkg = currentForegroundPkg,
                        beforeActivity = currentForegroundActivity,
                        beforeTreeHash = currentTreeHash,
                        activeEpochId = newEpoch,
                        isSecurityBarrier = true,
                        detail = detail
                    )
                    _preYieldSnapshot.set(s)
                    s to true
                }
            }
        }
        listener?.onYielded(snapAndSec.first, snapAndSec.second)
        return true
    }
}
