package app.opensky.android.agent

import app.opensky.android.CaptureChannel
import app.opensky.android.OpenskyAccessibilityService
import app.opensky.android.OverlayCallbacks
import app.opensky.android.PrefsStore
import app.opensky.core.ControlNormalizer
import app.opensky.core.NormalizedControl
import app.opensky.core.PerceptionProfile
import app.opensky.core.PerceptionTier
import app.opensky.core.RiskDegradationPolicy
import app.opensky.core.TakeoverReason
import app.opensky.core.TreeHealthReport
import app.opensky.core.VisualFrameRecord
import app.opensky.core.PreCaptureFrameBuffer
import app.opensky.core.PreCapturedFrame
import app.opensky.core.VisionSkipDecision
import app.opensky.core.VisionSkipInput
import app.opensky.core.VisionSkipPolicy
import app.opensky.core.VisualMemoryBuffer
import app.opensky.core.ZoomRegion
import kotlinx.coroutines.CancellationException

data class TurnObservation(
    val packageName: String,
    val controls: List<NormalizedControl>,
    val visibleText: String,
    val uiFingerprint: Long,
    val treeHealth: TreeHealthReport,
    val screenshotBase64: String?,
    val frameHash: Long,
    val captureChannel: CaptureChannel,
    val requiresHumanYield: Boolean = false,
    val yieldReason: String? = null,
    val takeoverReason: TakeoverReason? = null,
    val observeMs: Long = 0L,
    val a11yMs: Long = 0L,
    val captureMs: Long = 0L,
    val captureRawMs: Long = captureMs,
    val skippedVisionByPolicy: Boolean = false,
    val visionSkipDecision: VisionSkipDecision? = null
)

/**
 * Encapsulates per-turn hybrid perception (v3.0.3):
 *  1. Event-driven waitForUiQuiet()
 *  2. A11y control tree + TreeHealthScorer
 *  3. Aligned pre/post RiskDegradationPolicy checks (no wasted captures on sensitive screens)
 *  4. On-demand screenshot (skips redundant shots on healthy DETAILED trees)
 *  5. VisualMemoryBuffer ring storage
 */
