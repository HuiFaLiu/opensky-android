package app.opensky.core

enum class LoopPattern {
    NONE,
    SELF_REPEAT,
    PING_PONG_CYCLE,
    NO_PROGRESS_DRIFT,
}

sealed class LoopIntervention {
    object None : LoopIntervention()
    data class LlmSelfCorrect(
        val pattern: LoopPattern,
        val correctionAttempt: Int,
        val blockedActionSignatures: List<String>,
        val promptBlock: String,
        val forceVisionTier2: Boolean = true,
    ) : LoopIntervention()
    data class AskUserTakeover(
        val pattern: LoopPattern,
        val reason: String,
    ) : LoopIntervention()
}

/**
 * Detects stuck action loops (self-repeat, A-B-A-B ping-pong, and no-progress drift)
 * and guides bounded VLM self-correction before escalating to user takeover.
 */
class LoopCorrectionAdvisor(
    private val maxLlmCorrections: Int = MAX_LLM_CORRECTIONS_PER_LOOP,
) {
    private data class TurnRecord(
        val actionSignature: String,
        val packageName: String,
        val uiFingerprint: Long,
    )

    private val history = ArrayDeque<TurnRecord>(MAX_HISTORY + 1)
    private var correctionCount: Int = 0
    private var consecutiveNoProgress: Int = 0

    fun reset() {
        history.clear()
        correctionCount = 0
        consecutiveNoProgress = 0
    }

    fun recordTurn(actionSignature: String, packageName: String, uiFingerprint: Long) {
        val prev = history.lastOrNull()
        val twoBack = if (history.size >= 2) history[history.size - 2] else null

        if (prev != null) {
            val changedFromPrev = uiFingerprint != prev.uiFingerprint
            val returnedToTwoBack = twoBack != null && uiFingerprint == twoBack.uiFingerprint
            if (changedFromPrev && !returnedToTwoBack) {
                correctionCount = 0
                consecutiveNoProgress = 0
            } else if (!changedFromPrev && packageName == prev.packageName) {
                consecutiveNoProgress++
            }
        }

        history.addLast(
            TurnRecord(
                actionSignature = actionSignature.trim(),
                packageName = packageName,
                uiFingerprint = uiFingerprint,
            )
        )
        while (history.size > MAX_HISTORY) {
            history.removeFirst()
        }
    }

    fun evaluate(): LoopIntervention {
        val n = history.size
        val detectedPattern: LoopPattern
        val blockedSignatures: List<String>

        if (n >= 2 && isSelfRepeat(history[n - 2], history[n - 1])) {
            detectedPattern = LoopPattern.SELF_REPEAT
            blockedSignatures = listOf(history[n - 1].actionSignature)
        } else if (n >= 4 && isPingPongCycle(history[n - 4], history[n - 3], history[n - 2], history[n - 1])) {
            detectedPattern = LoopPattern.PING_PONG_CYCLE
            blockedSignatures = listOf(history[n - 2].actionSignature, history[n - 1].actionSignature).distinct()
        } else if (n >= 3 && isNoProgressDrift(history[n - 3], history[n - 2], history[n - 1])) {
            detectedPattern = LoopPattern.NO_PROGRESS_DRIFT
            blockedSignatures = listOf(
                history[n - 3].actionSignature,
                history[n - 2].actionSignature,
                history[n - 1].actionSignature,
            ).filter { it.isNotBlank() }.distinct()
        } else {
            return LoopIntervention.None
        }

        correctionCount++
        if (correctionCount <= maxLlmCorrections) {
            val promptBlock = buildPromptBlock(
                pattern = detectedPattern,
                attempt = correctionCount,
                blockedSignatures = blockedSignatures,
            )
            return LoopIntervention.LlmSelfCorrect(
                pattern = detectedPattern,
                correctionAttempt = correctionCount,
                blockedActionSignatures = blockedSignatures,
                promptBlock = promptBlock,
                forceVisionTier2 = true,
            )
        }

        val reason = buildTakeoverReason(detectedPattern, blockedSignatures)
        return LoopIntervention.AskUserTakeover(
            pattern = detectedPattern,
            reason = reason,
        )
    }

    private fun isSelfRepeat(prev: TurnRecord, last: TurnRecord): Boolean {
        return last.actionSignature.isNotBlank() &&
            prev.actionSignature == last.actionSignature &&
            prev.packageName == last.packageName &&
            prev.uiFingerprint == last.uiFingerprint
    }

    private fun isPingPongCycle(t0: TurnRecord, t1: TurnRecord, t2: TurnRecord, t3: TurnRecord): Boolean {
        return t0.actionSignature.isNotBlank() &&
            t1.actionSignature.isNotBlank() &&
            t0.actionSignature == t2.actionSignature &&
            t1.actionSignature == t3.actionSignature &&
            t2.actionSignature != t3.actionSignature
    }

    private fun isNoProgressDrift(t0: TurnRecord, t1: TurnRecord, t2: TurnRecord): Boolean {
        return t0.packageName == t1.packageName &&
            t1.packageName == t2.packageName &&
            t0.uiFingerprint == t1.uiFingerprint &&
            t1.uiFingerprint == t2.uiFingerprint
    }

    private fun buildPromptBlock(
        pattern: LoopPattern,
        attempt: Int,
        blockedSignatures: List<String>,
    ): String {
        val actionsText = if (blockedSignatures.isEmpty()) {
            "(recent actions)"
        } else {
            blockedSignatures.joinToString(", ")
        }
        return "[LOOP_CORRECTION_REQUIRED pattern=${pattern.name} attempt=$attempt/$maxLlmCorrections] " +
            "Detected repeated/stalled actions without progress: [$actionsText]. " +
            "DO NOT repeat these actions. Visually inspect the current screenshot carefully and choose " +
            "a different path (e.g., Back, scroll, search, or a different control)."
    }

    private fun buildTakeoverReason(
        pattern: LoopPattern,
        blockedSignatures: List<String>,
    ): String {
        val patternLabel = when (pattern) {
            LoopPattern.SELF_REPEAT -> "重复执行同一操作且界面无变化"
            LoopPattern.PING_PONG_CYCLE -> "在两个操作之间来回切换陷入循环"
            LoopPattern.NO_PROGRESS_DRIFT -> "连续多步操作后界面仍无进展"
            LoopPattern.NONE -> "操作停滞"
        }
        val detail = if (blockedSignatures.isNotEmpty()) {
            "（${blockedSignatures.joinToString(" / ").take(80)}）"
        } else {
            ""
        }
        return "检测到$patternLabel$detail，已自动尝试纠偏 $maxLlmCorrections 次仍未恢复。请帮我手动操作当前页面，或告诉我下一步该怎么走。"
    }

    companion object {
        const val MAX_LLM_CORRECTIONS_PER_LOOP = 2
        private const val MAX_HISTORY = 12
    }
}
