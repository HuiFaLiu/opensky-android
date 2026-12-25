package app.opensky.android

import app.opensky.android.agent.ProtocolFirstRouter
import app.opensky.android.agent.TurnObservation
import app.opensky.android.net.AdaptiveHttpTransport
import app.opensky.android.net.TransportProtocol
import app.opensky.core.ExecutionTier
import app.opensky.core.IntentActionKind
import app.opensky.core.LocalCommandRouter
import app.opensky.core.TreeHealthReport
import app.opensky.core.VisionSkipInput
import app.opensky.core.VisionSkipPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v6.9.0 pure-JVM app wiring tests (no Robolectric):
 * - ProtocolFirstRouter.resolveSafeIntentDecision allowlist & unsafe scheme rejection
 * - TurnObservation default fields paired with VisionSkipPolicy zero-capture decision
 * - AdaptiveHttpTransport honest capability detection on SDK < 34
 */
class V690AppWiringTest {

    private fun newProtocolFirstRouterWithoutAndroidContext(): ProtocolFirstRouter {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply {
            isAccessible = true
        }
        val unsafe = unsafeField.get(null)
        val allocateMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val stubPrefs = allocateMethod.invoke(unsafe, PrefsStore::class.java) as PrefsStore
        return ProtocolFirstRouter(
            localRouter = LocalCommandRouter(),
            prefs = stubPrefs
        )
    }

    @Test
    fun protocolFirstRouterSafeIntentAllowlistAndRejection() {
        val router = newProtocolFirstRouterWithoutAndroidContext()

        val dialSpec = router.resolveSafeIntentDecision("拨打10086")
        assertNotNull(dialSpec)
        assertEquals(IntentActionKind.DIAL, dialSpec!!.actionKind)
        assertEquals("tel:10086", dialSpec.uri)

        val btSpec = router.resolveSafeIntentDecision("打开蓝牙设置")
        assertNotNull(btSpec)
        assertEquals(IntentActionKind.SETTINGS, btSpec!!.actionKind)
        assertEquals("android.settings.BLUETOOTH_SETTINGS", btSpec.settingsAction)

        // Current DeepLinkRouter regex matches "导航去<dest>" (cnNavRegex)
        val navSpec = router.resolveSafeIntentDecision("导航去天安门")
        assertNotNull(navSpec)
        assertEquals(IntentActionKind.VIEW, navSpec!!.actionKind)
        assertTrue(navSpec.uri.startsWith("geo:0,0?q="))

        val rejectedInputs = listOf(
            "open_url:javascript:alert(1)",
            "open_url:file:///etc/passwd",
            "intent:#Intent;action=android.intent.action.VIEW;end",
            "taobao://s.taobao.com/search?q=phone",
            "data:text/html,<script>alert(1)</script>",
            "",
            "   "
        )
        for (input in rejectedInputs) {
            assertNull(
                "Unsafe or non-whitelist input '$input' must return null without throwing",
                router.resolveSafeIntentDecision(input)
            )
        }
    }

    @Test
    fun turnObservationDefaultsAndVisionSkipPolicyZeroCaptureWiring() {
        val healthyTree = TreeHealthReport(
            score = 0.85f,
            isEmptyTree = false,
            hasDominantWebView = false,
            hasDominantSurfaceView = false,
            hasSensitiveContent = false,
            shouldForceScreenshot = false,
            summary = "n=10,int=6,lbl=8,s=0.85"
        )

        val defaultedObs = TurnObservation(
            packageName = "com.android.settings",
            controls = emptyList(),
            visibleText = "设置",
            uiFingerprint = 123L,
            treeHealth = healthyTree,
            screenshotBase64 = null,
            frameHash = 0L,
            captureChannel = CaptureChannel.TREE_ONLY_API26_29,
            captureMs = 42L
        )
        assertEquals(42L, defaultedObs.captureRawMs)
        assertFalse(defaultedObs.skippedVisionByPolicy)
        assertNull(defaultedObs.visionSkipDecision)

        val skipDecision = VisionSkipPolicy.evaluate(
            VisionSkipInput(
                goal = "点击显示设置",
                foregroundPackage = "com.android.settings",
                treeHealth = healthyTree,
                interactiveControlCount = 6,
                labeledControlCount = 8
            )
        )
        assertTrue(skipDecision.allowTextOnly)
        assertEquals(ExecutionTier.TIER_1_TEXT, skipDecision.tier)

        val tier1ZeroCaptureObs = defaultedObs.copy(
            captureMs = 0L,
            captureRawMs = 0L,
            skippedVisionByPolicy = skipDecision.allowTextOnly,
            visionSkipDecision = skipDecision
        )
        assertEquals(0L, tier1ZeroCaptureObs.captureMs)
        assertEquals(0L, tier1ZeroCaptureObs.captureRawMs)
        assertTrue(tier1ZeroCaptureObs.skippedVisionByPolicy)
        assertEquals(skipDecision, tier1ZeroCaptureObs.visionSkipDecision)
    }

    @Test
    fun adaptiveHttpTransportReportsHonestOkHttpHttp2EvenOnSdk35() {
        val caps33 = AdaptiveHttpTransport.detectCapabilities(sdkInt = 33)
        assertEquals(TransportProtocol.OKHTTP_HTTP2, caps33.selectedProtocol)
        assertFalse(caps33.httpEngineAvailable)
        assertFalse(caps33.quicEnabled)

        val caps35 = AdaptiveHttpTransport.detectCapabilities(sdkInt = 35)
        assertEquals(TransportProtocol.OKHTTP_HTTP2, caps35.selectedProtocol)
        assertFalse(caps35.httpEngineAvailable)
        assertFalse(caps35.quicEnabled)

        val report = AdaptiveHttpTransport.capabilityReport(sdkInt = 35)
        assertEquals("HTTP/2 (OkHttp)", report.activeProtocol)
        assertFalse(report.http3Enabled)
    }
}
