package app.opensky.android.agent

import org.json.JSONArray
import org.json.JSONObject

enum class TraceAnomalyKind(val labelZh: String) {
    STAGNANT_LOOP("界面停滞循环"),
    OSCILLATION_LOOP("状态来回震荡"),
    INPUT_SUBMIT_CHURN("重复输入未提交"),
    UNEXPECTED_APP_EXIT("应用意外退回桌面"),
    VLM_PARSE_ERROR("模型返回解析失败"),
    VLM_HTTP_ERROR("模型接口请求错误"),
    VLM_TRUNCATED("模型输出被截断"),
    PLAN_NULL("模型未返回有效规划"),
    STALE_FRAME("操作前页面已过期"),
    SPECULATIVE_MISMATCH("预执行动作偏差"),
    STEP_FAILED("动作执行失败"),
    IME_SUBMIT_FAILED("输入法回车提交失败"),
    TAP_SNAP_OVERRIDE("点击坐标被控件吸附修正"),
    COMPLETION_REJECTED("提前完成被守卫拦截"),
    HUMAN_YIELD("人工接管/隐私让权"),
    WATCHDOG_TIMEOUT("单步或回合超时卡死"),
    SECURITY_BARRIER("系统隐私保护屏障"),
    EMPTY_PLAN("模型未输出有效动作"),
    CLICK_NO_EFFECT("点击未产生界面变化"),
    SCROLL_BOUNDARY("滑动已达边界"),
    REPEAT_ACTION("重复执行相同动作")
}

data class TraceStepRecord(
    val index: Int,
    val action: String,
    val target: String = "",
    val rawX: Int? = null,
    val rawY: Int? = null,
    val snappedX: Int? = null,
    val snappedY: Int? = null,
    val durationMs: Long = 0L,
    val ok: Boolean = true,
    val stalled: Boolean = false,
    val note: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("action", action)
        if (target.isNotEmpty()) put("target", target)
        if (rawX != null) put("rawX", rawX)
        if (rawY != null) put("rawY", rawY)
        if (snappedX != null) put("snappedX", snappedX)
        if (snappedY != null) put("snappedY", snappedY)
        put("durationMs", durationMs)
        put("ok", ok)
        if (stalled) put("stalled", true)
        if (note.isNotEmpty()) put("note", note)
    }

    companion object {
        fun fromJson(o: JSONObject): TraceStepRecord = TraceStepRecord(
            index = o.optInt("index", 0),
            action = o.optString("action", ""),
            target = o.optString("target", ""),
            rawX = if (o.has("rawX")) o.optInt("rawX") else null,
            rawY = if (o.has("rawY")) o.optInt("rawY") else null,
            snappedX = if (o.has("snappedX")) o.optInt("snappedX") else null,
            snappedY = if (o.has("snappedY")) o.optInt("snappedY") else null,
            durationMs = o.optLong("durationMs", 0L),
            ok = o.optBoolean("ok", true),
            stalled = o.optBoolean("stalled", false),
            note = o.optString("note", "")
        )
    }
}

data class TraceAnomalyRecord(
    val turn: Int,
    val timestampMs: Long,
    val kind: TraceAnomalyKind,
    val severity: String,
    val detail: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("turn", turn)
        put("ts", timestampMs)
        put("kind", kind.name)
        put("severity", severity)
        put("detail", detail)
    }

    companion object {
        fun fromJson(o: JSONObject): TraceAnomalyRecord {
            val kindName = o.optString("kind", TraceAnomalyKind.STEP_FAILED.name)
            val parsedKind = runCatching { TraceAnomalyKind.valueOf(kindName) }
                .getOrDefault(TraceAnomalyKind.STEP_FAILED)
            return TraceAnomalyRecord(
                turn = o.optInt("turn", 0),
                timestampMs = o.optLong("ts", 0L),
                kind = parsedKind,
                severity = o.optString("severity", "WARNING"),
                detail = o.optString("detail", "")
            )
        }
    }
}

