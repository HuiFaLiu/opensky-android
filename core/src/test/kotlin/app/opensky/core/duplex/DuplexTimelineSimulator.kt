package app.opensky.core.duplex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Deterministic 32 ms audio frame pumped through [DuplexTimelineSimulator].
 */
data class AudioFrame(
    val seq: Long,
    val startMs: Long,
    val endMs: Long,
    val rmsDb: Float,
    val vadProb: Float,
    val speechBandRatio: Float,
    val echoCorrelation: Float
)

/**
 * Streaming ASR events emitted by [FakeAsrStream].
 */
sealed class AsrEvent {
    abstract val text: String
    abstract val emitAtMs: Long
    abstract val epoch: Long

    data class Partial(
        override val text: String,
        override val emitAtMs: Long,
        override val epoch: Long,
        val isStable: Boolean = true
    ) : AsrEvent()

    data class Final(
        override val text: String,
        override val emitAtMs: Long,
        override val epoch: Long,
        val isStaleOverride: Boolean = false
    ) : AsrEvent()
}

enum class CommitKind {
    NEW,
    PATCH,
    APPEND
}

enum class CommitTag {
    NORMAL,
    REQUIRES_CONFIRM
}

data class CommitRecord(
    val seq: Int,
    val atMs: Long,
    val epoch: Long,
    val generation: Long,
    val text: String,
    val kind: CommitKind,
    val tag: CommitTag = CommitTag.NORMAL,
    val silenceWaitMs: Long = 0L
)

data class DiscardedEvent(
    val atMs: Long,
    val reason: String,
    val payload: String,
    val eventEpoch: Long,
    val currentEpoch: Long
)

enum class GestureStatus {
    QUEUED,
    DISPATCHED,
    CANCELLED_BEFORE_DISPATCH,
    DROPPED_STALE_FENCE
}

data class GestureRecord(
    val id: Int,
    val action: String,
    val target: String,
    val epoch: Long,
    val generation: Long,
    val queuedAtMs: Long,
    val plannedDelayMs: Long,
    var resolvedAtMs: Long? = null,
    var status: GestureStatus = GestureStatus.QUEUED,
    var dropReason: String? = null
)

data class TtsPlaybackRecord(
    val id: Int,
    val text: String,
    val startMs: Long,
    val scheduledEndMs: Long,
    var actualStopMs: Long? = null,
    var duckedAtMs: Long? = null,
    var stoppedByBargeIn: Boolean = false,
    var stopLatencyMs: Long? = null
)

/**
 * DSL builder describing a deterministic audio timeline quantized to [FRAME_MS] (32 ms) frames.
 */
class ScriptedAudioTrack(private val frameMs: Long = FRAME_MS) {

    data class Segment(
        val startMs: Long,
        val endMs: Long,
        val rmsDb: Float,
        val vadProb: Float,
        val speechBandRatio: Float,
        val echoCorrelation: Float,
        val label: String
    )

    private val segments = mutableListOf<Segment>()
    private var cursorMs: Long = 0L

    val totalDurationMs: Long
        get() = cursorMs

    fun speech(
        durationMs: Long,
        rmsDb: Float = -18f,
        vadProb: Float = 0.92f,
        speechBandRatio: Float = 0.82f,
        echoCorrelation: Float = 0.08f,
        label: String = "speech"
    ): ScriptedAudioTrack = append(durationMs, rmsDb, vadProb, speechBandRatio, echoCorrelation, label)

    fun silence(
        durationMs: Long,
        rmsDb: Float = -60f,
        vadProb: Float = 0.02f,
        speechBandRatio: Float = 0.05f,
        echoCorrelation: Float = 0.0f,
        label: String = "silence"
    ): ScriptedAudioTrack = append(durationMs, rmsDb, vadProb, speechBandRatio, echoCorrelation, label)

    fun noiseSpike(
        durationMs: Long,
        rmsDb: Float = -10f,
        vadProb: Float = 0.72f,
        speechBandRatio: Float = 0.20f,
        echoCorrelation: Float = 0.05f,
        label: String = "noise_spike"
    ): ScriptedAudioTrack = append(durationMs, rmsDb, vadProb, speechBandRatio, echoCorrelation, label)

    fun echoLeak(
        durationMs: Long,
        rmsDb: Float = -20f,
        vadProb: Float = 0.88f,
        speechBandRatio: Float = 0.78f,
        echoCorrelation: Float = 0.82f,
        label: String = "echo_leak"
    ): ScriptedAudioTrack = append(durationMs, rmsDb, vadProb, speechBandRatio, echoCorrelation, label)

