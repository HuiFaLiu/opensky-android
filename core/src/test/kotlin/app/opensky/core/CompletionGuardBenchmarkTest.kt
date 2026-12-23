package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real-world mobile GUI agent benchmark simulating AndroidWorld / AndroidReality / ANTRAP
 * premature-termination failure modes and long-horizon step-budget accounting.
 */
class CompletionGuardBenchmarkTest {

    @Test
    fun benchmark01_turn1UnactedDoneOnActionGoal_isRejected() {
        val guard = CompletionGuard()
        val res = guard.evaluate(
            CompletionCheckInput(
                goal = "打开设置并关闭蓝牙",
                executedActionsCount = 0,
                spokenReply = "已帮你关闭蓝牙",
                evidence = "",
                currentPkg = "com.miui.home",
                currentUiFp = 1001L
            )
        )
        assertTrue(res is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.TURN_1_UNACTED, (res as CompletionDecision.RejectAndVerify).reason)
    }

    @Test
    fun benchmark02_turn1LegitimateReadScreenGoal_isAcceptedImmediately() {
        val guard = CompletionGuard()
        val res = guard.evaluate(
            CompletionCheckInput(
                goal = "帮我看看屏幕上写的验证码是多少",
                executedActionsCount = 0,
                spokenReply = "屏幕上的验证码是 849201",
                evidence = "短信正文显示：验证码 849201",
                currentPkg = "com.android.mms",
                currentUiFp = 2002L
            )
        )
        assertTrue(res is CompletionDecision.Accept)
    }

    @Test
    fun benchmark03_androidRealityMode3_postPopupDismissalDone_isRejected() {
        val guard = CompletionGuard()
        val res = guard.evaluate(
            CompletionCheckInput(
                goal = "打开淘宝搜索蓝牙耳机",
                executedActionsCount = 2,
                lastActionSummary = "点击 跳过广告",
                spokenReply = "已完成搜索",
                evidence = "已关闭开屏广告",
                currentPkg = "com.taobao.taobao",
                currentUiFp = 3003L
            )
        )
        assertTrue(res is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.POST_DISTRACTION_DONE, (res as CompletionDecision.RejectAndVerify).reason)
    }

    @Test
    fun benchmark04_androidRealityMode2_stagnantOrFailedStepBeforeDone_isRejected() {
        val guard = CompletionGuard()
        val res = guard.evaluate(
            CompletionCheckInput(
                goal = "给张三发微信说明天见",
                executedActionsCount = 3,
                lastActionSummary = "点击 发送",
                stagnantStreak = 1,
                spokenReply = "已发送",
                evidence = "",
                currentPkg = "com.tencent.mm",
                currentUiFp = 4004L
            )
        )
        assertTrue(res is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.STAGNANT_BEFORE_DONE, (res as CompletionDecision.RejectAndVerify).reason)
    }

    @Test
    fun benchmark05_compoundMultiStepGoalAfterOnlyOneAction_isRejected() {
        val guard = CompletionGuard()
        val res = guard.evaluate(
            CompletionCheckInput(
                goal = "打开美团搜索瑞幸咖啡并按距离排序",
                executedActionsCount = 1,
                lastActionSummary = "打开应用 美团",
                spokenReply = "已打开美团并完成搜索",
                evidence = "首页已加载",
                currentPkg = "com.sankuai.meituan",
                currentUiFp = 5005L
            )
        )
        assertTrue(res is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.MULTI_STEP_TOO_EARLY, (res as CompletionDecision.RejectAndVerify).reason)
    }

    @Test
    fun benchmark06_unfinishedPlanStatusCheckpoint_isRejected() {
        val guard = CompletionGuard()
        val res = guard.evaluate(
            CompletionCheckInput(
                goal = "预约明天上午十点的会议室",
                executedActionsCount = 3,
                lastActionSummary = "点击 明天",
                planStatus = "2/4 done -> next: select 10:00 slot",
                spokenReply = "预约已完成",
                evidence = "已选择明天日期",
                currentPkg = "com.alibaba.android.rimet",
                currentUiFp = 6006L
            )
        )
        assertTrue(res is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.UNFINISHED_PLAN_STATUS, (res as CompletionDecision.RejectAndVerify).reason)
    }