data class TraceTurnRecord(
    val turn: Int,
    val startedAtMs: Long,
    var endedAtMs: Long = 0L,
    var tier: String = "FAST",
    var tierReason: String = "",
    var pkgBefore: String = "",
    var pkgAfter: String = "",
    var controlCount: Int = 0,
    var treeHealthScore: Float = 0f,
    var captureChannel: String = "",
    var keyboardVisible: Boolean = false,
    var hasScreenshot: Boolean = false,
    var screenshotKb: Int = 0,
    var uiFpBefore: Long = 0L,
    var uiFpAfter: Long = 0L,
    var frameHashBefore: Long = 0L,
    var frameHashAfter: Long = 0L,
    var vlmLatencyMs: Long = 0L,
    var vlmStepsCount: Int = 0,
    var vlmRawSummary: String = "",
    var guardKind: String = "NONE",
    var guardSeverity: String = "NONE",
    var guardMessage: String = "",
    var stagnantStreak: Int = 0,
    val steps: MutableList<TraceStepRecord> = mutableListOf()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("turn", turn)
        put("startedAtMs", startedAtMs)
        put("endedAtMs", endedAtMs)
        put("durationMs", if (endedAtMs > 0L && endedAtMs >= startedAtMs) endedAtMs - startedAtMs else 0L)
        put("tier", tier)
        if (tierReason.isNotEmpty()) put("tierReason", tierReason)
        put("pkgBefore", pkgBefore)
        put("pkgAfter", pkgAfter)
        put("controlCount", controlCount)
        put("treeHealthScore", treeHealthScore.toDouble())
        if (captureChannel.isNotEmpty()) put("captureChannel", captureChannel)
        put("keyboardVisible", keyboardVisible)
        put("hasScreenshot", hasScreenshot)
        put("screenshotKb", screenshotKb)
        put("uiFpBefore", uiFpBefore)
        put("uiFpAfter", uiFpAfter)
        put("frameHashBefore", frameHashBefore)
        put("frameHashAfter", frameHashAfter)
        put("vlmLatencyMs", vlmLatencyMs)
        put("vlmStepsCount", vlmStepsCount)
        if (vlmRawSummary.isNotEmpty()) put("vlmRawSummary", vlmRawSummary)
        if (guardKind != "NONE") {
            put("guardKind", guardKind)
            put("guardSeverity", guardSeverity)
            if (guardMessage.isNotEmpty()) put("guardMessage", guardMessage)
        }
        put("stagnantStreak", stagnantStreak)
        put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): TraceTurnRecord {
            val stepsArr = o.optJSONArray("steps")
            val parsedSteps = mutableListOf<TraceStepRecord>()
            if (stepsArr != null) {
                for (i in 0 until stepsArr.length()) {
                    val s = stepsArr.optJSONObject(i) ?: continue
                    parsedSteps += TraceStepRecord.fromJson(s)
                }
            }
            return TraceTurnRecord(
                turn = o.optInt("turn", 0),
                startedAtMs = o.optLong("startedAtMs", 0L),
                endedAtMs = o.optLong("endedAtMs", 0L),
                tier = o.optString("tier", "FAST"),
                tierReason = o.optString("tierReason", ""),
                pkgBefore = o.optString("pkgBefore", ""),
                pkgAfter = o.optString("pkgAfter", ""),
                controlCount = o.optInt("controlCount", 0),
                treeHealthScore = o.optDouble("treeHealthScore", 0.0).toFloat(),
                captureChannel = o.optString("captureChannel", ""),
                keyboardVisible = o.optBoolean("keyboardVisible", false),
                hasScreenshot = o.optBoolean("hasScreenshot", false),
                screenshotKb = o.optInt("screenshotKb", 0),
                uiFpBefore = o.optLong("uiFpBefore", 0L),
                uiFpAfter = o.optLong("uiFpAfter", 0L),
                frameHashBefore = o.optLong("frameHashBefore", 0L),
                frameHashAfter = o.optLong("frameHashAfter", 0L),
                vlmLatencyMs = o.optLong("vlmLatencyMs", 0L),
                vlmStepsCount = o.optInt("vlmStepsCount", 0),
                vlmRawSummary = o.optString("vlmRawSummary", ""),
                guardKind = o.optString("guardKind", "NONE"),
                guardSeverity = o.optString("guardSeverity", "NONE"),
                guardMessage = o.optString("guardMessage", ""),
                stagnantStreak = o.optInt("stagnantStreak", 0),
                steps = parsedSteps
            )
        }
    }
}

