package app.opensky.core

/**
 * Lightweight on-device visual ring buffer inspired by MiniSkydive's Computer Memory & SkyDive-Arena.
 *
 * - Retains the last [maxFrames] screen snapshots (metadata + visualCue + optional thumbnail base64)
 *   at 0 prompt token cost during routine turns.
 * - On-demand rewind via [recallByTurn], [recallByQuery], or [recallRecentTimeline] lets the agent
 *   recover historical visual states across apps or dynamic multi-frame sequences without guessing.
 */
data class VisualFrameRecord(
    val turn: Int,
    val packageName: String,
    val timestampMs: Long,
    val frameHash: Long,
    val uiFingerprint: Long,
    val actionSummary: String,
    val visualCue: String,
    val thumbnailBase64: String? = null
)

class VisualMemoryBuffer(
    private val maxFrames: Int = 8
) {
    private val ring = ArrayDeque<VisualFrameRecord>()

    val size: Int get() = ring.size

    fun reset() {
        ring.clear()
    }

    fun record(frame: VisualFrameRecord) {
        // Avoid duplicating identical turn records; replace if same turn
        val idx = ring.indexOfFirst { it.turn == frame.turn }
        if (idx >= 0) {
            ring[idx] = frame
        } else {
            ring.addLast(frame)
            while (ring.size > maxFrames) {
                ring.removeFirst()
            }
        }
    }

    fun recallByTurn(turn: Int): VisualFrameRecord? =
        ring.lastOrNull { it.turn == turn }

    fun recallByQuery(query: String, limit: Int = 3): List<VisualFrameRecord> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return ring.takeLast(limit)
        val matched = ring.filter { rec ->
            rec.visualCue.lowercase().contains(q) ||
                rec.actionSummary.lowercase().contains(q) ||
                rec.packageName.lowercase().contains(q)
        }
        return (if (matched.isNotEmpty()) matched else ring.toList()).takeLast(limit)
    }

    fun recallRecentTimeline(limit: Int = maxFrames): List<VisualFrameRecord> =
        ring.takeLast(limit)

    fun formatRecallContext(records: List<VisualFrameRecord>): String {
        if (records.isEmpty()) return "RECALL_SCREEN: no historical frames available."
        return buildString {
            append("RECALLED_FRAMES(").append(records.size).append("):\n")
            records.forEach { r ->
                append("T").append(r.turn)
                    .append("[").append(r.packageName.substringAfterLast('.')).append("] ")
                    .append(r.visualCue.take(120))
                if (r.actionSummary.isNotBlank()) {
                    append(" | act=").append(r.actionSummary.take(48))
                }
                append("\n")
            }
        }.trim()
    }
}
