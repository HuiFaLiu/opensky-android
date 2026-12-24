package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskCountProgressV540Test {

    @Test
    fun initTargetCountDetectsValorantLikeGoal() {
        val mem = TaskMemory()
        mem.initTargetCountFromGoal("打开抖音刷视频，如果不是无畏契约相关的就跳过，是的话点赞，然后接着往下滑，直到点赞了10个无畏契约相关的视频")

        assertEquals(10, mem.goalTargetCount)
        assertEquals(0, mem.completedTargetCount)
        assertEquals("点赞", mem.targetActionVerb)
        assertEquals("0/10", mem.formatTargetProgressShort())
        assertTrue(mem.formatForPrompt().contains("计数进度: 0/10"))
    }

    @Test
    fun recordTargetHitIncrementsAndUpdatesPromptAndNotes() {
        val mem = TaskMemory()
        mem.initTargetCountFromGoal("打开抖音刷视频，直到点赞了10个无畏契约相关的视频")

        assertTrue(mem.recordTargetHit("@Fish"))
        assertEquals(1, mem.completedTargetCount)
        assertEquals("1/10", mem.formatTargetProgressShort())
        assertTrue(mem.allNotes().any { it == "计数进度: 1/10 点赞 (@Fish)" })

        assertTrue(mem.recordTargetHit("@XLG电竞俱乐部"))
        assertEquals(2, mem.completedTargetCount)
        assertEquals("2/10", mem.formatTargetProgressShort())
        assertTrue(mem.allNotes().any { it == "计数进度: 2/10 点赞 (@XLG电竞俱乐部)" })
        assertTrue(mem.formatForPrompt().contains("计数进度: 2/10"))
    }

    @Test
    fun nonCountingGoalLeavesTargetCountZero() {
        val mem = TaskMemory()
        mem.initTargetCountFromGoal("打开抖音给雷军最新视频点个赞")

        assertEquals(0, mem.goalTargetCount)
        assertEquals(0, mem.completedTargetCount)
        assertEquals("", mem.targetActionVerb)
        assertEquals("", mem.formatTargetProgressShort())
        assertFalse(mem.recordTargetHit("雷军"))
        assertFalse(mem.formatForPrompt().contains("计数进度:"))
    }

    @Test
    fun singleCountAndClampAndOtherVerbs() {
        val mem = TaskMemory()

        // Single-item goal should not trigger counting mode
        mem.initTargetCountFromGoal("点赞1个无畏契约视频")
        assertEquals(0, mem.goalTargetCount)
        assertEquals("", mem.targetActionVerb)

        // Upper clamp to 50
        mem.initTargetCountFromGoal("点100个赞")
        assertEquals(50, mem.goalTargetCount)
        assertEquals("点赞", mem.targetActionVerb)

        // Other Chinese & English verbs
        mem.initTargetCountFromGoal("收藏5个教程")
        assertEquals(5, mem.goalTargetCount)
        assertEquals("收藏", mem.targetActionVerb)

        mem.initTargetCountFromGoal("关注3个博主")
        assertEquals(3, mem.goalTargetCount)
        assertEquals("关注", mem.targetActionVerb)

        mem.initTargetCountFromGoal("评论4个视频")
        assertEquals(4, mem.goalTargetCount)
        assertEquals("评论", mem.targetActionVerb)

        mem.initTargetCountFromGoal("Like 8 Valorant clips")
        assertEquals(8, mem.goalTargetCount)
        assertEquals("like", mem.targetActionVerb)

        // Reset clears counting state
        mem.recordTargetHit()
        mem.reset()
        assertEquals(0, mem.goalTargetCount)
        assertEquals(0, mem.completedTargetCount)
        assertEquals("", mem.targetActionVerb)
        assertEquals("", mem.formatTargetProgressShort())
    }
}
