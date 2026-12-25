package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v6.8.0 P0 hardening unit tests (pure JVM JUnit4).
 */
class V680P0HardeningTest {

    // -------------------------------------------------------------------------
    // 1. HumanPriorityArbiter
    // -------------------------------------------------------------------------

    @Test
    fun humanPriorityArbiter_whenHumanFirstDisabled_neverYieldsOnGestureTouchOrRapidActions() {
        val arbiter = HumanPriorityArbiter()
        arbiter.touchYieldEnabled = false

        var yieldCallbackCount = 0
        arbiter.listener = object : HumanYieldListener {
            override fun onYielded(snapshot: PreYieldSnapshot, removeAllOverlays: Boolean) {
                yieldCallbackCount++
            }
        }

        val now = 10_000L
        val epoch = arbiter.beginAgentTurn(
            foregroundPkg = "com.miui.calculator",
            activity = "Calculator",
            treeHash = "calc-hash-1",
            nowMs = now
        )
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)
        assertTrue(arbiter.isEpochCurrent(epoch))

        // Rapid sequence of lease acquisitions, gesture cancellations, outside touches, and a11y events
        for (i in 0 until 6) {
            val t = now + i * 60L
            val lease = arbiter.acquireActionLease(
                kind = ActionLeaseKind.TAP,
                durationMs = 40L,
                targetPkg = "com.miui.calculator",
                nowMs = t
            )
            assertFalse(
                "GESTURE_CANCELLED must not yield when touchYieldEnabled=false",
                arbiter.onGestureCancelledBySystem(nowMs = t + 10L)
            )
            assertFalse(
                "Outside touch must not yield when touchYieldEnabled=false",
                arbiter.onOutsideTouchDetected(downTimeMs = 500L + i, nowMs = t + 300L)
            )
            assertFalse(
                "A11y click must not yield when touchYieldEnabled=false",
                arbiter.onAccessibilityUserEvent(
                    eventType = 0x01,
                    pkg = "com.miui.calculator",
                    nowMs = t + 1500L
                )
            )
            assertFalse(
                "A11y scroll must not yield when touchYieldEnabled=false",
                arbiter.onAccessibilityUserEvent(
                    eventType = 0x1000,
                    pkg = "com.miui.calculator",
                    scrollDelta = 400,
                    nowMs = t + 1520L
                )
            )
            arbiter.clearLeaseIfMatches(lease.leaseId)
        }

        assertFalse(
            "Foreground switch must not yield when touchYieldEnabled=false",
            arbiter.onWindowChanged(
                newPkg = "com.android.systemui",
                isSystemLauncherOrUi = true,
                nowMs = now + 5_000L
            )
        )

