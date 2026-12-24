package app.opensky.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatIdentityGroundingV520Test {

    @Test
    fun groundedChatPrompt_containsIdentityForbidsRefusalAndEmbedsRecentContext() {
        val context = "Goal: 打开抖音... Outcome: 已完成"
        val prompt = buildGroundedChatSystemPrompt(context)

        assertTrue(prompt.contains("Sora"))
        assertTrue(prompt.contains("Android 手机上的真实手机操作智能体"))
        assertTrue(prompt.contains("无障碍屏幕控制与视觉理解能力"))
        assertTrue(prompt.contains("绝不要声称你无法操作手机 App"))
        assertTrue(prompt.contains("无法操作"))
        assertTrue(prompt.contains("没有屏幕权限"))
        assertTrue(prompt.contains("无法查看屏幕内容"))
        assertTrue(prompt.contains("近期任务上下文："))
        assertTrue(prompt.contains(context))
    }

    @Test
    fun groundedChatPrompt_omitsRecentContextSectionWhenBlankOrDefault() {
        val defaultPrompt = buildGroundedChatSystemPrompt()
        val blankPrompt = buildGroundedChatSystemPrompt("   \n\t  ")

        assertTrue(defaultPrompt.contains("Sora"))
        assertTrue(defaultPrompt.contains("绝不要声称你无法操作手机 App"))
        assertFalse(defaultPrompt.contains("近期任务上下文："))
        assertFalse(blankPrompt.contains("近期任务上下文："))
    }
}