    private fun append(
        durationMs: Long,
        rmsDb: Float,
        vadProb: Float,
        speechBandRatio: Float,
        echoCorrelation: Float,
        label: String
    ): ScriptedAudioTrack {
        require(durationMs >= 0L) { "durationMs must be non-negative, got $durationMs" }
        val start = cursorMs
        val end = start + durationMs
        segments.add(
            Segment(
                startMs = start,
                endMs = end,
                rmsDb = rmsDb,
                vadProb = vadProb,
                speechBandRatio = speechBandRatio,
                echoCorrelation = echoCorrelation,
                label = label
            )
        )
        cursorMs = end
        return this
    }

    fun sampleAt(timeMs: Long): Segment {
        return segments.firstOrNull { timeMs in it.startMs until it.endMs }
            ?: Segment(
                startMs = timeMs,
                endMs = timeMs + frameMs,
                rmsDb = -60f,
                vadProb = 0.02f,
                speechBandRatio = 0.05f,
                echoCorrelation = 0.0f,
                label = "silence"
            )
    }

    companion object {
        const val FRAME_MS: Long = 32L

        fun build(frameMs: Long = FRAME_MS, block: ScriptedAudioTrack.() -> Unit): ScriptedAudioTrack {
            return ScriptedAudioTrack(frameMs).apply(block)
        }
    }
}

/**
 * Deterministic ASR stream supporting partials, finals, and late/stale finals after epoch bump.
 */
class FakeAsrStream(private val clock: FakeClock) {

    private val scheduledHandles = mutableListOf<Cancellable>()
    private var listener: ((AsrEvent) -> Unit)? = null

    fun setListener(onEvent: (AsrEvent) -> Unit) {
        listener = onEvent
    }

    fun emitPartialAt(atMs: Long, text: String, epoch: Long, isStable: Boolean = true): Cancellable {
        val handle = clock.scheduleAt(atMs) {
            listener?.invoke(AsrEvent.Partial(text = text, emitAtMs = atMs, epoch = epoch, isStable = isStable))
        }
        scheduledHandles.add(handle)
        return handle
    }

    fun emitFinalAt(
        atMs: Long,
        text: String,
        epoch: Long,
        isStaleOverride: Boolean = false
    ): Cancellable {
        val handle = clock.scheduleAt(atMs) {
            listener?.invoke(
                AsrEvent.Final(
                    text = text,
                    emitAtMs = atMs,
                    epoch = epoch,
                    isStaleOverride = isStaleOverride
                )
            )
        }
        scheduledHandles.add(handle)
        return handle
    }

    fun emitPartialAfter(delayMs: Long, text: String, epoch: Long, isStable: Boolean = true): Cancellable {
        return emitPartialAt(clock.nowMs + delayMs, text, epoch, isStable)
    }

    fun emitFinalAfter(
        delayMs: Long,
        text: String,
        epoch: Long,
        isStaleOverride: Boolean = false
    ): Cancellable {
        return emitFinalAt(clock.nowMs + delayMs, text, epoch, isStaleOverride)
    }

    fun cancelAll() {
        scheduledHandles.forEach { it.cancel() }
        scheduledHandles.clear()
    }
}

/**
 * Chunk emitted by [FakeVlmSseClient].
 */
data class SseChunk(
    val epoch: Long,
    val generation: Long,
    val textDelta: String,
    val gestureAction: String? = null,
    val gestureTarget: String? = null,
    val isZombie: Boolean = false
)

/**
 * Deterministic VLM SSE simulator modeling 800-2500 ms TTFT, chunked deltas, and zombie chunks after cancel.
 */
class FakeVlmSseClient(private val clock: FakeClock) {

    private var activeEpoch: Long = -1L
    private var activeGeneration: Long = -1L
    private var activeHandles = mutableListOf<Cancellable>()
    private var zombieHandles = mutableListOf<Cancellable>()
    var cancelledCount: Int = 0
        private set
    var inFlight: Boolean = false
        private set

    fun startStream(
        epoch: Long,
        generation: Long,
        ttftMs: Long = 900L,
        deltas: List<SseChunk>,
        chunkIntervalMs: Long = 120L,
        onChunk: (SseChunk) -> Unit,
        onComplete: () -> Unit = {}
    ) {
        require(ttftMs in 800L..2500L) { "TTFT must be in [800, 2500] ms, got $ttftMs" }
        activeEpoch = epoch
        activeGeneration = generation
        inFlight = true
        activeHandles.clear()

        deltas.forEachIndexed { idx, chunk ->
            val delay = ttftMs + idx * chunkIntervalMs
            val handle = clock.scheduleAfter(delay) {
                onChunk(chunk.copy(epoch = epoch, generation = generation))
                if (idx == deltas.lastIndex) {
                    inFlight = false
                    onComplete()
                }
            }
            activeHandles.add(handle)
        }
        if (deltas.isEmpty()) {
            val handle = clock.scheduleAfter(ttftMs) {
                inFlight = false
                onComplete()
            }
            activeHandles.add(handle)
        }
    }

