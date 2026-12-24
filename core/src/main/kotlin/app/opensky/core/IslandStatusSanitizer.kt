package app.opensky.core

/**
 * Converts internal agent thoughts, raw SSE stream deltas, and verbose step descriptions
 * into concise, polished Chinese Live Activity copy suitable for the Dynamic Island pill.
 */
object IslandStatusSanitizer {

    const val DEFAULT_MAX_CHARS = 12
    private const val FALLBACK_WORKING = "思考中…"
    private const val FALLBACK_IDLE = "Sora"

    private val redundantPrefixes = listOf(
        Regex("""^第\s*\d+\s*/\s*\d+\s*步\s*[·:：\-]?\s*"""),
        Regex("""^批量\s*\d+\s*/\s*\d+\s*[·:：\-]?\s*"""),
        Regex("""^(?:Goal|Thought|Plan|Action|Step|Task|Reason|Debug|Note)\s*[:：]\s*""", RegexOption.IGNORE_CASE),
        Regex("""^(?:当前屏幕显示(?:的是|为)?|目前(?:页面|屏幕)(?:显示|是)?)\s*"""),
        Regex("""^执行中\s*[:：]\s*""")
    )

    private val turnTokenRegex = Regex("""\b[Tt]\d+\b""")
    private val rawQuoteRegex = Regex("""["'“”‘’「」『』`]+""")
    private val bracketDebugRegex = Regex("""\[[^\]]{0,24}\]""")
    private val multiSpaceRegex = Regex("""\s+""")
    private val cjkRegex = Regex("""[\u4e00-\u9fff]""")
    private val englishNoiseWordRegex = Regex(
        """(?<![A-Za-z])(?:tab|button|btn|input|field|icon|screen|page|view|click|tap|swipe|scroll|recall|previous|checking|check|wait|loading|retry|error|debug|null|none|true|false)(?![A-Za-z])""",
        RegexOption.IGNORE_CASE
    )

    fun sanitize(
        raw: String?,
        isWorking: Boolean = true,
        maxChars: Int = DEFAULT_MAX_CHARS
    ): String {
        val fallback = if (isWorking) FALLBACK_WORKING else FALLBACK_IDLE
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback

        // Preserve short brand/status literals directly
        if (trimmed.equals("Sora", ignoreCase = true)) return "Sora"

        // 1. Semantic fast-path mapping for known internal / English thought patterns
        mapSemanticIntent(trimmed)?.let { return clamp(it, maxChars) }

        // 2. Strip prefixes, debug turn markers (T9), quotes, and bracket tags
        var text = trimmed
            .replace("\r", " ")
            .replace("\n", " ")
        repeat(2) {
            for (regex in redundantPrefixes) {
                text = text.replace(regex, "")
            }
        }
        text = text
            .replace(bracketDebugRegex, " ")
            .replace(turnTokenRegex, "")
            .replace(rawQuoteRegex, "")
            .replace(englishNoiseWordRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()
            .trim('·', '：', ':', '-', '—', ',', '，', '.', '。', '…')

        // 3. If no Chinese characters remain (pure English model thought), fall back safely
        if (text.isEmpty() || !cjkRegex.containsMatchIn(text)) {
            return fallback
        }

        return clamp(text, maxChars)
    }

    private fun mapSemanticIntent(text: String): String? {
        val lower = text.lowercase()
        return when {
            lower.contains("recall") || text.contains("回溯") || text.contains("回看") || text.contains("回顾") ->
                "回顾上一步"
            lower.contains("take_screenshot") || lower.contains("screenshot") || text.contains("截屏") ||
                (text.contains("截图") && !text.contains("放入") && !text.contains("新建")) ->
                "截图中…"
            lower.contains("open browser") || (text.contains("打开") && text.contains("浏览器")) ->
                "正在打开浏览器"
            text.contains("打开") && text.contains("设置") ->
                "正在打开设置"
            text.contains("点击") && text.contains("发送") ->
                "点击发送"
            text.contains("搜索框") && (text.contains("输入") || text.contains("填入")) ->
                "输入搜索内容"
            text.contains("重新点击") && text.contains("输入") ->
                "重新输入内容"
            text.contains("总结") && (text.contains("结果") || text.contains("完成") || text.contains("回答")) ->
                "总结结果"
            text.contains("感知屏幕") ->
                "观察屏幕中…"
            else -> null
        }
    }

    private fun clamp(text: String, maxChars: Int): String {
        val limit = maxChars.coerceAtLeast(4)
        if (text.length <= limit) return text
        return text.take(limit - 1).trimEnd('·', '：', ':', ' ', '-', '—') + "…"
    }
}
