package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v6.9.0 pure-JVM unit tests covering:
 * - Mic-hijack 120-zero-window recovery with exponential backoff and reset
 * - Media-aware barge-in threshold and all-zero PCM16 detection
 * - LocalCommandRouter fast verb matching and compound-goal rejection
 * - VisionSkipPolicy true Tier-1 zero-capture contract paired with TurnLatencySample
 */
class V690TrueZeroCaptureAndVoiceTest {

    @Test
    fun micHijackRecoveryTriggersAt120ZeroWindowsWithExponentialBackoff() {
        assertEquals(120, MicHijackRecoveryTracker.CONSECUTIVE_ZERO_WINDOW_THRESHOLD)
        val tracker = MicHijackRecoveryTracker()

        // First 119 consecutive zero windows must not trigger reopen
        repeat(119) { idx ->
            val assessment = tracker.onFrame(isAllZero = true)
            assertFalse(
                "Zero window #${idx + 1} must not trigger reopen before threshold 120",
                assessment.shouldReopen
            )
            assertEquals(idx + 1, assessment.consecutiveZeroWindows)
            assertEquals(0, assessment.reopenAttempt)
        }

        // 120th zero window triggers attempt 1 with 250ms backoff
        val firstTrigger = tracker.onFrame(isAllZero = true)
        assertTrue(firstTrigger.shouldReopen)
        assertEquals(250L, firstTrigger.backoffDelayMs)
        assertEquals(1, firstTrigger.reopenAttempt)

        // Subsequent 120-window bursts double backoff up to 4000ms cap
        val expectedSchedule = listOf(
            2 to 500L,
            3 to 1000L,
            4 to 2000L,
            5 to 4000L,
            6 to 4000L
        )
        for ((expectedAttempt, expectedBackoffMs) in expectedSchedule) {
            repeat(119) {
                val waiting = tracker.onFrame(isAllZero = true)
                assertFalse(waiting.shouldReopen)
            }
            val trigger = tracker.onFrame(isAllZero = true)
            assertTrue("Attempt $expectedAttempt should trigger reopen", trigger.shouldReopen)
            assertEquals(expectedAttempt, trigger.reopenAttempt)
            assertEquals(expectedBackoffMs, trigger.backoffDelayMs)
        }

        // Non-zero frame resets attempt counter and consecutive zero count
        val recovered = tracker.onFrame(isAllZero = false)
        assertFalse(recovered.shouldReopen)
        assertEquals(0, recovered.consecutiveZeroWindows)
        assertEquals(0, recovered.reopenAttempt)

        // Next 120 zero windows start fresh at attempt 1 / 250ms
        repeat(119) {
            assertFalse(tracker.onFrame(isAllZero = true).shouldReopen)
        }
        val postRecoveryTrigger = tracker.onFrame(isAllZero = true)
        assertTrue(postRecoveryTrigger.shouldReopen)
        assertEquals(1, postRecoveryTrigger.reopenAttempt)
        assertEquals(250L, postRecoveryTrigger.backoffDelayMs)

        // Explicit reset clears state
        tracker.reset()
        val afterReset = tracker.onFrame(isAllZero = true)
        assertFalse(afterReset.shouldReopen)
        assertEquals(1, afterReset.consecutiveZeroWindows)
        assertEquals(0, afterReset.reopenAttempt)
    }

    @Test
    fun mediaAwareBargeInThresholdAdjustsForMusicPlayback() {
        assertEquals(-30.0, MicHijackRecoveryTracker.MEDIA_ACTIVE_BARGE_IN_DBFS, 0.0001)
        assertEquals(-44.0, MicHijackRecoveryTracker.MEDIA_IDLE_BARGE_IN_DBFS, 0.0001)
        assertEquals(-30.0, MicHijackRecoveryTracker.bargeInThresholdDbfs(isMusicActive = true), 0.0001)
        assertEquals(-44.0, MicHijackRecoveryTracker.bargeInThresholdDbfs(isMusicActive = false), 0.0001)

        val zeros = ShortArray(320)
        assertTrue(MicHijackRecoveryTracker.isAllZeroPcm16(zeros))

        val nonZeroAtEnd = ShortArray(320).also { it[319] = 1 }
        assertFalse(MicHijackRecoveryTracker.isAllZeroPcm16(nonZeroAtEnd))
        assertTrue(MicHijackRecoveryTracker.isAllZeroPcm16(nonZeroAtEnd, length = 319))

        val nonZeroNegative = ShortArray(160).also { it[42] = -5 }
        assertFalse(MicHijackRecoveryTracker.isAllZeroPcm16(nonZeroNegative))
    }

