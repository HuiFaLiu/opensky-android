package app.opensky.core

/**
 * Verdict returned by [StructuredTaskLedger.evaluateDoneGate] before allowing
 * a task to terminate with `done`.
 */
data class DoneGateVerdict(
    val allowDone: Boolean,
    val reason: String = "",
    val promptBlock: String = "",
)

/**
 * Immutable snapshot of the current [StructuredTaskLedger] state.
 */
data class LedgerSnapshot(
    val plan: List<String>,
    val completed: List<String>,
    val nextStep: String,
    val progress: String,
)

/**
 * Structured task state ledger and hard unfinished-plan gate
 * (inspired by QwenDive StructAgent `server/gateway.py:250`).
 *
 * Tracks a bounded list of planned milestones, deduplicated completed entries,
 * and the current next step, rejecting premature `done` transitions up to
 * [maxUnfinishedRejections] times so tasks finish cleanly without looping forever.
 */
class StructuredTaskLedger(
    private val maxUnfinishedRejections: Int = MAX_UNFINISHED_REJECTIONS,
) {
    companion object {
        const val MAX_UNFINISHED_REJECTIONS = 2
        private const val MAX_PLAN_MILESTONES = 6
    }

    private var plan: List<String> = emptyList()
    private var completed: List<String> = emptyList()
    private var nextStep: String = ""
    private var rejectionCount: Int = 0

    fun reset() {
        plan = emptyList()
        completed = emptyList()
        nextStep = ""
        rejectionCount = 0
    }

    fun update(
        plan: List<String>,
        completed: List<String>,
        nextStep: String,
    ) {
        this.plan = plan
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_PLAN_MILESTONES)
        this.completed = completed
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        this.nextStep = nextStep.trim()
    }

    fun snapshot(): LedgerSnapshot {
        val progress = if (plan.isEmpty()) "0/0" else "${completed.size}/${plan.size}"
        return LedgerSnapshot(
            plan = plan.toList(),
            completed = completed.toList(),
            nextStep = nextStep,
            progress = progress,
        )
    }

    fun evaluateDoneGate(): DoneGateVerdict {
        if (plan.isEmpty() && nextStep.isBlank()) {
            return DoneGateVerdict(allowDone = true)
        }

        val hasUnfinished = nextStep.isNotBlank() || (plan.isNotEmpty() && completed.size < plan.size)
        if (!hasUnfinished) {
            return DoneGateVerdict(allowDone = true)
        }

        rejectionCount += 1
        if (rejectionCount > maxUnfinishedRejections) {
            return DoneGateVerdict(
                allowDone = true,
                reason = "gate_budget_exhausted",
            )
        }

        val remaining = plan.filterNot { it in completed }
        val remainingText = if (remaining.isEmpty()) "none" else remaining.joinToString(", ")
        val nextText = nextStep.ifBlank { "none" }
        val promptBlock =
            "[UNFINISHED_PLAN_GATE] Cannot finish yet (${completed.size}/${plan.size} completed, " +
                "rejection $rejectionCount/$maxUnfinishedRejections). " +
                "Remaining milestones: $remainingText | next: $nextText"

        return DoneGateVerdict(
            allowDone = false,
            reason = "unfinished_milestones",
            promptBlock = promptBlock,
        )
    }

    fun toPromptBlock(): String {
        if (plan.isEmpty()) return ""
        val snap = snapshot()
        val planText = snap.plan.joinToString(", ")
        val doneText = if (snap.completed.isEmpty()) "none" else snap.completed.joinToString(", ")
        val nextText = snap.nextStep.ifBlank { "none" }
        return "[TASK_LEDGER progress=${snap.progress}] plan=$planText | done=$doneText | next=$nextText"
    }
}
