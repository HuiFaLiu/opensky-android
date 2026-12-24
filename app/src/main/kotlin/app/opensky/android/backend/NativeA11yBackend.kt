package app.opensky.android.backend

import app.opensky.android.OpenskyAccessibilityService
import app.opensky.core.ActionLeaseKind

/**
 * Default 100% zero-root native Android AccessibilityService backend.
 * Acquires monotonic HumanPriorityArbiter leases around every action only when no valid
 * outer lease (e.g. from StepExecutionPipeline) is already active, so lease shortening
 * matches the outer leaseId.
 */
class NativeA11yBackend(
    private val serviceProvider: () -> OpenskyAccessibilityService?
) : ActionBackend {
    override val backendName: String = "NativeA11yBackend"

    override fun isReady(): Boolean = serviceProvider() != null

    private fun ensureLease(acc: OpenskyAccessibilityService, kind: ActionLeaseKind, durationMs: Long) {
        val now = System.currentTimeMillis()
        val cur = acc.humanPriorityArbiter.activeLease
        if (cur == null || now > cur.eventLeaseUntilMs) {
            acc.humanPriorityArbiter.acquireActionLease(kind, durationMs, nowMs = now)
        }
    }

    override suspend fun tapNormalized(nx: Int, ny: Int, durationMs: Long): Boolean {
        val acc = serviceProvider() ?: return false
        val kind = if (durationMs >= 400L) ActionLeaseKind.LONG_PRESS else ActionLeaseKind.TAP
        ensureLease(acc, kind, durationMs)
        return acc.tapNormalized(nx, ny, durationMs)
    }

    override suspend fun swipeNormalized(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, holdAtEndMs: Long): Boolean {
        val acc = serviceProvider() ?: return false
        ensureLease(acc, ActionLeaseKind.SWIPE, durationMs + holdAtEndMs)
        return acc.swipeNormalized(x1, y1, x2, y2, durationMs, holdAtEndMs)
    }

    override suspend fun scrollByDy(dy: Int): Boolean {
        val acc = serviceProvider() ?: return false
        ensureLease(acc, ActionLeaseKind.SWIPE, 240L)
        return acc.scrollByDy(dy)
    }

    override suspend fun clickNodeDirect(controlId: String): Boolean {
        val acc = serviceProvider() ?: return false
        ensureLease(acc, ActionLeaseKind.NODE_CLICK, 120L)
        return acc.clickNodeDirect(controlId)
    }

    override suspend fun typeText(text: String, submit: Boolean): Boolean {
        val acc = serviceProvider() ?: return false
        ensureLease(acc, ActionLeaseKind.TYPE_TEXT, 200L)
        return acc.typeText(text, submit)
    }

    override suspend fun openApp(name: String): Boolean {
        val acc = serviceProvider() ?: return false
        ensureLease(acc, ActionLeaseKind.OPEN_APP, 600L)
        return acc.openAppByName(name)
    }

    override suspend fun runSystemAction(action: String, number: Int?): Boolean {
        val acc = serviceProvider() ?: return false
        ensureLease(acc, ActionLeaseKind.SYSTEM_ACTION, 200L)
        return acc.runSystemAction(action, number)
    }
}