class TurnObservationManager(
    private val prefs: PrefsStore,
    private val callbacks: OverlayCallbacks
) {
    val visualMemory = VisualMemoryBuffer(maxFrames = 8)
    val preCaptureBuffer = PreCaptureFrameBuffer()

    private var lastSentPkg: String = ""
    private var lastSentUiFp: Long = 0L
    private var lastSentFrameHash: Long = 0L
    private var lastSentBase64: String? = null
    private var lastSentSomSignature: Long = 0L
    private var lastSentMaxEdgePx: Int = -1
    private var consecutiveLowEntropyFrames: Int = 0

    fun reset() {
        visualMemory.reset()
        preCaptureBuffer.invalidate()
        lastSentPkg = ""
        lastSentUiFp = 0L
        lastSentFrameHash = 0L
        lastSentBase64 = null
        lastSentSomSignature = 0L
        lastSentMaxEdgePx = -1
        consecutiveLowEntropyFrames = 0
    }

    companion object {
        internal const val BLANK_TRANSITIONAL_JPEG_BYTES = 14_336
        internal const val LOW_CONTROL_FORCE_SCREENSHOT_THRESHOLD = 6

        // v5.7.0 tightened UI settle windows (cut per-turn observation overhead ~50%)
        internal const val OBSERVE_QUIET_MS = 110L
        internal const val OBSERVE_MAX_WAIT_MS = 450L
        internal const val RETRY_CAPTURE_QUIET_MS = 80L
        internal const val RETRY_CAPTURE_MAX_WAIT_MS = 260L
        internal const val BLANK_RETRY_QUIET_MS = 130L
        internal const val BLANK_RETRY_MAX_WAIT_MS = 420L

        // v5.7.0 FAST-mode image size budget (keep DETAILED crisp for dense UI)
        internal const val FAST_JPEG_QUALITY = 55
        internal const val FAST_MAX_EDGE_PX = 720
        internal const val FAST_MAX_EDGE_NO_SOM_PX = 640
        internal const val DETAILED_JPEG_QUALITY = 74
        internal const val DETAILED_MAX_EDGE_PX = 880
        internal const val DETAILED_MAX_EDGE_NO_SOM_PX = 760

        internal fun tuneProfileForCapture(profile: PerceptionProfile): PerceptionProfile =
            when (profile.tier) {
                PerceptionTier.FAST -> profile.copy(
                    maxEdgePx = FAST_MAX_EDGE_PX,
                    maxEdgeNoSomPx = FAST_MAX_EDGE_NO_SOM_PX,
                    jpegQuality = FAST_JPEG_QUALITY
                )
                PerceptionTier.DETAILED -> profile.copy(
                    maxEdgePx = DETAILED_MAX_EDGE_PX,
                    maxEdgeNoSomPx = DETAILED_MAX_EDGE_NO_SOM_PX,
                    jpegQuality = DETAILED_JPEG_QUALITY
                )
                PerceptionTier.RECOVERY -> profile
            }

        /**
         * Visual grounding gate: never skip screenshot capture (`img=NONE`) on step failure,
         * DETAILED/RECOVERY tiers, sparse trees (controls <= 6), visual media apps, or IME states.
         */
        internal fun shouldForceFreshScreenshot(
            forceScreenshot: Boolean,
            hasZoomRegion: Boolean,
            tier: PerceptionTier,
            isVisualMedia: Boolean,
            treeShouldForceScreenshot: Boolean,
            imeVisible: Boolean,
            controlCount: Int,
            isStepFailed: Boolean = false,
            turnIndex: Int = 0,
            treeHealthScore: Float = 1f
        ): Boolean =
            forceScreenshot ||
                isStepFailed ||
                hasZoomRegion ||
                tier != PerceptionTier.FAST ||
                isVisualMedia ||
                treeShouldForceScreenshot ||
                controlCount <= LOW_CONTROL_FORCE_SCREENSHOT_THRESHOLD ||
                imeVisible ||
                (turnIndex == 1 && treeHealthScore < 0.72f)

        /**
         * Detects ultra-small (<14KB) non-secure transitional blank/loading JPEGs (e.g., Douyin search
         * results skeleton frame right after tapping Search) that warrant one brief settle retry.
         */
        internal fun isLikelyBlankTransitionalFrame(
            base64Length: Int,
            skippedUnchanged: Boolean,
            isLikelySecureBlack: Boolean,
            hasZoomRegion: Boolean
        ): Boolean {
            if (skippedUnchanged || isLikelySecureBlack || hasZoomRegion || base64Length <= 0) return false
            val approxBytes = (base64Length * 3) / 4
            return approxBytes in 1 until BLANK_TRANSITIONAL_JPEG_BYTES
        }

        private val VISUAL_MEDIA_PACKAGES = setOf(
            "com.ss.android.ugc.aweme",        // 抖音
            "com.ss.android.ugc.aweme.lite",   // 抖音极速版
            "com.ss.android.ugc.trill",        // TikTok
            "com.zhiliaoapp.musically",        // TikTok Global
            "tv.danmaku.bili",                 // 哔哩哔哩
            "com.xingin.xhs",                  // 小红书
            "com.smile.gifmaker",              // 快手
            "com.kuaishou.nebula",             // 快手极速版
            "com.sina.weibo",                  // 微博
            "com.taobao.taobao",               // 淘宝
            "com.jingdong.app.mall",           // 京东
            "com.xunmeng.pinduoduo",           // 拼多多
            "com.dianping.v1",                 // 大众点评
            "com.sankuai.meituan",             // 美团
            "com.zhihu.android",               // 知乎
            "com.tencent.mm",                  // 微信（含视频号/朋友圈）
            "com.google.android.youtube"       // YouTube
        )

        fun isVisualMediaPackage(pkg: String): Boolean =
            pkg.isNotBlank() && pkg.lowercase() in VISUAL_MEDIA_PACKAGES

        internal fun computeSomSignature(somControls: List<NormalizedControl>): Long {
            if (somControls.isEmpty()) return 0L
            var h = 1469598103934665603L
            somControls.forEachIndexed { idx, c ->
                h = (h xor idx.toLong()) * 1099511628211L
                h = (h xor c.role.hashCode().toLong()) * 1099511628211L
                h = (h xor c.name.hashCode().toLong()) * 1099511628211L
                h = (h xor c.left.toLong()) * 1099511628211L
                h = (h xor c.top.toLong()) * 1099511628211L
                h = (h xor c.width.toLong()) * 1099511628211L
                h = (h xor c.height.toLong()) * 1099511628211L
            }
            return h
        }
    }

    /**
     * Lightweight API 34+ zero-flicker background pre-capture invoked during VLM thinking or settle
     * so the next turn hits memory immediately when screen settled on the same fingerprint.
     */
    suspend fun preCaptureBackgroundFrame(
        svc: OpenskyAccessibilityService?,
        profile: PerceptionProfile = PerceptionProfile.FAST
    ) {
        if (svc == null) return
        try {
            val arbiter = svc.humanPriorityArbiter
            if (!arbiter.isScreenshotAllowed || !svc.canUseZeroFlickerWindowCapture()) return
            if (svc.hasFocusedPasswordField || svc.hasAccessibilitySensitiveNode) return
            val epoch = arbiter.currentEpochId
            val pkg = svc.currentPackageName()
            if (svc.privacyDenylistPackages.contains(pkg)) return
            val fp = svc.fastUiFingerprint()
            if (pkg.isBlank() || fp == 0L) return
            val effectiveProfile = tuneProfileForCapture(profile)
            val shot = svc.takeScreenJpeg(
                somControls = emptyList(),
                cropRegion = null,
                profile = effectiveProfile,
                allowDisplayFallback = false
            ) ?: return
            if (!arbiter.isScreenshotAllowed || !arbiter.isEpochCurrent(epoch)) return
            if (svc.currentPackageName() != pkg || svc.fastUiFingerprint() != fp) return
            val stored = preCaptureBuffer.store(
                PreCapturedFrame(
                    epochId = epoch,
                    packageName = pkg,
                    uiFingerprint = fp,
                    frameHash = shot.frameHash,
                    base64Jpeg = shot.base64Jpeg,
                    width = shot.width,
                    height = shot.height,
                    isLikelySecureBlack = shot.isLikelySecureBlack,
                    maxEdgePx = effectiveProfile.maxEdgeNoSomPx,
                    capturedAtMs = System.currentTimeMillis(),
                    somControlCount = 0
                ),
                arbiter
            )
            if (stored) {
                SoraLog.info("PRE_CAPTURE", "stored pkg=$pkg fp=$fp edge=${effectiveProfile.maxEdgeNoSomPx}")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SoraLog.info("PRE_CAPTURE", "skipped err=${t.javaClass.simpleName}")
        }
    }

    suspend fun observe(
        svc: OpenskyAccessibilityService,
        tier: PerceptionTier,
        turnIndex: Int,
        zoomRegion: ZoomRegion? = null,
        forceScreenshot: Boolean = false,
        lastSettledPkg: String = "",
        lastSettledFp: Long = 0L,
        lastSettledAtMs: Long = 0L,
        lastSettledControls: List<NormalizedControl> = emptyList(),
        goalHint: String = "",
        isStepFailed: Boolean = false,
        goal: String = "",
        previousTurnFailed: Boolean = false,
        stagnantTurnCount: Int = 0,
        isFirstTurnInApp: Boolean = false,
        forceVisionRequested: Boolean = false,
        enableTier1VisionSkip: Boolean = false
    ): TurnObservation {
        val observeStartNs = System.nanoTime()
        var captureMs = 0L
        val profile = tuneProfileForCapture(
            when (tier) {
                PerceptionTier.FAST -> PerceptionProfile.FAST
                PerceptionTier.DETAILED -> PerceptionProfile.DETAILED
                PerceptionTier.RECOVERY -> PerceptionProfile.RECOVERY
            }
        )
        val arbiter = svc.humanPriorityArbiter

        // 1. Skip redundant quiet wait if post-action settle just completed on the same UI state
        val recentlySettled = !isStepFailed &&
            !forceScreenshot &&
            lastSettledAtMs > 0L &&
            (System.currentTimeMillis() - lastSettledAtMs) < 600L &&
            lastSettledFp != 0L &&
            svc.currentPackageName() == lastSettledPkg &&
            svc.fastUiFingerprint() == lastSettledFp
        if (!recentlySettled) {
            svc.waitForUiQuiet(quietMs = OBSERVE_QUIET_MS, maxWaitMs = OBSERVE_MAX_WAIT_MS)
        }

        // 2. Check HumanPriorityArbiter screenshot hard lock BEFORE touching screen
        if (!arbiter.isScreenshotAllowed) {
            val actualReason = arbiter.lastSnapshot?.reason ?: TakeoverReason.OUTSIDE_PHYSICAL_TOUCH
            return TurnObservation(
                packageName = svc.currentPackageName(),
                controls = emptyList(),
                visibleText = "",
                uiFingerprint = 0L,
                treeHealth = TreeHealthReport(0f, true, false, false, false, true, "yielded"),
                screenshotBase64 = null,
                frameHash = 0L,
                captureChannel = CaptureChannel.TREE_ONLY_API26_29,
                requiresHumanYield = true,
                yieldReason = "已让权给人工操作",
                takeoverReason = actualReason,
                observeMs = ((System.nanoTime() - observeStartNs) / 1_000_000L).coerceAtLeast(0L)
            )
        }

        // 3. A11y control extraction + TreeHealthScorer (reuse post-action afterControls only on FAST tier so DETAILED/RECOVERY never truncate)
        val a11yStartNs = System.nanoTime()
        val canReuseSettledControls = recentlySettled &&
            tier == PerceptionTier.FAST &&
            lastSettledControls.isNotEmpty()
        val rawControls: List<NormalizedControl>
        val visibleText: String
        if (canReuseSettledControls) {
            rawControls = lastSettledControls
            visibleText = svc.captureVisiblePageText(maxChars = profile.maxVisibleTextChars)
        } else {
            val captured = svc.captureControlsAndPageText(
                maxNodesOverride = profile.rawMaxNodes,
                maxPageTextChars = profile.maxVisibleTextChars
            )
            rawControls = captured.controls
            visibleText = captured.visiblePageText
        }
        val (sw, sh) = svc.screenSize()
        var controls = ControlNormalizer.selectNumbered(
            controls = rawControls,
            maxCount = profile.maxControls,
            goalHint = goalHint,
            screenWidth = sw,
            screenHeight = sh
        )
        val pkg = if (recentlySettled && lastSettledPkg.isNotBlank()) lastSettledPkg else svc.currentPackageName()
        var fp = if (recentlySettled && lastSettledFp != 0L) lastSettledFp else svc.fastUiFingerprint()
        arbiter.updateObservationContext(pkg = pkg, treeHash = fp.toString())
        val health = svc.scoreTreeHealth(controls)
        val a11yMs = ((System.nanoTime() - a11yStartNs) / 1_000_000L).coerceAtLeast(0L)

        // 4. RiskDegradationPolicy check on real focused password / sensitive A11y signals
        val preDecision = RiskDegradationPolicy.evaluate(
            isPasswordFocused = svc.hasFocusedPasswordField,
            sparseSensitiveTree = svc.hasAccessibilitySensitiveNode && controls.size <= 2
        )
        if (preDecision is RiskDegradationPolicy.DegradationDecision.YieldToHuman) {
            arbiter.onSecurityBarrierDetected(preDecision.userMessageZh)
            return TurnObservation(
                packageName = pkg,
                controls = emptyList(),
                visibleText = "",
                uiFingerprint = fp,
                treeHealth = health,
                screenshotBase64 = null,
                frameHash = 0L,
                captureChannel = CaptureChannel.TREE_ONLY_API26_29,
                requiresHumanYield = true,
                yieldReason = preDecision.userMessageZh,
                takeoverReason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
            )
        }

        // Stage A (A11y-first): Evaluate Tier-1 VisionSkipPolicy before touching screenshot capture or PreCaptureFrameBuffer
        val interactiveControlCount = controls.count { it.clickable || it.role == "edittext" }
        val labeledControlCount = controls.count {
            it.name.isNotBlank() && it.name !in setOf("图标按钮", "输入框", "滑块")
        }
        val hasActiveDialogOrOverlay = controls.any {
            it.className.contains("Dialog", ignoreCase = true) ||
                it.className.contains("PopupWindow", ignoreCase = true) ||
                it.className.contains("BottomSheet", ignoreCase = true)
        }
        val visionSkipDecision: VisionSkipDecision? = if (enableTier1VisionSkip && goal.isNotBlank()) {
            VisionSkipPolicy.evaluate(
                VisionSkipInput(
                    goal = goal,
                    foregroundPackage = pkg,
                    treeHealth = health,
                    interactiveControlCount = interactiveControlCount,
                    labeledControlCount = labeledControlCount,
                    previousTurnFailed = previousTurnFailed || isStepFailed,
                    stagnantTurnCount = stagnantTurnCount,
                    hasActiveDialogOrOverlay = hasActiveDialogOrOverlay,
                    isFirstTurnInApp = isFirstTurnInApp,
                    forceVisionRequested = forceVisionRequested || forceScreenshot || zoomRegion != null
                )
            )
        } else {
            null
        }
        if (visionSkipDecision?.allowTextOnly == true) {
            visualMemory.record(
                VisualFrameRecord(
                    turn = turnIndex,
                    packageName = pkg,
                    timestampMs = System.currentTimeMillis(),
                    frameHash = 0L,
                    uiFingerprint = fp,
                    actionSummary = "turn#$turnIndex (${controls.size} controls, tier1-text)",
                    visualCue = visibleText.take(240),
                    thumbnailBase64 = null
                )
            )
            return TurnObservation(
                packageName = pkg,
                controls = controls,
                visibleText = visibleText,
                uiFingerprint = fp,
                treeHealth = health,
                screenshotBase64 = "",
                frameHash = 0L,
                captureChannel = CaptureChannel.TREE_ONLY_API26_29,
                observeMs = ((System.nanoTime() - observeStartNs) / 1_000_000L).coerceAtLeast(0L),
                a11yMs = a11yMs,
                captureMs = 0L,
                captureRawMs = 0L,
                skippedVisionByPolicy = true,
                visionSkipDecision = visionSkipDecision
            )
        }

        // 5. Stage B (Vision fallback): NEVER run blind on visual/social/e-commerce apps, step failure, sparse trees (<=6), or DETAILED/RECOVERY turns!
        val isImeVisible = svc.isSoftKeyboardVisible()
        val mustCaptureFresh = forceScreenshot ||
            isStepFailed ||
            zoomRegion != null ||
            tier != PerceptionTier.FAST ||
            controls.size <= LOW_CONTROL_FORCE_SCREENSHOT_THRESHOLD
        val needScreenshot = shouldForceFreshScreenshot(
            forceScreenshot = forceScreenshot,
            hasZoomRegion = zoomRegion != null,
            tier = tier,
            isVisualMedia = isVisualMediaPackage(pkg),
            treeShouldForceScreenshot = health.shouldForceScreenshot,
            imeVisible = isImeVisible,
            controlCount = controls.size,
            isStepFailed = isStepFailed,
            turnIndex = turnIndex,
            treeHealthScore = health.score
        )
        var shotB64: String? = null
        var frameHash = 0L
        var channel = CaptureChannel.TREE_ONLY_API26_29

        if (needScreenshot) {
            val captureStartNs = System.nanoTime()
            val somList = if (prefs.somVisualEnabled && zoomRegion == null) controls else emptyList()
            val reqEdge = if (somList.isNotEmpty()) profile.maxEdgePx else profile.maxEdgeNoSomPx
            val preHit = if (!mustCaptureFresh) {
                preCaptureBuffer.consumeIfValid(
                    arbiter = arbiter,
                    packageName = pkg,
                    uiFingerprint = fp,
                    requiredMaxEdgePx = reqEdge,
                    requiredSomCount = somList.size
                )
            } else null

            if (preHit != null) {
                val ageMs = (System.currentTimeMillis() - preHit.capturedAtMs).coerceAtLeast(0L)
                SoraLog.info("PRE_CAPTURE", "hit pkg=$pkg fp=$fp ageMs=$ageMs edge=${preHit.maxEdgePx}")
            }

            val somSignature = computeSomSignature(somList)
            val canSkipEncodeHash = if (!mustCaptureFresh &&
                lastSentPkg == pkg &&
                lastSentUiFp == fp &&
                lastSentMaxEdgePx == reqEdge &&
                lastSentSomSignature == somSignature &&
                !lastSentBase64.isNullOrEmpty()
            ) lastSentFrameHash else null

            var shot = if (preHit != null) {
                app.opensky.android.ScreenshotResult(
                    base64Jpeg = preHit.base64Jpeg,
                    frameHash = preHit.frameHash,
                    width = preHit.width,
                    height = preHit.height,
                    isLikelySecureBlack = preHit.isLikelySecureBlack,
                    captureChannel = CaptureChannel.WINDOW_API34_ZERO_FLICKER
                )
            } else {
                val canZeroFlicker = svc.canUseZeroFlickerWindowCapture()
                if (canZeroFlicker) {
                    val firstShot = svc.takeScreenJpeg(
                        somControls = somList,
                        cropRegion = zoomRegion,
                        profile = profile,
                        allowDisplayFallback = false,
                        skipEncodeIfHashMatches = canSkipEncodeHash
                    )
                    if (firstShot != null) {
                        firstShot
                    } else if (!arbiter.isScreenshotAllowed) {
                        return TurnObservation(
                            packageName = pkg,
                            controls = emptyList(),
                            visibleText = "",
                            uiFingerprint = fp,
                            treeHealth = health,
                            screenshotBase64 = null,
                            frameHash = 0L,
                            captureChannel = CaptureChannel.WINDOW_API34_ZERO_FLICKER,
                            requiresHumanYield = true,
                            yieldReason = "当前页面受系统隐私保护，已自动隐藏悬浮窗并交由你手动操作。",
                            takeoverReason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
                        )
                    } else {
                        callbacks.withOverlayHiddenForCapture {
                            svc.takeScreenJpeg(
                                somControls = somList,
                                cropRegion = zoomRegion,
                                profile = profile,
                                allowDisplayFallback = true,
                                skipEncodeIfHashMatches = canSkipEncodeHash,
                                skipWindowCapture = true
                            )
                        }
                    }
                } else {
                    callbacks.withOverlayHiddenForCapture {
                        svc.takeScreenJpeg(
                            somControls = somList,
                            cropRegion = zoomRegion,
                            profile = profile,
                            allowDisplayFallback = true,
                            skipEncodeIfHashMatches = canSkipEncodeHash,
                            skipWindowCapture = true
                        )
                    }
                }
            }
            if (shot == null && !arbiter.isScreenshotAllowed) {
                return TurnObservation(
                    packageName = pkg,
                    controls = emptyList(),
                    visibleText = "",
                    uiFingerprint = fp,
                    treeHealth = health,
                    screenshotBase64 = null,
                    frameHash = 0L,
                    captureChannel = CaptureChannel.DISPLAY_FALLBACK_ALPHA_ZERO,
                    requiresHumanYield = true,
                    yieldReason = "当前页面受系统隐私保护，已自动隐藏悬浮窗并交由你手动操作。",
                    takeoverReason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
                )
            }
            if (shot == null && arbiter.isScreenshotAllowed && mustCaptureFresh) {
                svc.waitForUiQuiet(quietMs = RETRY_CAPTURE_QUIET_MS, maxWaitMs = RETRY_CAPTURE_MAX_WAIT_MS)
                shot = callbacks.withOverlayHiddenForCapture {
                    svc.takeScreenJpeg(
                        somControls = somList,
                        cropRegion = zoomRegion,
                        profile = profile,
                        allowDisplayFallback = true,
                        skipEncodeIfHashMatches = null,
                        skipWindowCapture = true
                    )
                }
                if (shot == null && !arbiter.isScreenshotAllowed) {
                    return TurnObservation(
                        packageName = pkg,
                        controls = emptyList(),
                        visibleText = "",
                        uiFingerprint = fp,
                        treeHealth = health,
                        screenshotBase64 = null,
                        frameHash = 0L,
                        captureChannel = CaptureChannel.DISPLAY_FALLBACK_ALPHA_ZERO,
                        requiresHumanYield = true,
                        yieldReason = "当前页面受系统隐私保护，已自动隐藏悬浮窗并交由你手动操作。",
                        takeoverReason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
                    )
                }
            }
            if (shot != null && arbiter.isScreenshotAllowed &&
                isLikelyBlankTransitionalFrame(
                    base64Length = shot.base64Jpeg.length,
                    skippedUnchanged = shot.skippedUnchanged,
                    isLikelySecureBlack = shot.isLikelySecureBlack,
                    hasZoomRegion = zoomRegion != null
                )
            ) {
                svc.waitForUiQuiet(quietMs = BLANK_RETRY_QUIET_MS, maxWaitMs = BLANK_RETRY_MAX_WAIT_MS)
                val retryRaw = svc.captureControls(maxNodesOverride = profile.rawMaxNodes)
                val retryControls = ControlNormalizer.selectNumbered(
                    controls = retryRaw,
                    maxCount = profile.maxControls,
                    goalHint = goalHint,
                    screenWidth = sw,
                    screenHeight = sh
                )
                val retrySom = if (somList.isNotEmpty() && zoomRegion == null) retryControls else emptyList()
                val retryShot = callbacks.withOverlayHiddenForCapture {
                    svc.takeScreenJpeg(
                        somControls = retrySom,
                        cropRegion = zoomRegion,
                        profile = profile,
                        allowDisplayFallback = true,
                        skipEncodeIfHashMatches = null,
                        skipWindowCapture = true
                    )
                }
                if (retryShot != null && retryShot.base64Jpeg.length > shot.base64Jpeg.length) {
                    shot = retryShot
                    fp = svc.fastUiFingerprint()
                    controls = retryControls
                }
            }
            if (shot != null) {
                if (shot.isLikelySecureBlack && controls.size <= 2) {
                    consecutiveLowEntropyFrames++
                } else {
                    consecutiveLowEntropyFrames = 0
                }
                val postDecision = RiskDegradationPolicy.evaluate(
                    lowEntropyBlackFrame = shot.isLikelySecureBlack,
                    isPasswordFocused = svc.hasFocusedPasswordField,
                    sparseSensitiveTree = (svc.hasAccessibilitySensitiveNode && controls.size <= 2) ||
                        consecutiveLowEntropyFrames >= 2
                )
                if (postDecision is RiskDegradationPolicy.DegradationDecision.YieldToHuman) {
                    arbiter.onSecurityBarrierDetected(postDecision.userMessageZh)
                    return TurnObservation(
                        packageName = pkg,
                        controls = emptyList(),
                        visibleText = "",
                        uiFingerprint = fp,
                        treeHealth = health,
                        screenshotBase64 = null,
                        frameHash = 0L,
                        captureChannel = shot.captureChannel,
                        requiresHumanYield = true,
                        yieldReason = postDecision.userMessageZh,
                        takeoverReason = TakeoverReason.SECURITY_OR_PRIVACY_BARRIER
                    )
                }
                shotB64 = if (shot.skippedUnchanged && !lastSentBase64.isNullOrEmpty()) {
                    lastSentBase64
                } else {
                    shot.base64Jpeg.ifEmpty { null }
                }
                frameHash = shot.frameHash
                channel = shot.captureChannel
                if (!shotB64.isNullOrEmpty()) {
                    lastSentPkg = pkg
                    lastSentUiFp = fp
                    lastSentFrameHash = frameHash
                    lastSentBase64 = shotB64
                    lastSentSomSignature = somSignature
                    lastSentMaxEdgePx = reqEdge
                }
            }
            captureMs = ((System.nanoTime() - captureStartNs) / 1_000_000L).coerceAtLeast(0L)
        }

        visualMemory.record(
            VisualFrameRecord(
                turn = turnIndex,
                packageName = pkg,
                timestampMs = System.currentTimeMillis(),
                frameHash = frameHash,
                uiFingerprint = fp,
                actionSummary = "turn#$turnIndex (${controls.size} controls)",
                visualCue = visibleText.take(240),
                thumbnailBase64 = null
            )
        )

        return TurnObservation(
            packageName = pkg,
            controls = controls,
            visibleText = visibleText,
            uiFingerprint = fp,
            treeHealth = health,
            screenshotBase64 = shotB64,
            frameHash = frameHash,
            captureChannel = channel,
            observeMs = ((System.nanoTime() - observeStartNs) / 1_000_000L).coerceAtLeast(0L),
            a11yMs = a11yMs,
            captureMs = captureMs,
            captureRawMs = if (needScreenshot) captureMs else 0L,
            skippedVisionByPolicy = false,
            visionSkipDecision = visionSkipDecision
        )
    }
}
