package app.opensky.core

/**
 * Pareto-optimal 3-tier adaptive perception & reasoning policy.
 *
 * - FAST: Routine turns stay ultra-low-latency & low-token (640px/560px, 32 controls, 360 chars, thinking OFF).
 * - DETAILED: Dense UI, truncated text/tree, sparse WebView/canvas, or zoom turns expand visual & text budgets
 *   without paying full chain-of-thought latency on Qwen.
 * - RECOVERY: Stagnant loops, state oscillation cycles, unexpected app exits, failed steps, persistent guard hints,
 *   or final verification turns escalate to full perception + reasoning budget, with 1-turn post-recovery cooldown
 *   hysteresis to prevent ping-pong.
 */
enum class PerceptionTier {
    FAST,
    DETAILED,
    RECOVERY
}

data class PerceptionProfile(
    val tier: PerceptionTier,
    val maxEdgePx: Int,
    val maxEdgeNoSomPx: Int,
    val jpegQuality: Int,
    val rawMaxNodes: Int,
    val maxControls: Int,
    val maxVisibleTextChars: Int,
    val qwenMaxPixels: Int,
    val imageDetail: String,
    val enableThinking: Boolean,
    val geminiThinkingBudget: Int
) {
    companion object {
        val FAST = PerceptionProfile(
            tier = PerceptionTier.FAST,
            maxEdgePx = 800,
            maxEdgeNoSomPx = 720,
            jpegQuality = 72,
            rawMaxNodes = 240,
            maxControls = 40,
            maxVisibleTextChars = 420,
            qwenMaxPixels = 400_000,
            imageDetail = "auto",
            enableThinking = false,
            geminiThinkingBudget = 0
        )

        val DETAILED = PerceptionProfile(
            tier = PerceptionTier.DETAILED,
            maxEdgePx = 960,
            maxEdgeNoSomPx = 800,
            jpegQuality = 76,
            rawMaxNodes = 320,
            maxControls = 48,
            maxVisibleTextChars = 720,
            qwenMaxPixels = 524_288,
            imageDetail = "high",
            enableThinking = false,
            geminiThinkingBudget = 0
        )

        val RECOVERY = PerceptionProfile(
            tier = PerceptionTier.RECOVERY,
            maxEdgePx = 1080,
            maxEdgeNoSomPx = 960,
            jpegQuality = 82,
            rawMaxNodes = 420,
            maxControls = 64,
            maxVisibleTextChars = 1_100,
            qwenMaxPixels = 786_432,
            imageDetail = "high",
            enableThinking = true,
            geminiThinkingBudget = 512
        )
    }
}

data class TierSignals(
    val turnIndex: Int,
    val maxTurns: Int,
    val stagnantStreak: Int = 0,
    val hasGuardHint: Boolean = false,
    val lastStepFailed: Boolean = false,
    val rawControlCount: Int = 0,
    val rawTruncated: Boolean = false,
    val visibleTextTruncated: Boolean = false,
    val returnedFromZoom: Boolean = false,
    val isCloseUp: Boolean = false,
    val isSparseUi: Boolean = false,
    val loopDetected: Boolean = false,
    val unexpectedAppExit: Boolean = false,
    val forceDetailedVerify: Boolean = false
)

data class TierDecision(
    val profile: PerceptionProfile,
    val reason: String?
)

class AdaptiveTierController {
    private var stickyDetailedTurns = 0

    fun reset() {
        stickyDetailedTurns = 0
    }

