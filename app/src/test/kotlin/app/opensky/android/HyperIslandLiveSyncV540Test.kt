package app.opensky.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sora v5.4.0 regression tests for live HyperOS 4 Super Island capsule compression
 * so step numbers stay visible alongside concise action labels (<= 7 chars).
 */
class HyperIslandLiveSyncV540Test {

    @Test
    fun `buildShortCriticalText compresses swipe up with step number within 7 chars`() {
        val chip = HyperIslandNotifier.buildShortCriticalText(14, 60, "向上滑动")
        assertEquals("14·上滑", chip)
        assertTrue("Expected chip length <= 7: $chip (${chip.length})", chip.length <= 7)
    }

    @Test
    fun `buildShortCriticalText compresses Douyin like action with step number within 7 chars`() {
        val chip = HyperIslandNotifier.buildShortCriticalText(14, 60, "点击「未点赞，喜欢3.6万」")
        assertEquals("14·点赞", chip)
        assertTrue("Expected chip length <= 7: $chip (${chip.length})", chip.length <= 7)
    }

    @Test
    fun `buildShortCriticalText compresses observing screen status with step number within 7 chars`() {
        val chip = HyperIslandNotifier.buildShortCriticalText(3, 60, "感知屏幕中…")
        assertEquals("3·看屏", chip)
        assertTrue("Expected chip length <= 7: $chip (${chip.length})", chip.length <= 7)
    }

    @Test
    fun `buildShortCriticalText preserves existing search click label for backward compatibility`() {
        val chip = HyperIslandNotifier.buildShortCriticalText(4, 60, "正在点击「搜索」")
        assertEquals("4·点击搜索", chip)
        assertTrue("Expected chip length <= 7: $chip (${chip.length})", chip.length <= 7)
    }
}
