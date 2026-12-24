package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionJournalTest {

    @Test
    fun `classifyActionTier classifies tier0 tier1 and tier2 accurately`() {
        val tier0Actions = listOf("observe", "screenshot", "read_ui", "wait", "prefetch", "analyze", "OBSERVE")
        for (action in tier0Actions) {
            assertEquals(
                "Expected TIER0_INTERNAL for '$action'",
                ReversibilityTier.TIER0_INTERNAL,
                ActionJournal.classifyActionTier(action)
            )
            assertTrue(ActionJournal.isSpeculativeExecutionAllowed(action))
        }

        val tier1Actions = listOf("open_app", "launch", "click", "tap", "type", "search", "scroll", "back")
        for (action in tier1Actions) {
            assertEquals(
                "Expected TIER1_REVERSIBLE for '$action'",
                ReversibilityTier.TIER1_REVERSIBLE,
                ActionJournal.classifyActionTier(action, "抖音")
            )
            assertTrue(ActionJournal.isSpeculativeExecutionAllowed(action, "抖音"))
        }

        val tier2Actions = listOf(
            "pay", "付款", "支付", "转账", "下单", "提交订单",
            "发送", "send", "delete", "删除", "清空", "submit", "confirm_order"
        )
        for (action in tier2Actions) {
            assertEquals(
                "Expected TIER2_IRREVERSIBLE for action '$action'",
                ReversibilityTier.TIER2_IRREVERSIBLE,
                ActionJournal.classifyActionTier(action)
            )
            assertFalse(ActionJournal.isSpeculativeExecutionAllowed(action))
        }

        // Destructive target overrides reversible action name
        val tier2Targets = listOf("确认付款", "立即支付", "提交订单", "confirm_order", "删除聊天", "send message")
        for (target in tier2Targets) {
            assertEquals(
                "Expected TIER2_IRREVERSIBLE for click on '$target'",
                ReversibilityTier.TIER2_IRREVERSIBLE,
                ActionJournal.classifyActionTier("click", target)
            )
            assertFalse(ActionJournal.isSpeculativeExecutionAllowed("click", target))
        }
    }

    @Test
    fun `record assigns monotonic seq and clear resets journal`() {
        val journal = ActionJournal()
        val first = journal.record(epoch = 1L, actionName = "observe", target = "screen", timestampMs = 100L)
        val second = journal.record(epoch = 1L, actionName = "open_app", target = "抖音", timestampMs = 200L)

        assertEquals(1L, first.seq)
        assertEquals(2L, second.seq)
        assertEquals(ReversibilityTier.TIER0_INTERNAL, first.tier)
        assertEquals(ReversibilityTier.TIER1_REVERSIBLE, second.tier)
        assertFalse(first.superseded)
        assertEquals(2, journal.entries().size)

        journal.clear()
        assertTrue(journal.entries().isEmpty())

        val afterClear = journal.record(epoch = 2L, actionName = "wait", target = "", timestampMs = 300L)
        assertEquals(1L, afterClear.seq)
    }

    @Test
    fun `planRollbackOnSteer emits LAUNCH_REPLACEMENT_APP for superseded open_app`() {
        val journal = ActionJournal()
        journal.record(epoch = 1L, actionName = "open_app", target = "抖音", timestampMs = 1000L)
        journal.record(epoch = 1L, actionName = "wait", target = "splash", timestampMs = 1100L)
        journal.record(epoch = 2L, actionName = "observe", target = "home", timestampMs = 1200L)

        val plan = journal.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 2L,
            patchKind = GoalPatchKind.REPLACE_TARGET,
            replacementTarget = "小红书"
        )

        assertFalse(plan.blockedIrreversible)
        assertEquals(2, plan.supersededEntries.size)
        assertTrue(plan.supersededEntries.all { it.superseded })
        assertEquals(1, plan.compensations.size)
        assertEquals(
            CompensationStep(
                op = CompensationOp.LAUNCH_REPLACEMENT_APP,
                target = "小红书",
                reason = "replace_speculative_app"
            ),
            plan.compensations.first()
        )

        // Epoch 2 entry must remain non-superseded
        val current = journal.entries()
        assertTrue(current[0].superseded)
        assertTrue(current[1].superseded)
        assertFalse(current[2].superseded)
    }

    @Test
    fun `planRollbackOnSteer emits CLEAR_INPUT on MODIFY_PARAM and REPLACE_TARGET for type`() {
        val journal = ActionJournal()
        journal.record(epoch = 1L, actionName = "type", target = "热拿铁", timestampMs = 100L)

        val plan = journal.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 2L,
            patchKind = GoalPatchKind.REPLACE_TARGET
        )

        assertFalse(plan.blockedIrreversible)
        assertEquals(1, plan.compensations.size)
        assertEquals(
            CompensationStep(
                op = CompensationOp.CLEAR_INPUT,
                target = "热拿铁",
                reason = "clear_superseded_input"
            ),
            plan.compensations.first()
        )

        val journal2 = ActionJournal()
        journal2.record(epoch = 1L, actionName = "type", target = "7:00", timestampMs = 100L)
        val modifyPlan = journal2.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 2L,
            patchKind = GoalPatchKind.MODIFY_PARAM
        )
        assertEquals(CompensationOp.CLEAR_INPUT, modifyPlan.compensations.single().op)
    }

    @Test
    fun `planRollbackOnSteer emits PRESS_BACK on CANCEL for tier1 actions only`() {
        val journal = ActionJournal()
        journal.record(epoch = 1L, actionName = "screenshot", target = "main", timestampMs = 100L)
        journal.record(epoch = 1L, actionName = "click", target = "商品卡片", timestampMs = 200L)

        val plan = journal.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 2L,
            patchKind = GoalPatchKind.CANCEL
        )

        assertFalse(plan.blockedIrreversible)
        assertEquals(2, plan.supersededEntries.size)
        assertEquals(1, plan.compensations.size)
        assertEquals(
            CompensationStep(
                op = CompensationOp.PRESS_BACK,
                target = "商品卡片",
                reason = "unwind_cancelled_step"
            ),
            plan.compensations.first()
        )
    }

    @Test
    fun `planRollbackOnSteer blocks and requests confirm when tier2 action was executed`() {
        val journal = ActionJournal()
        journal.record(epoch = 1L, actionName = "click", target = "提交订单", timestampMs = 500L)

        val plan = journal.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 2L,
            patchKind = GoalPatchKind.CANCEL
        )

        assertTrue(plan.blockedIrreversible)
        assertEquals(1, plan.supersededEntries.size)
        assertEquals(
            CompensationStep(
                op = CompensationOp.REQUIRE_USER_CONFIRM,
                target = "提交订单",
                reason = "irreversible_action_already_executed"
            ),
            plan.compensations.single()
        )

        // Calling rollback again for the same staleEpoch does not duplicate already-superseded entries
        val secondPlan = journal.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 3L,
            patchKind = GoalPatchKind.CANCEL
        )
        assertFalse(secondPlan.blockedIrreversible)
        assertTrue(secondPlan.supersededEntries.isEmpty())
        assertTrue(secondPlan.compensations.isEmpty())
    }
}
