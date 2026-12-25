package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sora v6.7.0 pure-JVM extreme edge-case & anti-regression red-team stress suite.
 */
class V670RedTeamEdgeStressTest {

    @Test
    fun malformedAndTruncatedCompactDslNeverThrowsAndFallsBackSafely() {
        val oversizedUnicode = "t \"" + "🚀你好世界\uD83D\uDE00".repeat(2048) + "\""
        val oversizedUnterminated = "t \"" + "界".repeat(8192)
        val nullByteInputs = listOf(
            "\u0000",
            "t \"\u0000abc\"",
            "c \u00001",
            "cc \"ok\"\u0000 | sys back",
            "tap 100\u0000 200"
        )
        val malformedInputs = listOf(
            "",
            "   ",
            "\n\t\r",
            "tap 500",
            "C \"unterminated",
            "S 100 200",
            "@@@garbage@@@",
            "{\"steps\":[",
            "{\"steps\":[{\"action\":\"tap\"",
            "c | ",
            " | c 1",
            "c 1 | | sys back",
            "sw 1 2 3",
            "sw 1 2 3 4 -5",
            "lp 10 20 0",
            "p 100 200 NaN",
            "p 100 200 Infinity",
            "p 100 200 -1.5",
            "sc 0",
            "w -10",
            "t \"escaped trailing \\",
            "t \"ok\" maybe",
            oversizedUnterminated
        ) + nullByteInputs

        for (input in malformedInputs) {
            // CompactActionDsl.parseLine must never throw
            val lineResult = CompactActionDsl.parseLine(input)
            val segmentResult = CompactActionDsl.parseSegment(input)
            if (input !in listOf("t \"\u0000abc\"")) {
                assertNull("Expected parseLine to reject malformed input: ${input.take(60)}", lineResult)
                assertNull("Expected parseSegment to reject malformed input: ${input.take(60)}", segmentResult)
            }

            // StreamingDslParser must never throw across full feed, 1-char deltas, or split UTF-16 chars
            val fullParser = StreamingDslParser()
            val fullSteps = fullParser.feedDelta(input) + fullParser.flush()
            if (input !in listOf("t \"\u0000abc\"")) {
                assertTrue(
                    "Expected StreamingDslParser to emit no steps or mark malformed for: ${input.take(60)}",
                    fullSteps.isEmpty() || fullParser.malformed
                )
            }
        }

        // Oversized valid unicode string must parse cleanly without throwing
        val parsedOversized = CompactActionDsl.parseLine(oversizedUnicode)
        assertNotNull(parsedOversized)
        assertEquals(1, parsedOversized!!.size)
        assertEquals(MobileAction.TYPE, parsedOversized[0].action)

        // Streaming 1-char chunking (including split surrogate pairs) on malformed input never throws
        val charByCharParser = StreamingDslParser()
        val chunkTarget = "C \"unterminated 🚀 | @@@garbage@@@ | {\"steps\":["
        for (ch in chunkTarget) {
            charByCharParser.feedDelta(ch.toString())
        }
        val flushed = charByCharParser.flush()
        assertTrue(flushed.isEmpty())
        assertTrue(charByCharParser.malformed)
        charByCharParser.reset()
        assertFalse(charByCharParser.malformed)

        // isLikelyDsl safely rejects JSON, markdown fences, empty, and garbage
        assertFalse(CompactActionDsl.isLikelyDsl(""))
        assertFalse(CompactActionDsl.isLikelyDsl("{\"steps\":["))
        assertFalse(CompactActionDsl.isLikelyDsl("```json\n{\"steps\":[]}"))
        assertFalse(CompactActionDsl.isLikelyDsl("@@@garbage@@@"))
        assertTrue(CompactActionDsl.isLikelyDsl("c 1"))
    }