    fun selectTier(s: TierSignals): TierDecision {
        // 1. RECOVERY (+ Thinking): reserved for hard loops, >=3 stagnant turns, unexpected app exit, or failed+stagnant
        val needRecovery = s.stagnantStreak >= 3 ||
            s.loopDetected ||
            s.unexpectedAppExit ||
            (s.lastStepFailed && s.stagnantStreak >= 1) ||
            (s.hasGuardHint && s.stagnantStreak >= 2)
        if (needRecovery) {
            stickyDetailedTurns = 1
            val reason = buildList {
                if (s.stagnantStreak >= 3) add("stagnant=${s.stagnantStreak}")
                if (s.loopDetected) add("oscillation")
                if (s.unexpectedAppExit) add("app_exit")
                if (s.lastStepFailed && s.stagnantStreak >= 1) add("step_failed+stagnant")
                if (s.hasGuardHint && s.stagnantStreak >= 2) add("guard_hint+stagnant")
            }.joinToString(",")
            return TierDecision(PerceptionProfile.RECOVERY, reason)
        }

        // 2. DETAILED (no Thinking): single failed step, 1-2 stagnant turns, dense/truncated UI, sparse canvas, zoom, or verify
        val needDetailed = s.stagnantStreak in 1..2 ||
            s.lastStepFailed ||
            s.forceDetailedVerify ||
            s.rawTruncated ||
            s.rawControlCount >= 40 ||
            s.visibleTextTruncated ||
            s.isSparseUi ||
            s.returnedFromZoom ||
            s.isCloseUp ||
            s.hasGuardHint
        if (needDetailed) {
            val reason = buildList {
                if (s.stagnantStreak in 1..2) add("stagnant=${s.stagnantStreak}")
                if (s.lastStepFailed) add("step_failed")
                if (s.forceDetailedVerify) add("verify")
                if (s.rawTruncated || s.rawControlCount >= 40) add("dense_ui")
                if (s.visibleTextTruncated) add("text_truncated")
                if (s.isSparseUi) add("sparse_ui")
                if (s.returnedFromZoom || s.isCloseUp) add("zoom")
                if (s.hasGuardHint) add("guard_hint")
            }.joinToString(",")
            return TierDecision(PerceptionProfile.DETAILED, reason)
        }

        // 3. Post-recovery hysteresis cooldown (prevents FAST <-> RECOVERY ping-pong)
        if (stickyDetailedTurns > 0) {
            stickyDetailedTurns--
            return TierDecision(PerceptionProfile.DETAILED, "post_recovery_cooldown")
        }

        return TierDecision(PerceptionProfile.FAST, null)
    }
}

/**
 * Adaptive UI quiescence settle configuration.
 * Avoids both mid-transition premature captures (by requiring consecutive identical polls after change)
 * and wasted fixed sleeps on no-op taps (via noChangeTimeoutMs fast-fail).
 */
data class SettleConfig(
    val initialDelayMs: Long,
    val pollIntervalMs: Long,
    val noChangeTimeoutMs: Long,
    val maxSettleMs: Long,
    val requiredStablePolls: Int
)

object UiSettlePolicy {
    val SPLASH_DISMISS = SettleConfig(
        initialDelayMs = 60L,
        pollIntervalMs = 40L,
        noChangeTimeoutMs = 260L,
        maxSettleMs = 600L,
        requiredStablePolls = 2
    )

    fun forAction(
        action: MobileAction,
        isDeepLinkOrNav: Boolean,
        isLastInBatch: Boolean
    ): SettleConfig = when {
        action == MobileAction.WAIT -> SettleConfig(0L, 0L, 0L, 0L, 0)
        action == MobileAction.OPEN_APP -> SettleConfig(120L, 60L, 1_200L, 2_600L, 2)
        isDeepLinkOrNav -> SettleConfig(100L, 50L, 900L, 2_000L, 2)
        !isLastInBatch -> SettleConfig(35L, 35L, 220L, 420L, 1)
        action == MobileAction.SCROLL || action == MobileAction.SWIPE -> SettleConfig(45L, 40L, 240L, 650L, 2)
        action == MobileAction.TYPE -> SettleConfig(30L, 35L, 180L, 400L, 1)
        else -> SettleConfig(35L, 35L, 260L, 700L, 2)
    }
}