    fun cancelActiveStream() {
        if (inFlight || activeHandles.isNotEmpty()) {
            cancelledCount++
        }
        activeHandles.forEach { it.cancel() }
        activeHandles.clear()
        inFlight = false
    }

    /**
     * Schedules a late "zombie" SSE chunk that ignores cancellation and arrives after [delayMs]
     * carrying the stale `(epoch, generation)` captured before cancellation.
     */
    fun zombieChunkAfterCancel(
        delayMs: Long,
        staleEpoch: Long,
        staleGeneration: Long,
        action: String = "tap",
        target: String = "pay",
        textDelta: String = "{\"action\":\"$action\",\"target\":\"$target\"}",
        onZombieDelivered: (SseChunk) -> Unit
    ): Cancellable {
        val handle = clock.scheduleAfter(delayMs) {
            onZombieDelivered(
                SseChunk(
                    epoch = staleEpoch,
                    generation = staleGeneration,
                    textDelta = textDelta,
                    gestureAction = action,
                    gestureTarget = target,
                    isZombie = true
                )
            )
        }
        zombieHandles.add(handle)
        return handle
    }
}

/**
 * Deterministic gesture dispatcher modeling 50-250 ms dispatch delay with pre-flight `(epoch, generation)` fence.
 */
class FakeGestureDispatcher(
    private val clock: FakeClock,
    private val fenceProvider: () -> Pair<Long, Long>
) {

    private var nextId: Int = 1
    private val handles = mutableMapOf<Int, Cancellable>()
    val records = mutableListOf<GestureRecord>()

    fun enqueue(
        action: String,
        target: String,
        epoch: Long,
        generation: Long,
        dispatchDelayMs: Long = 150L
    ): GestureRecord {
        require(dispatchDelayMs in 50L..250L) {
            "dispatchDelayMs must be in [50, 250] ms, got $dispatchDelayMs"
        }
        val record = GestureRecord(
            id = nextId++,
            action = action,
            target = target,
            epoch = epoch,
            generation = generation,
            queuedAtMs = clock.nowMs,
            plannedDelayMs = dispatchDelayMs
        )
        records.add(record)

        val handle = clock.scheduleAfter(dispatchDelayMs) {
            handles.remove(record.id)
            if (record.status != GestureStatus.QUEUED) return@scheduleAfter

            val (currentEpoch, currentGeneration) = fenceProvider()
            if (record.epoch != currentEpoch || record.generation != currentGeneration) {
                record.status = GestureStatus.DROPPED_STALE_FENCE
                record.resolvedAtMs = clock.nowMs
                record.dropReason =
                    "fence mismatch: gesture=($epoch,$generation) current=($currentEpoch,$currentGeneration)"
            } else {
                record.status = GestureStatus.DISPATCHED
                record.resolvedAtMs = clock.nowMs
            }
        }
        handles[record.id] = handle
        return record
    }

    /**
     * Cancels all queued gestures that belong to an older epoch/generation (or all queued if [cancelAll] is true).
     */
    fun cancelBeforeDispatch(
        minValidEpoch: Long? = null,
        cancelAll: Boolean = false,
        reason: String = "aborted_by_user"
    ): Int {
        var cancelled = 0
        for (record in records) {
            if (record.status != GestureStatus.QUEUED) continue
            val shouldCancel = cancelAll || (minValidEpoch != null && record.epoch < minValidEpoch)
            if (shouldCancel) {
                handles.remove(record.id)?.cancel()
                record.status = GestureStatus.CANCELLED_BEFORE_DISPATCH
                record.resolvedAtMs = clock.nowMs
                record.dropReason = reason
                cancelled++
            }
        }
        return cancelled
    }

    fun dispatchedGestures(): List<GestureRecord> = records.filter { it.status == GestureStatus.DISPATCHED }

    fun cancelledBeforeDispatchGestures(): List<GestureRecord> =
        records.filter { it.status == GestureStatus.CANCELLED_BEFORE_DISPATCH }

    fun droppedStaleFenceGestures(): List<GestureRecord> =
        records.filter { it.status == GestureStatus.DROPPED_STALE_FENCE }
}

/**
 * Deterministic TTS engine modeling `[startMs, endMs]`, duck/stop latency, and echo leakage flags.
 */
