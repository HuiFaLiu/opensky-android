package app.opensky.android.agent

import app.opensky.core.ActionStep
import app.opensky.core.MobileAction
import app.opensky.core.NormalizedControl

/**
 * Human-readable Chinese descriptions for actions displayed in Dynamic Island & trace chips.
 * Never leaks raw normalized coordinates like "(500, 159)" or engineering "#N" IDs when semantic labels exist.
 */
object StepDescriber {
    fun describe(step: ActionStep): String = describe(step, emptyList())

    fun describe(step: ActionStep, controls: List<NormalizedControl>): String {
        val resolvedLabel = step.number
            ?.let { n -> controls.getOrNull(n - 1)?.name?.trim()?.takeIf { it.isNotEmpty() } }
            ?: step.text?.trim()?.takeIf { it.isNotEmpty() }

        return when (step.action) {
            MobileAction.TAP -> if (resolvedLabel != null) {
                "点击「${resolvedLabel.take(14)}」"
            } else {
                "点击屏幕${regionHint(step.y)}"
            }
            MobileAction.LONG_PRESS -> if (resolvedLabel != null) {
                "长按「${resolvedLabel.take(14)}」"
            } else {
                "长按屏幕${regionHint(step.y)}"
            }
            MobileAction.SWIPE -> swipeDirectionLabel(step.x, step.y, step.x2, step.y2)
            MobileAction.SCROLL -> if ((step.dy ?: 0) >= 0) "向下滚动" else "向上滚动"
            MobileAction.TYPE -> "输入「${step.text.orEmpty().take(16)}」"
            MobileAction.OPEN_APP -> "打开 ${step.text.orEmpty().take(16)}"
            MobileAction.SYSTEM_ACTION -> systemActionLabel(step.text.orEmpty())
            MobileAction.CLICK_NUMBER -> if (resolvedLabel != null) {
                "点击「${resolvedLabel.take(14)}」"
            } else {
                "点击目标控件"
            }
            MobileAction.CLICK_CONTROL -> "点击「${step.text.orEmpty().take(14)}」"
            MobileAction.ZOOM -> "放大查看细节"
            MobileAction.PINCH -> when {
                (step.scale ?: 1.8f) > 1.05f -> "双指放大"
                (step.scale ?: 1.8f) < 0.95f -> "双指缩小"
                else -> "双指缩放"
            }
            MobileAction.WAIT -> "等待页面加载"
            MobileAction.ASK_USER -> "等待确认：${step.text.orEmpty().take(18)}"
            MobileAction.RECALL_SCREEN -> "回看历史画面"
            MobileAction.SHOW_NUMBERS -> "显示控件编号"
            MobileAction.HIDE_NUMBERS -> "隐藏控件编号"
            MobileAction.POINT_CONTROL -> "定位目标控件"
            MobileAction.LABEL -> "标注屏幕元素"
            MobileAction.DONE -> "完成任务"
        }
    }

    private fun regionHint(y: Int?): String = when {
        y == null -> "区域"
        y < 280 -> "顶部"
        y > 720 -> "底部"
        else -> "中部"
    }

    private fun swipeDirectionLabel(x1: Int?, y1: Int?, x2: Int?, y2: Int?): String {
        if (x1 == null || y1 == null || x2 == null || y2 == null) return "滑动页面"
        val dx = x2 - x1
        val dy = y2 - y1
        return if (kotlin.math.abs(dy) >= kotlin.math.abs(dx)) {
            if (dy < 0) "向上滑动" else "向下滑动"
        } else {
            if (dx < 0) "向左滑动" else "向右滑动"
        }
    }

    private fun systemActionLabel(raw: String): String {
        val lower = raw.trim().lowercase()
        return when {
            lower == "back" -> "返回上一页"
            lower == "home" -> "返回桌面"
            lower == "recents" -> "切换最近任务"
            lower == "enter" -> "确认提交"
            lower.startsWith("volume_up") -> "调大音量"
            lower.startsWith("volume_down") -> "调小音量"
            lower.startsWith("volume_mute") -> "静音"
            lower.startsWith("brightness") -> "调节亮度"
            lower.startsWith("open_display") -> "打开显示设置"
            lower.startsWith("open_wifi") -> "打开 Wi-Fi 设置"
            lower.startsWith("open_bluetooth") -> "打开蓝牙设置"
            lower.startsWith("open_about") -> "打开关于手机"
            lower.startsWith("take_screenshot") -> "保存截屏"
            else -> "执行系统快捷操作"
        }
    }
}
