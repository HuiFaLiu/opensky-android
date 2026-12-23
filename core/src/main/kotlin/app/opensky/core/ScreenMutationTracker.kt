package app.opensky.core

/**
 * Lightweight event-driven Background Screen Watcher (v3.0 M3).
 *
 * Enhancements over v2.9:
 *  - Busy-screen animation suppression: ignores repeated TYPE_WINDOW_CONTENT_CHANGED mutations
 *    when [controlTableHash] is unchanged and mutations stay inside an already-animating [regionKey].
 *  - Event listener hook for SharedFlow-backed zero-polling `waitForUiQuiet()`.
 */
class ScreenMutationTracker(
    private val capacity: Int = 16,
    private val contentThrottleMs: Long = 180L,
    @Volatile var onMutationRecorded: ((MutationEvent) -> Unit)? = null
) {
    data class MutationEvent(
        val timestampMs: Long,
        val packageName: String,
        val isWindowChange: Boolean,
        val summary: String = "",
        val regionKey: String? = null,
        val controlTableHash: Long = 0L
    )

    private val ring = ArrayDeque<MutationEvent>(capacity)
    private var lastContentEventMs: Long = 0L
    private var lastControlTableHash: Long = 0L
    private var lastAnimatingRegionKey: String? = null
    private var consecutiveSameRegionCount: Int = 0
    @Volatile var latestPackage: String = ""
        private set
    @Volatile var lastEventMs: Long = 0L
        private set

    fun recordEvent(
        timestampMs: Long,
        packageName: String,
        isWindowChange: Boolean,
        summary: String = "",
        regionKey: String? = null,
        controlTableHash: Long = 0L
    ): Boolean {
        val emitted = recordEventLocked(timestampMs, packageName, isWindowChange, summary, regionKey, controlTableHash)
        if (emitted != null) {
            onMutationRecorded?.invoke(emitted)
            return true
        }
        return false
    }

    @Synchronized
    private fun recordEventLocked(
        timestampMs: Long,
        packageName: String,
        isWindowChange: Boolean,
        summary: String,
        regionKey: String?,
        controlTableHash: Long
    ): MutationEvent? {
        val pkg = packageName.trim()
        val pkgChanged = pkg.isNotEmpty() && pkg != latestPackage

        // Busy-screen animation suppression: repeated content-only mutations in the same region
        // with an identical normalized control-table fingerprint are suppressed after the 1st hit.
        if (!isWindowChange && !pkgChanged &&
            controlTableHash != 0L && controlTableHash == lastControlTableHash &&
            !regionKey.isNullOrBlank() && regionKey == lastAnimatingRegionKey
        ) {
            consecutiveSameRegionCount += 1
            if (consecutiveSameRegionCount >= 2) {
                return null
            }
        } else {
            consecutiveSameRegionCount = if (!isWindowChange && !regionKey.isNullOrBlank()) 1 else 0
            lastAnimatingRegionKey = if (isWindowChange || pkgChanged) null else regionKey
            if (controlTableHash != 0L) lastControlTableHash = controlTableHash
        }

        if (!isWindowChange && !pkgChanged && (timestampMs - lastContentEventMs) < contentThrottleMs) {
            return null
        }
        lastContentEventMs = timestampMs
        if (pkg.isNotEmpty()) {
            latestPackage = pkg
        }
        lastEventMs = maxOf(lastEventMs, timestampMs)
        if (ring.size >= capacity) {
            ring.removeFirst()
        }
        val ev = MutationEvent(
            timestampMs = timestampMs,
            packageName = pkg.ifEmpty { latestPackage },
            isWindowChange = isWindowChange || pkgChanged,
            summary = summary,
            regionKey = regionKey,
            controlTableHash = controlTableHash
        )
        ring.addLast(ev)
        return ev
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
        lastControlTableHash = 0L
        lastAnimatingRegionKey = null
        consecutiveSameRegionCount = 0
        latestPackage = ""
        lastEventMs = 0L
    }
}
