package app.opensky.core

/**
 * Classification of an utterance received while an agent task is actively executing.
 * Inspired by QwenDive's full-duplex split between live steering, turn queueing, and barge-in.
 */
enum class MidFlightRouteKind {
    BARGE_IN_STOP,
    LIVE_STEERING,
    CHAINED_QUEUE,
    IGNORE_AMBIENT,
}

data class MidFlightDecision(
    val kind: MidFlightRouteKind,
    val cleanedText: String,
    val reason: String,
)

data class SelectiveFilterResult(
    val shouldProcess: Boolean,
    val reason: String,
)

/**
 * L2 fast-filter (< 0.2ms) for selective execution of voice utterances.
 * Suppresses ambient chatter and filler laughs before invoking cloud reasoning.
 */
object SelectiveExecutionFilter {
    const val FOLLOWUP_WINDOW_MS = 15_000L

    private val PUNCT_AND_SPACE = Regex("[\\s\\p{P}\\p{Z}]+")
    private val PURE_LAUGH_OR_HUM = Regex("^(?:哈+|嗯+|哦+)$")

    private val AMBIENT_FILLER_LAUGHS = setOf(
        "哈哈",
        "哈哈哈",
        "嗯",
        "哦",
    )

    private val AMBIENT_CHATTER_PATTERNS = setOf(
        "嗯",
        "哦",
        "好的",
        "哈哈",
        "哈哈哈",
        "谢谢",
        "没事",
        "算了",
        "等一下我接个电话",
        "喂",
        "你好",
        "ok",
        "okay",
        "haha",
    )

    fun evaluate(
        rawText: String,
        nowMs: Long,
        lastAddressedAtMs: Long,
        forceAddressed: Boolean = false,
    ): SelectiveFilterResult {
        if (forceAddressed) {
            return SelectiveFilterResult(shouldProcess = true, reason = "force_addressed")
        }

        val normalized = normalize(rawText)
        if (normalized.length < 2) {
            return SelectiveFilterResult(shouldProcess = false, reason = "empty_or_too_short")
        }

        val inFollowup = lastAddressedAtMs > 0L && (nowMs - lastAddressedAtMs) <= FOLLOWUP_WINDOW_MS
        val lower = normalized.lowercase()

        if (!inFollowup && (lower in AMBIENT_CHATTER_PATTERNS || PURE_LAUGH_OR_HUM.matches(lower))) {
            return SelectiveFilterResult(shouldProcess = false, reason = "ambient_chatter")
        }

        if (lower in AMBIENT_FILLER_LAUGHS || PURE_LAUGH_OR_HUM.matches(lower)) {
            return SelectiveFilterResult(shouldProcess = false, reason = "ambient_filler")
        }

        return SelectiveFilterResult(
            shouldProcess = true,
            reason = if (inFollowup) "followup_window" else "command_candidate",
        )
    }

    private fun normalize(rawText: String): String =
        rawText.replace(PUNCT_AND_SPACE, "").trim()
}

/**
 * Thread-safe router that splits mid-flight user utterances into:
 * - immediate barge-in cancellation
 * - live steering hints drained into the active execution loop
 * - bounded chained tasks queued for sequential execution
 * - ignored ambient filler
 */
