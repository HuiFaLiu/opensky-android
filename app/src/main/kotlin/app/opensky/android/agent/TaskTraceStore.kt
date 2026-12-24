package app.opensky.android.agent

import org.json.JSONObject
import java.io.File

/**
 * Disk-backed ring-buffer store for task execution trajectories (`filesDir/task_traces/`).
 * Enforces both session-count and total-byte ceilings with atomic temp-file writes.
 */
class TaskTraceStore(
    private val dir: File,
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES
) {
    companion object {
        const val MAX_SESSIONS = 30
        const val MAX_TOTAL_BYTES = 8L * 1024L * 1024L
        private const val FILE_PREFIX = "trace_"
        private const val FILE_SUFFIX = ".json"
    }

    @Synchronized
    fun saveSession(session: TaskTraceSession): File? {
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            val safeId = session.sessionId.replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifBlank {
                "s_${session.startedAtMs}"
            }
            val target = File(dir, "$FILE_PREFIX$safeId$FILE_SUFFIX")
            val tmp = File(dir, "$FILE_PREFIX$safeId.tmp")
            tmp.writeText(session.toJson().toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
            pruneIfNeeded()
            target
        }.getOrNull()
    }

    @Synchronized
    fun listSessionFiles(): List<File> {
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f ->
            f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX)
        }?.sortedByDescending { it.lastModified() }.orEmpty()
    }

    @Synchronized
    fun loadRecentSessions(limit: Int = maxSessions): List<TaskTraceSession> {
        return listSessionFiles()
            .take(limit.coerceAtLeast(1))
            .mapNotNull { file ->
                runCatching {
                    TaskTraceSession.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
                }.getOrNull()
            }
            .sortedByDescending { it.startedAtMs }
    }

    @Synchronized
    fun loadLatestSession(): TaskTraceSession? = loadRecentSessions(limit = 1).firstOrNull()

    @Synchronized
    fun listSummaries(limit: Int = maxSessions): List<TaskTraceSummary> =
        loadRecentSessions(limit).map { it.toSummary() }

    @Synchronized
    fun stats(): TraceStoreStats {
        val files = listSessionFiles()
        if (files.isEmpty()) return TraceStoreStats()
        val totalBytes = files.sumOf { it.length() }
        val sessions = loadRecentSessions(limit = maxSessions)
        val totalAnomalies = sessions.sumOf { it.anomalies.size }
        val latest = sessions.firstOrNull()
        return TraceStoreStats(
            sessionCount = sessions.size,
            totalAnomalies = totalAnomalies,
            totalBytes = totalBytes,
            latestGoal = latest?.goal.orEmpty(),
            latestOutcome = latest?.outcome.orEmpty(),
            latestTurns = latest?.turns?.size ?: 0,
            latestAnomalies = latest?.anomalies?.size ?: 0
        )
    }

    @Synchronized
    fun clearAll() {
        listSessionFiles().forEach { runCatching { it.delete() } }
    }

    private fun pruneIfNeeded() {
        val files = listSessionFiles().toMutableList()
        // Remove excess sessions beyond maxSessions (oldest first)
        while (files.size > maxSessions) {
            val oldest = files.removeAt(files.lastIndex)
            runCatching { oldest.delete() }
        }
        // Remove oldest sessions if total size exceeds maxTotalBytes
        var total = files.sumOf { it.length() }
        while (total > maxTotalBytes && files.size > 1) {
            val oldest = files.removeAt(files.lastIndex)
            total -= oldest.length()
            runCatching { oldest.delete() }
        }
    }
}