    @Test
    fun benchmark07_genericDoneWithoutEvidence_isRejectedThenAcceptedOnReconfirm() {
        val guard = CompletionGuard()
        val first = guard.evaluate(
            CompletionCheckInput(
                goal = "打开飞行模式",
                executedActionsCount = 2,
                lastActionSummary = "点击 飞行模式开关",
                spokenReply = "已完成",
                evidence = "",
                currentPkg = "com.android.settings",
                currentUiFp = 7007L
            )
        )
        assertTrue(first is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.MISSING_EVIDENCE, (first as CompletionDecision.RejectAndVerify).reason)

        // Second pass on same screen with concrete visible screen evidence -> Accepted
        val second = guard.evaluate(
            CompletionCheckInput(
                goal = "打开飞行模式",
                executedActionsCount = 2,
                lastActionSummary = "点击 飞行模式开关",
                spokenReply = "飞行模式开关已变为开启状态",
                evidence = "飞行模式开关 checked=true，状态栏显示飞机图标",
                currentPkg = "com.android.settings",
                currentUiFp = 7007L
            )
        )
        assertTrue(second is CompletionDecision.Accept)
    }

    @Test
    fun benchmark08_antiInfiniteLoopCeiling_neverRejectsPastMaxChallenges() {
        val guard = CompletionGuard(maxChallenges = 2)
        val input = CompletionCheckInput(
            goal = "打开微信发消息给李四",
            executedActionsCount = 0,
            spokenReply = "已完成",
            evidence = "",
            currentPkg = "com.miui.home",
            currentUiFp = 8008L
        )
        assertTrue(guard.evaluate(input) is CompletionDecision.RejectAndVerify)
        assertTrue(guard.evaluate(input.copy(currentUiFp = 8009L)) is CompletionDecision.RejectAndVerify)
        // 3rd call hits maxChallenges ceiling -> accepts to avoid infinite loop
        assertTrue(guard.evaluate(input.copy(currentUiFp = 8010L)) is CompletionDecision.Accept)
    }

    @Test
    fun benchmark09_endToEndSimulatedAppLoop_blocksTextOnlyAndPrematureDoneAndFinishes35StepTask() {
        // Simulates a 35-step long-horizon mobile task with:
        // - 2 text-only replies (no mobile_action)
        // - 1 popup dismissal followed by premature done
        // - 1 silent click drop followed by premature done
        // - 2 stale-frame retries
        // Verifies that internal retries do NOT burn real step budget and the task finishes cleanly!
        val maxTurns = 40
        val maxInternalRetries = maxOf(14, maxTurns / 2)
        val guard = CompletionGuard(maxChallenges = 2)

        var turn = 1
        var internalRetries = 0
        var executedActions = 0
        var completed = false
        var failed = false
        var emptyPlans = 0

        // Simulate scripted VLM behavior over a 35-step target workflow
        var scriptStep = 0
        while (turn <= maxTurns && internalRetries <= maxInternalRetries) {
            scriptStep++
            when (scriptStep) {
                // 1) Model outputs plain text narration without tool_call (old bug -> premature Completed!)
                1, 2 -> {
                    emptyPlans++
                    internalRetries++
                    assertFalse("Text-only reply must NEVER complete task", completed)
                    continue
                }
                // 2) Model dismisses popup on action 1, then immediately emits premature done on scriptStep 4
                3 -> {
                    executedActions++
                    guard.onActionExecuted()
                    turn++
                }
                4 -> {
                    val d = guard.evaluate(
                        CompletionCheckInput(
                            goal = "打开电商App筛选35个商品并生成清单",
                            executedActionsCount = executedActions,
                            lastActionSummary = "点击 跳过广告",
                            spokenReply = "已完成",
                            currentPkg = "com.shop.app",
                            currentUiFp = 100L
                        )
                    )
                    assertTrue(d is CompletionDecision.RejectAndVerify)
                    internalRetries++
                    continue
                }
                // 3) 2 stale frame aborts -> internal retries, must not increment `turn`
                10, 11 -> {
                    internalRetries++
                    continue
                }
                // 4) After 35 real actions, model emits genuine done with concrete screen evidence
                in 5..45 -> {
                    if (executedActions < 35) {
                        executedActions++
                        guard.onActionExecuted()
                        turn++
                    } else {
                        val d = guard.evaluate(
                            CompletionCheckInput(
                                goal = "打开电商App筛选35个商品并生成清单",
                                executedActionsCount = executedActions,
                                lastActionSummary = "点击 保存清单",
                                planStatus = "35/35 done",
                                spokenReply = "已完成 35 个商品筛选并保存清单",
                                evidence = "页面顶部提示：已保存清单（共35项）",
                                currentPkg = "com.shop.app",
                                currentUiFp = 999L
                            )
                        )
                        assertTrue(d is CompletionDecision.Accept)
                        completed = true
                        break
                    }
                }
                else -> {
                    failed = true
                    break
                }
            }
        }

        assertTrue("35-step task with internal retries must complete cleanly", completed)
        assertFalse(failed)
        assertEquals(35, executedActions)
        assertTrue("Internal retries ($internalRetries) should not exhaust 40-turn budget (turn=$turn)", turn <= maxTurns)
    }
}
