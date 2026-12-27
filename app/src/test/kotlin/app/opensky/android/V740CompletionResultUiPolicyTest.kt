package app.opensky.android

import app.opensky.android.overlay.CompletionResultPresentationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V740CompletionResultUiPolicyTest {

    @Test
    fun shouldShowExpandAffordanceReflectsLengthAndNewlines() {
        assertFalse(CompletionResultPresentationPolicy.shouldShowExpandAffordance("已为你打开设置"))

        val longText = "已完成商品筛选与比价分析，共检查了三个平台的优惠券与满减规则，建议优先下单价格最低且评分最高的自营版本，并核对预计配送时间与售后退换保障条款。"
        assertTrue(longText.length > CompletionResultPresentationPolicy.EXPAND_CHAR_THRESHOLD)
        assertTrue(CompletionResultPresentationPolicy.shouldShowExpandAffordance(longText))

        val multiLineText = "已为你完成设置\n夜间模式：已开启"
        assertTrue(CompletionResultPresentationPolicy.shouldShowExpandAffordance(multiLineText))
    }

    @Test
    fun resolveAutoDismissMsHandlesExpandedShortAndLongContent() {
        val shortText = "已为你打开设置"
        val longText = "a".repeat(CompletionResultPresentationPolicy.EXPAND_CHAR_THRESHOLD + 1)

        assertEquals(
            0L,
            CompletionResultPresentationPolicy.resolveAutoDismissMs(shortText, expanded = true)
        )
        assertEquals(
            0L,
            CompletionResultPresentationPolicy.resolveAutoDismissMs(longText, expanded = true)
        )

        assertEquals(
            CompletionResultPresentationPolicy.SHORT_AUTO_DISMISS_MS,
            CompletionResultPresentationPolicy.resolveAutoDismissMs(shortText, expanded = false)
        )
        assertEquals(
            5_000L,
            CompletionResultPresentationPolicy.SHORT_AUTO_DISMISS_MS
        )

        assertEquals(
            CompletionResultPresentationPolicy.LONG_AUTO_DISMISS_MS,
            CompletionResultPresentationPolicy.resolveAutoDismissMs(longText, expanded = false)
        )
        assertEquals(
            8_000L,
            CompletionResultPresentationPolicy.LONG_AUTO_DISMISS_MS
        )
    }
}
