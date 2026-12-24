package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInAndGoalPatchTest {

    @Test
    fun `constraint additions and parameter edits classify as STEER_IN_PLACE`() {
        val cases = listOf(
            "顺便把备注写少冰" to GoalPatchKind.ADD_CONSTRAINT,
            "备注不要葱" to GoalPatchKind.ADD_CONSTRAINT,
            "加上半糖" to GoalPatchKind.ADD_CONSTRAINT,
            "改到7点半" to GoalPatchKind.MODIFY_PARAM,
            "换成冰美式" to GoalPatchKind.REPLACE_TARGET,
            "去公司" to GoalPatchKind.MODIFY_PARAM
        )

        for ((utterance, expectedKind) in cases) {
            val decision = BargeInController.classifyInterrupt(
                utterance = utterance,
                activeGoal = "点一杯瑞幸咖啡",
                snrDb = 15f
            )
            assertEquals("Expected STEER_IN_PLACE for '$utterance'", BargeInController.Action.STEER_IN_PLACE, decision.action)
            assertEquals("Expected patchKind $expectedKind for '$utterance'", expectedKind, decision.patchKind)
            assertEquals(utterance, decision.cleanedText)
            assertEquals(utterance, decision.cleanedDirective)
            assertTrue(decision.promptInjection.contains(utterance))
        }
    }

    @Test
    fun `self-repair clauses strip negated prefix cleanly`() {
        val coffeeRepair = BargeInController.classifyInterrupt(
            utterance = "热拿铁……不对换成冰美式",
            activeGoal = "点一杯咖啡",
            snrDb = 16f
        )
        assertEquals(BargeInController.Action.STEER_IN_PLACE, coffeeRepair.action)
        assertEquals(GoalPatchKind.REPLACE_TARGET, coffeeRepair.patchKind)
        assertEquals("换成冰美式", coffeeRepair.cleanedText)
        assertEquals("换成冰美式", coffeeRepair.cleanedDirective)
        assertTrue(coffeeRepair.promptInjection.contains("换成冰美式"))
        assertFalse(coffeeRepair.promptInjection.contains("热拿铁"))

        val timeRepair = BargeInController.classifyInterrupt(
            utterance = "7点，不是，改到7点半",
            activeGoal = "定闹钟",
            snrDb = 16f
        )
        assertEquals(BargeInController.Action.STEER_IN_PLACE, timeRepair.action)
        assertEquals(GoalPatchKind.MODIFY_PARAM, timeRepair.patchKind)
        assertEquals("改到7点半", timeRepair.cleanedText)
        assertEquals("改到7点半", timeRepair.cleanedDirective)
        assertTrue(timeRepair.promptInjection.contains("改到7点半"))
        assertFalse(timeRepair.promptInjection.contains("7点，"))
    }

    @Test
    fun `ambient chatter and low-SNR cues remain ignored and hard stops map to CANCEL`() {
        for (chatter in listOf("吃饭了", "对对对", "今天天气不错", "嗯")) {
            val d = BargeInController.classifyInterrupt(chatter, activeGoal = "打开设置")
            assertEquals(BargeInController.Action.IGNORE, d.action)
            assertEquals(GoalPatchKind.NONE, d.patchKind)
        }

        val lowSnr = BargeInController.classifyInterrupt("顺便把备注写少冰", activeGoal = "点咖啡", snrDb = 5f)
        assertEquals(BargeInController.Action.IGNORE, lowSnr.action)
        assertEquals(GoalPatchKind.NONE, lowSnr.patchKind)

        val stop = BargeInController.classifyInterrupt("取消任务", activeGoal = "点咖啡", snrDb = 15f)
        assertEquals(BargeInController.Action.HARD_STOP, stop.action)
        assertEquals(GoalPatchKind.CANCEL, stop.patchKind)
        assertEquals("取消任务", stop.cleanedText)
    }

    @Test
    fun `TaskSessionState applies multiple goal patches monotonically and preserves prior constraints`() {
        val state = TaskSessionState(goal = "点一杯瑞幸拿铁", maxTurns = 15)
        assertEquals("点一杯瑞幸拿铁", state.originalGoal)
        assertEquals(0L, state.steerEpoch)
        assertTrue(state.isEpochCurrent(0L))
        assertEquals("点一杯瑞幸拿铁", state.effectiveGoal())
        assertTrue(state.currentPatches().isEmpty())

        val e1 = state.applyGoalPatch(
            kind = GoalPatchKind.REPLACE_TARGET,
            rawText = "热拿铁……不对换成冰美式",
            cleanedText = "换成冰美式",
            timestampMs = 1000L
        )
        assertEquals(1L, e1)
        assertEquals(1L, state.steerEpoch)
        assertFalse(state.isEpochCurrent(0L))
        assertTrue(state.isEpochCurrent(1L))

        val e2 = state.applyGoalPatch(
            kind = GoalPatchKind.ADD_CONSTRAINT,
            rawText = "顺便把备注写少冰",
            cleanedText = "顺便把备注写少冰",
            timestampMs = 2000L
        )
        assertEquals(2L, e2)
        assertTrue(e2 > e1)
        assertFalse(state.isEpochCurrent(e1))
        assertTrue(state.isEpochCurrent(e2))

        val e3 = state.applyGoalPatch(
            kind = GoalPatchKind.MODIFY_PARAM,
            rawText = "7点，不是，改到7点半",
            cleanedText = "改到7点半",
            timestampMs = 3000L
        )
        assertEquals(3L, e3)
        assertTrue(e3 > e2)

        // Original goal remains untouched for backward compatibility
        assertEquals("点一杯瑞幸拿铁", state.goal)
        assertEquals("点一杯瑞幸拿铁", state.originalGoal)

        val effective = state.effectiveGoal()
        assertTrue(effective.contains("点一杯瑞幸拿铁"))
        assertTrue(effective.contains("换成冰美式"))
        assertTrue(effective.contains("顺便把备注写少冰"))
        assertTrue(effective.contains("改到7点半"))
        assertTrue(effective.indexOf("换成冰美式") < effective.indexOf("顺便把备注写少冰"))
        assertTrue(effective.indexOf("顺便把备注写少冰") < effective.indexOf("改到7点半"))

        val patches = state.currentPatches()
        assertEquals(3, patches.size)
        assertEquals(listOf(1L, 2L, 3L), patches.map { it.epoch })
        assertEquals(
            listOf(GoalPatchKind.REPLACE_TARGET, GoalPatchKind.ADD_CONSTRAINT, GoalPatchKind.MODIFY_PARAM),
            patches.map { it.kind }
        )
    }
}
