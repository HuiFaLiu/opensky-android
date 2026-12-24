package app.opensky.core

data class ExtractedPreference(
    val predicate: String,
    val objectValue: String,
    val kind: FactKind,
    val source: MemorySource,
    val rawText: String
)

object PreferenceExtractor {

    private val DURABLE_CUES_CN = listOf(
        "记住",
        "以后都",
        "以后",
        "下次都",
        "别再",
        "不要再",
        "从今天起",
        "永远",
        "默认"
    )

    private val DURABLE_CUES_EN = listOf(
        "remember",
        "from now on",
        "always",
        "never again"
    )

    private val COFFEE_KEYWORDS = listOf(
        "美式", "拿铁", "咖啡", "瑞幸", "星巴克", "卡布奇诺", "摩卡", "澳白",
        "coffee", "latte", "americano", "espresso", "cappuccino"
    )

    private val ICE_KEYWORDS = listOf(
        "少冰", "去冰", "正常冰", "热饮", "多冰", "常温", "冰的", "热的"
    )

    private val SUGAR_KEYWORDS = listOf(
        "半糖", "无糖", "少糖", "微糖", "全糖", "三分糖", "五分糖", "七分糖", "不加糖"
    )

    private val DIETARY_KEYWORDS = listOf(
        "不吃辣", "不要葱", "不要香菜", "不吃", "过敏", "忌口",
        "allergic", "no spicy", "no cilantro", "no onion"
    )

    private val APP_BAN_KEYWORDS = listOf(
        "别再打开", "不要再打开", "屏蔽", "never open", "don't open", "block app"
    )

    private val ALIAS_CUES = listOf(
        "叫我", "称呼我", "call me"
    )

    private val HOME_ADDRESS_CUES = listOf(
        "我家在", "家住", "我住在", "my home is", "home address is", "home address:"
    )

    private val WORK_ADDRESS_CUES = listOf(
        "我公司在", "公司在", "办公地址是", "办公地址:", "my office is", "work address is", "work address:"
    )

    private val LEADING_CUE_STRIP_REGEX = Regex(
        "^(?:请|帮我)?(?:记住|以后都|以后|下次都|从今天起|永远|默认)[，,：:\\s]*|" +
            "^(?:please\\s+)?(?:remember(?:\\s+that)?|from\\s+now\\s+on|always|never\\s+again)[,:\\s]+",
        RegexOption.IGNORE_CASE
    )

    private val TRAILING_PUNCT_REGEX = Regex("[。！!?.，,；;]+$")

    private val APP_BAN_EXTRACT_REGEX = Regex(
        "(?:别再打开|不要再打开|屏蔽|never\\s+open|don'?t\\s+open|block\\s+app)\\s*(.+)",
        RegexOption.IGNORE_CASE
    )

    private val ALIAS_EXTRACT_REGEX = Regex(
        "(?:叫我|称呼我|call\\s+me)\\s*(.+)",
        RegexOption.IGNORE_CASE
    )

    private val HOME_EXTRACT_REGEX = Regex(
        "(?:我家在|家住|我住在|my\\s+home\\s+is|home\\s+address\\s*(?:is|:))\\s*(.+)",
        RegexOption.IGNORE_CASE
    )

    private val WORK_EXTRACT_REGEX = Regex(
        "(?:我公司在|公司在|办公地址(?:是|:)|my\\s+office\\s+is|work\\s+address\\s*(?:is|:))\\s*(.+)",
        RegexOption.IGNORE_CASE
    )

