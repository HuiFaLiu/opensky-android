package app.opensky.core

enum class FastVerbKind {
    SCROLL_UP,
    SCROLL_DOWN,
    SWIPE_LEFT,
    SWIPE_RIGHT,
    GO_BACK,
    GO_HOME,
    PAUSE_AGENT,
    STOP_AGENT
}

enum class SystemShortcutKind {
    VOLUME_UP,
    VOLUME_DOWN,
    VOLUME_MUTE,
    MEDIA_PLAY_PAUSE,
    MEDIA_NEXT,
    MEDIA_PREV,
    TAKE_SCREENSHOT,
    OPEN_QUICK_SETTINGS,
    OPEN_NOTIFICATIONS,
}

class LocalCommandRouter(private val clockMs: () -> Long = { System.currentTimeMillis() }) {
    private var lastScrollAtMs: Long = 0L
    private var lastScrollDirection: Int = 0

    // Connectors / action verbs that indicate a compound multi-step task (must go to AI Agent, NOT local shortcuts!)
    private val MULTI_STEP_HINTS = Regex(
        """(然后|并且|再去|，|；|,|;|截屏|截图|总结|放入|保存|粘贴|记下|写进|发到|搜索|搜一下|查找|查一下|找一下|发送|发个|发给|发消息|买个|买点|购买|点一下|点击|开启|打开|关闭|调整|看一下|问一下|帮我|and |then |search |find |send |click |tap |buy |turn )""",
        RegexOption.IGNORE_CASE
    )

    fun recordCompleted(step: ActionStep) {
        if (step.action == MobileAction.SCROLL && step.dy != null && step.dy != 0) {
            lastScrollAtMs = clockMs()
            lastScrollDirection = if (step.dy > 0) 1 else -1
        } else if (step.action != MobileAction.WAIT) {
            lastScrollDirection = 0
        }
    }

    fun clearMemory() {
        lastScrollDirection = 0
        lastScrollAtMs = 0L
    }