    @Test
    fun localFastVerbMatchesSimpleVoiceCommandsAndRejectsCompoundGoals() {
        val router = LocalCommandRouter()
        assertEquals(FastVerbKind.SCROLL_DOWN, router.matchFastVerb("向下滑"))
        assertEquals(FastVerbKind.SCROLL_UP, router.matchFastVerb("向上滑"))
        assertEquals(FastVerbKind.GO_BACK, router.matchFastVerb("返回"))
        assertEquals(FastVerbKind.GO_HOME, router.matchFastVerb("回桌面"))
        assertEquals(FastVerbKind.PAUSE_AGENT, router.matchFastVerb("暂停"))
        assertEquals(FastVerbKind.STOP_AGENT, router.matchFastVerb("停止"))
        assertEquals(FastVerbKind.SCROLL_DOWN, router.matchFastVerb("scroll down"))

        // Compound multi-step goals must never be swallowed as single local fast verbs
        assertNull(router.matchFastVerb("打开抖音向下滑点赞3个视频"))
        assertNull(router.matchFastVerb("在淘宝搜索耳机然后返回"))
    }

    @Test
    fun visionSkipPolicyTrueZeroCaptureContract() {
        val healthyNativeTree = TreeHealthReport(
            score = 0.88f,
            isEmptyTree = false,
            hasDominantWebView = false,
            hasDominantSurfaceView = false,
            hasSensitiveContent = false,
            shouldForceScreenshot = false,
            summary = "n=12,int=8,lbl=10,s=0.88"
        )
        val allowDecision = VisionSkipPolicy.evaluate(
            VisionSkipInput(
                goal = "点击设置里的通用选项",
                foregroundPackage = "com.android.settings",
                treeHealth = healthyNativeTree,
                interactiveControlCount = 8,
                labeledControlCount = 10
            )
        )
        assertTrue(allowDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_1_TEXT, allowDecision.tier)

        val telemetry = TurnLatencyTelemetry()
        val zeroCaptureSample = TurnLatencySample(
            turn = 1,
            tier = allowDecision.tier,
            observeMs = 12L,
            a11yMs = 12L,
            captureMs = 0L,
            captureRawMs = 0L,
            totalMs = 140L
        )
        telemetry.record(zeroCaptureSample)
        val summary = telemetry.summarize()
        assertEquals(1, summary.tierCounts[ExecutionTier.TIER_1_TEXT])
        assertEquals(0L, summary.capture.maxMs)
        assertEquals(0L, summary.captureRaw.maxMs)

        // Dominant WebView forces TIER_2_VISION
        val webViewTree = healthyNativeTree.copy(hasDominantWebView = true, summary = "webview")
        val webViewDecision = VisionSkipPolicy.evaluate(
            VisionSkipInput(
                goal = "点击登录按钮",
                foregroundPackage = "com.example.browser",
                treeHealth = webViewTree,
                interactiveControlCount = 8,
                labeledControlCount = 10
            )
        )
        assertFalse(webViewDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_2_VISION, webViewDecision.tier)

        // Empty tree forces TIER_2_VISION
        val emptyTree = healthyNativeTree.copy(
            score = 0f,
            isEmptyTree = true,
            shouldForceScreenshot = true,
            summary = "empty_tree"
        )
        val emptyDecision = VisionSkipPolicy.evaluate(
            VisionSkipInput(
                goal = "点击确定",
                foregroundPackage = "com.android.settings",
                treeHealth = emptyTree,
                interactiveControlCount = 0,
                labeledControlCount = 0
            )
        )
        assertFalse(emptyDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_2_VISION, emptyDecision.tier)

        // Visual semantic goal forces TIER_2_VISION even on healthy tree
        val visualGoalDecision = VisionSkipPolicy.evaluate(
            VisionSkipInput(
                goal = "看一下图片里的颜色并识别二维码",
                foregroundPackage = "com.android.settings",
                treeHealth = healthyNativeTree,
                interactiveControlCount = 8,
                labeledControlCount = 10
            )
        )
        assertFalse(visualGoalDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_2_VISION, visualGoalDecision.tier)
    }
}
