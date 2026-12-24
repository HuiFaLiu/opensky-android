package app.opensky.core

import java.util.concurrent.atomic.AtomicLong

/** Monotonic session token guard (dead ChatExchange/history/frameHash fields purged in v3.0). */
class SessionGuard {
    private val counter = AtomicLong(0L)
    private val steerEpoch = AtomicLong(0L)

    fun currentToken(): Long = counter.get()

    fun beginSession(): Long {
        steerEpoch.incrementAndGet()
        return counter.incrementAndGet()
    }

    fun cancel(): Long = counter.incrementAndGet()

    fun isActive(token: Long): Boolean = counter.get() == token
    fun isCurrent(token: Long): Boolean = isActive(token)
    fun nextSession(): Long = beginSession()
    fun currentId(): Long = currentToken()

    fun currentSteerEpoch(): Long = steerEpoch.get()

    fun bumpSteerEpoch(): Long = steerEpoch.incrementAndGet()

    fun isEpochActive(sessionToken: Long, expectedSteerEpoch: Long): Boolean =
        isActive(sessionToken) && steerEpoch.get() == expectedSteerEpoch
}
