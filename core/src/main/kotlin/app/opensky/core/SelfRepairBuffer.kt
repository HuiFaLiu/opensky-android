package app.opensky.core

/**
 * Pre-commit utterance cleaner and self-repair resolver (v4.6.0).
 *
 * Resolves single and chained Mandarin self-repairs before committing an utterance
 * to intent routing or execution:
 *  - Full-clause replacement: "打开抖音不对打开小红书" -> "打开小红书"
 *  - Slot/object replacement: "帮我点热拿铁不对换成冰美式" -> "帮我点冰美式"
 *  - Chained slot repair: "定明天7点，不对8点，还是7点半吧" -> "定明天7点半"
 *  - Destructive-verb detection: marks `requiresConfirmation = true`.
 */
class SelfRepairBuffer {

    data class RepairResult(
        val resolvedText: String,
        val rawText: String,
        val repairApplied: Boolean,
        val requiresConfirmation: Boolean,
        val detectedDestructiveVerbs: List<String> = emptyList(),
        val appliedMarkers: List<String> = emptyList()
    )

    private val buffer = StringBuilder()

    fun update(partialText: String) {
        buffer.clear()
        buffer.append(partialText)
    }

    fun append(chunk: String) {
        buffer.append(chunk)
    }

    fun raw(): String = buffer.toString()

    fun resolve(): RepairResult = resolve(buffer.toString())

    fun clear() {
        buffer.clear()
    }

    companion object {
        private val destructiveVerbs = listOf(
            "删除", "清空", "支付", "转账", "付款", "发送", "下单"
        )

        /** Ordered repair markers (longer first to avoid partial splitting). */
        private val repairMarkerPattern = Regex(
            """[，,、；;\s]*(?:不对换成|不对改成|不是换成|不是改成|不对|不是|错了|换成|改成|重说|还是|算了)[，,、；;\s]*"""
        )

        /** Action prefixes preserved when the repair tail replaces only the object/slot. */
        private val actionPrefixes = listOf(
            "帮我点一杯", "帮我打开", "帮我查一下", "帮我买", "帮我定", "帮我订", "帮我点", "帮我发", "帮我",
            "给我点一杯", "给我打开", "给我点", "给我买", "给我定",
            "请打开", "打开", "启动", "进入", "切换到",
            "点一杯", "点", "查一下", "查询", "搜索", "搜一下",
            "定", "订", "买", "去", "发微信给", "发给", "发微信"
        ).sortedByDescending { it.length }

        /** Full-clause starters indicating the repair replaces the entire preceding clause. */
        private val fullClauseStarters = listOf(
            "帮我", "给我", "请", "打开", "启动", "进入", "切换到", "关闭", "关掉",
            "查一下", "查询", "搜索", "搜一下", "点一杯", "点", "定", "订",
            "发微信", "发消息", "发给", "发", "去", "买", "设置", "导航到", "播放", "拨打"
        ).sortedByDescending { it.length }

        /** Matches trailing Chinese time/number slot expressions such as "7点", "8点半", "下午3点20分". */
        private val trailingTimeSlotRegex = Regex(
            """([0-9零一二两三四五六七八九十]+点(?:半|[0-9零一二三四五六七八九十]+分?)?)$"""
        )

        private val trailingParticles = charArrayOf('吧', '呀', '啊', '呢', '啦', '哦', '嘛')
        private val trimPunctuation = charArrayOf(' ', '\t', '\n', '\r', '，', ',', '。', '.', '、', '；', ';', '！', '!', '？', '?')

        fun resolve(rawText: String): RepairResult {
            val cleanedRaw = rawText.trim()
            if (cleanedRaw.isEmpty()) {
                return RepairResult(
                    resolvedText = "",
                    rawText = rawText,
                    repairApplied = false,
                    requiresConfirmation = false
                )
            }

            val matches = repairMarkerPattern.findAll(cleanedRaw).toList()
            if (matches.isEmpty()) {
                val danger = detectDestructiveVerbs(cleanedRaw)
                return RepairResult(
                    resolvedText = cleanedRaw,
                    rawText = rawText,
                    repairApplied = false,
                    requiresConfirmation = danger.isNotEmpty(),
                    detectedDestructiveVerbs = danger
                )
            }

            val appliedMarkers = mutableListOf<String>()
            var current = cleanSegment(cleanedRaw.substring(0, matches.first().range.first))

            for (i in matches.indices) {
                val match = matches[i]
                val marker = match.value.trim(*trimPunctuation)
                val nextStart = match.range.last + 1
                val nextEnd = if (i + 1 < matches.size) matches[i + 1].range.first else cleanedRaw.length
                val nextRaw = cleanedRaw.substring(nextStart, nextEnd)
                val next = cleanSegment(nextRaw)

                if (marker == "算了") {
                    appliedMarkers.add(marker)
                    current = next
                    continue
                }

                if (next.isEmpty()) {
                    // Trailing repair marker with no replacement spoken yet; keep track of marker
                    appliedMarkers.add(marker)
                    continue
                }

                appliedMarkers.add(marker)
                current = mergeRepair(current, marker, next)
            }

            val resolved = current.trim(*trimPunctuation)
            val danger = detectDestructiveVerbs(resolved)
            return RepairResult(
                resolvedText = resolved,
                rawText = rawText,
                repairApplied = appliedMarkers.isNotEmpty() && resolved != cleanedRaw,
                requiresConfirmation = danger.isNotEmpty(),
                detectedDestructiveVerbs = danger,
                appliedMarkers = appliedMarkers
            )
        }

        fun detectDestructiveVerbs(text: String): List<String> {
            return destructiveVerbs.filter { text.contains(it) }
        }

        private fun cleanSegment(segment: String): String {
            return segment.trim(*trimPunctuation).trimEnd(*trailingParticles).trim(*trimPunctuation)
        }

        private fun mergeRepair(previous: String, marker: String, replacement: String): String {
            if (previous.isEmpty() || marker == "重说") {
                return replacement
            }

            // If replacement starts with a full verb/action clause, replace the whole clause
            if (startsWithFullClause(replacement)) {
                return replacement
            }

            // Time-slot repair: e.g. "定明天7点" + "8点" -> "定明天8点", then "7点半" -> "定明天7点半"
            val prevTime = trailingTimeSlotRegex.find(previous)
            val replTime = trailingTimeSlotRegex.find(replacement)
            if (prevTime != null && replTime != null && replTime.range.first == 0) {
                return previous.substring(0, prevTime.range.first) + replacement
            }

            // Action prefix + object replacement: e.g. "帮我点热拿铁" + "换成" + "冰美式" -> "帮我点冰美式"
            val prefix = actionPrefixes.firstOrNull { previous.startsWith(it) && previous.length > it.length }
            if (prefix != null) {
                return prefix + replacement
            }

            return replacement
        }

        private fun startsWithFullClause(text: String): Boolean {
            return fullClauseStarters.any { starter ->
                text.startsWith(starter) && text.length > starter.length
            }
        }
    }
}
