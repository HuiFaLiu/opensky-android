package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeltaFeedbackFormatterTest {

    @Test
    fun `replace target strips redundant leading verb`() {
        val fb = DeltaFeedbackFormatter.format(GoalPatchKind.REPLACE_TARGET, "换成冰美式")
        assertTrue(fb.shouldSpeak)
        assertEquals("已改为：冰美式", fb.islandBadgeText)
        assertEquals("已改成冰美式", fb.shortSpokenEcho)
        assertTrue(fb.shortSpokenEcho.length <= 12)
    }

    @Test
    fun `modify param strips redundant leading verb`() {
        val fb = DeltaFeedbackFormatter.format(GoalPatchKind.MODIFY_PARAM, "改到7点半")
        assertTrue(fb.shouldSpeak)
        assertEquals("已改为：7点半", fb.islandBadgeText)
        assertEquals("已改成7点半", fb.shortSpokenEcho)

        val fbAlt = DeltaFeedbackFormatter.format(GoalPatchKind.MODIFY_PARAM, "换为大杯")
        assertEquals("已改成大杯", fbAlt.shortSpokenEcho)

        val fbModify = DeltaFeedbackFormatter.format(GoalPatchKind.MODIFY_PARAM, "改成明天早上")
        assertEquals("已改成明天早上", fbModify.shortSpokenEcho)
    }

    @Test
    fun `add constraint produces concise echo within 12 chars`() {
        val fb = DeltaFeedbackFormatter.format(GoalPatchKind.ADD_CONSTRAINT, "顺便把备注写少冰")
        assertTrue(fb.shouldSpeak)
        assertEquals("已补充：备注写少冰", fb.islandBadgeText)
        assertEquals("已加上备注写少冰", fb.shortSpokenEcho)
        assertTrue(fb.shortSpokenEcho.length <= 12)
    }

    @Test
    fun `long constraint and modification echoes are capped at 12 chars`() {
        val longAdd = DeltaFeedbackFormatter.format(
            GoalPatchKind.ADD_CONSTRAINT,
            "顺便帮我加一个特别详细的门牌号和联系电话备注"
        )
        assertTrue(longAdd.shouldSpeak)
        assertTrue(longAdd.shortSpokenEcho.length <= 12)
        assertTrue(longAdd.shortSpokenEcho.startsWith("已加上"))

        val longMod = DeltaFeedbackFormatter.format(
            GoalPatchKind.REPLACE_TARGET,
            "换成冰摇浓缩燕麦拿铁大杯去冰半糖"
        )
        assertTrue(longMod.shouldSpeak)
        assertTrue(longMod.shortSpokenEcho.length <= 12)
        assertTrue(longMod.shortSpokenEcho.startsWith("已改成"))
    }

    @Test
    fun `backchannels are detected and suppressed`() {
        val samples = listOf(
            "嗯",
            "嗯嗯",
            "好",
            "好的",
            "行",
            "明白",
            "知道了",
            "ok",
            "okay",
            "got it",
            "yeah",
            "嗯。",
            "Got it!"
        )
        for (sample in samples) {
            assertTrue("Expected backchannel: $sample", DeltaFeedbackFormatter.isBackchannel(sample))
            val fb = DeltaFeedbackFormatter.format(GoalPatchKind.MODIFY_PARAM, sample)
            assertFalse("Expected shouldSpeak=false for: $sample", fb.shouldSpeak)
            assertEquals("", fb.islandBadgeText)
            assertEquals("", fb.shortSpokenEcho)
        }
        assertFalse(DeltaFeedbackFormatter.isBackchannel("换成冰美式"))
        assertFalse(DeltaFeedbackFormatter.isBackchannel(""))
    }

    @Test
    fun `none patch kind suppresses feedback`() {
        val fb = DeltaFeedbackFormatter.format(GoalPatchKind.NONE, "换成冰美式")
        assertFalse(fb.shouldSpeak)
        assertEquals("", fb.islandBadgeText)
        assertEquals("", fb.shortSpokenEcho)
    }

    @Test
    fun `cancel and pause return fixed concise echoes`() {
        val cancel = DeltaFeedbackFormatter.format(GoalPatchKind.CANCEL, "算了取消")
        assertTrue(cancel.shouldSpeak)
        assertEquals("已取消", cancel.islandBadgeText)
        assertEquals("好的，已取消", cancel.shortSpokenEcho)

        val pause = DeltaFeedbackFormatter.format(GoalPatchKind.PAUSE, "先停一下")
        assertTrue(pause.shouldSpeak)
        assertEquals("已暂停", pause.islandBadgeText)
        assertEquals("已暂停", pause.shortSpokenEcho)
    }
}
