package app.opensky.core

enum class ReversibilityTier { TIER0_INTERNAL, TIER1_REVERSIBLE, TIER2_IRREVERSIBLE }

enum class CompensationOp { NONE, LAUNCH_REPLACEMENT_APP, PRESS_BACK, CLEAR_INPUT, REQUIRE_USER_CONFIRM }

data class JournalEntry(
    val seq: Long,
    val epoch: Long,
    val actionName: String,
    val target: String,
    val tier: ReversibilityTier,
    val timestampMs: Long,
    val superseded: Boolean = false
)

data class CompensationStep(
    val op: CompensationOp,
    val target: String = "",
    val reason: String = ""
)

data class RollbackPlan(
    val supersededEntries: List<JournalEntry>,
    val compensations: List<CompensationStep>,
    val blockedIrreversible: Boolean
)

/**
 * Tracks executed actions with epoch tags and reversibility tiers so mid-task
 * voice steering can safely supersede stale actions and emit compensation steps.
 */
class ActionJournal {

    private val lock = Any()
    private val records = mutableListOf<JournalEntry>()
    private var nextSeq: Long = 1L

    companion object {
        const val MAX_RECORDS = 120
        private val tier2Keywords = listOf(
            "pay", "付款", "支付", "转账", "下单", "提交订单", "发送", "send",
            "delete", "删除", "清空", "submit", "confirm_order"
        )

        private val tier0Actions = setOf(
            "observe", "screenshot", "read_ui", "wait", "prefetch", "analyze"
        )

        private val tier1Actions = setOf(
            "open_app", "launch", "click", "tap", "type", "search", "scroll", "back"
        )

        fun classifyActionTier(actionName: String, target: String = ""): ReversibilityTier {
            val normalizedAction = actionName.trim().lowercase()
            val normalizedTarget = target.trim().lowercase()

            if (tier2Keywords.any { normalizedAction.contains(it) || normalizedTarget.contains(it) }) {
                return ReversibilityTier.TIER2_IRREVERSIBLE
            }
            if (normalizedAction in tier0Actions) {
                return ReversibilityTier.TIER0_INTERNAL
            }
            if (normalizedAction in tier1Actions) {
                return ReversibilityTier.TIER1_REVERSIBLE
            }
            return ReversibilityTier.TIER1_REVERSIBLE
        }

        fun isSpeculativeExecutionAllowed(actionName: String, target: String = ""): Boolean {
            return classifyActionTier(actionName, target) != ReversibilityTier.TIER2_IRREVERSIBLE
        }
    }

    fun record(
        epoch: Long,
        actionName: String,
        target: String,
        timestampMs: Long = System.currentTimeMillis()
    ): JournalEntry {
        synchronized(lock) {
            val entry = JournalEntry(
                seq = nextSeq++,
                epoch = epoch,
                actionName = actionName,
                target = target,
                tier = classifyActionTier(actionName, target),
                timestampMs = timestampMs,
                superseded = false
            )
            records.add(entry)
        while (records.size > MAX_RECORDS) {
            val idx = records.indexOfFirst { it.superseded || it.tier != ReversibilityTier.TIER2_IRREVERSIBLE }
            records.removeAt(if (idx >= 0) idx else 0)
        }
            return entry
        }
    }

    fun entries(): List<JournalEntry> {
        synchronized(lock) {
            return records.toList()
        }
    }

    fun planRollbackOnSteer(
        staleEpoch: Long,
        newEpoch: Long,
        patchKind: GoalPatchKind,
        replacementTarget: String? = null
    ): RollbackPlan {
        synchronized(lock) {
            val superseded = mutableListOf<JournalEntry>()
            val compensations = mutableListOf<CompensationStep>()
            var blockedIrreversible = false
            var launchReplacementAdded = false
            val trimmedReplacement = replacementTarget?.trim().orEmpty()

            for (i in records.indices) {
                val entry = records[i]
                if (!entry.superseded && entry.epoch <= staleEpoch) {
                    val updated = entry.copy(superseded = true)
                    records[i] = updated
                    superseded.add(updated)

                    val normalizedAction = updated.actionName.trim().lowercase()
                    when (updated.tier) {
                        ReversibilityTier.TIER2_IRREVERSIBLE -> {
                            blockedIrreversible = true
                            compensations.add(
                                CompensationStep(
                                    op = CompensationOp.REQUIRE_USER_CONFIRM,
                                    target = updated.target,
                                    reason = "irreversible_action_already_executed"
                                )
                            )
                        }
                        ReversibilityTier.TIER1_REVERSIBLE -> {
                            if ((normalizedAction == "open_app" || normalizedAction == "launch") &&
                                trimmedReplacement.isNotEmpty() &&
                                !launchReplacementAdded
                            ) {
                                compensations.add(
                                    CompensationStep(
                                        op = CompensationOp.LAUNCH_REPLACEMENT_APP,
                                        target = trimmedReplacement,
                                        reason = "replace_speculative_app"
                                    )
                                )
                                launchReplacementAdded = true
                            }
                            if (normalizedAction == "type" &&
                                (patchKind == GoalPatchKind.MODIFY_PARAM || patchKind == GoalPatchKind.REPLACE_TARGET)
                            ) {
                                compensations.add(
                                    CompensationStep(
                                        op = CompensationOp.CLEAR_INPUT,
                                        target = updated.target,
                                        reason = "clear_superseded_input"
                                    )
                                )
                            }
                            if (patchKind == GoalPatchKind.CANCEL) {
                                compensations.add(
                                    CompensationStep(
                                        op = CompensationOp.PRESS_BACK,
                                        target = updated.target,
                                        reason = "unwind_cancelled_step"
                                    )
                                )
                            }
                        }
                        ReversibilityTier.TIER0_INTERNAL -> {
                            // Read-only / internal actions require no compensation.
                        }
                    }
                }
            }

            return RollbackPlan(
                supersededEntries = superseded,
                compensations = compensations,
                blockedIrreversible = blockedIrreversible
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            records.clear()
            nextSeq = 1L
        }
    }
}