class FakeTtsEngine(
    private val clock: FakeClock,
    private val duckLatencyMs: Long = 16L,
    private val stopLatencyMs: Long = 32L
) {

    private var nextId: Int = 1
    private var endHandle: Cancellable? = null
    private var stopHandle: Cancellable? = null
    private var current: TtsPlaybackRecord? = null

    val history = mutableListOf<TtsPlaybackRecord>()
    val isSpeaking: Boolean
        get() = current != null && current?.actualStopMs == null

    var echoLeakActive: Boolean = false
        private set

    fun speak(
        text: String,
        durationMs: Long,
        enableEchoLeak: Boolean = false
    ): TtsPlaybackRecord {
        stopImmediately(byBargeIn = false)
        val record = TtsPlaybackRecord(
            id = nextId++,
            text = text,
            startMs = clock.nowMs,
            scheduledEndMs = clock.nowMs + durationMs
        )
        current = record
        echoLeakActive = enableEchoLeak
        history.add(record)

        endHandle = clock.scheduleAfter(durationMs) {
            if (current === record && record.actualStopMs == null) {
                record.actualStopMs = clock.nowMs
                echoLeakActive = false
                current = null
            }
        }
        return record
    }

    fun requestBargeInStop(detectedAtMs: Long = clock.nowMs, speechStartMs: Long? = null) {
        val active = current ?: return
        if (active.actualStopMs != null) return
        if (stopHandle != null) return

        // Duck first.
        clock.scheduleAfter(duckLatencyMs) {
            if (current === active && active.duckedAtMs == null) {
                active.duckedAtMs = clock.nowMs
            }
        }

        // Complete stop after stopLatencyMs.
        stopHandle = clock.scheduleAfter(stopLatencyMs) {
            endHandle?.cancel()
            endHandle = null
            stopHandle = null
            if (current === active && active.actualStopMs == null) {
                active.actualStopMs = clock.nowMs
                active.stoppedByBargeIn = true
                active.stopLatencyMs = clock.nowMs - (speechStartMs ?: detectedAtMs)
                echoLeakActive = false
                current = null
            }
        }
    }

    fun stopImmediately(byBargeIn: Boolean = false) {
        endHandle?.cancel()
        endHandle = null
        stopHandle?.cancel()
        stopHandle = null
        current?.let {
            if (it.actualStopMs == null) {
                it.actualStopMs = clock.nowMs
                it.stoppedByBargeIn = byBargeIn
            }
        }
        echoLeakActive = false
        current = null
    }

    fun activeRecord(): TtsPlaybackRecord? = current
}

/**
 * Result returned by [TurnPolicyAdapter] hooks.
 */
sealed class PolicyDirective {
    object None : PolicyDirective()
    object TriggerBargeInStop : PolicyDirective()
    data class CommitTurn(
        val text: String,
        val kind: CommitKind = CommitKind.NEW,
        val tag: CommitTag = CommitTag.NORMAL,
        val silenceWaitMs: Long = 0L
    ) : PolicyDirective()

    data class CancelAndBumpEpoch(val reason: String) : PolicyDirective()
    data class DiscardStale(val reason: String) : PolicyDirective()
    data class DedupeDrop(val reason: String) : PolicyDirective()
}

/**
 * Pluggable turn-taking policy interface so tests can run standalone with [DefaultTurnPolicyAdapter]
 * or plug directly into `AdaptiveEndpointPolicy` + `SelfRepairBuffer` during integration.
 */
interface TurnPolicyAdapter {
    fun onAudioFrame(frame: AudioFrame, ttsActive: Boolean, currentEpoch: Long): PolicyDirective
    fun onAsrEvent(event: AsrEvent, nowMs: Long, currentEpoch: Long, hasInFlightExecution: Boolean): PolicyDirective
    fun onEpochCancelled(newEpoch: Long, nowMs: Long) {}
    fun onTurnCommitted(record: CommitRecord) {}
}

/**
 * Standalone default [TurnPolicyAdapter] implementing adaptive endpointing, echo/noise rejection,
 * self-repair folding, cancel/abort detection, incremental slot patch/append, and in-flight dedup.
 */
