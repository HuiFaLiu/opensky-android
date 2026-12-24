package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TapSnapGuardV540Test {

    @Test
    fun `snapTapTarget does not hijack tap onto generic icon button container beyond 8 units`() {
        val genericBtn = NormalizedControl(
            id = "gen_1",
            role = "container",
            name = "图标按钮",
            left = 880.0,
            top = 480.0,
            width = 90.0,
            height = 80.0,
            centerX = 925,
            centerY = 520,
            clickable = true,
            enabled = true
        )

        // Distance in Y is |542 - 520| = 22 > 8 -> must NOT hijack
        val result = ControlNormalizer.snapTapTarget(listOf(genericBtn), x = 925, y = 542)
        assertNull(result)
    }

    @Test
    fun `snapTapTarget still snaps onto named control like like button`() {
        val likeBtn = NormalizedControl(
            id = "like_1",
            role = "button",
            name = "未点赞，喜欢3.6万",
            left = 880.0,
            top = 490.0,
            width = 90.0,
            height = 80.0,
            centerX = 925,
            centerY = 530,
            clickable = true,
            enabled = true
        )

        val result = ControlNormalizer.snapTapTarget(listOf(likeBtn), x = 925, y = 542)
        assertNotNull(result)
        assertEquals("like_1", result?.id)
    }
}
