package app.opensky.android.backend

/**
 * Optional Tier-2 non-root Shizuku backend (strictly opt-in via Settings -> Shizuku).
 * Detects Shizuku runtime reflectively without requiring a compile-time Shizuku SDK dependency,
 * and delegates transparently to [fallback] whenever Shizuku is disabled or unavailable.
 */
class ShizukuActionBackend(
    private val enabledProvider: () -> Boolean,
    private val fallback: ActionBackend
) : ActionBackend {
    override val backendName: String
        get() = if (isShizukuBinderAlive()) "${fallback.backendName} (shizuku_detected_fallback)" else fallback.backendName

    fun isShizukuBinderAlive(): Boolean {
        if (!enabledProvider()) return false
        return runCatching {
            val cls = Class.forName("rikka.shizuku.Shizuku")
            cls.getMethod("pingBinder").invoke(null) as? Boolean ?: false
        }.getOrDefault(false)
    }

    override fun isReady(): Boolean = isShizukuBinderAlive() || fallback.isReady()
    override suspend fun tapNormalized(nx: Int, ny: Int, durationMs: Long): Boolean = fallback.tapNormalized(nx, ny, durationMs)
    override suspend fun swipeNormalized(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, holdAtEndMs: Long): Boolean = fallback.swipeNormalized(x1, y1, x2, y2, durationMs, holdAtEndMs)
    override suspend fun scrollByDy(dy: Int): Boolean = fallback.scrollByDy(dy)
    override suspend fun clickNodeDirect(controlId: String): Boolean = fallback.clickNodeDirect(controlId)
    override suspend fun typeText(text: String, submit: Boolean): Boolean = fallback.typeText(text, submit)
    override suspend fun openApp(name: String): Boolean = fallback.openApp(name)
    override suspend fun runSystemAction(action: String, number: Int?): Boolean = fallback.runSystemAction(action, number)

    companion object {
        fun isEnabledForDispatch(
            userToggleEnabled: Boolean,
            shizukuAvailable: Boolean,
            binderAlive: Boolean,
        ): Boolean = userToggleEnabled && shizukuAvailable && binderAlive
    }
}