class DefaultTurnPolicyAdapter(
    private val baseEndpointMs: Long = 850L,
    private val trailingParticleEndpointMs: Long = 1500L,
    private val continuationEndpointMs: Long = 1150L,
    private val incompleteClauseEndpointMs: Long = 1400L
) : TurnPolicyAdapter {

    private var consecutiveSpeechFrames: Int = 0
    private var bargeInSpeechStartMs: Long? = null
    private var bargeInTriggeredForActiveTts: Boolean = false

    private var bufferedUtterance: String = ""
    private var lastSpeechActivityMs: Long? = null
    private var hasPendingUtterance: Boolean = false
    private var lastCommittedText: String = ""
    private var lastCommittedAtMs: Long = -10_000L
    private var activeExecutionText: String = ""
    private var hasActiveExecution: Boolean = false
    private var pendingRepairSawAmbiguity: Boolean = false
    private var pendingPatchMode: Boolean = false

    private val cancelPhrases = listOf("算了别点", "算了", "别点", "取消", "停一下", "停下", "等等", "别动")
    private val repairMarkers = listOf("不对，", "不对,", "不对", "不是，", "不是,", "不是", "还是")
    private val destructiveVerbs = listOf("删除", "清空", "卸载", "转账", "付款", "支付")
    private val trailingParticles = listOf("的", "地", "得", "和", "跟", "把", "给", "在", "去", "想", "要")
    private val continuationOpenPrefixes = listOf("打开美团", "帮我打开美团", "发微信", "给张三发微信")
    private val patchPrefixes = listOf("顺便改到", "改成", "改到", "换成")
    private val appendPrefixes = listOf("去", "到", "送到", "加")

    override fun onAudioFrame(frame: AudioFrame, ttsActive: Boolean, currentEpoch: Long): PolicyDirective {
        // 1. Echo cancellation gate: reject frames correlated with active TTS output.
        val isEcho = ttsActive && frame.echoCorrelation >= 0.65f
        if (isEcho) {
            consecutiveSpeechFrames = 0
            bargeInSpeechStartMs = null
            return PolicyDirective.None
        }

        // 2. Speech candidate requires voiced probability, energy, and speech-band ratio.
        val isSpeechCandidate = frame.vadProb >= 0.60f &&
            frame.rmsDb >= -38f &&
            frame.speechBandRatio >= 0.55f

        if (isSpeechCandidate) {
            if (bargeInSpeechStartMs == null) {
                bargeInSpeechStartMs = frame.startMs
            }
            consecutiveSpeechFrames++
            lastSpeechActivityMs = frame.endMs

            // Require sustained speech (3 consecutive frames = 96 ms) to barge in during TTS.
            if (ttsActive && !bargeInTriggeredForActiveTts && consecutiveSpeechFrames >= 3) {
                bargeInTriggeredForActiveTts = true
                return PolicyDirective.TriggerBargeInStop
            }
            return PolicyDirective.None
        } else {
            consecutiveSpeechFrames = 0
            bargeInSpeechStartMs = null
            if (!ttsActive) {
                bargeInTriggeredForActiveTts = false
            }
        }

        // 3. Adaptive endpoint check when silence follows pending utterance.
        if (hasPendingUtterance && bufferedUtterance.isNotBlank()) {
            val lastSpeech = lastSpeechActivityMs ?: return PolicyDirective.None
            val silenceMs = frame.endMs - lastSpeech
            val requiredSilence = computeEndpointThresholdMs(bufferedUtterance)
            if (silenceMs >= requiredSilence) {
                val text = bufferedUtterance.trim()
                val tag = if (pendingRepairSawAmbiguity || destructiveVerbs.any { text.contains(it) }) {
                    CommitTag.REQUIRES_CONFIRM
                } else {
                    CommitTag.NORMAL
                }
                val kind = when {
                    pendingPatchMode -> CommitKind.PATCH
                    shouldTreatAsAppend(text, frame.endMs) -> CommitKind.APPEND
                    else -> CommitKind.NEW
                }
                clearBuffer()
                return PolicyDirective.CommitTurn(
                    text = text,
                    kind = kind,
                    tag = tag,
                    silenceWaitMs = silenceMs
                )
            }
        }
        return PolicyDirective.None
    }

    override fun onAsrEvent(
        event: AsrEvent,
        nowMs: Long,
        currentEpoch: Long,
        hasInFlightExecution: Boolean
    ): PolicyDirective {
        // Epoch fence: reject late/stale finals or partials belonging to an earlier epoch.
        if (event.epoch < currentEpoch) {
            return PolicyDirective.DiscardStale("stale_epoch_${event.epoch}_lt_$currentEpoch")
        }
        if (event is AsrEvent.Final && event.isStaleOverride) {
            return PolicyDirective.DiscardStale("stale_final_override")
        }

        val incoming = event.text.trim()
        if (incoming.isEmpty()) return PolicyDirective.None

        // Immediate cancel / barge-in control detection while executing or queued.
        if (hasInFlightExecution && cancelPhrases.any { incoming.contains(it) }) {
            clearBuffer()
            hasActiveExecution = false
            activeExecutionText = ""
            return PolicyDirective.CancelAndBumpEpoch("cancel_phrase:$incoming")
        }

        // Dedup repeated identical command while slow SSE / execution is still in-flight.
        if (hasInFlightExecution && normalize(incoming) == normalize(activeExecutionText)) {
            return PolicyDirective.DedupeDrop("duplicate_inflight:$incoming")
        }

        // Track ambiguity for destructive self-repairs (e.g., "帮我把微信" + "不对，删除...").
        if (destructiveVerbs.any { incoming.contains(it) } &&
            repairMarkers.any { incoming.contains(it) }
        ) {
            pendingRepairSawAmbiguity = true
        }

        // Fold self-repair clauses or accumulate multi-pause chunks.
        bufferedUtterance = foldRepairAndAppend(bufferedUtterance, incoming)
        if (patchPrefixes.any { incoming.startsWith(it) } && (hasInFlightExecution || hasActiveExecution)) {
            pendingPatchMode = true
        }

        lastSpeechActivityMs = nowMs
        hasPendingUtterance = true

        // If this is an explicit Final for an incremental patch while executing, commit immediately.
        if (event is AsrEvent.Final && pendingPatchMode) {
            val text = bufferedUtterance.trim()
            clearBuffer()
            return PolicyDirective.CommitTurn(
                text = text,
                kind = CommitKind.PATCH,
                tag = CommitTag.NORMAL,
                silenceWaitMs = 0L
            )
        }

        // If this is an explicit Final for a rapid append shortly after commit, emit APPEND immediately.
        if (event is AsrEvent.Final && shouldTreatAsAppend(incoming, nowMs)) {
            val text = incoming
            clearBuffer()
            return PolicyDirective.CommitTurn(
                text = text,
                kind = CommitKind.APPEND,
                tag = CommitTag.NORMAL,
                silenceWaitMs = nowMs - lastCommittedAtMs
            )
        }

        // If destructive repair is explicitly emitted as Final, commit tagged REQUIRES_CONFIRM.
        if (event is AsrEvent.Final && pendingRepairSawAmbiguity) {
            val text = bufferedUtterance.trim()
            clearBuffer()
            return PolicyDirective.CommitTurn(
                text = text,
                kind = CommitKind.NEW,
                tag = CommitTag.REQUIRES_CONFIRM,
                silenceWaitMs = 0L
            )
        }

        return PolicyDirective.None
    }

    override fun onEpochCancelled(newEpoch: Long, nowMs: Long) {
        clearBuffer()
        hasActiveExecution = false
        activeExecutionText = ""
    }

    override fun onTurnCommitted(record: CommitRecord) {
        lastCommittedText = record.text
        lastCommittedAtMs = record.atMs
        if (record.kind == CommitKind.NEW) {
            activeExecutionText = record.text
            hasActiveExecution = true
        } else if (record.kind == CommitKind.PATCH || record.kind == CommitKind.APPEND) {
            activeExecutionText = "$activeExecutionText ${record.text}".trim()
            hasActiveExecution = true
        }
    }

    private fun shouldTreatAsAppend(text: String, nowMs: Long): Boolean {
        if (lastCommittedText.isBlank()) return false
        val sinceCommit = nowMs - lastCommittedAtMs
        if (sinceCommit !in 0L..600L) return false
        if (repairMarkers.any { text.contains(it) }) return false
        if (cancelPhrases.any { text.contains(it) }) return false
        return appendPrefixes.any { text.startsWith(it) } && text.length <= 10
    }

    private fun computeEndpointThresholdMs(text: String): Long {
        val trimmed = text.trimEnd('。', '，', '.', ',', '…', ' ')
        if (trailingParticles.any { trimmed.endsWith(it) }) {
            return trailingParticleEndpointMs
        }
        if (trimmed == "给张三" || trimmed.startsWith("帮我把")) {
            return incompleteClauseEndpointMs
        }
        if (continuationOpenPrefixes.any { trimmed.endsWith(it) }) {
            return continuationEndpointMs
        }
        if (trimmed.contains("打开") && trimmed.length <= 6) {
            return continuationEndpointMs
        }
        return baseEndpointMs
    }

    private fun foldRepairAndAppend(existing: String, incoming: String): String {
        if (existing.isBlank()) return incoming
        if (incoming == existing) return existing
        // If ASR sends a cumulative prefix containing existing, prefer incoming.
        if (incoming.startsWith(existing)) return incoming

        // Check self-repair markers: replace prior clause/slot with repaired expression.
        for (marker in repairMarkers) {
            if (incoming.startsWith(marker)) {
                val repaired = incoming.removePrefix(marker).trim()
                if (repaired.isNotEmpty()) {
                    // Preserve leading "定明天" context for pure time repair like "不对8点" -> "定明天8点"
                    val timeOnly = repaired.matches(Regex("^\\d+点.*$"))
                    return if (timeOnly && existing.startsWith("定明天")) {
                        "定明天$repaired"
                    } else if (marker == "还是" && repaired.contains("点")) {
                        if (existing.startsWith("定明天")) "定明天$repaired" else repaired
                    } else {
                        repaired
                    }
                }
            }
        }

        // Incremental patch replacement / append.
        if (patchPrefixes.any { incoming.startsWith(it) }) {
            return "$existing $incoming".trim()
        }

        // Multi-pause concatenation.
        return if (existing.endsWith(incoming)) existing else "$existing$incoming"
    }

    private fun normalize(text: String): String = text.replace(Regex("[\\s，。,.！？!?]"), "")

    private fun clearBuffer() {
        bufferedUtterance = ""
        hasPendingUtterance = false
        pendingRepairSawAmbiguity = false
        pendingPatchMode = false
    }
}

