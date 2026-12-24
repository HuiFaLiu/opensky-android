package app.opensky.core.duplex

import java.util.PriorityQueue

/**
 * Handle returned by [FakeClock] scheduling methods allowing deterministic cancellation.
 */
interface Cancellable {
    val isCancelled: Boolean
    fun cancel()
}

/**
 * Pure-JVM deterministic virtual clock backed by a min-heap ordered by `(runAtMs, seq)`.
 *
 * Guarantees FIFO execution order for tasks scheduled at the exact same timestamp and
 * executes zero wall-clock sleeps.
 */
class FakeClock(initialTimeMs: Long = 0L) {

    private class ScheduledTask(
        val runAtMs: Long,
        val seq: Long,
        val block: () -> Unit
    ) : Comparable<ScheduledTask>, Cancellable {
        @Volatile
        override var isCancelled: Boolean = false
            private set

        override fun cancel() {
            isCancelled = true
        }

        override fun compareTo(other: ScheduledTask): Int {
            val timeCmp = runAtMs.compareTo(other.runAtMs)
            return if (timeCmp != 0) timeCmp else seq.compareTo(other.seq)
        }
    }

    var nowMs: Long = initialTimeMs
        private set

    private var nextSeq: Long = 0L
    private val queue = PriorityQueue<ScheduledTask>()

    val pendingCount: Int
        get() = queue.count { !it.isCancelled }

    /**
     * Schedules [block] to run after [delayMs] virtual milliseconds from [nowMs].
     */
    fun scheduleAfter(delayMs: Long, block: () -> Unit): Cancellable {
        require(delayMs >= 0L) { "delayMs must be non-negative, got $delayMs" }
        val task = ScheduledTask(
            runAtMs = nowMs + delayMs,
            seq = nextSeq++,
            block = block
        )
        queue.add(task)
        return task
    }

    /**
     * Schedules [block] to run at exact virtual timestamp [atMs].
     */
    fun scheduleAt(atMs: Long, block: () -> Unit): Cancellable {
        require(atMs >= nowMs) { "Cannot schedule in the past: atMs=$atMs < nowMs=$nowMs" }
        val task = ScheduledTask(
            runAtMs = atMs,
            seq = nextSeq++,
            block = block
        )
        queue.add(task)
        return task
    }

    /**
     * Advances virtual time by [ms], executing every due non-cancelled task in `(runAtMs, seq)` order.
     */
    fun advanceBy(ms: Long) {
        require(ms >= 0L) { "ms must be non-negative, got $ms" }
        advanceTo(nowMs + ms)
    }

    /**
     * Advances virtual time to [targetMs], executing every due non-cancelled task in `(runAtMs, seq)` order.
     */
    fun advanceTo(targetMs: Long) {
        require(targetMs >= nowMs) { "Cannot rewind clock: targetMs=$targetMs < nowMs=$nowMs" }
        while (queue.isNotEmpty()) {
            val next = queue.peek() ?: break
            if (next.isCancelled) {
                queue.poll()
                continue
            }
            if (next.runAtMs > targetMs) break
            queue.poll()
            nowMs = next.runAtMs
            next.block()
        }
        nowMs = targetMs
    }

    /**
     * Cancels all pending scheduled tasks.
     */
    fun cancelAll() {
        while (queue.isNotEmpty()) {
            queue.poll()?.cancel()
        }
    }
}
