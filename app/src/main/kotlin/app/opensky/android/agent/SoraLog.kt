package app.opensky.android.agent

import android.util.Log

/**
 * Structured single-line production telemetry logger for `adb logcat -s SoraLog`.
 * Maintains an in-memory 200-line ring buffer for diagnostic inspection without logging secrets or base64.
 */
object SoraLog {
    private const val TAG = "SoraLog"
    private const val MAX_RING = 200
    private val ring = ArrayDeque<String>(MAX_RING)

    private val SECRET_PATTERN = Regex(
        """(?i)(Bearer\s+[A-Za-z0-9._\-]{8,}|AIza[0-9A-Za-z\-_]{16,}|sk-[A-Za-z0-9\-_]{12,}|[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,})"""
    )

    internal fun sanitize(raw: String, maxLen: Int): String {
        val singleLine = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('"', '\'')
            .trim()
        val redacted = SECRET_PATTERN.replace(singleLine, "[REDACTED]")
        return redacted.take(maxLen)
    }

    private fun emit(event: String, kv: String) {
        val line = "$event $kv"
        synchronized(this) {
            if (ring.size >= MAX_RING) ring.removeFirst()
            ring.addLast(line)
        }
        runCatching { Log.i(TAG, line) }
    }

    fun turn(
        t: Int,
        maxT: Int,
        tier: String,
        tierReason: String?,
        vlmMs: Long,
        promptTok: Int,
        cachedTok: Int,
        pkg: String,
        think: Boolean,
        steps: Int,
        isDone: Boolean
    ) = emit(
        "SORA_TURN",
        "t=$t/$maxT tier=$tier reason=${tierReason ?: "none"} think=$think vlmMs=$vlmMs " +
            "promptTok=$promptTok cachedTok=$cachedTok pkg=$pkg steps=$steps done=$isDone"
    )

    fun batch(
        t: Int,
        index: Int,
        total: Int,
        action: String,
        ok: Boolean,
        noOpStreak: Int,
        fpSame: Boolean,
        abort: String? = null
    ) = emit(
        "SORA_BATCH",
        "t=$t step=${index + 1}/$total act=$action ok=$ok noOp=$noOpStreak fpSame=$fpSame abort=\"${sanitize(abort ?: "none", 64)}\""
    )

    fun guard(t: Int, kind: String, decision: String, detail: String) = emit(
        "SORA_GUARD",
        "t=$t kind=$kind decision=$decision detail=\"${sanitize(detail, 80)}\""
    )

    fun yield(reason: String, latencyMs: Long, barrier: Boolean) = emit(
        "SORA_YIELD",
        "reason=$reason latencyMs=$latencyMs barrier=$barrier"
    )

    fun snap(rawX: Int, rawY: Int, snappedX: Int, snappedY: Int, label: String) = emit(
        "SORA_SNAP",
        "raw=($rawX,$rawY) snapped=($snappedX,$snappedY) label=\"${sanitize(label, 24)}\""
    )

    fun info(kind: String, detail: String) = emit(
        "SORA_INFO",
        "kind=$kind detail=\"${sanitize(detail, 120)}\""
    )

    @Synchronized
    fun dumpRing(): String = ring.joinToString("\n")
}