    fun extractFromUserUtterance(
        utterance: String,
        source: MemorySource = MemorySource.USER_EXPLICIT
    ): List<ExtractedPreference> {
        val raw = utterance.trim()
        if (raw.isEmpty()) return emptyList()

        if (!hasDurableCue(raw)) return emptyList()

        val lower = raw.lowercase()

        // 1. App ban cues -> app.ban (CONSTRAINT)
        if (APP_BAN_KEYWORDS.any { it in lower }) {
            val target = APP_BAN_EXTRACT_REGEX.find(raw)
                ?.groupValues?.getOrNull(1)
                ?.let(::cleanValue)
                .orEmpty()
            if (target.isEmpty()) return emptyList()
            return listOf(
                ExtractedPreference(
                    predicate = "app.ban",
                    objectValue = target,
                    kind = FactKind.CONSTRAINT,
                    source = source,
                    rawText = raw
                )
            )
        }

        // 2. Alias cues -> user.alias (ALIAS)
        if (ALIAS_CUES.any { it in lower }) {
            val alias = ALIAS_EXTRACT_REGEX.find(raw)
                ?.groupValues?.getOrNull(1)
                ?.let(::cleanValue)
                .orEmpty()
            if (alias.isEmpty()) return emptyList()
            return listOf(
                ExtractedPreference(
                    predicate = "user.alias",
                    objectValue = alias,
                    kind = FactKind.ALIAS,
                    source = source,
                    rawText = raw
                )
            )
        }

        // 3. Home / work address cues -> address.home / address.work (FACT)
        if (HOME_ADDRESS_CUES.any { it in lower }) {
            val addr = HOME_EXTRACT_REGEX.find(raw)
                ?.groupValues?.getOrNull(1)
                ?.let(::cleanValue)
                .orEmpty()
            if (addr.isEmpty()) return emptyList()
            return listOf(
                ExtractedPreference(
                    predicate = "address.home",
                    objectValue = addr,
                    kind = FactKind.FACT,
                    source = source,
                    rawText = raw
                )
            )
        }

        if (WORK_ADDRESS_CUES.any { it in lower }) {
            val addr = WORK_EXTRACT_REGEX.find(raw)
                ?.groupValues?.getOrNull(1)
                ?.let(::cleanValue)
                .orEmpty()
            if (addr.isEmpty()) return emptyList()
            return listOf(
                ExtractedPreference(
                    predicate = "address.work",
                    objectValue = addr,
                    kind = FactKind.FACT,
                    source = source,
                    rawText = raw
                )
            )
        }

        val cleaned = stripLeadingCue(raw)
        if (cleaned.isEmpty()) return emptyList()

        // 4. Dietary / allergy cues -> food.restriction (CONSTRAINT)
        if (DIETARY_KEYWORDS.any { it in lower }) {
            return listOf(
                ExtractedPreference(
                    predicate = "food.restriction",
                    objectValue = cleaned,
                    kind = FactKind.CONSTRAINT,
                    source = source,
                    rawText = raw
                )
            )
        }

        // 5. Coffee / drink ice / sugar cues -> coffee.preference | drink.ice | drink.sugar
        val hasCoffee = COFFEE_KEYWORDS.any { it in lower }
        val hasIce = ICE_KEYWORDS.any { it in raw }
        val hasSugar = SUGAR_KEYWORDS.any { it in raw }
        if (hasCoffee || hasIce || hasSugar) {
            val predicate = when {
                hasCoffee -> "coffee.preference"
                hasIce && !hasSugar -> "drink.ice"
                hasSugar && !hasIce -> "drink.sugar"
                else -> "coffee.preference"
            }
            return listOf(
                ExtractedPreference(
                    predicate = predicate,
                    objectValue = cleaned,
                    kind = FactKind.PREFERENCE,
                    source = source,
                    rawText = raw
                )
            )
        }

        // 6. Generic durable cue -> user.note (PREFERENCE)
        return listOf(
            ExtractedPreference(
                predicate = "user.note",
                objectValue = cleaned,
                kind = FactKind.PREFERENCE,
                source = source,
                rawText = raw
            )
        )
    }

    private fun hasDurableCue(text: String): Boolean {
        if (DURABLE_CUES_CN.any { it in text }) return true
        val lower = text.lowercase()
        return DURABLE_CUES_EN.any { cue ->
            Regex("\\b${Regex.escape(cue)}\\b").containsMatchIn(lower)
        }
    }

    private fun stripLeadingCue(text: String): String {
        var result = text.trim()
        // Strip up to two chained cues like "记住以后都..."
        repeat(2) {
            val next = result.replaceFirst(LEADING_CUE_STRIP_REGEX, "").trim()
            if (next == result) return cleanValue(result)
            result = next
        }
        return cleanValue(result)
    }

    private fun cleanValue(text: String): String {
        return text.trim().replace(TRAILING_PUNCT_REGEX, "").trim()
    }
}
