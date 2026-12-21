package app.opensky.android.agent

import app.opensky.core.ActionStep
import app.opensky.core.MobileAction

/**
 * Human-readable step describer (v3.0 M3: zero per-app hardcoding, all 8 legacy private
 * search schemes purged).
 */
object StepDescriber {
    fun describe(step: ActionStep): String = when (step.action) {
        MobileAction.TAP -> "点击 (${step.x ?: 0}, ${step.y ?: 0})"
        MobileAction.LONG_PRESS -> "长按 (${step.x ?: 0}, ${step.y ?: 0})"
        MobileAction.SWIPE -> "滑动 (${step.x ?: 0},${step.y ?: 0})→(${step.x2 ?: 0},${step.y2 ?: 0})"
        MobileAction.SCROLL -> if ((step.dy ?: 0) >= 0) "向下滚动" else "向上滚动"
        MobileAction.TYPE -> "输入「${step.text.orEmpty().take(18)}」" + if (step.submit) "并提交" else ""
        MobileAction.OPEN_APP -> "打开 ${step.text.orEmpty()}"
        MobileAction.CLICK_NUMBER -> "点击编号 #${step.number ?: 0}"
        MobileAction.CLICK_CONTROL -> "点击「${step.text.orEmpty().take(16)}」"
        MobileAction.POINT_CONTROL -> "指向「${step.text.orEmpty().take(16)}」"
        MobileAction.SHOW_NUMBERS -> "显示控件编号"
        MobileAction.HIDE_NUMBERS -> "隐藏控件编号"
        MobileAction.LABEL -> "标注「${step.text.orEmpty().take(16)}」"
        MobileAction.ZOOM -> "局部放大检视"
        MobileAction.WAIT -> "等待界面稳定"
        MobileAction.ASK_USER -> "询问确认：${step.text.orEmpty().take(20)}"
        MobileAction.RECALL_SCREEN -> "回溯历史屏幕"
        MobileAction.DONE -> "任务完成"
        MobileAction.SYSTEM_ACTION -> {
            val raw = step.text.orEmpty().lowercase()
            when {
                raw == "back" -> "返回上一页"
                raw == "home" -> "返回桌面"
                raw == "recents" -> "打开最近任务"
                raw == "notifications" -> "下拉通知栏"
                raw == "quick_settings" -> "打开快捷设置"
                raw.startsWith("web_search:") -> "搜索「${step.text.orEmpty().substringAfter(':').take(16)}」"
                raw.startsWith("open_url:") -> "打开网页"
                raw.startsWith("volume_") -> "调节音量"
                raw.startsWith("media_") -> "控制媒体播放"
                else -> "系统操作 ${step.text.orEmpty().take(18)}"
            }
        }
    }
}
