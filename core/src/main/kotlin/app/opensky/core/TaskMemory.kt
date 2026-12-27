package app.opensky.core

data class CapturedFact(
    val key: String,
    val value: String,
    val sourcePkg: String = "",
    val turn: Int = 0
)

/**
 * Compact cross-app working memory & progress tracker (v3.12.0 active-capture edition).
 * - Supports key=value in-place upsert so updated metrics overwrite stale values without bloating slots.
 * - Protects critical slots (`user_reply=`, `calc=`, `result=`, `copied=`, `answer=`, `user_pref=`) from FIFO eviction.
 * - Tracks `visitedPackages` and structured `capturedFacts` automatically across app transitions so
 *   CompletionGuard and the VLM never lose cross-app context (e.g. Calculator -> Notes).
 */
class TaskMemory(private val maxLedgerSize: Int = 8, private val maxNotes: Int = 8) {
    private val notes = mutableListOf<String>()
    private val ledger = mutableListOf<String>()
    private val visitedPackages = LinkedHashSet<String>()
    private val capturedFacts = LinkedHashMap<String, CapturedFact>()
    var currentPlanStatus: String = ""
        private set
    var screenshotTaken: Boolean = false
        private set
    var goalTargetCount: Int = 0
    var completedTargetCount: Int = 0
    var targetActionVerb: String = ""

    fun markScreenshotTaken() {
        screenshotTaken = true
    }

    fun reset() {
        notes.clear()
        ledger.clear()
        visitedPackages.clear()
        capturedFacts.clear()
        currentPlanStatus = ""
        screenshotTaken = false
        goalTargetCount = 0
        completedTargetCount = 0
        targetActionVerb = ""
    }

    fun initTargetCountFromGoal(goal: String) {
        goalTargetCount = 0
        completedTargetCount = 0
        targetActionVerb = ""
        val clean = goal.trim()
        if (clean.isEmpty()) return
        for ((verb, regex) in TARGET_COUNT_PATTERNS) {
            val match = regex.find(clean) ?: continue
            val rawCount = match.groupValues.getOrNull(1)?.toIntOrNull() ?: continue
            if (rawCount < 2) continue
            goalTargetCount = rawCount.coerceIn(2, 50)
            completedTargetCount = 0
            targetActionVerb = verb
            return
        }
    }

    fun recordTargetHit(itemHint: String = ""): Boolean {
        if (goalTargetCount <= 0) return false
        completedTargetCount++
        val verbSuffix = if (targetActionVerb.isNotBlank()) " $targetActionVerb" else ""
        val hintSuffix = if (itemHint.isNotBlank()) " ($itemHint)" else ""
        addNote("计数进度: $completedTargetCount/$goalTargetCount$verbSuffix$hintSuffix")
        return true
    }

    fun formatTargetProgressShort(): String =
        if (goalTargetCount > 0) "$completedTargetCount/$goalTargetCount" else ""

