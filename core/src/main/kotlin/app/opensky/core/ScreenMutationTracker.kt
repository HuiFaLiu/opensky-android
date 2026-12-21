package app.opensky.core

/**
 * Lightweight event-driven Background Screen Watcher (后台零轮询盯屏队列).
 *
 * Fed by Android AccessibilityEvent (TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOW_CONTENT_CHANGED)
 * or simulated environment events with ~180ms throttling for content mutations while window/package
 * transitions are always recorded immediately.
 *
 * Enables two zero-token optimizations:
 *  1. Zero-IPC Fast Path for StaleFrameGuard: if mutationCountSince(thinkStartMs) == 0,
 *     the screen did not change while the VLM was thinking.
 *  2. Proactive Loading Wait: detects when transient loading/skeleton mutations settle
 *     (isScreenQuietFor) without burning LLM turns on WAIT.
 */
class ScreenMutationTracker(
    private val capacity: Int = 16,
    private val contentThrottleMs: Long = 180L
) {
    data class MutationEvent(
        val timestampMs: Long,
        val packageName: String,
        val isWindowChange: Boolean,
        val summary: String = ""
    )

    private val ring = ArrayDeque<MutationEvent>(capacity)
    private var lastContentEventMs: Long = 0L
    @Volatile var latestPackage: String = ""
        private set
    @Volatile var lastEventMs: Long = 0L
        private set

    @Synchronized
    fun recordEvent(
        timestampMs: Long,
        packageName: String,
        isWindowChange: Boolean,
        summary: String = ""
    ): Boolean {
        val pkg = packageName.trim()
        val pkgChanged = pkg.isNotEmpty() && pkg != latestPackage
        if (!isWindowChange && !pkgChanged && (timestampMs - lastContentEventMs) < contentThrottleMs) {
            return false
        }
        lastContentEventMs = timestampMs
        if (pkg.isNotEmpty()) {
            latestPackage = pkg
        }
        lastEventMs = maxOf(lastEventMs, timestampMs)
        if (ring.size >= capacity) {
            ring.removeFirst()
        }
        ring.addLast(MutationEvent(timestampMs, pkg.ifEmpty { latestPackage }, isWindowChange || pkgChanged, summary))
        return true
    }

    @Synchronized
    fun mutationCountSince(sinceMs: Long): Int = ring.count { it.timestampMs > sinceMs }

    @Synchronized
    fun hasWindowOrPackageChangeSince(sinceMs: Long, expectedPackage: String): Boolean {
        if (expectedPackage.isNotBlank() && latestPackage.isNotBlank() && latestPackage != expectedPackage) {
            return true
        }
        return ring.any { it.timestampMs > sinceMs && it.isWindowChange }
    }

    /** Returns true when no screen mutation has occurred for at least [quietWindowMs]. */
    @Synchronized
    fun isScreenQuietFor(quietWindowMs: Long, nowMs: Long): Boolean {
        if (lastEventMs == 0L) return true
        return (nowMs - lastEventMs) >= quietWindowMs
    }

    @Synchronized
    fun recentEvents(limit: Int = 6): List<MutationEvent> = ring.takeLast(limit.coerceAtLeast(1))

    @Synchronized
    fun reset() {
        ring.clear()
        lastContentEventMs = 0L
        latestPackage = ""
        lastEventMs = 0L
    }
}