    fun stripGreeting(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("""^(?:(?:hey|hi|ok|okay)?\s*(?:opensky|sora)|(?:嘿|你好|小)?(?:sora|索拉))[,，!！\s]*""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""^(?:can you|could you|please|帮我|请帮我|麻烦|请)\s*""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""[。！？.!?]+$"""), "")
        return s.trim()
    }

    fun route(rawInput: String): ActionStep? {
        val text = stripGreeting(rawInput)
        if (text.isEmpty()) return null
        val lower = text.lowercase()

        // 1. Follow-up scroll within 15s
        if (lastScrollDirection != 0 && clockMs() - lastScrollAtMs < 15_000L) {
            if (lower in setOf("a little more", "a bit more", "scroll a little more", "more") ||
                text in setOf("再滚动一点", "再滾動一點", "再捲動一點", "再滑一点", "再往下一点")
            ) {
                return ActionStep(MobileAction.SCROLL, dy = lastScrollDirection * 220)
            }
        }

        // 2. Numbered navigation
        if (lower in setOf("show numbers", "number controls", "numbers") ||
            text in setOf("显示编号", "顯示編號", "展示编号", "编号")
        ) {
            return ActionStep(MobileAction.SHOW_NUMBERS)
        }
        if (lower in setOf("hide numbers", "clear numbers") ||
            text in setOf("隐藏编号", "隱藏編號", "关闭编号")
        ) {
            return ActionStep(MobileAction.HIDE_NUMBERS)
        }
        parseClickNumber(text)?.let { num ->
            return ActionStep(MobileAction.CLICK_NUMBER, number = num)
        }

        // 3. Scroll commands
        Regex("""^scroll (down|up)(?:\s+(\d+))?$""").matchEntire(lower)?.let { m ->
            val dir = if (m.groupValues[1] == "down") 1 else -1
            val amount = m.groupValues[2].toIntOrNull()?.coerceIn(100, 3000) ?: 600
            return ActionStep(MobileAction.SCROLL, dy = dir * amount)
        }
        if (lower in setOf("scroll down a bit", "scroll down a little")) {
            return ActionStep(MobileAction.SCROLL, dy = 220)
        }
        if (lower in setOf("scroll up a bit", "scroll up a little")) {
            return ActionStep(MobileAction.SCROLL, dy = -220)
        }
        if (text in setOf("向下滚动", "往下滚", "往下滑", "向下滑", "下滑")) {
            return ActionStep(MobileAction.SCROLL, dy = 600)
        }
        if (text in setOf("向上滚动", "往上滚", "往上滑", "向上滑", "上滑")) {
            return ActionStep(MobileAction.SCROLL, dy = -600)
        }
        if (lower in setOf("refresh", "pull to refresh") || text in setOf("下拉刷新", "刷新页面", "刷新一下")) {
            return ActionStep(MobileAction.SWIPE, x = 500, y = 260, x2 = 500, y2 = 760, durationMs = 320)
        }
        if (lower in setOf("enter", "press enter", "submit") || text in setOf("回车", "按回车", "确认搜索", "点搜索回车")) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "enter")
        }
        if (lower in setOf("clear input", "clear text") || text in setOf("清空", "清空输入", "清空输入框", "删除文字")) {
            return ActionStep(MobileAction.TYPE, text = "", reason = "clear")
        }

        // 4. System navigation
        if (lower in setOf("back", "go back", "previous page") || text in setOf("返回", "后退", "退回", "返回上一页", "上一页", "退回去")) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "back")
        }
        if (lower in setOf("home", "go home") || text in setOf("回桌面", "回到桌面", "主页", "桌面")) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "home")
        }
        if (lower in setOf("recents", "switch apps", "recent apps") || text in setOf("最近任务", "切换应用", "多任务")) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "recents")
        }
        if (lower in setOf("notifications", "open notifications") || text in setOf("通知栏", "打开通知栏", "下拉通知")) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "notifications")
        }
        if (lower in setOf("quick settings", "control center", "open quick settings") ||
            text in setOf("快捷设置", "控制中心", "打开控制中心", "下拉控制中心")
        ) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "quick_settings")
        }
        if (lower in setOf("screenshot", "take screenshot", "take a screenshot") ||
            text in setOf("截屏", "截图", "截个图", "截个屏", "屏幕截图")
        ) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "take_screenshot")
        }
        if (lower in setOf("lock screen", "lock phone", "turn off screen") ||
            text in setOf("锁屏", "熄屏", "锁定屏幕", "关闭屏幕")
        ) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "lock_screen")
        }
        if (lower in setOf("flashlight on", "turn on flashlight", "torch on") ||
            text in setOf("打开手电筒", "开手电筒", "开启手电筒", "手电筒打开")
        ) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "flashlight_on")
        }
        if (lower in setOf("flashlight off", "turn off flashlight", "torch off") ||
            text in setOf("关闭手电筒", "关手电筒", "关掉手电筒", "手电筒关闭")
        ) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "flashlight_off")
        }
        if (lower in setOf("clear clipboard", "empty clipboard") ||
            text in setOf("清空剪贴板", "清除剪贴板", "清空剪切板")
        ) {
            return ActionStep(MobileAction.SYSTEM_ACTION, text = "clipboard_clear")
        }
        // 4b. System volume & media controls (run before MULTI_STEP_HINTS since "调"/"turn " appear there)
        val isCompound = Regex("""(然后|并且|再去|，|；|,|;|\band\s+|\bthen\s+)""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (!isCompound) {
            Regex("""^(?:复制|复制到剪贴板|copy(?:\s+to\s+clipboard)?)\s+(.+)$""", RegexOption.IGNORE_CASE)
                .matchEntire(text)?.let { m ->
                    val payload = m.groupValues[1].trim()
                    if (payload.isNotEmpty()) {
                        return ActionStep(MobileAction.SYSTEM_ACTION, text = "clipboard_copy:$payload")
                    }
                }
        }
        if (!isCompound) {
            if (lower in setOf("unmute", "unmute volume", "restore volume", "turn on sound") ||
                text in setOf("取消静音", "解除静音", "恢复声音", "打开声音", "恢复音量", "开启声音")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_unmute")
            }
            if (lower in setOf("max volume", "maximum volume", "full volume", "volume max") ||
                text in setOf("最大音量", "音量最大", "音量调到最大", "声音调到最大", "声音最大", "音量拉满", "声音拉满")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_max")
            }
            if (lower in setOf("mute", "mute volume", "mute sound", "silence", "turn off sound") ||
                text in setOf("静音", "开启静音", "调成静音", "音量归零", "关闭声音", "关掉声音", "别出声")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_mute")
            }
            if (text in setOf("音量一半", "声音一半", "音量调到一半", "把音量调到一半")) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_set", number = 50)
            }
            Regex("""^(?:把)?(?:音量|声音)(?:调到|调整到|设为|设置到|调至)?\s*(\d{1,3})\s*(?:%|百分比)?$""")
                .matchEntire(text)?.let { m ->
                    val pct = m.groupValues[1].toIntOrNull()
                    if (pct != null && pct in 0..100) {
                        return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_set", number = pct)
                    }
                }
            Regex("""^(?:set\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*%?$""", RegexOption.IGNORE_CASE)
                .matchEntire(text)?.let { m ->
                    val pct = m.groupValues[1].toIntOrNull()
                    if (pct != null && pct in 0..100) {
                        return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_set", number = pct)
                    }
                }
            if (lower in setOf("volume up", "turn up volume", "turn up the volume", "louder", "increase volume", "raise volume", "too quiet", "can't hear", "volume is too low") ||
                text in setOf("调大音量", "音量调大", "音量调高", "音量加", "加音量", "大声点", "大声一点", "声音大点", "声音大一点",
                    "音量太小了", "音量太小", "声音太小了", "声音太小", "音量小了", "声音小了", "有点小声", "太小声", "太小声了", "听不清", "听不见", "声音不够大", "音量不够") ||
                Regex("""^(?:把)?(?:音量|声音)(?:调|开|放)?(?:大|高)(?:一?点|一些)?$""").matches(text) ||
                Regex("""^(?:觉得|感觉)?(?:音量|声音)(?:有点|太|不够)(?:小|低|轻|大)(?:了)?$""").matches(text) && !text.contains("太大") && !text.contains("有点大")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_up")
            }
            if (lower in setOf("volume down", "turn down volume", "turn down the volume", "quieter", "decrease volume", "lower volume", "too loud", "volume is too high") ||
                text in setOf("调小音量", "音量调小", "音量调低", "音量减", "减音量", "小声点", "小声一点", "声音小点", "声音小一点",
                    "音量太大了", "音量太大", "声音太大了", "声音太大", "音量大了", "声音大了", "太大声", "太大声了", "太吵了", "有点吵", "声音有点大", "音量有点大") ||
                Regex("""^(?:把)?(?:音量|声音)(?:调|开|放)?(?:小|低)(?:一?点|一些)?$""").matches(text)
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "volume_down")
            }
            if (lower in setOf("max brightness", "maximum brightness", "full brightness", "brightest") ||
                text in setOf("亮度最大", "最大亮度", "屏幕最亮", "亮度调到最大", "亮度拉满", "屏幕亮度最大")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "brightness_max")
            }
            if (lower in setOf("min brightness", "minimum brightness", "lowest brightness", "dimmest") ||
                text in setOf("亮度最小", "最小亮度", "亮度最低", "最低亮度", "屏幕最暗", "亮度调到最小", "亮度调到最低")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "brightness_min")
            }
            Regex("""^(?:把)?(?:屏幕)?亮度(?:调到|调整到|设为|设置到|调至)?\s*(\d{1,3})\s*(?:%|百分比)?$""")
                .matchEntire(text)?.let { m ->
                    val pct = m.groupValues[1].toIntOrNull()
                    if (pct != null && pct in 0..100) {
                        return ActionStep(MobileAction.SYSTEM_ACTION, text = "brightness_set", number = pct)
                    }
                }
            Regex("""^(?:set\s+)?(?:screen\s+)?brightness\s+(?:to\s+)?(\d{1,3})\s*%?$""", RegexOption.IGNORE_CASE)
                .matchEntire(text)?.let { m ->
                    val pct = m.groupValues[1].toIntOrNull()
                    if (pct != null && pct in 0..100) {
                        return ActionStep(MobileAction.SYSTEM_ACTION, text = "brightness_set", number = pct)
                    }
                }
            if (lower in setOf("brightness up", "increase brightness", "brighter", "turn up brightness", "screen brighter", "too dark") ||
                text in setOf("调亮屏幕", "调高亮度", "亮度调高", "亮度调亮", "屏幕亮一点", "亮一点", "屏幕调亮", "加亮度", "增加亮度", "屏幕太暗了", "屏幕太暗", "太暗了", "亮度太低了", "亮度太低") ||
                Regex("""^(?:把)?(?:屏幕)?亮度(?:调|开)?(?:高|亮|大)(?:一?点|一些)?$""").matches(text)
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "brightness_up")
            }
            if (lower in setOf("brightness down", "decrease brightness", "dimmer", "turn down brightness", "dim screen", "screen dimmer", "too bright") ||
                text in setOf("调暗屏幕", "调低亮度", "亮度调低", "亮度调暗", "屏幕暗一点", "暗一点", "屏幕调暗", "减亮度", "降低亮度", "屏幕太亮了", "屏幕太亮", "太亮了", "太刺眼了", "亮度太高了", "亮度太高") ||
                Regex("""^(?:把)?(?:屏幕)?亮度(?:调|开)?(?:低|暗|小)(?:一?点|一些)?$""").matches(text)
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "brightness_down")
            }
            if (lower in setOf("pause", "pause music", "resume", "resume music", "play pause", "play/pause") ||
                text in setOf("暂停", "暂停播放", "继续播放", "恢复播放", "播放暂停", "暂停音乐", "继续音乐", "停一下音乐")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "media_play_pause")
            }
            if (lower in setOf("next song", "next track", "skip", "skip track", "skip song") ||
                text in setOf("下一首", "切歌", "换一首", "下一曲", "下首")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "media_next")
            }
            if (lower in setOf("previous song", "previous track", "prev track", "last song") ||
                text in setOf("上一首", "上一曲", "上首", "回到上一首")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "media_prev")
            }
            if (lower in setOf("wifi settings", "open wifi settings", "open wifi") ||
                text in setOf("打开wifi设置", "打开WiFi设置", "wifi设置", "WiFi设置", "无线网络设置")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "open_wifi_settings")
            }
            if (lower in setOf("bluetooth settings", "open bluetooth settings", "open bluetooth") ||
                text in setOf("打开蓝牙设置", "蓝牙设置")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "open_bluetooth_settings")
            }
            if (lower in setOf("display settings", "brightness settings") ||
                text in setOf("打开显示设置", "显示设置", "亮度设置")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "open_display_settings")
            }
            if (lower in setOf("sound settings") ||
                text in setOf("打开声音设置", "声音设置", "音量设置")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "open_sound_settings")
            }
            if (lower in setOf("battery settings") ||
                text in setOf("打开电池设置", "电池设置", "省电设置")
            ) {
                return ActionStep(MobileAction.SYSTEM_ACTION, text = "open_battery_settings")
            }
            Regex("""^(?:搜索|搜一下|百度一下)\s+(.+)$""").matchEntire(text)?.let { m ->
                val q = m.groupValues[1].trim()
                if (q.isNotEmpty() && !q.contains("音乐") && !q.contains("歌")) {
                    return ActionStep(MobileAction.SYSTEM_ACTION, text = "web_search:$q")
                }
            }
        }

        // 5. Literal label / type (single-step only)
        if (!isCompound) {
            Regex("""^label\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(text)?.let {
                return ActionStep(MobileAction.LABEL, text = it.groupValues[1].trim())
            }
            Regex("""^(?:标注|标记)\s*(.+)$""").matchEntire(text)?.let {
                return ActionStep(MobileAction.LABEL, text = it.groupValues[1].trim())
            }
            Regex("""^type\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(text)?.let {
                return ActionStep(MobileAction.TYPE, text = it.groupValues[1])
            }
            Regex("""^(?:输入|打字)\s*(.+)$""").matchEntire(text)?.let {
                return ActionStep(MobileAction.TYPE, text = it.groupValues[1].trim())
            }
        }

        // 6. Pure atomic "open <app>" or "click <control>" ONLY (never swallow multi-step goals!)
        Regex("""^open(?:\s+up)?\s+([a-z0-9 ._-]{1,20}?)(?:\s+app)?$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let { m ->
                val target = m.groupValues[1].trim()
                if (!MULTI_STEP_HINTS.containsMatchIn(target)) {
                    return ActionStep(MobileAction.OPEN_APP, text = target)
                }
            }
        Regex("""^打开\s*([^\s,，。]{1,12}?)(?:应用|软件)?$""").matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            if (!MULTI_STEP_HINTS.containsMatchIn(target)) {
                return ActionStep(MobileAction.OPEN_APP, text = target)
            }
        }
        // Direct local accessibility click by control name ("点击 蓝牙" / "点一下 搜索" / "tap Settings")
        Regex("""^(?:点击|點選|點擊|点一下|按一下)\s*([^\s,，。]{1,16})$""").matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            if (!MULTI_STEP_HINTS.containsMatchIn(target)) {
                return ActionStep(MobileAction.CLICK_CONTROL, text = target)
            }
        }
        Regex("""^(?:click|tap)\s+(?:the\s+)?([a-z0-9 _-]{1,24}?)(?:\s+button)?$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let { m ->
                val target = m.groupValues[1].trim()
                if (!MULTI_STEP_HINTS.containsMatchIn(target)) {
                    return ActionStep(MobileAction.CLICK_CONTROL, text = target)
                }
            }

        // 7. Point / highlight control locally
        Regex("""^(?:point (?:to|at)|highlight)\s+(?:the\s+)?(.{1,24}?)(?:\s+button)?$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let { m ->
                val target = m.groupValues[1].trim()
                if (!MULTI_STEP_HINTS.containsMatchIn(target)) {
                    return ActionStep(MobileAction.POINT_CONTROL, text = target)
                }
            }
        Regex("""^(?:指出|高亮|找到)\s*([^\s,，。]{1,16}?)(?:按钮|图标)?$""").matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            if (!MULTI_STEP_HINTS.containsMatchIn(target)) {
                return ActionStep(MobileAction.POINT_CONTROL, text = target)
            }
        }

        return null
    }

    private fun parseClickNumber(text: String): Int? {
        Regex("""^(?:click|tap|press)\s+(?:number\s+)?(\d{1,2})$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let {
                return it.groupValues[1].toIntOrNull()?.takeIf { n -> n in 1..48 }
            }
        Regex("""^(?:点击|點選|點擊|点|按)\s*(?:编号|編號|第)?\s*([0-9一二三四五六七八九十两兩]{1,3})(?:号|个|個)?$""")
            .matchEntire(text)?.let {
                return parseChineseOrDigit(it.groupValues[1])?.takeIf { n -> n in 1..48 }
            }
        return null
    }

    private fun parseChineseOrDigit(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        val map = mapOf(
            '一' to 1, '二' to 2, '两' to 2, '兩' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
        )
        if (s == "十") return 10
        if (s.length == 1) return map[s[0]]
        if (s.startsWith("十") && s.length == 2) return map[s[1]]?.let { 10 + it }
        if (s.endsWith("十") && s.length == 2) return map[s[0]]?.let { it * 10 }
        if (s.length == 3 && s[1] == '十') {
            val tens = map[s[0]] ?: return null
            val ones = map[s[2]] ?: return null
            return tens * 10 + ones
        }
        return null
    }

    /**
     * 0-token compound-goal leading app extraction (e.g. "打开抖音，搜索雷军，..." -> "抖音").
     * Caller should verify the extracted target resolves to an installed package before launching.
     */
    fun extractLeadingAppLaunch(rawInput: String): String? {
        val text = stripGreeting(rawInput)
        if (text.isEmpty()) return null
        val cnRegex = Regex("""^(?:打开|进入|启动)\s*([^\s,，。；;]{1,12}?)(?:应用|软件)?\s*(?:[，,；;]|然后|并且|并|去|再|里|中)\s*(.+)$""")
        cnRegex.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            val rest = m.groupValues[2].trim()
            if (target.isNotEmpty() && rest.isNotEmpty() &&
                !MULTI_STEP_HINTS.containsMatchIn(target) &&
                !target.contains("设置")
            ) {
                return target
            }
        }
        val enRegex = Regex("""^(?:open(?:\s+up)?|launch)\s+([a-z0-9 ._-]{1,20}?)(?:\s+app)?\s*(?:[,;]|\band\b|\bthen\b|\bin\b)\s*(.+)$""", RegexOption.IGNORE_CASE)
        enRegex.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            val rest = m.groupValues[2].trim()
            if (target.isNotEmpty() && rest.isNotEmpty() &&
                !MULTI_STEP_HINTS.containsMatchIn(target) &&
                !target.equals("settings", ignoreCase = true)
            ) {
                return target
            }
        }
        return null
    }

    /**
     * Pure, deterministic 0-LLM matcher for short, unambiguous single-verb voice commands.
     * Rejects utterances longer than 12 trimmed characters, compound conjunctions/action verbs,
     * and digit+quantifier expressions.
     */
    fun matchFastVerb(utterance: String): FastVerbKind? {
        val trimmed = utterance.trim()
        if (trimmed.isEmpty() || trimmed.length > 12) return null
        if (FAST_VERB_COMPOUND_GUARD.containsMatchIn(trimmed)) return null

        val normalized = trimmed
            .replace(Regex("""[。！？.!?，,；;]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .lowercase()
        if (normalized.isEmpty()) return null

        return when (normalized) {
            "向下滑", "往下滑", "下滑", "scroll down" -> FastVerbKind.SCROLL_DOWN
            "向上滑", "往上滑", "上滑", "scroll up" -> FastVerbKind.SCROLL_UP
            "向左滑", "往左滑", "左滑", "swipe left" -> FastVerbKind.SWIPE_LEFT
            "向右滑", "往右滑", "右滑", "swipe right" -> FastVerbKind.SWIPE_RIGHT
            "返回", "后退", "上一页", "go back", "back" -> FastVerbKind.GO_BACK
            "回桌面", "回到桌面", "返回桌面", "go home" -> FastVerbKind.GO_HOME
            "暂停", "先暂停", "pause" -> FastVerbKind.PAUSE_AGENT
            "停止", "别动", "停下", "取消任务", "stop" -> FastVerbKind.STOP_AGENT
            else -> null
        }
    }

    /**
     * Deterministic 0-LLM (< 20ms) everyday OS shortcut matcher (Sora v7.6.0, absorbed from
     * QwenDive's client/local_shortcuts.py). Rejects compound multi-step utterances so they
     * are routed to the AI Agent.
     */
    fun routeSystemShortcut(rawInput: String): SystemShortcutKind? {
        val text = stripGreeting(rawInput)
        if (text.isEmpty()) return null
        if (COMPOUND_CONNECTOR_REGEX.containsMatchIn(text)) return null

        val normalized = text.replace(Regex("""\s+"""), " ").trim().lowercase()
        return when (normalized) {
            "音量大一点", "调大音量", "声音大一点", "加大音量",
            "volume up", "louder" -> SystemShortcutKind.VOLUME_UP

            "音量小一点", "调小音量", "声音小一点", "减小音量",
            "volume down", "quieter" -> SystemShortcutKind.VOLUME_DOWN

            "静音", "关掉声音", "关闭声音",
            "mute" -> SystemShortcutKind.VOLUME_MUTE

            "暂停播放", "继续播放", "播放暂停",
            "play pause", "pause music", "resume music" -> SystemShortcutKind.MEDIA_PLAY_PAUSE

            "下一首", "切歌",
            "next song", "next track" -> SystemShortcutKind.MEDIA_NEXT

            "上一首",
            "previous song", "prev track" -> SystemShortcutKind.MEDIA_PREV

            "截个屏", "截一下屏", "截屏", "截图",
            "take screenshot", "screenshot" -> SystemShortcutKind.TAKE_SCREENSHOT

            "打开控制中心", "下拉控制中心", "快捷设置",
            "quick settings" -> SystemShortcutKind.OPEN_QUICK_SETTINGS

            "打开通知栏", "下拉通知栏", "看下通知",
            "open notifications" -> SystemShortcutKind.OPEN_NOTIFICATIONS

            else -> null
        }
    }

    companion object {
        private val FAST_VERB_COMPOUND_GUARD = Regex(
            """(并|然后|再|打开|搜索|点赞|\d+\s*[个次下条页步])"""
        )
        private val COMPOUND_CONNECTOR_REGEX = Regex(
            """(然后|并且|再去|，|；|,|;|\band\s+|\bthen\s+)""",
            RegexOption.IGNORE_CASE
        )
    }
}
