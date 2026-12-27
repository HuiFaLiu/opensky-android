package app.opensky.android.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thread-safe singleton recorder that captures every task session, per-turn perception/VLM/action
 * trace, and anomaly (loops, stalls, parse errors, timeouts, tap snap overrides, completion rejects),
 * flushing incrementally to [TaskTraceStore] so even sudden crashes or force-stops preserve traces.
 */
object TaskTraceRecorder {
    private val lock = Any()
    private val seq = AtomicInteger(0)
    @Volatile private var store: TaskTraceStore? = null
    private var activeSession: TaskTraceSession? = null
    private var activeTurn: TraceTurnRecord? = null

    private val _stats = MutableStateFlow(TraceStoreStats())
    val stats: StateFlow<TraceStoreStats> = _stats.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (store == null) {
                store = TaskTraceStore(File(context.applicationContext.filesDir, "task_traces"))
                refreshStatsLocked()
            }
        }
    }

    /** Test hook for JVM unit tests without Android Context. */
    internal fun initForTest(customStore: TaskTraceStore) {
        synchronized(lock) {
            store = customStore
            activeSession = null
            activeTurn = null
            refreshStatsLocked()
        }
    }

    internal fun currentStore(): TaskTraceStore? = store

    fun startSession(goal: String, modelName: String = "", backend: String = "") {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val id = "${now}_${seq.incrementAndGet()}"
            activeSession = TaskTraceSession(
                sessionId = id,
                startedAtMs = now,
                goal = TaskTraceRedactor.redact(goal, maxLen = 240),
                modelName = TaskTraceRedactor.redact(modelName, maxLen = 80),
                backend = backend.take(40)
            )
            activeTurn = null
            flushActiveLocked()
        }
    }

    fun beginTurn(
        turn: Int,
        tier: String,
        tierReason: String,
        pkgBefore: String,
        controlCount: Int,
        treeHealthScore: Float,
        captureChannel: String,
        keyboardVisible: Boolean,
        uiFpBefore: Long,
        frameHashBefore: Long,
        hasScreenshot: Boolean = false,
        screenshotKb: Int = 0
    ) {
        synchronized(lock) {
            val session = activeSession ?: return
            activeTurn?.takeIf { it.endedAtMs == 0L }?.let { prev ->
                prev.endedAtMs = System.currentTimeMillis()
            }
            val rec = TraceTurnRecord(
                turn = turn,
                startedAtMs = System.currentTimeMillis(),
                tier = tier,
                tierReason = tierReason.take(80),
                pkgBefore = pkgBefore.take(100),
                controlCount = controlCount,
                treeHealthScore = treeHealthScore,
                captureChannel = captureChannel.take(40),
                keyboardVisible = keyboardVisible,
                hasScreenshot = hasScreenshot,
                screenshotKb = screenshotKb,
                uiFpBefore = uiFpBefore,
                frameHashBefore = frameHashBefore
            )
            session.turns += rec
            while (session.turns.size > 60) { session.turns.removeAt(0) }
            activeTurn = rec
        }
    }

    fun recordVlmResult(latencyMs: Long, summary: String, stepsCount: Int = 0) {
        synchronized(lock) {
            val t = activeTurn ?: return
            t.vlmLatencyMs = latencyMs
            t.vlmStepsCount = stepsCount
            t.vlmRawSummary = TaskTraceRedactor.redact(summary, maxLen = 220)
        }
    }

    fun recordStep(
        action: String,
        target: String = "",
        rawX: Int? = null,
        rawY: Int? = null,
        snappedX: Int? = null,
        snappedY: Int? = null,
        durationMs: Long = 0L,
        ok: Boolean = true,
        stalled: Boolean = false,
        note: String = ""
    ) {
        synchronized(lock) {
            val t = activeTurn ?: return
            t.steps += TraceStepRecord(
                index = t.steps.size + 1,
                action = action,
                target = TaskTraceRedactor.redact(target, maxLen = 100),
                rawX = rawX,
                rawY = rawY,
                snappedX = snappedX,
                snappedY = snappedY,
                durationMs = durationMs,
                ok = ok,
                stalled = stalled,
                note = TaskTraceRedactor.redact(note, maxLen = 140)
            )
        }
    }

    fun recordAnomaly(kind: TraceAnomalyKind, detail: String, severity: String = "WARNING", turnOverride: Int? = null) {
        synchronized(lock) {
            val session = activeSession ?: return
            val turnNo = turnOverride ?: activeTurn?.turn ?: session.turns.size
            session.anomalies += TraceAnomalyRecord(
                turn = turnNo,
                timestampMs = System.currentTimeMillis(),
                kind = kind,
                severity = severity,
                detail = TaskTraceRedactor.redact(detail, maxLen = 240)
            )
            while (session.anomalies.size > 200) { session.anomalies.removeAt(0) }
        }
    }

    fun endTurn(
        pkgAfter: String,
        uiFpAfter: Long,
        frameHashAfter: Long,
        guardKind: String = "NONE",
        guardSeverity: String = "NONE",
        guardMessage: String = "",
        stagnantStreak: Int = 0
    ) {
        synchronized(lock) {
            val t = activeTurn ?: return
            t.endedAtMs = System.currentTimeMillis()
            t.pkgAfter = pkgAfter.take(100)
            t.uiFpAfter = uiFpAfter
            t.frameHashAfter = frameHashAfter
            t.guardKind = guardKind
            t.guardSeverity = guardSeverity
            t.guardMessage = TaskTraceRedactor.redact(guardMessage, maxLen = 200)
            t.stagnantStreak = stagnantStreak
            flushActiveLocked()
        }
    }

    fun finishSession(outcome: String, detail: String = "") {
        synchronized(lock) {
            val session = activeSession ?: return
            val now = System.currentTimeMillis()
            activeTurn?.takeIf { it.endedAtMs == 0L }?.let { t ->
                t.endedAtMs = now
            }
            session.endedAtMs = now
            session.outcome = outcome.take(40)
            session.outcomeDetail = TaskTraceRedactor.redact(detail, maxLen = 240)
            flushActiveLocked()
            activeSession = null
            activeTurn = null
        }
    }

    fun clearAll() {
        synchronized(lock) {
            store?.clearAll()
            refreshStatsLocked()
        }
    }

    fun refreshStats() {
        synchronized(lock) { refreshStatsLocked() }
    }

    fun formatSessionMarkdown(session: TaskTraceSession): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val durSec = if (session.endedAtMs >= session.startedAtMs) {
            String.format(Locale.US, "%.1fs", (session.endedAtMs - session.startedAtMs) / 1000.0)
        } else "running"
        return buildString {
            append("## Session `").append(session.sessionId).append("`\n")
            append("- **Goal**: ").append(session.goal).append("\n")
            append("- **Time**: ").append(df.format(Date(session.startedAtMs)))
                .append(" (duration: ").append(durSec).append(")\n")
            append("- **Outcome**: `").append(session.outcome).append("`")
            if (session.outcomeDetail.isNotEmpty()) append(" — ").append(session.outcomeDetail)
            append("\n")
            if (session.modelName.isNotEmpty() || session.backend.isNotEmpty()) {
                append("- **Model / Backend**: ").append(session.modelName.ifEmpty { "default" })
                    .append(" / ").append(session.backend.ifEmpty { "unknown" }).append("\n")
            }
            append("- **Turns**: ").append(session.turns.size)
                .append(" | **Anomalies**: ").append(session.anomalies.size).append("\n\n")

            if (session.anomalies.isNotEmpty()) {
                append("### Anomalies (Loops / Errors / Stalls)\n")
                session.anomalies.forEach { a ->
                    append("- **[T").append(a.turn).append("][").append(a.severity).append("][")
                        .append(a.kind.name).append("]** ")
                        .append(a.kind.labelZh).append(": ").append(a.detail).append("\n")
                }
                append("\n")
            }

            if (session.turns.isNotEmpty()) {
                append("### Turn-by-Turn Trajectory\n")
                session.turns.forEach { t ->
                    val tDur = if (t.endedAtMs > 0L && t.endedAtMs >= t.startedAtMs) "${t.endedAtMs - t.startedAtMs}ms" else "?"
                    append("#### T").append(t.turn)
                        .append(" [").append(t.tier).append(if (t.tierReason.isNotEmpty()) ":${t.tierReason}" else "").append("]")
                        .append(" `").append(t.pkgBefore.substringAfterLast('.')).append(" -> ")
                        .append(t.pkgAfter.ifEmpty { t.pkgBefore }.substringAfterLast('.')).append("`")
                        .append(" | ctrl=").append(t.controlCount)
                        .append(" health=").append((t.treeHealthScore * 100).toInt()).append("%")
                        .append(" img=").append(if (t.hasScreenshot) "${t.screenshotKb}KB" else "NONE")
                        .append(" ime=").append(if (t.keyboardVisible) "ON" else "off")
                        .append(" vlm=").append(t.vlmLatencyMs).append("ms")
                        .append(" vlmSteps=").append(t.vlmStepsCount)
                        .append(" total=").append(tDur).append("\n")
                    if (t.vlmRawSummary.isNotEmpty()) {
                        append("  - Plan: ").append(t.vlmRawSummary).append("\n")
                    }
                    t.steps.forEach { s ->
                        append("  - Step ").append(s.index).append(": `").append(s.action).append("`")
                        if (s.target.isNotEmpty()) append(" target=\"").append(s.target).append("\"")
                        if (s.rawX != null && s.rawY != null) {
                            append(" raw=(").append(s.rawX).append(",").append(s.rawY).append(")")
                        }
                        if (s.snappedX != null && s.snappedY != null) {
                            append(" snapped=(").append(s.snappedX).append(",").append(s.snappedY).append(")")
                        }
                        append(" ok=").append(s.ok)
                        if (s.stalled) append(" STALLED")
                        append(" (").append(s.durationMs).append("ms)")
                        if (s.note.isNotEmpty()) append(" — ").append(s.note)
                        append("\n")
                    }
                    if (t.guardKind != "NONE") {
                        append("  - Guard: **").append(t.guardSeverity).append(" / ").append(t.guardKind)
                            .append("** (stagnant=").append(t.stagnantStreak).append(") ")
                            .append(t.guardMessage).append("\n")
                    }
                }
            }
        }
    }

    fun formatLatestMarkdown(): String {
        val latest = synchronized(lock) { activeSession ?: store?.loadLatestSession() }
            ?: return "暂无任务轨迹日志。执行一次任务后即可在此复制或导出完整诊断包。"
        return formatSessionMarkdown(latest)
    }

    private fun flushActiveLocked() {
        val s = activeSession
        val st = store
        if (s != null && st != null) {
            st.saveSession(s)
        }
        refreshStatsLocked()
    }

    private fun refreshStatsLocked() {
        val st = store ?: return
        _stats.value = st.stats()
    }
}
