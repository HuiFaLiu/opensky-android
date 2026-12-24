package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Round8PopupAndRiskRegressionTest {

    @Test
    fun `R8-01 RiskClassifier never downgrades destructive CJK close or cancel prefixes to NONE`() {
        assertEquals(RiskEffect.PAY, RiskClassifier.classifyLabel("关闭自动续费"))
        assertEquals(RiskEffect.PAY, RiskClassifier.classifyLabel("取消订单并退款"))
        assertEquals(RiskEffect.DELETE, RiskClassifier.classifyLabel("关闭账号"))
        assertEquals(RiskEffect.DELETE, RiskClassifier.classifyLabel("关闭账户"))
        assertEquals(RiskEffect.MOVE, RiskClassifier.classifyLabel("关闭安全防护"))
        assertTrue(RiskClassifier.isHighRisk("关闭自动续费"))
        assertTrue(RiskClassifier.isHighRisk("关闭账号"))

        // Benign dismiss labels remain NONE
        assertEquals(RiskEffect.NONE, RiskClassifier.classifyLabel("关闭"))
        assertEquals(RiskEffect.NONE, RiskClassifier.classifyLabel("关闭广告"))
        assertEquals(RiskEffect.NONE, RiskClassifier.classifyLabel("暂不更新"))
        assertEquals(RiskEffect.NONE, RiskClassifier.classifyLabel("跳过"))
    }

    @Test
    fun `R8-02 PopupSafetyClassifier accepts expanded benign dismiss labels and blocks unsafe context`() {
        val benign = listOf(
            "稍后再说", "以后再评价", "暂不评价", "不再提示", "残忍离开",
            "skip update", "remind me later", "rate later", "not interested"
        )
        for (label in benign) {
            assertEquals(
                "Expected SAFE_BENIGN_MODAL for '$label'",
                PopupDismissDecision.SAFE_BENIGN_MODAL,
                PopupSafetyClassifier.classify(label, "发现新版本 3.15，是否立即体验？")
            )
            assertTrue(PopupSafetyClassifier.isSafeToAutoDismiss(label, "给我们打个分吧"))
        }

        // Unsafe surrounding text must unconditionally block even benign labels
        assertEquals(
            PopupDismissDecision.BLOCKED_UNSAFE_CONTEXT,
            PopupSafetyClassifier.classify("跳过", "请输入支付密码完成付款")
        )
        assertFalse(PopupSafetyClassifier.isSafeToAutoDismiss("稍后再说", "是否允许应用访问您的位置权限？"))
    }

    @Test
    fun `R8-03 SystemDialogDetector handles ANR escalation, Crash dismissal, and Permission Wall`() {
        val waitCtrl = NormalizedControl("n1", "button", "等待", 100.0, 600.0, 300.0, 100.0, 250, 650, true, null, true, false)
        val closeCtrl = NormalizedControl("n2", "button", "关闭应用", 500.0, 600.0, 300.0, 100.0, 650, 650, true, null, true, false)

        // First ANR -> Wait
        val anr1 = SystemDialogDetector.detect("android", "某应用无响应。要将其关闭吗？", listOf(waitCtrl, closeCtrl), priorAnrWaitCount = 0)
        assertEquals(SystemDialogKind.ANR, anr1.kind)
        assertEquals("n1", anr1.recommendedControl?.id)

        // Repeated ANR -> Close app
        val anr2 = SystemDialogDetector.detect("android", "某应用无响应。要将其关闭吗？", listOf(waitCtrl, closeCtrl), priorAnrWaitCount = 1)
        assertEquals(SystemDialogKind.ANR, anr2.kind)
        assertEquals("n2", anr2.recommendedControl?.id)

        // Crash dialog -> Close app
        val crash = SystemDialogDetector.detect("android", "某应用屡次停止运行", listOf(closeCtrl))
        assertEquals(SystemDialogKind.CRASH, crash.kind)
        assertEquals("n2", crash.recommendedControl?.id)

        // Runtime permission walls (AOSP, Google, MIUI) -> never auto-allow
        for (permPkg in listOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.lbe.security.miui"
        )) {
            val allowCtrl = NormalizedControl("n3", "button", "仅在使用中允许", 200.0, 700.0, 600.0, 100.0, 500, 750, true, null, true, false)
            val perm = SystemDialogDetector.detect(permPkg, "是否允许访问相机？", listOf(allowCtrl))
            assertEquals(SystemDialogKind.PERMISSION_WALL, perm.kind)
            assertNull(perm.recommendedControl)
        }
    }
}