data class TaskTraceSession(
    val sessionId: String,
    val startedAtMs: Long,
    var endedAtMs: Long = 0L,
    val goal: String,
    val modelName: String = "",
    val backend: String = "",
    var outcome: String = "RUNNING",
    var outcomeDetail: String = "",
    val turns: MutableList<TraceTurnRecord> = mutableListOf(),
    val anomalies: MutableList<TraceAnomalyRecord> = mutableListOf()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", 1)
        put("sessionId", sessionId)
        put("startedAtMs", startedAtMs)
        put("endedAtMs", endedAtMs)
        put("durationMs", if (endedAtMs > 0L && endedAtMs >= startedAtMs) endedAtMs - startedAtMs else 0L)
        put("goal", goal)
        if (modelName.isNotEmpty()) put("modelName", modelName)
        if (backend.isNotEmpty()) put("backend", backend)
        put("outcome", outcome)
        if (outcomeDetail.isNotEmpty()) put("outcomeDetail", outcomeDetail)
        put("turnCount", turns.size)
        put("anomalyCount", anomalies.size)
        put("turns", JSONArray().apply { turns.forEach { put(it.toJson()) } })
        put("anomalies", JSONArray().apply { anomalies.forEach { put(it.toJson()) } })
    }

    fun toSummary(): TaskTraceSummary = TaskTraceSummary(
        sessionId = sessionId,
        startedAtMs = startedAtMs,
        durationMs = if (endedAtMs >= startedAtMs) endedAtMs - startedAtMs else 0L,
        goal = goal,
        outcome = outcome,
        turnCount = turns.size,
        anomalyCount = anomalies.size,
        topAnomaly = anomalies.firstOrNull()?.kind?.labelZh.orEmpty()
    )

    companion object {
        fun fromJson(o: JSONObject): TaskTraceSession {
            val turnsArr = o.optJSONArray("turns")
            val parsedTurns = mutableListOf<TraceTurnRecord>()
            if (turnsArr != null) {
                for (i in 0 until turnsArr.length()) {
                    val t = turnsArr.optJSONObject(i) ?: continue
                    parsedTurns += TraceTurnRecord.fromJson(t)
                }
            }
            val anomaliesArr = o.optJSONArray("anomalies")
            val parsedAnomalies = mutableListOf<TraceAnomalyRecord>()
            if (anomaliesArr != null) {
                for (i in 0 until anomaliesArr.length()) {
                    val a = anomaliesArr.optJSONObject(i) ?: continue
                    parsedAnomalies += TraceAnomalyRecord.fromJson(a)
                }
            }
            return TaskTraceSession(
                sessionId = o.optString("sessionId", ""),
                startedAtMs = o.optLong("startedAtMs", 0L),
                endedAtMs = o.optLong("endedAtMs", 0L),
                goal = o.optString("goal", ""),
                modelName = o.optString("modelName", ""),
                backend = o.optString("backend", ""),
                outcome = o.optString("outcome", "UNKNOWN"),
                outcomeDetail = o.optString("outcomeDetail", ""),
                turns = parsedTurns,
                anomalies = parsedAnomalies
            )
        }
    }
}

data class TaskTraceSummary(
    val sessionId: String,
    val startedAtMs: Long,
    val durationMs: Long,
    val goal: String,
    val outcome: String,
    val turnCount: Int,
    val anomalyCount: Int,
    val topAnomaly: String = ""
)

data class TraceStoreStats(
    val sessionCount: Int = 0,
    val totalAnomalies: Int = 0,
    val totalBytes: Long = 0L,
    val latestGoal: String = "",
    val latestOutcome: String = "",
    val latestTurns: Int = 0,
    val latestAnomalies: Int = 0
)
