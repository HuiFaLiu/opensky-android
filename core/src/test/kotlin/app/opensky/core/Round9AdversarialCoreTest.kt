package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 9 adversarial regression suite covering:
 * - R9-01: Dense UI control snapping (child-over-container, SeekBar exclusion, portrait isotropic dy)
 * - R9-02: Nested ZOOM width/height scaling and right/bottom edge clamp
 * - R9-03: Multi-entity CompletionGuard answer verification, short valid status replies, mutation vs query separation
 * - R9-04: TaskMemory structured price/spec extraction & 2-segment package key collision immunity
 */
class Round9AdversarialCoreTest {

    @Test
    fun `R9-01 dense child button inside clickable container wins over parent and seekbar is never snapped`() {
        val raw = listOf(
            // Large clickable product card container
            RawControl(
                id = "card",
                role = "container",
                name = "小米15 Pro 5299元",
                left = 40,
                top = 400,
                right = 1040,
                bottom = 860,
                clickable = true
            ),
            // Tiny nested "加购" button inside the card
            RawControl(
                id = "buy_btn",
                role = "button",
                name = "加购",
                left = 820,
                top = 740,
                right = 980,
                bottom = 820,
                clickable = true
            ),
            // Brightness SeekBar
            RawControl(
                id = "brightness_slider",
                role = "seekbar",
                name = "亮度调节",
                left = 100,
                top = 1200,
                right = 980,
                bottom = 1280,
                clickable = true
            )
        )
        val controls = ControlNormalizer.normalize(raw, screenWidth = 1080, screenHeight = 2400)
        assertTrue("SeekBar must be preserved in normalized controls", controls.any { it.role == "seekbar" })

        // Tapping near the nested "加购" button (even slightly outside its box but inside the card) must prefer the child button
        val buyCtrl = controls.first { it.id == "buy_btn" }
        val snappedChild = ControlNormalizer.snapTapTarget(controls, buyCtrl.centerX - 18, buyCtrl.centerY - 8)
        assertNotNull(snappedChild)
        assertEquals("buy_btn", snappedChild!!.id)

        // Tapping on a SeekBar track must NEVER snap to its center (would corrupt slider drag/tap precision)
        val sliderCtrl = controls.first { it.id == "brightness_slider" }
        val snappedSlider = ControlNormalizer.snapTapTarget(controls, (sliderCtrl.left + 80.0).toInt(), sliderCtrl.centerY)
        assertNull("SeekBar/slider must be excluded from center-snapping", snappedSlider)
    }

    @Test
    fun `R9-01 portrait isotropic dyThreshold preserves stacked dense rows`() {
        val raw = listOf(
            RawControl("r1", "button", "行1", left = 100, top = 500, right = 900, bottom = 540, clickable = true),
            RawControl("r2", "button", "行2", left = 100, top = 560, right = 900, bottom = 600, clickable = true)
        )
        val controls = ControlNormalizer.normalize(raw, screenWidth = 1080, screenHeight = 2400)
        assertEquals(2, controls.size)
        val r1 = controls.first { it.id == "r1" }
        val r2 = controls.first { it.id == "r2" }
        // Tapping r1 center must stay on r1 and never jump to r2
        assertEquals("r1", ControlNormalizer.snapTapTarget(controls, r1.centerX, r1.centerY)?.id)
        assertEquals("r2", ControlNormalizer.snapTapTarget(controls, r2.centerX, r2.centerY)?.id)
    }

    @Test
    fun `R9-02 nested ZOOM scales width and height and preserves right bottom edge`() {
        val outerCrop = ZoomRegion(x = 200, y = 400, w = 400, h = 500)
        val nestedZoom = ActionStep(
            action = MobileAction.ZOOM,
            x = 250,
            y = 500,
            w = 500,
            h = 400
        )
        val mappedZoom = ZoomMapper.mapStepToFullScreen(nestedZoom, outerCrop)
        assertEquals(300, mappedZoom.x)
        assertEquals(650, mappedZoom.y)
        assertEquals(200, mappedZoom.w)
        assertEquals(200, mappedZoom.h)

        val edgeTap = ZoomMapper.mapPointToFullScreen(1000, 1000, outerCrop)
        assertEquals(600, edgeTap.first)
        assertEquals(900, edgeTap.second)
    }

