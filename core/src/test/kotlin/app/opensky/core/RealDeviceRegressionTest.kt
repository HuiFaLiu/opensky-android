package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealDeviceRegressionTest {

    @Test
    fun `touchYieldEnabled false suppresses outside touch, gesture cancel, a11y interaction, and app escape`() {
        val arbiter = HumanPriorityArbiter().apply {
            touchYieldEnabled = false
        }
        arbiter.beginAgentTurn(foregroundPkg = "com.microsoft.emmx", nowMs = 1_000L)

        assertFalse(arbiter.onOutsideTouchDetected(downTimeMs = 1_200L, nowMs = 2_000L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertFalse(arbiter.onGestureCancelledBySystem(nowMs = 2_100L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertFalse(arbiter.onAccessibilityUserEvent(eventType = 0x01, pkg = "com.microsoft.emmx", nowMs = 2_200L))
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        assertFalse(
            arbiter.onWindowChanged(
                newPkg = "com.miui.home",
                isSystemLauncherOrUi = true,
                isPrivacyDenylisted = false,
                nowMs = 2_300L
            )
        )
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        // Security / privacy barrier MUST still trigger even when touchYieldEnabled is false
        assertTrue(
            arbiter.onWindowChanged(
                newPkg = "com.eg.android.AlipayGphone",
                isPrivacyDenylisted = true,
                nowMs = 2_400L
            )
        )
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertEquals(TakeoverReason.SECURITY_OR_PRIVACY_BARRIER, arbiter.lastSnapshot?.reason)
    }

    @Test
    fun `resume button own-overlay touch suppresses HyperOS zero-downTime ACTION_OUTSIDE race`() {
        val arbiter = HumanPriorityArbiter().apply {
            touchYieldEnabled = true
        }
        arbiter.beginAgentTurn(foregroundPkg = "com.microsoft.emmx", nowMs = 10_000L)
        // User taps Resume (▶) on L2B thumb capsule
        arbiter.onOwnOverlayTouchDown(downTimeMs = 99_123L, nowMs = 10_100L)

        // 24ms later, L2A receives ACTION_OUTSIDE with mismatched/zero downTime on HyperOS
        val yielded = arbiter.onOutsideTouchDetected(downTimeMs = 0L, nowMs = 10_124L)
        assertFalse("Own-overlay touch within 350ms must suppress cross-window ACTION_OUTSIDE", yielded)
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)

        // Genuine user touch 600ms later MUST still yield
        val genuineYield = arbiter.onOutsideTouchDetected(downTimeMs = 99_800L, nowMs = 10_700L)
        assertTrue(genuineYield)
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
    }

    @Test
    fun `StaleFrameGuard allows TYPE on same-package UI mutation but aborts on package switch`() {
        val typeSteps = listOf(ActionStep(MobileAction.TYPE, text = "扫雷游戏"))
        val samePkg = StaleFrameGuard.check(
            plannedPkg = "com.microsoft.emmx",
            plannedUiFp = 111L,
            livePkg = "com.microsoft.emmx",
            liveUiFp = 222L,
            steps = typeSteps
        )
        assertFalse("TYPE on same package should not be blocked by background UI churn", samePkg.isStale)

        val switchedPkg = StaleFrameGuard.check(
            plannedPkg = "com.microsoft.emmx",
            plannedUiFp = 111L,
            livePkg = "com.tencent.mm",
            liveUiFp = 222L,
            steps = typeSteps
        )
        assertTrue(switchedPkg.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, switchedPkg.status)
    }

    @Test
    fun `TaskSessionState retains stepHistory and lastTurnIndex across recovery reset`() {
        val state = TaskSessionState(goal = "打开Edge搜索扫雷游戏", maxTurns = 60)
        state.lastTurnIndex = 3
        state.stepHistory.add("Turn 1: 打开 Edge -> ok")
        state.stepHistory.add("Turn 2: 点击搜索框 -> ok")
        state.resetRecoverySignals()

        assertEquals(3, state.lastTurnIndex)
        assertEquals(2, state.stepHistory.size)
        assertEquals("Turn 1: 打开 Edge -> ok", state.stepHistory.first())
    }

    @Test
    fun `Sora wake word works across WakeWordMatcher and BargeInController`() {
        val hit = WakeWordMatcher.match("Sora，打开设置")
        assertTrue(hit.matched)
        assertEquals("打开设置", hit.command)

        val steer = BargeInController.classifyInterrupt("Sora，帮我改搜旧金山天气", activeGoal = "搜扫雷")
        assertEquals(BargeInController.Action.STEER_IN_PLACE, steer.action)
    }

    @Test
    fun `R-06 pauseForNoOpStall transitions to STALL_PAUSED instead of HUMAN_YIELDED`() {
        val arbiter = HumanPriorityArbiter().apply {
            touchYieldEnabled = false
        }
        arbiter.beginAgentTurn(foregroundPkg = "com.miui.calculator", nowMs = 5_000L)
        val paused = arbiter.pauseForNoOpStall(nowMs = 6_000L)

        assertTrue(paused)
        assertEquals(ArbiterState.STALL_PAUSED, arbiter.state)
        assertEquals(TakeoverReason.NO_OP_STALL, arbiter.lastSnapshot?.reason)

        arbiter.resumeFromYield(afterPkg = "com.miui.calculator")
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)
    }

    @Test
    fun `R-07 CompletionGuard rejects vague DONE on query and calc tasks without concrete answer entity`() {
        val guard = CompletionGuard()

        val vagueRefresh = guard.evaluate(
            CompletionCheckInput(
                goal = "打开设置查看当前屏幕刷新率",
                executedActionsCount = 3,
                spokenReply = "已找到刷新率信息",
                currentPkg = "com.android.settings",
                visiblePageText = "刷新率 60 Hz"
            )
        )
        assertTrue(vagueRefresh is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.MISSING_ANSWER_ENTITY, (vagueRefresh as CompletionDecision.RejectAndVerify).reason)

        guard.reset()
        val concreteRefresh = guard.evaluate(
            CompletionCheckInput(
                goal = "打开设置查看当前屏幕刷新率",
                executedActionsCount = 3,
                spokenReply = "当前屏幕刷新率为 60 Hz",
                currentPkg = "com.android.settings",
                visiblePageText = "刷新率 60 Hz"
            )
        )
        assertEquals(CompletionDecision.Accept, concreteRefresh)

        guard.reset()
        val vagueCalc = guard.evaluate(
            CompletionCheckInput(
                goal = "打开计算器计算 128 乘以 36",
                executedActionsCount = 8,
                spokenReply = "已完成",
                currentPkg = "com.miui.calculator",
                visiblePageText = "128×36 = 4,608"
            )
        )
        assertTrue(vagueCalc is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.MISSING_ANSWER_ENTITY, (vagueCalc as CompletionDecision.RejectAndVerify).reason)

        guard.reset()
        val concreteCalc = guard.evaluate(
            CompletionCheckInput(
                goal = "打开计算器计算 128 乘以 36",
                executedActionsCount = 8,
                spokenReply = "128 × 36 = 4,608",
                currentPkg = "com.miui.calculator",
                visiblePageText = "128×36 = 4,608"
            )
        )
        assertEquals(CompletionDecision.Accept, concreteCalc)
    }

    @Test
    fun `R-08 AdaptiveTierController keeps single failure and verify in DETAILED and reserves RECOVERY for real loops`() {
        val ctrl = AdaptiveTierController()

        val singleFail = ctrl.selectTier(TierSignals(turnIndex = 2, maxTurns = 40, lastStepFailed = true, stagnantStreak = 0))
        assertEquals(PerceptionTier.DETAILED, singleFail.profile.tier)
        assertFalse(singleFail.profile.enableThinking)

        val verify = ctrl.selectTier(TierSignals(turnIndex = 2, maxTurns = 40, forceDetailedVerify = true, stagnantStreak = 0))
        assertEquals(PerceptionTier.DETAILED, verify.profile.tier)
        assertFalse(verify.profile.enableThinking)

        val mildStagnant = ctrl.selectTier(TierSignals(turnIndex = 3, maxTurns = 40, stagnantStreak = 2))
        assertEquals(PerceptionTier.DETAILED, mildStagnant.profile.tier)
        assertFalse(mildStagnant.profile.enableThinking)

        val deepStuck = ctrl.selectTier(TierSignals(turnIndex = 4, maxTurns = 40, stagnantStreak = 3))
        assertEquals(PerceptionTier.RECOVERY, deepStuck.profile.tier)
        assertTrue(deepStuck.profile.enableThinking)
    }

    @Test
    fun `R-10 ControlNormalizer snapTapTarget snaps native buttons within tolerance and skips WebView or oversized containers`() {
        val btn8 = NormalizedControl(
            id = "n1", role = "button", name = "8",
            left = 400.0, top = 600.0, width = 120.0, height = 80.0,
            centerX = 460, centerY = 640, clickable = true, enabled = true, className = "android.widget.Button"
        )
        val webView = NormalizedControl(
            id = "n2", role = "container", name = "web",
            left = 100.0, top = 100.0, width = 300.0, height = 300.0,
            centerX = 250, centerY = 250, clickable = true, enabled = true, className = "android.webkit.WebView"
        )
        val hugeBg = NormalizedControl(
            id = "n3", role = "container", name = "root",
            left = 0.0, top = 0.0, width = 1000.0, height = 1000.0,
            centerX = 500, centerY = 500, clickable = true, enabled = true, className = "android.widget.FrameLayout"
        )
        val controls = listOf(hugeBg, btn8, webView)

        // Direct hit inside button 8 snaps to its center
        val direct = ControlNormalizer.snapTapTarget(controls, 412, 610)
        assertEquals("n1", direct?.id)

        // Slight VLM jitter 12 units outside right edge of button 8 still snaps cleanly
        val jitter = ControlNormalizer.snapTapTarget(controls, 532, 640)
        assertEquals("n1", jitter?.id)

        // Tap inside WebView must NOT snap
        val onWeb = ControlNormalizer.snapTapTarget(controls, 240, 240)
        assertEquals(null, onWeb)

        // Tap far away on huge background container must NOT snap
        val farAway = ControlNormalizer.snapTapTarget(controls, 50, 50)
        assertEquals(null, farAway)
    }

    @Test
    fun `R-11 TaskMemory protects cross-app calc and result keys from FIFO eviction and supports hyphenated keys`() {
        val mem = TaskMemory(maxNotes = 4)
        mem.addNote("calc=4,608")
        mem.addNote("result=60 Hz")
        mem.addNote("step-1.status=opened")
        mem.addNote("tmp1=a")
        mem.addNote("tmp2=b")
        mem.addNote("tmp3=c")

        val notes = mem.allNotes()
        assertTrue("calc= must survive eviction", notes.any { it == "calc=4,608" })
        assertTrue("result= must survive eviction", notes.any { it == "result=60 Hz" })

        // Upsert hyphenated/dotted key in place
        mem.addNote("step-1.status=done")
        assertTrue(mem.allNotes().any { it == "step-1.status=done" })
    }

    @Test
    fun `R-12 ZoomMapper rounds mapped coordinates instead of truncating`() {
        val crop = ZoomRegion(x = 100, y = 200, w = 300, h = 400)
        // 100 + 0.333 * 300 = 199.9 -> rounds to 200 (truncation would give 199)
        val (fx, fy) = ZoomMapper.mapPointToFullScreen(333, 666, crop)
        assertEquals(200, fx)
        assertEquals(466, fy)
    }

    @Test
    fun `R-14 DETAILED profile keeps geminiThinkingBudget at zero for KV-cache stability and dense tree escalates to DETAILED`() {
        assertEquals(0, PerceptionProfile.FAST.geminiThinkingBudget)
        assertEquals(0, PerceptionProfile.DETAILED.geminiThinkingBudget)
        assertFalse(PerceptionProfile.DETAILED.enableThinking)
        assertTrue(PerceptionProfile.RECOVERY.enableThinking)
        assertTrue(PerceptionProfile.RECOVERY.geminiThinkingBudget > 0)

        val ctrl = AdaptiveTierController()
        val dense = ctrl.selectTier(
            TierSignals(
                turnIndex = 2,
                maxTurns = 40,
                rawControlCount = 260,
                rawTruncated = true
            )
        )
        assertEquals(PerceptionTier.DETAILED, dense.profile.tier)
        assertEquals(0, dense.profile.geminiThinkingBudget)
    }

    @Test
    fun `R-16 PrefixCacheSession keeps prior turns byte-identical across append-only multi-turn execution`() {
        val cache = PrefixCacheSession(maxContextTokens = 12_800)
        cache.setSemiStaticContext(goal = "打开计算器计算 128 乘以 36", customInstructions = "简洁回答")
        cache.appendCompletedTurn(1, "打开计算器", "已打开计算器", turnTokens = 120, hadImage = true)
        val snapAfter1 = cache.toConversationTurns()
        cache.appendCompletedTurn(2, "批量点击 128×36=", "屏幕显示 4,608", turnTokens = 150, hadImage = true)
        val snapAfter2 = cache.toConversationTurns()
        cache.appendCompletedTurn(3, "回报结果", "128 × 36 = 4,608", turnTokens = 90, hadImage = false)
        val snapAfter3 = cache.toConversationTurns()

        assertTrue(snapAfter2.size > snapAfter1.size)
        assertTrue(snapAfter3.size > snapAfter2.size)
        for (i in snapAfter1.indices) {
            assertEquals(snapAfter1[i].role, snapAfter2[i].role)
            assertEquals(snapAfter1[i].content, snapAfter2[i].content)
            assertEquals(snapAfter1[i].role, snapAfter3[i].role)
            assertEquals(snapAfter1[i].content, snapAfter3[i].content)
        }
        for (i in snapAfter2.indices) {
            assertEquals(snapAfter2[i].role, snapAfter3[i].role)
            assertEquals(snapAfter2[i].content, snapAfter3[i].content)
        }
    }

    @Test
    fun `R-21 CompletionGuard blocks cross-app premature done when target app never visited`() {
        val guard = CompletionGuard()
        val calcOnly = guard.evaluate(
            CompletionCheckInput(
                goal = "打开计算器算 128 乘以 36，然后写入备忘录",
                executedActionsCount = 5,
                lastActionSummary = "点击 =",
                spokenReply = "结果是 4,608，已记录",
                evidence = "计算器显示 4,608",
                currentPkg = "com.miui.calculator",
                currentUiFp = 101L,
                visitedPackages = setOf("com.miui.home", "com.miui.calculator")
            )
        )
        assertTrue(calcOnly is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.MISSING_TARGET_APP, (calcOnly as CompletionDecision.RejectAndVerify).reason)

        // Once Notes is visited and written, completion is accepted cleanly
        guard.onActionExecuted()
        val afterNotes = guard.evaluate(
            CompletionCheckInput(
                goal = "打开计算器算 128 乘以 36，然后写入备忘录",
                executedActionsCount = 8,
                lastActionSummary = "点击 保存",
                spokenReply = "已将 128 × 36 = 4,608 写入备忘录",
                evidence = "小米笔记已保存正文 4,608",
                currentPkg = "com.miui.notes",
                currentUiFp = 202L,
                visitedPackages = setOf("com.miui.home", "com.miui.calculator", "com.miui.notes")
            )
        )
        assertTrue(afterNotes is CompletionDecision.Accept)
    }

    @Test
    fun `R-22 CompletionGuard blocks post-TYPE unsubmitted done unless goal asks for draft only`() {
        val guard = CompletionGuard()
        val unsubmitted = guard.evaluate(
            CompletionCheckInput(
                goal = "打开微信发消息给张三说晚上见",
                executedActionsCount = 4,
                lastActionSummary = "输入 晚上见",
                lastExecutedAction = MobileAction.TYPE,
                spokenReply = "已发给张三",
                evidence = "输入框显示晚上见",
                currentPkg = "com.tencent.mm",
                currentUiFp = 303L,
                visitedPackages = setOf("com.tencent.mm")
            )
        )
        assertTrue(unsubmitted is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.POST_TYPE_UNSUBMITTED, (unsubmitted as CompletionDecision.RejectAndVerify).reason)

        // Draft-only goal must NOT be blocked
        val draftGuard = CompletionGuard()
        val draftOk = draftGuard.evaluate(
            CompletionCheckInput(
                goal = "打开微信给张三只输入草稿晚上见，不要发送",
                executedActionsCount = 4,
                lastActionSummary = "输入 晚上见",
                lastExecutedAction = MobileAction.TYPE,
                spokenReply = "已在输入框写好草稿，未发送",
                evidence = "输入框已填晚上见",
                currentPkg = "com.tencent.mm",
                currentUiFp = 304L,
                visitedPackages = setOf("com.tencent.mm")
            )
        )
        assertTrue(draftOk is CompletionDecision.Accept)
    }

    @Test
    fun `R-23 CompletionGuard blocks Turn-1 query hallucination and accepts short numeric answers and date planStatus`() {
        val guard = CompletionGuard()
        val turn1Hallucination = guard.evaluate(
            CompletionCheckInput(
                goal = "查看手机存储空间剩余多少",
                executedActionsCount = 0,
                spokenReply = "当前剩余 128GB",
                evidence = "",
                currentPkg = "com.miui.home",
                currentUiFp = 401L
            )
        )
        assertTrue(turn1Hallucination is CompletionDecision.RejectAndVerify)
        assertEquals(PrematureDoneReason.TURN_1_UNACTED, (turn1Hallucination as CompletionDecision.RejectAndVerify).reason)

        // Short exact numeric replies ("80%", "60Hz", "4608") must NOT be misclassified as generic
        assertFalse(CompletionGuard.isGenericReply("80%"))
        assertFalse(CompletionGuard.isGenericReply("60Hz"))
        assertFalse(CompletionGuard.isGenericReply("4608"))
        assertTrue(CompletionGuard.hasConcreteAnswerEntity("80%"))
        assertTrue(CompletionGuard.hasConcreteAnswerEntity("26℃"))
        assertTrue(CompletionGuard.hasConcreteAnswerEntity("1.5TB"))

        // Calendar date "12/23" in planStatus must NOT trigger UNFINISHED_PLAN_STATUS
        assertFalse(CompletionGuard.hasUnfinishedPlanStatus("已创建 12/23 日程"))
        assertTrue(CompletionGuard.hasUnfinishedPlanStatus("1/3 done"))
    }

    @Test
    fun `R-24 TaskMemory auto-captures calculator result and cross-app transition facts`() {
        val mem = TaskMemory()
        mem.recordVisitedPackage("com.miui.calculator")
        val extracted = mem.autoCaptureCalculatorResult("128 × 36 = 4,608", "com.miui.calculator", turn = 2)
        assertEquals("4,608", extracted)

        mem.autoCapturePackageTransition("com.android.settings", "刷新率 120Hz 高刷模式", turn = 3)
        mem.recordVisitedPackage("com.miui.notes")

        val prompt = mem.formatForPrompt()
        assertTrue(prompt.contains("Visited: calculator->notes"))
        assertTrue(prompt.contains("calc=4,608"))
        assertTrue(prompt.contains("from_settings=刷新率 120Hz 高刷模式"))
        assertTrue(mem.visitedPackages().contains("com.miui.notes"))
    }

    @Test
    fun `R-25 ActionGuard allows alternating calculator digits when screen progresses and allows intentional cross-app OPEN_APP`() {
        val guard = ActionGuard()
        val tap1 = listOf(ActionStep(MobileAction.TAP, x = 200, y = 700))
        val tap2 = listOf(ActionStep(MobileAction.TAP, x = 500, y = 700))

        // Typing "1", "2", "1", "2" on Calculator -> every tap produces a new UI fingerprint
        val v1 = guard.evaluate(tap1, beforeHash = 1L, afterHash = 2L, beforeUiFp = 10L, afterUiFp = 11L, beforePkg = "com.miui.calculator", afterPkg = "com.miui.calculator")
        val v2 = guard.evaluate(tap2, beforeHash = 2L, afterHash = 3L, beforeUiFp = 11L, afterUiFp = 12L, beforePkg = "com.miui.calculator", afterPkg = "com.miui.calculator")
        val v3 = guard.evaluate(tap1, beforeHash = 3L, afterHash = 4L, beforeUiFp = 12L, afterUiFp = 13L, beforePkg = "com.miui.calculator", afterPkg = "com.miui.calculator")
        val v4 = guard.evaluate(tap2, beforeHash = 4L, afterHash = 5L, beforeUiFp = 13L, afterUiFp = 14L, beforePkg = "com.miui.calculator", afterPkg = "com.miui.calculator")

        assertEquals(GuardKind.NONE, v1.kind)
        assertEquals(GuardKind.NONE, v2.kind)
        assertEquals(GuardKind.NONE, v3.kind)
        assertEquals(GuardKind.NONE, v4.kind)

        // Intentional cross-app OPEN_APP switch back to Calculator must not trip OSCILLATION_LOOP
        val crossGuard = ActionGuard()
        val openCalc = listOf(ActionStep(MobileAction.OPEN_APP, text = "计算器"))
        val openNotes = listOf(ActionStep(MobileAction.OPEN_APP, text = "备忘录"))
        crossGuard.evaluate(openCalc, 1L, 2L, 100L, 200L, "com.miui.notes", "com.miui.calculator")
        crossGuard.evaluate(openNotes, 2L, 1L, 200L, 100L, "com.miui.calculator", "com.miui.notes")
        val vBack = crossGuard.evaluate(openCalc, 1L, 2L, 100L, 200L, "com.miui.notes", "com.miui.calculator")
        assertFalse("Intentional OPEN_APP switch should not trigger OSCILLATION_LOOP", vBack.kind == GuardKind.OSCILLATION_LOOP)
    }

    @Test
    fun `R-26 ControlNormalizer landscape isotropic scaling preserves adjacent toolbar buttons and tightens horizontal snap`() {
        // Two adjacent toolbar buttons on a 2670x1200 landscape display: 18 norm-X units apart (~48px physical)
        val b1 = NormalizedControl("b1", "button", "撤销", left = 100.0, top = 40.0, width = 14.0, height = 40.0, centerX = 107, centerY = 60)
        val b2 = NormalizedControl("b2", "button", "重做", left = 118.0, top = 40.0, width = 14.0, height = 40.0, centerX = 125, centerY = 60)

        val pickedLandscape = ControlNormalizer.selectNumbered(
            listOf(b1, b2),
            screenWidth = 2670,
            screenHeight = 1200
        )
        assertEquals("Both landscape toolbar buttons must survive deduplication", 2, pickedLandscape.size)

        // On 2670x1200 landscape, 15 norm-X units outside b1's right edge (~40px away) must NOT over-snap
        val farLandscapeTap = ControlNormalizer.snapTapTarget(
            listOf(b1),
            x = 129,
            y = 60,
            screenWidth = 2670,
            screenHeight = 1200
        )
        assertEquals(null, farLandscapeTap)
    }

    @Test
    fun `R-27 HumanPriorityArbiter tightened touch lease yields under 150ms after gesture completion and clears failed lease`() {
        val arbiter = HumanPriorityArbiter()
        arbiter.beginAgentTurn(foregroundPkg = "com.miui.calculator", nowMs = 1_000L)
        val lease = arbiter.acquireActionLease(ActionLeaseKind.TAP, durationMs = 220L, nowMs = 1_000L)
        // Gesture finishes at 1_060ms -> trailing touch window closes at 1_180ms (120ms)
        arbiter.shortenTouchLeaseAfterGestureComplete(lease.leaseId, nowMs = 1_060L)
        assertFalse(arbiter.onOutsideTouchDetected(downTimeMs = 1_100L, nowMs = 1_150L))
        assertTrue(arbiter.onOutsideTouchDetected(downTimeMs = 1_200L, nowMs = 1_200L))
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)

        // Failed speculative OPEN_APP lease cleared immediately -> touch yields at once
        arbiter.beginAgentTurn(foregroundPkg = "com.miui.home", nowMs = 2_000L)
        val openLease = arbiter.acquireActionLease(ActionLeaseKind.OPEN_APP, durationMs = 600L, nowMs = 2_000L)
        arbiter.clearLeaseIfMatches(openLease.leaseId)
        assertTrue(arbiter.onOutsideTouchDetected(downTimeMs = 2_050L, nowMs = 2_050L))
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
    }

    @Test
    fun `R-28 HumanPriorityArbiter zero downTime own-overlay touch never poisons future ACTION_OUTSIDE yield`() {
        val arbiter = HumanPriorityArbiter()
        arbiter.beginAgentTurn(foregroundPkg = "com.android.settings", nowMs = 10_000L)
        // Own overlay touch with HyperOS 0L downTime suppresses within 350ms wall window
        arbiter.onOwnOverlayTouchDown(downTimeMs = 0L, nowMs = 10_100L)
        assertFalse(arbiter.onOutsideTouchDetected(downTimeMs = 0L, nowMs = 10_200L))
        // After 350ms wall window passes, a genuine outside touch with 0L downTime MUST yield
        assertTrue(arbiter.onOutsideTouchDetected(downTimeMs = 0L, nowMs = 10_600L))
        assertEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
    }

    @Test
    fun `R-29 BargeInController steers on 换一个 and hard-stops on 别动 while rejecting low-SNR echo`() {
        val steer = BargeInController.classifyInterrupt("换一个方案吧", activeGoal = "搜索耳机", snrDb = 15f)
        assertEquals(BargeInController.Action.STEER_IN_PLACE, steer.action)

        val hardStop = BargeInController.classifyInterrupt("别动", activeGoal = "搜索耳机", snrDb = 14f)
        assertEquals(BargeInController.Action.HARD_STOP, hardStop.action)

        val lowSnrEcho = BargeInController.classifyInterrupt("换一个", activeGoal = "搜索耳机", snrDb = 6f)
        assertEquals(BargeInController.Action.IGNORE, lowSnrEcho.action)
    }

    @Test
    fun `R-30 WakeWordMatcher enforces ASCII word boundary on Latin aliases`() {
        val falseMatch = WakeWordMatcher.match("soraia is talking", customWakeWord = "Sora")
        assertFalse("Prefix substring inside another ASCII word must not wake", falseMatch.matched)

        val realMatch = WakeWordMatcher.match("Sora 打开计算器", customWakeWord = "Sora")
        assertTrue(realMatch.matched)
        assertEquals("打开计算器", realMatch.command)

        val zhMatch = WakeWordMatcher.match("嘿Sora，打开微信", customWakeWord = "Sora")
        assertTrue(zhMatch.matched)
        assertEquals("打开微信", zhMatch.command)
    }

    @Test
    fun `R-31 RiskClassifier flags 退出登录 as MOVE instead of safe dismiss while keeping 退出 safe`() {
        assertEquals(RiskEffect.MOVE, RiskClassifier.classifyLabel("退出登录"))
        assertEquals(RiskEffect.NONE, RiskClassifier.classifyLabel("退出"))
        assertEquals(RiskEffect.NONE, RiskClassifier.classifyLabel("取消"))
    }
}
