package app.opensky.android.backend

/**
 * Pure Kotlin execution backend interface decoupling AgentOrchestrator/StepExecutionPipeline
 * from AccessibilityService vs optional Tier-2 Shizuku backend.
 */
interface ActionBackend {
    val backendName: String
    fun isReady(): Boolean
    suspend fun tapNormalized(nx: Int, ny: Int, durationMs: Long = 55L): Boolean
    suspend fun swipeNormalized(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 240L, holdAtEndMs: Long = 0L): Boolean
    suspend fun scrollByDy(dy: Int): Boolean
    suspend fun clickNodeDirect(controlId: String): Boolean
    suspend fun typeText(text: String, submit: Boolean = false): Boolean
    suspend fun openApp(name: String): Boolean
    suspend fun runSystemAction(action: String, number: Int? = null): Boolean
}