        assertNotEquals(ArbiterState.HUMAN_YIELDED, arbiter.state)
        assertEquals(ArbiterState.AGENT_ACTIVE, arbiter.state)
        assertEquals(0, yieldCallbackCount)
        assertTrue(arbiter.isEpochCurrent(epoch))
    }

    // -------------------------------------------------------------------------
    // 2. TransitionReplayCache
    // -------------------------------------------------------------------------

    @Test
    fun transitionReplayCache_compoundSearchGoals_neverParameterizeToRouteB() {
        val compoundGoals = listOf(
            "在淘宝搜索降噪耳机并按价格从低到高排序",
            "在抖音搜索人工智能最新动态并点赞第一个视频",
            "打开美团搜索火锅然后按销量排序"
        )

        val cache = TransitionReplayCache()
        val templateEdge = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = "在淘宝搜索{PARAM}",
            structuralUiSignature = "search_bar|edit_text|home",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            ),
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
        )
        assertTrue(cache.recordTransition(templateEdge))

        for (goal in compoundGoals) {
            val normalized = GoalTemplateNormalizer.normalize(goal)
            assertNull("Compound goal must not extract parameter: $goal", normalized.parameter)
            assertFalse(
                "Compound goal template must not contain {PARAM}: ${normalized.template}",
                normalized.template.contains(GoalTemplateNormalizer.PARAM_TOKEN)
            )

            val lookup = cache.lookup(
                packageName = "com.taobao.taobao",
                goal = goal,
                structuralUiSignature = "search_bar|edit_text|home"
            )
            assertEquals(
                "Compound goal must fall back to cloud (not Route B): $goal",
                ReplayRoute.ROUTE_C_CLOUD_FALLBACK,
                lookup.route
            )
            assertNull(lookup.resolvedStep)
        }
    }

    @Test
    fun transitionReplayCache_simpleSingleIntentSearch_normalizesAndSubstitutesCleanly() {
        val normalized = GoalTemplateNormalizer.normalize("在淘宝搜索降噪耳机")
        assertEquals("在淘宝搜索{PARAM}", normalized.template)
        assertEquals("降噪耳机", normalized.parameter)

        val cache = TransitionReplayCache()
        val edge = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = normalized.template,
            structuralUiSignature = "search_bar|edit_text|home",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            ),
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
        )
        assertTrue(cache.recordTransition(edge))

        val lookup = cache.lookup(
            packageName = "com.taobao.taobao",
            goal = "在淘宝搜索机械键盘",
            structuralUiSignature = "search_bar|edit_text|home"
        )
        assertEquals(ReplayRoute.ROUTE_B_PARAM_SUBSTITUTED, lookup.route)
        assertNotNull(lookup.resolvedStep)
        assertEquals("机械键盘", lookup.resolvedStep?.text)
    }

    @Test
    fun transitionReplayCache_verifyPostReplayTransition_rejectsUnchangedAndMismatchAndCircuitBreaks() {
        val cache = TransitionReplayCache()
        val edge = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = "在淘宝搜索{PARAM}",
            structuralUiSignature = "home|search_box|tab_bar",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            ),
            expectedNextSignature = "results|sort|filter|list|price",
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
        )
        assertTrue(cache.recordTransition(edge))
        assertEquals(1, cache.size())

        // Unchanged UI signature must be rejected (mismatch #1)
        val unchangedOk = cache.verifyPostReplayTransition(
            edge = edge,
            afterPackage = "com.taobao.taobao",
            afterUiSignature = "home|search_box|tab_bar",
            beforeUiSignature = "home|search_box|tab_bar"
        )
        assertFalse(unchangedOk)
        assertEquals(1, cache.consecutiveMismatchCount(edge))
        assertEquals("Edge should remain until 2nd consecutive mismatch", 1, cache.size())

        // Mismatched expectedNextSignature must be rejected and trigger circuit breaker (mismatch #2)
        val mismatchedOk = cache.verifyPostReplayTransition(
            edge = edge,
            afterPackage = "com.taobao.taobao",
            afterUiSignature = "login|password|captcha|verify|dialog",
            beforeUiSignature = "home|search_box|tab_bar"
        )
        assertFalse(mismatchedOk)
        assertEquals("Edge must be evicted after 2 consecutive mismatches", 0, cache.size())
    }

    @Test
    fun transitionReplayCache_verifyPostReplayTransition_acceptsMatchingSignatureAndResetsCounter() {
        val cache = TransitionReplayCache()
        val edge = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = "在淘宝搜索{PARAM}",
            structuralUiSignature = "home|search_box",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            ),
            expectedNextSignature = "results|sort|filter|list|price",
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
        )
        assertTrue(cache.recordTransition(edge))

        // 1 mismatch first
        assertFalse(
            cache.verifyPostReplayTransition(
                edge = edge,
                afterPackage = "com.taobao.taobao",
                afterUiSignature = "home|search_box",
                beforeUiSignature = "home|search_box"
            )
        )
        assertEquals(1, cache.consecutiveMismatchCount(edge))

        // Then matching transition resets consecutive mismatch count
        assertTrue(
            cache.verifyPostReplayTransition(
                edge = edge,
                afterPackage = "com.taobao.taobao",
                afterUiSignature = "results|sort|filter|list|coupon",
                beforeUiSignature = "home|search_box"
            )
        )
        assertEquals(0, cache.consecutiveMismatchCount(edge))
        assertEquals(1, cache.size())
    }

    // -------------------------------------------------------------------------
    // 3. SystemPromptComposer
    // -------------------------------------------------------------------------

    @Test
    fun systemPromptComposer_staticCoreIncludesRequiredRulesAndSystemActions() {
        val core = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        assertTrue("STATIC_CORE_SYSTEM_PROMPT must include QUERY/CALC rule", core.contains("QUERY/CALC"))
        assertTrue("STATIC_CORE_SYSTEM_PROMPT must include STATE-DELTA rule", core.contains("STATE-DELTA"))
        assertTrue("STATIC_CORE_SYSTEM_PROMPT must include system_action back", core.contains("`back`"))
        assertTrue("STATIC_CORE_SYSTEM_PROMPT must include system_action home", core.contains("`home`"))
        assertTrue("STATIC_CORE_SYSTEM_PROMPT must include system_action recents", core.contains("`recents`"))
        assertTrue("STATIC_CORE_SYSTEM_PROMPT must include system_action enter", core.contains("`enter`"))
    }

    @Test
    fun systemPromptComposer_dynamicRuleTailInjectsCreatorAndPlanStatusWithoutMutatingCore() {
        val coreBefore = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT

        val douyinTail = SystemPromptComposer.buildDynamicRuleTail(
            goal = "在抖音搜索科技博主最新作品",
            currentPackage = "com.ss.android.ugc.aweme"
        )
        assertTrue("Douyin goal must inject creator hint", douyinTail.contains("Hint(Creator)"))

        val xhsTail = SystemPromptComposer.buildDynamicRuleTail(
            goal = "打开小红书找美食博主主页",
            currentPackage = "com.xingin.xhs"
        )
        assertTrue("Xiaohongshu goal must inject creator hint", xhsTail.contains("Hint(Creator)"))

        val multiStepTail = SystemPromptComposer.buildDynamicRuleTail(
            goal = "先查计算器结果然后写进笔记",
            currentPackage = "com.miui.calculator"
        )
        assertTrue("Multi-step goal must inject plan_status hint", multiStepTail.contains("plan_status"))

        val coreAfter = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        assertEquals(coreBefore, coreAfter)
        assertTrue(
            "STATIC_CORE_SYSTEM_PROMPT bytes must remain identical",
            coreBefore.toByteArray(Charsets.UTF_8).contentEquals(coreAfter.toByteArray(Charsets.UTF_8))
        )
    }

    // -------------------------------------------------------------------------
    // 4. StreamGuard
    // -------------------------------------------------------------------------

    @Test
    fun streamGuard_retryAttemptDetectsDivergenceAndAbortsConflictingDispatch() {
        val step0 = ActionStep(action = MobileAction.CLICK_NUMBER, number = 3)
        val step1Expected = ActionStep(action = MobileAction.TYPE, text = "降噪耳机", submit = false)
        val step1Conflicting = ActionStep(action = MobileAction.TYPE, text = "蓝牙音箱", submit = false)
        val step2 = ActionStep(action = MobileAction.SWIPE, x = 500, y = 750, x2 = 500, y2 = 250)

        val dispatched = mutableListOf<Pair<Int, ActionStep>>()
        var abortReason: String? = null

        val guard = StreamGuard(
            attemptId = 2L,
            previouslyDispatchedSteps = listOf(step0, step1Expected),
            onOrderedStep = { offset, step -> dispatched += offset to step },
            onDivergenceAbort = { reason -> abortReason = reason }
        )

        // Matching prefix step 0 should be accepted WITHOUT re-dispatching
        assertTrue(guard.onChunk(offset = 0, step = step0, attempt = 2L))
        assertTrue("Previously dispatched step must not be re-dispatched", dispatched.isEmpty())

        // Conflicting step 1 on attempt 2 must trigger divergence abort
        assertFalse(guard.onChunk(offset = 1, step = step1Conflicting, attempt = 2L))
        assertTrue(guard.diverged)
        assertNotNull(abortReason)
        assertTrue(guard.divergenceReason.contains("offset=1"))

        // Subsequent step 2 after abort must be ignored and never dispatched
        assertFalse(guard.onChunk(offset = 2, step = step2, attempt = 2L))
        assertTrue("No conflicting or post-abort step may be dispatched", dispatched.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 5. TurnLatencyTelemetry
    // -------------------------------------------------------------------------

    @Test
    fun turnLatencyTelemetry_newHonestFieldsDefaultSafelyAndRecordAccurately() {
        val defaultSample = TurnLatencySample(turn = 1)
        assertEquals(0L, defaultSample.captureRawMs)
        assertEquals(0L, defaultSample.somRenderMs)
        assertEquals(0L, defaultSample.encodeMs)
        assertEquals(0L, defaultSample.drainMs)
        assertFalse(defaultSample.specMismatchDirty)
        assertEquals(0L, defaultSample.rollbackMs)

        val telemetry = TurnLatencyTelemetry()
        telemetry.record(defaultSample)
        telemetry.record(
            TurnLatencySample(
                turn = 2,
                tier = ExecutionTier.TIER_2_VISION,
                captureRawMs = 140L,
                somRenderMs = 28L,
                encodeMs = 19L,
                drainMs = 60L,
                specMismatchDirty = true,
                rollbackMs = 210L,
                totalMs = 980L
            )
        )
        // Negative values must be sanitized to 0
        telemetry.record(
            TurnLatencySample(
                turn = 3,
                captureRawMs = -5L,
                somRenderMs = -1L,
                encodeMs = -3L,
                drainMs = -2L,
                rollbackMs = -9L
            )
        )

        val recorded = telemetry.samples()
        assertEquals(3, recorded.size)

        val s2 = recorded[1]
        assertEquals(140L, s2.captureRawMs)
        assertEquals(28L, s2.somRenderMs)
        assertEquals(19L, s2.encodeMs)
        assertEquals(60L, s2.drainMs)
        assertTrue(s2.specMismatchDirty)
        assertEquals(210L, s2.rollbackMs)

        val s3 = recorded[2]
        assertEquals(0L, s3.captureRawMs)
        assertEquals(0L, s3.somRenderMs)
        assertEquals(0L, s3.encodeMs)
        assertEquals(0L, s3.drainMs)
        assertEquals(0L, s3.rollbackMs)

        val summary = telemetry.summarize()
        assertEquals(140L, summary.captureRaw.maxMs)
        assertEquals(28L, summary.somRender.maxMs)
        assertEquals(19L, summary.encode.maxMs)
        assertEquals(60L, summary.drain.maxMs)
        assertEquals(210L, summary.rollback.maxMs)
        assertEquals(1, summary.specMismatchCount)
    }
}
