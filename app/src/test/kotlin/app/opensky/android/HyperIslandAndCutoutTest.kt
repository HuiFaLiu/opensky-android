package app.opensky.android

import org.json.JSONObject
import app.opensky.android.overlay.ControlAnchorLayer
import app.opensky.android.ui.OpenskyTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperIslandAndCutoutTest {

    @Test
    fun `R-18 HyperIslandNotifier buildFocusParamJson matches Xiaomi param_v2 schema with protocol 1 and stop action`() {
        val ongoingJson = HyperIslandNotifier.buildFocusParamJson(
            title = "Sora · 2/5",
            content = "正在点击搜索框",
            step = 2,
            totalSteps = 5,
            isCompleted = false,
            cancel = false,
            enableFloat = true
        )
        assertTrue(ongoingJson.toByteArray(Charsets.UTF_8).size <= HyperIslandNotifier.MAX_FOCUS_PARAM_BYTES)
        assertFalse(ongoingJson.contains("浮光"))

        val root = JSONObject(ongoingJson)
        val pv2 = root.getJSONObject("param_v2")
        assertEquals(1, pv2.getInt("protocol"))
        assertEquals(false, pv2.getBoolean("filterWhenNoPermission"))
        assertEquals(true, pv2.getBoolean("updatable"))
        assertEquals("reopen", pv2.getString("reopen"))

        val actions = pv2.getJSONArray("actions")
        assertEquals(1, actions.length())
        assertEquals("miui.focus.action_stop", actions.getJSONObject(0).getString("action"))

        val island = pv2.getJSONObject("param_island")
        val big = island.getJSONObject("bigIslandArea")
        assertTrue(big.has("imageTextInfoLeft"))
        assertFalse(big.has("textInfo"))
        val small = island.getJSONObject("smallIslandArea")
        assertTrue(small.has("picInfo"))
        assertFalse(small.has("title"))

        val doneJson = HyperIslandNotifier.buildFocusParamJson(
            title = "任务已完成",
            content = "当前刷新率为 60 Hz",
            isCompleted = true,
            cancel = false
        )
        val donePv2 = JSONObject(doneJson).getJSONObject("param_v2")
        assertEquals(1, donePv2.getInt("protocol"))
        assertFalse(donePv2.has("actions"))
    }

    @Test
    fun `R-19 CutoutDetector computeIslandCenterOffset centers over portrait punch-hole and avoids mid-screen side cutout in landscape`() {
        // Portrait center punch-hole (Xiaomi 14: 1200x2670, hole center x=600, y=64)
        val (pOffX, pTopY) = CutoutDetector.computeIslandCenterOffset(
            hasCutoutRect = true,
            cutoutCenterX = 600,
            cutoutCenterY = 64,
            position = CutoutPosition.CENTER,
            safeInsetTop = 108,
            screenWidth = 1200,
            screenHeight = 2670,
            islandHeightPx = 96,
            statusBarHeightPx = 108
        )
        assertEquals(0, pOffX)
        assertEquals(12, pTopY) // clamped inside status bar (108 - 96 = 12)

        // Portrait left punch-hole (1080x2400, hole center x=120, y=60)
        val (leftOffX, leftTopY) = CutoutDetector.computeIslandCenterOffset(
            hasCutoutRect = true,
            cutoutCenterX = 120,
            cutoutCenterY = 60,
            position = CutoutPosition.LEFT,
            safeInsetTop = 100,
            screenWidth = 1080,
            screenHeight = 2400,
            islandHeightPx = 80,
            statusBarHeightPx = 100
        )
        assertEquals(-420, leftOffX) // 120 - 540
        assertEquals(20, leftTopY)

        // Landscape rotated 90 deg (2670x1200, physical top hole now on LEFT edge at x=64, y=600)
        val (lOffX, lTopY) = CutoutDetector.computeIslandCenterOffset(
            hasCutoutRect = true,
            cutoutCenterX = 64,
            cutoutCenterY = 600,
            position = CutoutPosition.LEFT,
            safeInsetTop = 0,
            screenWidth = 2670,
            screenHeight = 1200,
            islandHeightPx = 80,
            statusBarHeightPx = 84
        )
        // Must NOT drop to y=560 in the middle of the landscape screen; stays top-centered in status band!
        assertEquals(0, lOffX)
        assertEquals(2, lTopY)
    }

    @Test
    fun `R-20 HyperIslandNotifier shortCriticalText stays concise and strictly Sora branded`() {
        val active = HyperIslandNotifier.buildShortCriticalText(step = 3, totalSteps = 8, isCompleted = false)
        val running = HyperIslandNotifier.buildShortCriticalText(step = 0, totalSteps = 0, isCompleted = false)
        val done = HyperIslandNotifier.buildShortCriticalText(step = 0, totalSteps = 0, isCompleted = true)
        assertEquals("Sora 3/8", active)
        assertEquals("Sora · 执行中", running)
        assertEquals("Sora · 已完成", done)
        assertTrue(active.length <= 14 && running.length <= 14 && done.length <= 14)
        assertFalse(active.contains("浮光") || running.contains("浮光") || done.contains("浮光"))
    }

    @Test
    fun `R-21 Dynamic Island stays single-row inside status bar with zero camera overlap in both idle and active states`() {
        // Xiaomi 14 style 72x72px centered top punch-hole at density 3.0, statusBarHeight = 108px (36dp)
        val idle = ControlAnchorLayer.computeIslandCutoutMetrics(
            cutoutWidthPx = 72,
            cutoutHeightPx = 72,
            isCenterTopCutout = true,
            density = 3.0f,
            isExpandedCard = false,
            statusBarHeightPx = 108
        )
        assertTrue("bridge must exceed physical punch-hole width", idle.bridgeWidthPx > 72)
        assertTrue("idle height must stay strictly inside status bar (<= 34dp)", idle.minHeightPx in 84..102)
        assertTrue("idle width must stay ultra-compact (<= 108dp)", idle.totalWidthPx <= 324)
        assertEquals("idle wings are symmetrical so xBiasPx == 0", 0, idle.xBiasPx)
        assertTrue("center cutout flag must be preserved", idle.isCenterTopCutout)

        val active = ControlAnchorLayer.computeIslandCutoutMetrics(
            cutoutWidthPx = 72,
            cutoutHeightPx = 72,
            isCenterTopCutout = true,
            density = 3.0f,
            leftContentWidthPx = 114,
            rightContentWidthPx = 192,
            isExpandedCard = true,
            statusBarHeightPx = 108
        )
        assertTrue("active height must stay strictly inside status bar (<= 34dp)", active.minHeightPx in 84..102)
        assertTrue("active width must stay compact (<= 168dp) between clock and signal icons", active.totalWidthPx <= 504)
        // Verify exact camera bridge centering: windowLeft + padStart + leftW + bridgeW/2 == screenW/2
        val hPadPx = (6f * 3.0f).toInt()
        val bridgeCenterOffsetFromScreenCenter = active.xBiasPx - active.totalWidthPx / 2 + hPadPx + active.leftWingWidthPx + active.bridgeWidthPx / 2
        assertTrue("bridge center must align with camera hole within 1px", kotlin.math.abs(bridgeCenterOffsetFromScreenCenter) <= 1)

        // No center cutout (e.g. non-cutout or landscape)
        val noCutout = ControlAnchorLayer.computeIslandCutoutMetrics(
            cutoutWidthPx = 0,
            cutoutHeightPx = 0,
            isCenterTopCutout = false,
            density = 3.0f,
            statusBarHeightPx = 108
        )
        assertEquals(0, noCutout.bridgeWidthPx)
        assertTrue(noCutout.minHeightPx in 84..102)

        // Both light & dark overlay palettes fuse island with pure black punch-hole and white text
        assertEquals(0xFFF5F7FB.toInt(), OpenskyTokens.OVERLAY_LIGHT.islandText)
        assertEquals(0xFFF5F7FB.toInt(), OpenskyTokens.OVERLAY_DARK.islandText)
        assertEquals(0xFF0A0C12.toInt(), OpenskyTokens.OVERLAY_LIGHT.islandBg)
        assertEquals(0xFF0A0C12.toInt(), OpenskyTokens.OVERLAY_DARK.islandBg)
    }
}