class FullDuplexVoiceRouter(
    private val maxQueuedTasks: Int = 5,
) {
    private val liveSteeringQueue = ArrayDeque<String>()
    private val chainedTaskQueue = ArrayDeque<String>()

    fun classifyMidFlight(rawText: String): MidFlightDecision {
        val trimmed = rawText.trim()
        val normalized = trimmed.replace(PUNCT_AND_SPACE, "").lowercase()
        if (normalized.isEmpty()) {
            return MidFlightDecision(
                kind = MidFlightRouteKind.IGNORE_AMBIENT,
                cleanedText = "",
                reason = "empty",
            )
        }

        if (isStopMarker(trimmed, normalized)) {
            return MidFlightDecision(
                kind = MidFlightRouteKind.BARGE_IN_STOP,
                cleanedText = trimmed,
                reason = "stop_marker",
            )
        }

        val chainedRemainder = stripChainedConnector(trimmed)
        if (chainedRemainder != null) {
            if (chainedRemainder.isEmpty()) {
                return MidFlightDecision(
                    kind = MidFlightRouteKind.IGNORE_AMBIENT,
                    cleanedText = "",
                    reason = "empty_chained_task",
                )
            }
            return MidFlightDecision(
                kind = MidFlightRouteKind.CHAINED_QUEUE,
                cleanedText = chainedRemainder,
                reason = "chained_connector",
            )
        }

        if (normalized in AMBIENT_FILLERS || PURE_LAUGH_OR_HUM.matches(normalized)) {
            return MidFlightDecision(
                kind = MidFlightRouteKind.IGNORE_AMBIENT,
                cleanedText = "",
                reason = "ambient_filler",
            )
        }

        return MidFlightDecision(
            kind = MidFlightRouteKind.LIVE_STEERING,
            cleanedText = trimmed,
            reason = "live_steering_hint",
        )
    }

    @Synchronized
    fun submitMidFlight(rawText: String): MidFlightDecision {
        val decision = classifyMidFlight(rawText)
        when (decision.kind) {
            MidFlightRouteKind.LIVE_STEERING -> {
                if (decision.cleanedText.isNotEmpty()) {
                    liveSteeringQueue.addLast(decision.cleanedText)
                }
            }

            MidFlightRouteKind.CHAINED_QUEUE -> {
                if (decision.cleanedText.isNotEmpty()) {
                    if (chainedTaskQueue.size < maxQueuedTasks) {
                        chainedTaskQueue.addLast(decision.cleanedText)
                    } else {
                        return decision.copy(reason = "queue_full")
                    }
                }
            }

            MidFlightRouteKind.BARGE_IN_STOP,
            MidFlightRouteKind.IGNORE_AMBIENT,
            -> Unit
        }
        return decision
    }

    @Synchronized
    fun drainLiveSteering(): List<String> {
        if (liveSteeringQueue.isEmpty()) return emptyList()
        val drained = liveSteeringQueue.toList()
        liveSteeringQueue.clear()
        return drained
    }

    @Synchronized
    fun pollNextChainedTask(): String? = chainedTaskQueue.removeFirstOrNull()

    @Synchronized
    fun queuedTaskCount(): Int = chainedTaskQueue.size

    @Synchronized
    fun clearAll() {
        liveSteeringQueue.clear()
        chainedTaskQueue.clear()
    }

    private fun isStopMarker(trimmed: String, normalized: String): Boolean {
        for (marker in CJK_STOP_MARKERS) {
            if (normalized == marker || normalized.startsWith(marker)) {
                return true
            }
        }
        val lowerTrimmed = trimmed.lowercase()
        for (marker in ASCII_STOP_MARKERS) {
            if (lowerTrimmed == marker) return true
            if (lowerTrimmed.startsWith(marker)) {
                val next = lowerTrimmed[marker.length]
                if (!next.isLetterOrDigit()) return true
            }
        }
        return false
    }

    private fun stripChainedConnector(trimmed: String): String? {
        val lower = trimmed.lowercase()
        for (connector in CHAINED_CONNECTORS) {
            if (lower.startsWith(connector)) {
                val after = trimmed.substring(connector.length)
                    .trimStart(*LEADING_SEPARATORS)
                    .trim()
                return after
            }
        }
        return null
    }

    private companion object {
        val PUNCT_AND_SPACE = Regex("[\\s\\p{P}\\p{Z}]+")
        val PURE_LAUGH_OR_HUM = Regex("^(?:哈+|嗯+|哦+)$")

        val CJK_STOP_MARKERS = listOf(
            "停止",
            "停下",
            "别动",
            "取消",
            "停",
        )

        val ASCII_STOP_MARKERS = listOf(
            "stop",
            "cancel",
        )

        // Ordered longest-first so multi-character connectors strip cleanly before shorter prefixes.
        val CHAINED_CONNECTORS = listOf(
            "after that",
            "完了帮我",
            "之后帮我",
            "再帮我",
            "等会儿",
            "then ",
            "然后",
            "顺便",
            "待会",
            "等下",
            "接着",
        )

        val AMBIENT_FILLERS = setOf(
            "嗯",
            "哦",
            "哈哈",
            "哈哈哈",
            "没事",
        )

        val LEADING_SEPARATORS = charArrayOf(
            ' ', '\t', ',', '，', '.', '。', '!', '！', '?', '？', ':', '：', ';', '；', '、',
        )
    }
}
