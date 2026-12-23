package app.opensky.core

/**
 * Compact cross-app working memory & progress tracker (v2.6.0 structured upsert edition).
 * - Supports key=value in-place upsert so updated metrics overwrite stale values without bloating slots.
 * - Protects critical user clarification slots (`user_reply=`) from FIFO eviction in long-horizon tasks.
 */
class TaskMemory(private val maxLedgerSize: Int = 8, private val maxNotes: Int = 6) {
    private val notes = mutableListOf<String>()
    private val ledger = mutableListOf<String>()
    var currentPlanStatus: String = ""
        private set

    fun reset() {
        notes.clear()
        ledger.clear()
        currentPlanStatus = ""
    }

    fun addNote(note: String?) {
        val clean = note?.trim().orEmpty().take(180)
        if (clean.isEmpty()) return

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
        note.startsWith("user_reply=", ignoreCase = true) || isProtectedPref(note)

    fun updatePlanStatus(status: String?) {
        val clean = status?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            currentPlanStatus = clean.take(100)
        }
    }

    fun recordTurn(turn: Int, summary: String, foregroundPkg: String = "") {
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
        if (notes.isNotEmpty()) {
            sb.append("Mem:\n")
            notes.forEachIndexed { i, n ->
                sb.append("M${i + 1}:").append(n).append("\n")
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
        private val KV_REGEX = Regex("""^([A-Za-z0-9_\u4e00-\u9fa5]{1,24})\s*=\s*(.+)$""")
    }
}
