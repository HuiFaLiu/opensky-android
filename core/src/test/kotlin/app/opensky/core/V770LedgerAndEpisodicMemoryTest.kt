package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V770LedgerAndEpisodicMemoryTest {

    @Test
    fun ledgerRejectsPrematureDoneWhenMilestonesUnfinishedOrNextStepBlankMismatch() {
        val ledger = StructuredTaskLedger()
        ledger.update(
            plan = listOf("打开微信", "找到张三", "发送消息"),
            completed = listOf("打开微信"),
            nextStep = "找到张三",
        )

        val verdict = ledger.evaluateDoneGate()
        assertFalse(verdict.allowDone)
        assertTrue(verdict.promptBlock.contains("[UNFINISHED_PLAN_GATE]"))
        assertTrue(verdict.promptBlock.contains("1/3"))
        assertTrue(verdict.promptBlock.contains("找到张三"))

        val completedPlanWithNext = StructuredTaskLedger()
        completedPlanWithNext.update(
            plan = listOf("打开微信", "发送消息"),
            completed = listOf("打开微信", "发送消息"),
            nextStep = "确认送达",
        )
        val nextStepVerdict = completedPlanWithNext.evaluateDoneGate()
        assertFalse(nextStepVerdict.allowDone)
        assertTrue(nextStepVerdict.promptBlock.contains("[UNFINISHED_PLAN_GATE]"))
        assertTrue(nextStepVerdict.promptBlock.contains("确认送达"))
    }

    @Test
    fun ledgerAllowsDoneOnceAllMilestonesCompletedAndNextStepBlank() {
        val ledger = StructuredTaskLedger()
        ledger.update(
            plan = listOf("打开微信", "找到张三", "发送消息"),
            completed = listOf("打开微信", "找到张三", "发送消息"),
            nextStep = "   ",
        )

        val verdict = ledger.evaluateDoneGate()
        assertTrue(verdict.allowDone)
        assertEquals("", verdict.promptBlock)
    }

    @Test
    fun ledgerReleasesGateAfterMaxUnfinishedRejectionsExceeded() {
        assertEquals(2, StructuredTaskLedger.MAX_UNFINISHED_REJECTIONS)

        val ledger = StructuredTaskLedger()
        ledger.update(
            plan = listOf("步骤一", "步骤二"),
            completed = emptyList(),
            nextStep = "步骤一",
        )

        val first = ledger.evaluateDoneGate()
        assertFalse(first.allowDone)
        assertTrue(first.promptBlock.contains("[UNFINISHED_PLAN_GATE]"))
        assertTrue(first.promptBlock.contains("rejection 1/2"))

        val second = ledger.evaluateDoneGate()
        assertFalse(second.allowDone)
        assertTrue(second.promptBlock.contains("[UNFINISHED_PLAN_GATE]"))
        assertTrue(second.promptBlock.contains("rejection 2/2"))

        val third = ledger.evaluateDoneGate()
        assertTrue(third.allowDone)
        assertEquals("gate_budget_exhausted", third.reason)
    }

    @Test
    fun ledgerPromptBlockIncludesProgressRatio() {
        val ledger = StructuredTaskLedger()
        ledger.update(
            plan = listOf("打开设置", "进入显示", "开启深色模式"),
            completed = listOf("打开设置"),
            nextStep = "进入显示",
        )

        val block = ledger.toPromptBlock()
        assertTrue(block.contains("1/3"))
        assertEquals("1/3", ledger.snapshot().progress)
    }

    @Test
    fun episodicMemoryEnforcesRollingCap() {
        val index = EpisodicMemoryIndex(maxEpisodes = 3)
        for (i in 1..5) {
            index.record(
                timestampMs = i * 60_000L,
                packageName = "app.test.$i",
                userText = "任务$i",
                actionsSummary = "执行$i",
            )
        }

        assertEquals(3, index.size())
        val summaries = index.recentSummary(limit = 10)
        assertEquals(3, summaries.size)
        assertTrue(summaries[0].contains("任务3"))
        assertTrue(summaries[1].contains("任务4"))
        assertTrue(summaries[2].contains("任务5"))
        assertTrue(summaries.none { it.contains("任务1") || it.contains("任务2") })
    }

    @Test
    fun episodicMemoryParsesRelativeLookbackExpressions() {
        assertEquals(5L * 60_000L, EpisodicMemoryIndex.parseRelativeLookbackMs("刚才"))
        assertEquals(20L * 60_000L, EpisodicMemoryIndex.parseRelativeLookbackMs("10分钟前"))
        assertEquals(45L * 60_000L, EpisodicMemoryIndex.parseRelativeLookbackMs("半小时前"))
        assertEquals(24L * 60L * 60_000L, EpisodicMemoryIndex.parseRelativeLookbackMs("今天"))
    }

    @Test
    fun episodicMemoryRecallFiltersByTimeWindowAndKeyword() {
        val nowMs = 1_700_000_000_000L
        val index = EpisodicMemoryIndex()

        // Older WeChat episode outside the 5-minute window for "刚才"
        index.record(
            timestampMs = nowMs - 10L * 60_000L,
            packageName = "com.tencent.mm",
            userText = "在微信给李四发消息",
            actionsSummary = "发送成功",
        )
        // Recent non-WeChat episode inside the 5-minute window
        index.record(
            timestampMs = nowMs - 2L * 60_000L,
            packageName = "com.eg.android.AlipayGphone",
            userText = "打开支付宝付款码",
            actionsSummary = "显示付款码",
        )
        // Recent WeChat episode inside the 5-minute window
        val recentWechat = index.record(
            timestampMs = nowMs - 60_000L,
            packageName = "com.tencent.mm",
            userText = "打开微信发消息给张三",
            actionsSummary = "已发消息",
        )

        val recalled = index.recall("刚才微信", nowMs)
        assertEquals(1, recalled.size)
        assertEquals(recentWechat.id, recalled.first().id)
    }

    @Test
    fun episodicMemoryRecentSummaryFormatsChronologically() {
        val index = EpisodicMemoryIndex()
        index.record(
            timestampMs = 1_000L,
            packageName = "com.android.settings",
            userText = "打开蓝牙",
            actionsSummary = "点击开关",
        )
        index.record(
            timestampMs = 2_000L,
            packageName = "com.tencent.mm",
            userText = "打开微信",
            actionsSummary = "",
        )
        index.record(
            timestampMs = 3_000L,
            packageName = "com.autonavi.minimap",
            userText = "导航回家",
            actionsSummary = "开始导航",
        )

        val summaries = index.recentSummary(limit = 2)
        assertEquals(2, summaries.size)
        assertEquals("[com.tencent.mm] U:打开微信 | Act:-", summaries[0])
        assertEquals("[com.autonavi.minimap] U:导航回家 | Act:开始导航", summaries[1])
    }
}