    @Test
    fun `R9-03 CompletionGuard rejects partial multi-entity answers and accepts full or valid short status replies`() {
        val guard = CompletionGuard()
        val partial = guard.evaluate(
            CompletionCheckInput(
                goal = "查看手机型号和内存",
                executedActionsCount = 2,
                lastActionSummary = "打开关于手机",
                spokenReply = "您的手机型号是 Xiaomi 15 Pro",
                evidence = "屏幕显示 Xiaomi 15 Pro",
                currentPkg = "com.android.settings",
                currentUiFp = 1001L,
                visiblePageText = "设备名称 Xiaomi 15 Pro 内存 16GB 存储 512GB"
            )
        )
        assertTrue(
            "Single-entity reply to multi-entity query must be rejected, got $partial",
            partial is CompletionDecision.RejectAndVerify
        )

        val guard2 = CompletionGuard()
        val full = guard2.evaluate(
            CompletionCheckInput(
                goal = "查看手机型号和内存",
                executedActionsCount = 2,
                lastActionSummary = "打开关于手机",
                spokenReply = "您的手机型号是 Xiaomi 15 Pro，内存 16GB。",
                evidence = "关于手机显示 Xiaomi 15 Pro 与 16GB 内存",
                currentPkg = "com.android.settings",
                currentUiFp = 1002L,
                visiblePageText = "设备名称 Xiaomi 15 Pro 内存 16GB"
            )
        )
        assertTrue("Full multi-entity reply must be accepted, got $full", full is CompletionDecision.Accept)

        val guard3 = CompletionGuard()
        val shortStatus = guard3.evaluate(
            CompletionCheckInput(
                goal = "查一下蓝牙开了吗",
                executedActionsCount = 2,
                lastActionSummary = "进入蓝牙设置",
                spokenReply = "已关闭",
                evidence = "蓝牙开关当前关闭",
                currentPkg = "com.android.settings",
                currentUiFp = 1003L,
                visiblePageText = "蓝牙 已关闭"
            )
        )
        assertTrue("Valid short status reply '已关闭' must be accepted, got $shortStatus", shortStatus is CompletionDecision.Accept)

        val guard4 = CompletionGuard()
        val pureMutation = guard4.evaluate(
            CompletionCheckInput(
                goal = "清理手机内存",
                executedActionsCount = 2,
                lastActionSummary = "点击一键清理",
                spokenReply = "已完成",
                evidence = "已点击一键清理并显示清理完成",
                currentPkg = "com.miui.securitycenter",
                currentUiFp = 1004L,
                visiblePageText = "清理完成 已释放 1.2GB"
            )
        )
        assertTrue("Pure mutation goal '清理手机内存' must not be rejected as missing query answer, got $pureMutation", pureMutation is CompletionDecision.Accept)
    }

    @Test
    fun `R9-04 TaskMemory extracts structured prices and avoids package key collisions`() {
        val mem = TaskMemory()
        val longJdText = "热销推荐 京东自营 官方旗舰店 满减优惠券 限时直降 现货速发 ".repeat(4) + "小米15 Pro 16GB+512GB 到手价 ¥5299.00"
        val longTbText = "天猫官方旗舰店 百亿补贴 极速发货 售后保障 ".repeat(4) + "小米15 Pro 16GB+512GB 券后 ¥5199.00"

        mem.autoCapturePackageTransition("com.jingdong.app", longJdText, turn = 2)
        mem.autoCapturePackageTransition("com.taobao.app", longTbText, turn = 4)

        val facts = mem.capturedFacts()
        assertEquals(2, facts.size)
        val jdFact = facts.entries.firstOrNull { it.key.contains("jingdong") }?.value
        val tbFact = facts.entries.firstOrNull { it.key.contains("taobao") }?.value
        assertNotNull("JD fact key should preserve 2-segment package name", jdFact)
        assertNotNull("Taobao fact key should preserve 2-segment package name", tbFact)
        assertTrue("JD structured price should survive truncation: ${jdFact!!.value}", jdFact.value.contains("5299"))
        assertTrue("Taobao structured price should survive truncation: ${tbFact!!.value}", tbFact.value.contains("5199"))
        assertFalse("Keys must not collide on generic 'app' suffix", jdFact.key == tbFact.key)
    }
}