/**
 * Pure-JVM deterministic Full-Duplex Timeline Simulator.
 *
 * Pumps 32 ms [AudioFrame]s on a [FakeClock] with zero `Thread.sleep()`, wiring together:
 * - [ScriptedAudioTrack]
 * - [FakeAsrStream]
 * - [FakeVlmSseClient]
 * - [FakeGestureDispatcher]
 * - [FakeTtsEngine]
 * - Pluggable [TurnPolicyAdapter]
 */
class DuplexTimelineSimulator(
    val clock: FakeClock = FakeClock(),
    val policy: TurnPolicyAdapter = DefaultTurnPolicyAdapter(),
    val frameMs: Long = ScriptedAudioTrack.FRAME_MS
) {

    var currentEpoch: Long = 1L
        private set
    var currentGeneration: Long = 1L
        private set

    val asr = FakeAsrStream(clock)
    val sse = FakeVlmSseClient(clock)
    val gestures = FakeGestureDispatcher(clock) { currentEpoch to currentGeneration }
    val tts = FakeTtsEngine(clock)

    val frames = mutableListOf<AudioFrame>()
    val commits = mutableListOf<CommitRecord>()
    val discardedEvents = mutableListOf<DiscardedEvent>()
    val droppedSseChunks = mutableListOf<SseChunk>()
    val dedupeDrops = mutableListOf<String>()
    val bargeInEventsMs = mutableListOf<Long>()

    private var track: ScriptedAudioTrack = ScriptedAudioTrack(frameMs)
    private var nextFrameSeq: Long = 0L
    private var pumpHandle: Cancellable? = null
    private var lastFrameStartMs: Long? = null
    private var currentSpeechStartMs: Long? = null
    var maxFrameGapMs: Long = 0L
        private set

    init {
        asr.setListener { event -> handleAsrEvent(event) }
    }

    fun loadTrack(scriptedTrack: ScriptedAudioTrack) {
        track = scriptedTrack
    }

    fun startAudioPump() {
        if (pumpHandle != null) return
        scheduleNextFrame(0L)
    }

    private fun scheduleNextFrame(delayMs: Long) {
        pumpHandle = clock.scheduleAfter(delayMs) {
            val seq = nextFrameSeq++
            val startMs = clock.nowMs
            val endMs = startMs + frameMs

            lastFrameStartMs?.let { prev ->
                val gap = startMs - prev
                if (gap > maxFrameGapMs) {
                    maxFrameGapMs = gap
                }
            }
            lastFrameStartMs = startMs

            val sample = track.sampleAt(startMs)
            val frame = AudioFrame(
                seq = seq,
                startMs = startMs,
                endMs = endMs,
                rmsDb = sample.rmsDb,
                vadProb = sample.vadProb,
                speechBandRatio = sample.speechBandRatio,
                echoCorrelation = sample.echoCorrelation
            )
            frames.add(frame)

            val isSpeech = !(tts.isSpeaking && frame.echoCorrelation >= 0.65f) &&
                frame.vadProb >= 0.60f &&
                frame.rmsDb >= -38f &&
                frame.speechBandRatio >= 0.55f
            if (isSpeech && currentSpeechStartMs == null) {
                currentSpeechStartMs = frame.startMs
            } else if (!isSpeech) {
                currentSpeechStartMs = null
            }

            applyDirective(policy.onAudioFrame(frame, tts.isSpeaking, currentEpoch))
            scheduleNextFrame(frameMs)
        }
    }

    fun runFor(durationMs: Long) {
        startAudioPump()
        clock.advanceBy(durationMs)
    }

    fun runUntil(targetMs: Long) {
        startAudioPump()
        clock.advanceTo(targetMs)
    }

    fun stopAudioPump() {
        pumpHandle?.cancel()
        pumpHandle = null
    }

    /**
     * Explicit epoch bump (e.g., user cancel or barge-in abort).
     * Cancels active SSE stream and queued gestures from older epochs.
     */
    fun bumpEpochAndCancel(reason: String) {
        currentEpoch++
        currentGeneration++
        sse.cancelActiveStream()
        gestures.cancelBeforeDispatch(minValidEpoch = currentEpoch, reason = reason)
        policy.onEpochCancelled(currentEpoch, clock.nowMs)
    }

    /**
     * Delivers an SSE chunk through the `(epoch, generation)` fence.
     */
    fun receiveSseChunk(chunk: SseChunk) {
        if (chunk.epoch != currentEpoch || chunk.generation != currentGeneration) {
            droppedSseChunks.add(chunk)
            discardedEvents.add(
                DiscardedEvent(
                    atMs = clock.nowMs,
                    reason = "sse_epoch_fence_drop",
                    payload = "${chunk.gestureAction ?: ""}(${chunk.gestureTarget ?: ""})",
                    eventEpoch = chunk.epoch,
                    currentEpoch = currentEpoch
                )
            )
            return
        }
        val action = chunk.gestureAction
        val target = chunk.gestureTarget
        if (action != null && target != null) {
            gestures.enqueue(
                action = action,
                target = target,
                epoch = chunk.epoch,
                generation = chunk.generation,
                dispatchDelayMs = 150L
            )
        }
    }

    private fun handleAsrEvent(event: AsrEvent) {
        val hasInFlight = sse.inFlight || gestures.records.any { it.status == GestureStatus.QUEUED }
        val directive = policy.onAsrEvent(
            event = event,
            nowMs = clock.nowMs,
            currentEpoch = currentEpoch,
            hasInFlightExecution = hasInFlight
        )
        when (directive) {
            is PolicyDirective.DiscardStale -> {
                discardedEvents.add(
                    DiscardedEvent(
                        atMs = clock.nowMs,
                        reason = directive.reason,
                        payload = event.text,
                        eventEpoch = event.epoch,
                        currentEpoch = currentEpoch
                    )
                )
            }
            is PolicyDirective.DedupeDrop -> {
                dedupeDrops.add(directive.reason)
            }
            else -> applyDirective(directive)
        }
    }

    private fun applyDirective(directive: PolicyDirective) {
        when (directive) {
            PolicyDirective.None -> Unit
            PolicyDirective.TriggerBargeInStop -> {
                bargeInEventsMs.add(clock.nowMs)
                tts.requestBargeInStop(detectedAtMs = clock.nowMs, speechStartMs = currentSpeechStartMs)
            }
            is PolicyDirective.CommitTurn -> {
                currentGeneration++
                val record = CommitRecord(
                    seq = commits.size + 1,
                    atMs = clock.nowMs,
                    epoch = currentEpoch,
                    generation = currentGeneration,
                    text = directive.text,
                    kind = directive.kind,
                    tag = directive.tag,
                    silenceWaitMs = directive.silenceWaitMs
                )
                commits.add(record)
                policy.onTurnCommitted(record)
            }
            is PolicyDirective.CancelAndBumpEpoch -> {
                bumpEpochAndCancel(directive.reason)
            }
            is PolicyDirective.DiscardStale -> {
                discardedEvents.add(
                    DiscardedEvent(
                        atMs = clock.nowMs,
                        reason = directive.reason,
                        payload = "",
                        eventEpoch = currentEpoch,
                        currentEpoch = currentEpoch
                    )
                )
            }
            is PolicyDirective.DedupeDrop -> {
                dedupeDrops.add(directive.reason)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Built-in continuous invariants
    // -------------------------------------------------------------------------

    fun assertNoDeafWindow(maxGapMs: Long = 32L) {
        assertTrue("Expected frames to be pumped", frames.isNotEmpty())
        assertTrue(
            "Deaf window detected: maxFrameGapMs=$maxFrameGapMs > allowed $maxGapMs",
            this.maxFrameGapMs <= maxGapMs
        )
    }

    fun assertNoStaleGesture() {
        val staleDispatched = gestures.dispatchedGestures().filter { g ->
            g.epoch < currentEpoch
        }
        assertTrue(
            "Stale gesture(s) dispatched after epoch bump (currentEpoch=$currentEpoch): $staleDispatched",
            staleDispatched.isEmpty()
        )
    }

    fun assertNoPrematureCommit(forbiddenSubstrings: List<String> = emptyList()) {
        for (forbidden in forbiddenSubstrings) {
            val bad = commits.filter { it.text.trim() == forbidden.trim() }
            assertTrue(
                "Premature commit detected for '$forbidden': $commits",
                bad.isEmpty()
            )
        }
    }

    fun assertTtsOutcome(
        expectedStoppedByBargeIn: Boolean,
        maxStopLatencyMs: Long? = null
    ) {
        val lastTts = tts.history.lastOrNull()
        assertTrue("Expected at least one TTS playback record", lastTts != null)
        lastTts!!
        assertEquals(
            "Unexpected TTS barge-in outcome for '${lastTts.text}' (bargeIns=$bargeInEventsMs)",
            expectedStoppedByBargeIn,
            lastTts.stoppedByBargeIn
        )
        if (!expectedStoppedByBargeIn) {
            assertFalse("TTS should not have been stopped by barge-in", lastTts.stoppedByBargeIn)
        }
        if (expectedStoppedByBargeIn && maxStopLatencyMs != null) {
            val latency = lastTts.stopLatencyMs
            assertTrue("Expected stopLatencyMs to be recorded", latency != null)
            assertTrue(
                "TTS stop latency ${latency}ms exceeded ${maxStopLatencyMs}ms",
                latency!! <= maxStopLatencyMs
            )
        }
    }
}