    fun recordVisitedPackage(pkg: String?) {
        val clean = pkg?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            visitedPackages.remove(clean)
            visitedPackages.add(clean)
            while (visitedPackages.size > MAX_VISITED_PACKAGES) {
                val oldest = visitedPackages.firstOrNull() ?: break
                visitedPackages.remove(oldest)
            }
        }
    }

    fun visitedPackages(): Set<String> = visitedPackages.toSet()

    fun captureFact(key: String, value: String, sourcePkg: String = "", turn: Int = 0) {
        val k = key.trim().take(32)
        val v = value.trim().take(120)
        if (k.isEmpty() || v.isEmpty()) return
        capturedFacts.remove(k)
        capturedFacts[k] = CapturedFact(key = k, value = v, sourcePkg = sourcePkg, turn = turn)
        while (capturedFacts.size > maxNotes) {
            val oldest = capturedFacts.keys.firstOrNull { !isProtectedFactKey(it) }
                ?: capturedFacts.keys.firstOrNull()
                ?: break
            capturedFacts.remove(oldest)
        }
        addNote("$k=$v")
    }

    fun capturedFacts(): Map<String, CapturedFact> = capturedFacts.toMap()

    /**
     * Automatically extracts and protects numeric calculation output when the agent is in a calculator app.
     */
    fun autoCaptureCalculatorResult(visibleText: String, pkg: String, turn: Int): String? {
        val lowerPkg = pkg.lowercase()
        if (!lowerPkg.contains("calc")) return null
        val clean = visibleText.trim()
        if (clean.isEmpty()) return null
        // Prefer an explicit "= 4,608" result, otherwise the last standalone multi-digit number in display text
        val eqMatch = CALC_EQUALS_REGEX.findAll(clean).lastOrNull()?.groupValues?.getOrNull(1)?.trim()
        val candidate = eqMatch ?: CALC_NUMBER_REGEX.findAll(clean).lastOrNull()?.value?.trim()
        if (candidate.isNullOrBlank()) return null
        captureFact("calc", candidate, sourcePkg = pkg, turn = turn)
        return candidate
    }

    /**
     * Automatically snapshots a concise snippet when leaving a non-launcher source app so cross-app tasks
     * retain extracted facts even if the model forgot to emit an explicit `note` field.
     */
    fun autoCapturePackageTransition(fromPkg: String, visibleText: String, turn: Int) {
        val cleanPkg = fromPkg.trim()
        if (cleanPkg.isEmpty()) return
        val lower = cleanPkg.lowercase()
        if (lower.contains("launcher") || lower.contains("miui.home") || lower.contains("systemui")) return
        if (lower.contains("calc")) {
            autoCaptureCalculatorResult(visibleText, cleanPkg, turn)
            return
        }
        val normalized = visibleText.trim().replace(Regex("\\s+"), " ")
        if (normalized.length < 4) return
        val extractedTokens = STRUCTURED_FACT_REGEX.findAll(normalized)
            .map { it.value.trim() }
            .distinct()
            .take(5)
            .toList()
        val compact = when {
            normalized.length <= 96 -> normalized
            extractedTokens.isNotEmpty() -> extractedTokens.joinToString(", ").take(120)
            else -> normalized.take(96)
        }
        val pkgParts = cleanPkg.split('.').filter { it.isNotBlank() }
        val genericTail = setOf("app", "android", "mobile", "client", "main", "lite", "hd", "pro")
        val rawShort = when {
            pkgParts.size >= 2 && pkgParts.last().lowercase() in genericTail ->
                "${pkgParts[pkgParts.size - 2]}_${pkgParts.last()}"
            pkgParts.isNotEmpty() -> pkgParts.last()
            else -> cleanPkg
        }
        val shortPkg = rawShort.replace(Regex("[^A-Za-z0-9_]"), "").take(22)
        if (shortPkg.isEmpty()) return
        val key = "from_$shortPkg"
        capturedFacts.remove(key)
        capturedFacts[key] = CapturedFact(
            key = key,
            value = "$UNTRUSTED_SCREEN_PREFIX$compact",
            sourcePkg = cleanPkg,
            turn = turn
        )
        while (capturedFacts.size > maxNotes) {
            val evictKey = capturedFacts.keys.firstOrNull { !isProtectedFactKey(it) }
                ?: capturedFacts.keys.firstOrNull()
                ?: break
            capturedFacts.remove(evictKey)
        }
    }

    fun addNote(note: String?) {
        val clean = note?.trim().orEmpty().take(180)
        if (clean.isEmpty()) return
        if (clean.startsWith("screenshot=", ignoreCase = true)) {
            screenshotTaken = true
        }

        val keyMatch = KV_REGEX.matchEntire(clean)
        if (keyMatch != null) {
            val key = keyMatch.groupValues[1].trim()
            val existingIdx = notes.indexOfFirst { existing ->
                val m = KV_REGEX.matchEntire(existing)
                m != null && m.groupValues[1].trim().equals(key, ignoreCase = true)
            }
            if (existingIdx >= 0) {
                notes.removeAt(existingIdx)
            }
            notes.add(clean)
        } else {
            val dupIdx = notes.indexOfFirst { it.equals(clean, ignoreCase = true) }
            if (dupIdx >= 0) return
            notes.add(clean)
        }

        while (notes.size > maxNotes) {
            val nonProtectedIdx = notes.indexOfFirst { !isProtectedNote(it) }
            val nonPrefIdx = notes.indexOfFirst { !isProtectedPref(it) }
            val evictIdx = when {
                nonProtectedIdx >= 0 -> nonProtectedIdx
                nonPrefIdx >= 0 -> nonPrefIdx
                else -> 0
            }
            notes.removeAt(evictIdx)
        }
    }

    private fun isProtectedPref(note: String): Boolean =
        note.startsWith("user_pref=", ignoreCase = true)

    private fun isProtectedNote(note: String): Boolean =
        note.startsWith("user_reply=", ignoreCase = true) ||
            note.startsWith("result=", ignoreCase = true) ||
            note.startsWith("calc=", ignoreCase = true) ||
            note.startsWith("copied=", ignoreCase = true) ||
            note.startsWith("answer=", ignoreCase = true) ||
            note.startsWith("screenshot=", ignoreCase = true) ||
            isProtectedPref(note)

    fun updatePlanStatus(status: String?) {
        val clean = status?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            currentPlanStatus = clean.take(100)
        }
    }

    fun recordTurn(turn: Int, summary: String, foregroundPkg: String = "") {
        recordVisitedPackage(foregroundPkg)
        val pkgTag = foregroundPkg.substringAfterLast('.').take(12).takeIf { it.isNotBlank() }?.let { "[$it]" } ?: ""
        ledger.add("T$turn$pkgTag:${summary.take(96)}")
        while (ledger.size > maxLedgerSize) ledger.removeAt(0)
    }

    fun allNotes(): List<String> = notes.toList()
    fun allLedger(): List<String> = ledger.toList()

    fun formatForPrompt(): String {
        val sb = StringBuilder()
        if (currentPlanStatus.isNotBlank()) {
            sb.append("Plan: ").append(currentPlanStatus).append("\n")
        }
        if (goalTargetCount > 0) {
            sb.append("计数进度: ").append(completedTargetCount).append("/").append(goalTargetCount).append("\n")
        }
        if (visitedPackages.isNotEmpty()) {
            val pkgs = visitedPackages.map { it.substringAfterLast('.').ifBlank { it } }.distinct().takeLast(6)
            sb.append("Visited: ").append(pkgs.joinToString("->")).append("\n")
        }
        if (notes.isNotEmpty()) {
            sb.append("Mem:\n")
            notes.forEachIndexed { i, n ->
                sb.append("M${i + 1}:").append(n).append("\n")
            }
        }
        val extraFacts = capturedFacts.values.filter { f ->
            notes.none { it.startsWith("${f.key}=", ignoreCase = true) }
        }
        if (extraFacts.isNotEmpty()) {
            sb.append("Facts:\n")
            extraFacts.takeLast(maxNotes).forEach { f ->
                if (f.value.startsWith(UNTRUSTED_SCREEN_PREFIX)) {
                    val body = f.value.removePrefix(UNTRUSTED_SCREEN_PREFIX)
                    sb.append("-").append(UNTRUSTED_SCREEN_PREFIX).append(f.key).append("=").append(body).append("\n")
                } else {
                    sb.append("-").append(f.key).append("=").append(f.value).append("\n")
                }
            }
        }
        if (ledger.isNotEmpty()) {
            sb.append("Log:\n")
            ledger.forEach { line ->
                sb.append("-").append(line).append("\n")
            }
        }
        return sb.toString().trim()
    }

    companion object {
        const val MAX_VISITED_PACKAGES = 32
        private val KV_REGEX = Regex("""^([A-Za-z0-9_.\-\u4e00-\u9fa5]{1,32})\s*=\s*(.+)$""")
        private val CALC_EQUALS_REGEX = Regex("""=\s*(-?\d[\d,]*(?:\.\d+)?)""")
        private val CALC_NUMBER_REGEX = Regex("""-?\d[\d,]*(?:\.\d+)?""")
        private val STRUCTURED_FACT_REGEX = Regex(
            """(?:[¥￥$]\s*\d+(?:[.,]\d+)?|\d+(?:[.,]\d+)?\s*(?:元|TB|GB|MB|Hz|GHz|mAh|%|℃|°C|W)|(?:Android|HyperOS|MIUI|OS)\s*\d+(?:\.\d+)*)""",
            RegexOption.IGNORE_CASE
        )
        private val TARGET_COUNT_PATTERNS = listOf(
            "点赞" to Regex("""点赞了?\s*(\d+)\s*个"""),
            "点赞" to Regex("""点\s*(\d+)\s*个赞"""),
            "收藏" to Regex("""收藏了?\s*(\d+)\s*个"""),
            "关注" to Regex("""关注了?\s*(\d+)\s*个"""),
            "评论" to Regex("""评论了?\s*(\d+)\s*个"""),
            "like" to Regex("""\blike\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        )

        const val UNTRUSTED_SCREEN_PREFIX = "[UNTRUSTED_SCREEN] "

        private fun isProtectedFactKey(k: String): Boolean {
            val lower = k.lowercase()
            return lower == "calc" || lower == "copied" || lower == "result" || lower == "answer" || lower == "screenshot" || lower == "user_pref" || lower.startsWith("from_")
        }
    }
}
