package app.opensky.core

import java.util.concurrent.atomic.AtomicLong

data class ChatExchange(val user: String, val assistant: String)

class SessionGuard {
    private val counter = AtomicLong(0L)
    private val history = ArrayDeque<ChatExchange>()
    @Volatile
    private var lastFrameHash: Long? = null

    fun currentToken(): Long = counter.get()

    fun beginSession(): Long {
        lastFrameHash = null
        return counter.incrementAndGet()
    }

    fun cancel(): Long = counter.incrementAndGet()

    fun isActive(token: Long): Boolean = counter.get() == token
    fun isCurrent(token: Long): Boolean = isActive(token)
    fun nextSession(): Long = beginSession()
    fun currentId(): Long = currentToken()

    fun isFrameUnchanged(hash: Long): Boolean {
        val prev = lastFrameHash
        lastFrameHash = hash
        return prev != null && prev == hash
    }

    fun resetFrameHash() {
        lastFrameHash = null
    }

    @Synchronized
    fun recordExchange(user: String, assistant: String) {
        history.addLast(ChatExchange(user, assistant))
        while (history.size > 4) history.removeFirst()
    }

    @Synchronized
    fun recentHistory(): List<ChatExchange> = history.toList()

    @Synchronized
    fun clearHistory() = history.clear()
}
