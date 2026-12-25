package app.opensky.android

import app.opensky.android.memory.ReplayCachePersistence
import app.opensky.android.memory.ReplayPrivacySanitizer
import app.opensky.core.ActionStep
import app.opensky.core.GoalTemplateNormalizer
import app.opensky.core.MobileAction
import app.opensky.core.ReplayControlFingerprint
import app.opensky.core.ReplayRoute
import app.opensky.core.TransitionEdge
import app.opensky.core.TransitionReplayCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplayPersistenceV660Test {

    @Test
    fun sanitizerRejectsSensitivePatternsAndWeChatLiteralTyping() {
        val safeClick = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = "打开淘宝首页点击搜索框",
            structuralUiSignature = "sig_home_v1",
            actionTemplate = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索框"),
            targetControlFingerprint = ReplayControlFingerprint("搜索框", "button", "com.taobao.taobao")
        )
        val safeParamSearch = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = "打开淘宝搜索${GoalTemplateNormalizer.PARAM_TOKEN}",
            structuralUiSignature = "sig_search_v1",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false
            ),
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
        )

        assertTrue(ReplayPrivacySanitizer.isSafeToPersist(safeClick))
        assertTrue(ReplayPrivacySanitizer.isSafeToPersist(safeParamSearch))

        val sensitiveEdges = listOf(
            "phone_number" to safeClick.copy(
                normalizedGoalTemplate = "联系 13800138000",
                actionTemplate = ActionStep(MobileAction.TYPE, text = "13800138000", submit = false)
            ),
            "password" to safeClick.copy(
                normalizedGoalTemplate = "输入登录密码",
                actionTemplate = ActionStep(MobileAction.TYPE, text = "密码:Abc12345", submit = false)
            ),
            "otp_code" to safeClick.copy(
                normalizedGoalTemplate = "填写短信验证码",
                actionTemplate = ActionStep(MobileAction.TYPE, text = "验证码 482910", submit = false)
            ),
            "api_key" to safeClick.copy(
                normalizedGoalTemplate = "粘贴密钥配置",
                actionTemplate = ActionStep(MobileAction.TYPE, text = "sk-1234567890abcdef", submit = false)
            ),
            "wechat_literal_type" to TransitionEdge(
                packageName = "com.tencent.mm",
                normalizedGoalTemplate = "给张三发微信",
                structuralUiSignature = "sig_wechat_chat_v1",
                actionTemplate = ActionStep(MobileAction.TYPE, text = "晚上七点老地方见", submit = false),
                targetControlFingerprint = ReplayControlFingerprint("输入框", "textbox", "com.tencent.mm")
            )
        )

        for ((label, edge) in sensitiveEdges) {
            assertFalse(
                "ReplayPrivacySanitizer must reject sensitive edge '$label'",
                ReplayPrivacySanitizer.isSafeToPersist(edge)
            )
        }
    }

    @Test
    fun persistenceEncryptsStripsSensitiveEdgesAndRestoresSafeEdges() {
        val tempFile = File.createTempFile("replay_cache_v660_", ".enc")
        try {
            val key = ByteArray(32) { idx -> ((idx * 7) + 13).toByte() }
            val persistence = ReplayCachePersistence(
                file = tempFile,
                encryptFn = { plain -> ReplayCachePersistence.aesGcmEncrypt(plain, key) },
                decryptFn = { cipher -> ReplayCachePersistence.aesGcmDecrypt(cipher, key) }
            )

            val sourceCache = TransitionReplayCache(maxEntries = 16)
            val safeExactEdge = TransitionEdge(
                packageName = "com.taobao.taobao",
                normalizedGoalTemplate = "打开淘宝首页点击搜索框",
                structuralUiSignature = "sig_taobao_home_v1",
                actionTemplate = ActionStep(MobileAction.CLICK_CONTROL, text = "搜索框"),
                targetControlFingerprint = ReplayControlFingerprint("搜索框", "button", "com.taobao.taobao")
            )
            val safeParamEdge = TransitionEdge(
                packageName = "com.taobao.taobao",
                normalizedGoalTemplate = "打开淘宝搜索${GoalTemplateNormalizer.PARAM_TOKEN}",
                structuralUiSignature = "sig_taobao_search_v1",
                actionTemplate = ActionStep(
                    action = MobileAction.TYPE,
                    text = GoalTemplateNormalizer.PARAM_TOKEN,
                    submit = false
                ),
                parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN
            )

            val sensitivePhone = "13800138000"
            val sensitivePassword = "密码:Abc12345"
            val sensitiveOtp = "验证码 482910"
            val sensitiveApiKey = "sk-1234567890abcdef"
            val sensitiveWeChatMsg = "晚上七点老地方见"

            val sensitiveEdges = listOf(
                TransitionEdge(
                    packageName = "com.example.contacts",
                    normalizedGoalTemplate = "拨号搜索 $sensitivePhone",
                    structuralUiSignature = "sig_contacts_1",
                    actionTemplate = ActionStep(MobileAction.TYPE, text = sensitivePhone, submit = false)
                ),
                TransitionEdge(
                    packageName = "com.example.auth",
                    normalizedGoalTemplate = "输入密码",
                    structuralUiSignature = "sig_auth_1",
                    actionTemplate = ActionStep(MobileAction.TYPE, text = sensitivePassword, submit = false)
                ),
                TransitionEdge(
                    packageName = "com.example.otp",
                    normalizedGoalTemplate = "填写验证码",
                    structuralUiSignature = "sig_otp_1",
                    actionTemplate = ActionStep(MobileAction.TYPE, text = sensitiveOtp, submit = false)
                ),
                TransitionEdge(
                    packageName = "com.example.dev",
                    normalizedGoalTemplate = "填写API密钥",
                    structuralUiSignature = "sig_dev_1",
                    actionTemplate = ActionStep(MobileAction.TYPE, text = sensitiveApiKey, submit = false)
                ),
                TransitionEdge(
                    packageName = "com.tencent.mm",
                    normalizedGoalTemplate = "给张三发微信",
                    structuralUiSignature = "sig_wx_1",
                    actionTemplate = ActionStep(MobileAction.TYPE, text = sensitiveWeChatMsg, submit = false)
                )
            )

            assertTrue(sourceCache.recordTransition(safeExactEdge))
            assertTrue(sourceCache.recordTransition(safeParamEdge))
            sensitiveEdges.forEach { assertTrue(sourceCache.recordTransition(it)) }
            assertEquals(7, sourceCache.size())

            persistence.save(sourceCache)
            assertTrue(tempFile.exists())
            assertTrue(tempFile.length() > 0L)

            val rawText = tempFile.readBytes().toString(Charsets.UTF_8)
            assertFalse(rawText.contains(sensitivePhone))
            assertFalse(rawText.contains(sensitivePassword))
            assertFalse(rawText.contains("Abc12345"))
            assertFalse(rawText.contains(sensitiveOtp))
            assertFalse(rawText.contains("482910"))
            assertFalse(rawText.contains(sensitiveApiKey))
            assertFalse(rawText.contains(sensitiveWeChatMsg))

            val restoredCache = TransitionReplayCache(maxEntries = 16)
            persistence.loadInto(restoredCache)

            assertEquals("Only the 2 safe edges should be restored", 2, restoredCache.size())

            val exactLookup = restoredCache.lookup(
                "com.taobao.taobao",
                "打开淘宝首页点击搜索框",
                "sig_taobao_home_v1"
            )
            assertEquals(ReplayRoute.ROUTE_A_EXACT, exactLookup.route)
            assertEquals("搜索框", exactLookup.resolvedStep?.text)

            val paramLookup = restoredCache.lookup(
                "com.taobao.taobao",
                "打开淘宝搜索蓝牙键盘",
                "sig_taobao_search_v1"
            )
            assertEquals(ReplayRoute.ROUTE_B_PARAM_SUBSTITUTED, paramLookup.route)
            assertEquals("蓝牙键盘", paramLookup.resolvedStep?.text)
            assertFalse(paramLookup.resolvedStep?.submit ?: true)

            assertEquals(
                ReplayRoute.ROUTE_C_CLOUD_FALLBACK,
                restoredCache.lookup("com.tencent.mm", "给张三发微信", "sig_wx_1").route
            )
        } finally {
            tempFile.delete()
        }
    }
}