    @Test
    fun visionSkipPolicyStrictlyProtectsEmptyTreeWebViewFlutterAndOverlays() {
        val healthyTree = TreeHealthReport(
            score = 0.92f,
            isEmptyTree = false,
            hasDominantWebView = false,
            hasDominantSurfaceView = false,
            hasSensitiveContent = false,
            shouldForceScreenshot = false,
            summary = "healthy"
        )
        val emptyTree = TreeHealthReport(
            score = 0f,
            isEmptyTree = true,
            hasDominantWebView = false,
            hasDominantSurfaceView = false,
            hasSensitiveContent = false,
            shouldForceScreenshot = true,
            summary = "empty"
        )
        val webViewTree = healthyTree.copy(hasDominantWebView = true)
        val surfaceTree = healthyTree.copy(hasDominantSurfaceView = true)
        val lowScoreTree = healthyTree.copy(score = 0.64f)
        val forcedTree = healthyTree.copy(shouldForceScreenshot = true)

        val mustUseVisionCases = listOf(
            VisionSkipInput("打开设置", "com.android.settings", emptyTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.settings", webViewTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.settings", surfaceTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.settings", healthyTree, 10, 10, hasActiveDialogOrOverlay = true),
            VisionSkipInput("打开设置", "com.android.settings", lowScoreTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.settings", forcedTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.settings", healthyTree, 3, 10),
            VisionSkipInput("打开设置", "com.android.settings", healthyTree, 10, 3),
            VisionSkipInput("打开设置", "com.autonavi.minimap", healthyTree, 10, 10),
            VisionSkipInput("打开设置", "com.ss.android.ugc.aweme", healthyTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.camera", healthyTree, 10, 10),
            VisionSkipInput("打开设置", "com.miui.camera", healthyTree, 10, 10),
            VisionSkipInput("帮我扫码付款", "com.android.settings", healthyTree, 10, 10),
            VisionSkipInput("刷视频看封面", "com.android.settings", healthyTree, 10, 10),
            VisionSkipInput("pinch zoom the map", "com.android.settings", healthyTree, 10, 10),
            VisionSkipInput("打开设置", "com.android.settings", healthyTree, 10, 10, previousTurnFailed = true),
            VisionSkipInput("打开设置", "com.android.settings", healthyTree, 10, 10, stagnantTurnCount = 1),
            VisionSkipInput("打开设置", "com.android.settings", healthyTree, 10, 10, forceVisionRequested = true)
        )

        for (input in mustUseVisionCases) {
            val decision = VisionSkipPolicy.evaluate(input)
            assertFalse("Expected allowTextOnly=false for $input (reason=${decision.reason})", decision.allowTextOnly)
            assertEquals("Expected TIER_2_VISION for $input", ExecutionTier.TIER_2_VISION, decision.tier)
        }

        // Sanity check: genuinely healthy text-based screen is allowed on Tier-1
        val healthyDecision = VisionSkipPolicy.evaluate(
            VisionSkipInput(
                goal = "打开WLAN设置",
                foregroundPackage = "com.android.settings",
                treeHealth = healthyTree,
                interactiveControlCount = 8,
                labeledControlCount = 8
            )
        )
        assertTrue(healthyDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_1_TEXT, healthyDecision.tier)
    }

    @Test
    fun staleFrameGuardIgnoresHyperOsIslandAndImeFlashesButAbortsRealSwitch() {
        val tapStep = listOf(ActionStep(action = MobileAction.TAP, x = 540, y = 960))
        val transientPackages = listOf(
            "com.android.systemui",
            "com.miui.systemui",
            "com.xiaomi.xmsf",
            "com.sohu.inputmethod.sogou.xiaomi",
            "com.tencent.wetype"
        )

        for (transientPkg in transientPackages) {
            val verdictForward = StaleFrameGuard.check(
                plannedPkg = "com.ss.android.ugc.aweme",
                plannedUiFp = 1001L,
                livePkg = transientPkg,
                liveUiFp = 1001L,
                steps = tapStep
            )
            assertEquals(
                "Expected FRESH when transient overlay $transientPkg flashes over app",
                StaleFrameStatus.FRESH,
                verdictForward.status
            )

            val verdictReverse = StaleFrameGuard.check(
                plannedPkg = transientPkg,
                plannedUiFp = 1001L,
                livePkg = "com.ss.android.ugc.aweme",
                liveUiFp = 1001L,
                steps = tapStep
            )
            assertEquals(
                "Expected FRESH when returning from transient overlay $transientPkg to app",
                StaleFrameStatus.FRESH,
                verdictReverse.status
            )
        }

        // Real foreground app switch must abort with STALE_PACKAGE_CHANGED
        val realSwitchVerdict = StaleFrameGuard.check(
            plannedPkg = "com.ss.android.ugc.aweme",
            plannedUiFp = 1001L,
            livePkg = "com.tencent.mm",
            liveUiFp = 1001L,
            steps = tapStep
        )
        assertTrue(realSwitchVerdict.isStale)
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, realSwitchVerdict.status)

        // Mid-batch real switch must also abort with STALE_PACKAGE_CHANGED
        val midBatchSwitch = StaleFrameGuard.checkMidBatch(
            prevPkg = "com.ss.android.ugc.aweme",
            prevUiFp = 1001L,
            livePkg = "com.tencent.mm",
            liveUiFp = 1001L,
            lastExecuted = tapStep.first(),
            nextStep = ActionStep(action = MobileAction.CLICK_NUMBER, number = 3)
        )
        assertEquals(StaleFrameStatus.STALE_PACKAGE_CHANGED, midBatchSwitch.status)
    }

    @Test
    fun replayCacheConcurrentStressAndConsecutiveInvalidationRecovery() {
        val cache = TransitionReplayCache(maxEntries = 32)
        val threadCount = 8
        val opsPerThread = 200
        val pool = Executors.newFixedThreadPool(threadCount)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)
        val errors = CopyOnWriteArrayList<Throwable>()
        val completedOps = AtomicInteger(0)

        for (t in 0 until threadCount) {
            pool.submit {
                try {
                    startLatch.await()
                    for (i in 0 until opsPerThread) {
                        val keyIdx = (t * 31 + i) % 48
                        val pkg = "com.example.app${keyIdx % 4}"
                        val goal = "搜索 关键词$keyIdx"
                        val sig = "sig_v${keyIdx % 5}_$keyIdx"
                        val edge = TransitionEdge(
                            packageName = pkg,
                            normalizedGoalTemplate = "搜索 ${GoalTemplateNormalizer.PARAM_TOKEN}",
                            structuralUiSignature = sig,
                            actionTemplate = ActionStep(
                                action = MobileAction.TYPE,
                                text = GoalTemplateNormalizer.PARAM_TOKEN,
                                submit = false
                            )
                        )
                        when (i % 3) {
                            0 -> cache.recordTransition(edge)
                            1 -> cache.lookup(pkg, goal, sig)
                            2 -> cache.invalidateEdge(edge)
                        }
                        completedOps.incrementAndGet()
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue("Concurrent stress test timed out", doneLatch.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertTrue("Unexpected exceptions during concurrent stress: $errors", errors.isEmpty())
        assertEquals(threadCount * opsPerThread, completedOps.get())
        assertTrue("Cache size exceeded maxEntries=32: ${cache.size()}", cache.size() <= 32)

        // Sequential lifecycle verification:
        // Route A hit -> UI redesign invalidateEdge -> Route C fallback -> re-record ->
        // Route B param substitution -> second UI redesign invalidateEdge -> Route C fallback
        cache.clear()
        val exactEdge = TransitionEdge(
            packageName = "com.example.shop",
            normalizedGoalTemplate = "打开购物车",
            structuralUiSignature = "home_v1",
            actionTemplate = ActionStep(action = MobileAction.CLICK_CONTROL, text = "购物车")
        )
        assertTrue(cache.recordTransition(exactEdge))

        val routeAHit = cache.lookup("com.example.shop", "打开购物车", "home_v1")
        assertEquals(ReplayRoute.ROUTE_A_EXACT, routeAHit.route)
        assertEquals("购物车", routeAHit.resolvedStep?.text)

        assertTrue(cache.invalidateEdge(exactEdge))
        val routeCFallback1 = cache.lookup("com.example.shop", "打开购物车", "home_v1")
        assertEquals(ReplayRoute.ROUTE_C_CLOUD_FALLBACK, routeCFallback1.route)

        val norm = GoalTemplateNormalizer.normalize("搜索 机械键盘")
        assertEquals("搜索 ${GoalTemplateNormalizer.PARAM_TOKEN}", norm.template)
        val paramEdge = TransitionEdge(
            packageName = "com.example.shop",
            normalizedGoalTemplate = norm.template,
            structuralUiSignature = "home_v2",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            )
        )
        assertTrue(cache.recordTransition(paramEdge))

        val routeBHit = cache.lookup("com.example.shop", "搜索 蓝牙耳机", "home_v2")
        assertEquals(ReplayRoute.ROUTE_B_PARAM_SUBSTITUTED, routeBHit.route)
        assertEquals("蓝牙耳机", routeBHit.resolvedStep?.text)

        assertTrue(cache.invalidateEdge(paramEdge))
        val routeCFallback2 = cache.lookup("com.example.shop", "搜索 蓝牙耳机", "home_v2")
        assertEquals(ReplayRoute.ROUTE_C_CLOUD_FALLBACK, routeCFallback2.route)
    }

    @Test
    fun replaySafetyGateAndActionGuardAdversarialBlocks() {
        val safeClick = ActionStep(action = MobileAction.CLICK_CONTROL, text = "搜索")
        val validFp = ReplayControlFingerprint(text = "搜索", role = "Button", packageName = "com.example.app")

        // Risky labels must be blocked
        for (riskyLabel in listOf("确认支付", "立即购买", "删除账号")) {
            val verdict = ReplaySafetyGate.canCacheOrReplay(
                step = ActionStep(action = MobileAction.CLICK_CONTROL, text = riskyLabel),
                targetLabel = riskyLabel,
                structuralUiSignature = "ui_sig_1"
            )
            assertFalse("Expected ReplaySafetyGate to block label '$riskyLabel'", verdict.allowed)
        }

        // TYPE(submit=true) must be blocked
        val typeSubmitVerdict = ReplaySafetyGate.canCacheOrReplay(
            step = ActionStep(action = MobileAction.TYPE, text = "hello", submit = true),
            structuralUiSignature = "ui_sig_1"
        )
        assertFalse(typeSubmitVerdict.allowed)
        assertEquals("type_submit_blocked", typeSubmitVerdict.reason)

        // SYSTEM_ACTION("enter") must be blocked
        val sysEnterVerdict = ReplaySafetyGate.canCacheOrReplay(
            step = ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter"),
            structuralUiSignature = "ui_sig_1"
        )
        assertFalse(sysEnterVerdict.allowed)
        assertEquals("risky_system_action", sysEnterVerdict.reason)

        // RiskEffect.SEND / PAY / DELETE / RUN must all be blocked
        for (effect in listOf(RiskEffect.SEND, RiskEffect.PAY, RiskEffect.DELETE, RiskEffect.RUN)) {
            val verdict = ReplaySafetyGate.canCacheOrReplay(
                step = safeClick.copy(effect = effect),
                structuralUiSignature = "ui_sig_1"
            )
            assertFalse("Expected ReplaySafetyGate to block effect $effect", verdict.allowed)
            assertTrue(verdict.reason.startsWith("high_risk_effect:"))
        }

        // Blank UI signature must be blocked
        val blankSigVerdict = ReplaySafetyGate.canCacheOrReplay(
            step = safeClick,
            structuralUiSignature = "   "
        )
        assertFalse(blankSigVerdict.allowed)
        assertEquals("blank_ui_signature", blankSigVerdict.reason)

        // Mismatched package must be blocked
        val pkgMismatchVerdict = ReplaySafetyGate.canCacheOrReplay(
            step = safeClick,
            targetFingerprint = validFp,
            currentPackage = "com.other.evilapp",
            structuralUiSignature = "ui_sig_1"
        )
        assertFalse(pkgMismatchVerdict.allowed)
        assertEquals("package_mismatch", pkgMismatchVerdict.reason)

        // Mismatched control role against live controls must be blocked
        val roleMismatchVerdict = ReplaySafetyGate.canCacheOrReplay(
            step = safeClick,
            targetFingerprint = validFp,
            liveControls = listOf(
                ReplayControlFingerprint(text = "搜索", role = "TextView", packageName = "com.example.app")
            ),
            currentPackage = "com.example.app",
            structuralUiSignature = "ui_sig_1"
        )
        assertFalse(roleMismatchVerdict.allowed)
        assertEquals("control_fingerprint_mismatch", roleMismatchVerdict.reason)

        // ActionGuard anti-enter-loop circuit breaker
        val guard = ActionGuard()
        val enterStep = listOf(ActionStep(action = MobileAction.SYSTEM_ACTION, text = "enter"))
        val firstEnter = guard.evaluate(
            steps = enterStep,
            beforeHash = 111L,
            afterHash = 111L,
            beforePkg = "com.example.app",
            afterPkg = "com.example.app",
            stepFailed = true
        )
        assertEquals(GuardKind.STAGNANT_LOOP, firstEnter.kind)
        assertEquals(GuardSeverity.WARNING, firstEnter.severity)
        assertNotNull(firstEnter.message)
        assertTrue(firstEnter.message!!.contains("ENTER/SUBMIT FAILED"))

        val secondEnter = guard.evaluate(
            steps = enterStep,
            beforeHash = 111L,
            afterHash = 222L,
            beforePkg = "com.example.app",
            afterPkg = "com.example.app",
            stepFailed = true
        )
        assertEquals(GuardKind.STAGNANT_LOOP, secondEnter.kind)
        assertEquals(GuardSeverity.CRITICAL, secondEnter.severity)
        assertNotNull(secondEnter.message)
        assertTrue(secondEnter.message!!.contains("Do NOT call system_action(\"enter\") again"))
    }
}
