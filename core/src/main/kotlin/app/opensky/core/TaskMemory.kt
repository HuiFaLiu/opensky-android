package app.opensky.core

/**
 * Compact cross-app working memory & progress tracker (v2.3.0 low-token edition).
 * Keeps essential cross-app facts and recent step outcomes while bounding prompt overhead.
 */
class TaskMemory(private val maxLedgerSize: Int = 8) {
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
        val clean = note?.trim().orEmpty()
        if (clean.isEmpty()) return
        if (notes.none { it.equals(clean, ignoreCase = true) }) {
            notes.add(clean.take(180))
            while (notes.size > 6) notes.removeAt(0)
        }
    }

    fun updatePlanStatus(status: String?) {
        val clean = status?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            currentPlanStatus = clean.take(100)
        }
    }

    fun recordTurn(turn: Int, summary: String, foregroundPkg: String = "") {
        val pkgTag = foregroundPkg.substringAfterLast('.').take(12).takeIf { it.isNotBlank() }?.let { "[$it]" } ?: ""
        ledger.add("T$turn$pkgTag:${summary.take(60)}")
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
}
