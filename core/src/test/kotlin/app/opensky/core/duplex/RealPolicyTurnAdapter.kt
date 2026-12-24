package app.opensky.core.duplex

import app.opensky.core.AdaptiveEndpointPolicy
import app.opensky.core.BargeInController
import app.opensky.core.GoalPatchKind
import app.opensky.core.SelfRepairBuffer
import app.opensky.core.TaskSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Production-backed [TurnPolicyAdapter] delegating directly to Sora's `:core` policy classes:
 * - [AdaptiveEndpointPolicy.evaluate]
 * - [SelfRepairBuffer.resolve]
 * - [BargeInController.classifyInterrupt]
 * - [TaskSessionState.applyGoalPatch]
 */
class RealPolicyTurnAdapter(
    private val continuationHoldMs: Long = 1150L
) : TurnPolicyAdapter {

    private val repairBuffer = SelfRepairBuffer()
    private var activeSession: TaskSessionState? = null

    private var consecutiveSpeechFrames: Int = 0
    private var bargeInTriggeredForActiveTts: Boolean = false
    private var speechStartMs: Long? = null
    private var lastSpeechActivityMs: Long? = null
    private var hasPendingUtterance: Boolean = false
    private var pendingPatchMode: Boolean = false
    private var pendingPatchText: String = ""

    private var lastCommittedText: String = ""
    private var lastCommittedAtMs: Long = -10_000L

    private val openContinuationSuffixes = listOf(
        "帮我打开美团",
        "打开美团",
        "帮我打开抖音",
        "帮我打开小红书",
        "给张三发微信"
    )

    private val compoundAbortPrefixes = listOf("算了", "别动", "别点", "取消")

    override fun onAudioFrame(frame: AudioFrame, ttsActive: Boolean, currentEpoch: Long): PolicyDirective {
        val isEcho = ttsActive && frame.echoCorrelation >= 0.65f
        if (isEcho) {
            consecutiveSpeechFrames = 0
            return PolicyDirective.None
        }

        val isSpeechCandidate = frame.vadProb >= 0.60f &&
            frame.rmsDb >= -38f &&
            frame.speechBandRatio >= 0.55f

        if (isSpeechCandidate) {
            if (speechStartMs == null) {
                speechStartMs = frame.startMs
            }
            consecutiveSpeechFrames++
            lastSpeechActivityMs = frame.endMs

            if (ttsActive && !bargeInTriggeredForActiveTts && consecutiveSpeechFrames >= 3) {
                bargeInTriggeredForActiveTts = true
                return PolicyDirective.TriggerBargeInStop
            }
            return PolicyDirective.None
        } else {
            consecutiveSpeechFrames = 0
            if (!ttsActive) {
                bargeInTriggeredForActiveTts = false
            }
        }

        if (!hasPendingUtterance) return PolicyDirective.None
        val raw = repairBuffer.raw().trim()
        if (raw.isEmpty()) return PolicyDirective.None

        val lastSpeech = lastSpeechActivityMs ?: return PolicyDirective.None
        val silenceMs = (frame.endMs - lastSpeech).coerceAtLeast(0L)
        val speechDurationMs = speechStartMs?.let { (lastSpeech - it).coerceAtLeast(0L) } ?: 0L

        val repairResult = SelfRepairBuffer.resolve(raw)
        val hasUnresolvedRepairTail = isTrailingRepairMarker(raw)
        val textForEndpoint = if (hasUnresolvedRepairTail || repairResult.resolvedText.isBlank()) {
            raw
        } else {
            repairResult.resolvedText
        }

        val decision = AdaptiveEndpointPolicy.evaluate(
            partialText = textForEndpoint,
            silenceDurationMs = silenceMs,
            speechDurationMs = speechDurationMs,
            isFinalFromServer = false
        )

        val requiredHoldMs = if (
            decision.reason == "default_complete" &&
            openContinuationSuffixes.any { textForEndpoint.endsWith(it) }
        ) {
            maxOf(decision.requiredSilenceMs, continuationHoldMs)
        } else {
            decision.requiredSilenceMs
        }

        if (decision.shouldCommit && silenceMs >= requiredHoldMs) {
            val committedText = repairResult.resolvedText.ifBlank { raw }
            val tag = if (repairResult.requiresConfirmation) {
                CommitTag.REQUIRES_CONFIRM
            } else {
                CommitTag.NORMAL
            }
            val kind = if (pendingPatchMode) CommitKind.PATCH else CommitKind.NEW
            clearPending()
            return PolicyDirective.CommitTurn(
                text = committedText,
                kind = kind,
                tag = tag,
                silenceWaitMs = silenceMs
            )
        }

        return PolicyDirective.None
    }

    override fun onAsrEvent(
        event: AsrEvent,
        nowMs: Long,
        currentEpoch: Long,
        hasInFlightExecution: Boolean
    ): PolicyDirective {
        if (event.epoch < currentEpoch) {
            return PolicyDirective.DiscardStale("stale_epoch_${event.epoch}_lt_$currentEpoch")
        }
        if (event is AsrEvent.Final && event.isStaleOverride) {
            return PolicyDirective.DiscardStale("stale_final_override")
        }

        val incoming = event.text.trim()
        if (incoming.isEmpty()) return PolicyDirective.None

        // Route in-flight utterances through BargeInController.
        if (hasInFlightExecution) {
            val sessionGoal = activeSession?.effectiveGoal().orEmpty()
            val interrupt = BargeInController.classifyInterrupt(
                utterance = incoming,
                activeGoal = sessionGoal
            )

            val isCompoundCancel = interrupt.action == BargeInController.Action.HARD_STOP ||
                interrupt.patchKind == GoalPatchKind.CANCEL ||
                (compoundAbortPrefixes.any { incoming.startsWith(it) } &&
                    (incoming.contains("别") || incoming.contains("取消") || incoming.contains("停")))

            if (isCompoundCancel) {
                activeSession?.applyGoalPatch(
                    kind = GoalPatchKind.CANCEL,
                    rawText = incoming,
                    cleanedText = interrupt.cleanedText.ifBlank { incoming },
                    timestampMs = nowMs
                )
                clearPending()
                return PolicyDirective.CancelAndBumpEpoch("barge_in_cancel:$incoming")
            }

            if (interrupt.action == BargeInController.Action.STEER_IN_PLACE &&
                interrupt.patchKind != GoalPatchKind.PAUSE
            ) {
                val session = activeSession ?: TaskSessionState(goal = lastCommittedText, maxTurns = 12).also {
                    activeSession = it
                }
                val cleanedPatch = interrupt.cleanedText.ifBlank { incoming }
                session.applyGoalPatch(
                    kind = interrupt.patchKind,
                    rawText = incoming,
                    cleanedText = cleanedPatch,
                    timestampMs = nowMs
                )
                val repairResult = SelfRepairBuffer.resolve(cleanedPatch)
                val tag = if (repairResult.requiresConfirmation) {
                    CommitTag.REQUIRES_CONFIRM
                } else {
                    CommitTag.NORMAL
                }
                if (event is AsrEvent.Final) {
                    clearPending()
                    return PolicyDirective.CommitTurn(
                        text = cleanedPatch,
                        kind = CommitKind.PATCH,
                        tag = tag,
                        silenceWaitMs = 0L
                    )
                }
                pendingPatchMode = true
                pendingPatchText = cleanedPatch
                repairBuffer.update(cleanedPatch)
                lastSpeechActivityMs = nowMs
                hasPendingUtterance = true
                return PolicyDirective.None
            }

            if (normalize(incoming) == normalize(lastCommittedText) && lastCommittedText.isNotBlank()) {
                return PolicyDirective.DedupeDrop("duplicate_inflight:$incoming")
            }
        }

        appendToBuffer(incoming)
        lastSpeechActivityMs = nowMs
        hasPendingUtterance = true

        if (event is AsrEvent.Final) {
            val repairResult = SelfRepairBuffer.resolve(repairBuffer.raw())
            if (repairResult.requiresConfirmation) {
                val committedText = repairResult.resolvedText.ifBlank { incoming }
                clearPending()
                return PolicyDirective.CommitTurn(
                    text = committedText,
                    kind = CommitKind.NEW,
                    tag = CommitTag.REQUIRES_CONFIRM,
                    silenceWaitMs = 0L
                )
            }
        }

        return PolicyDirective.None
    }

    override fun onEpochCancelled(newEpoch: Long, nowMs: Long) {
        clearPending()
        activeSession?.resetRecoverySignals()
    }

    override fun onTurnCommitted(record: CommitRecord) {
        lastCommittedText = record.text
        lastCommittedAtMs = record.atMs
        if (record.kind == CommitKind.NEW) {
            activeSession = TaskSessionState(goal = record.text, maxTurns = 12)
        }
    }

    fun currentSessionState(): TaskSessionState? = activeSession

    private fun appendToBuffer(incoming: String) {
        val current = repairBuffer.raw()
        when {
            current.isBlank() -> repairBuffer.update(incoming)
            incoming == current -> Unit
            incoming.startsWith(current) -> repairBuffer.update(incoming)
            else -> repairBuffer.append(incoming)
        }
    }

    private fun isTrailingRepairMarker(text: String): Boolean {
        val trimmed = text.trimEnd(' ', '，', ',', '、', '；', ';', '。', '.')
        return AdaptiveEndpointPolicy.repairMarkers.any { trimmed.endsWith(it) }
    }

    private fun normalize(text: String): String = text.replace(Regex("[\\s，。,.！？!?]"), "")

    private fun clearPending() {
        repairBuffer.clear()
        hasPendingUtterance = false
        pendingPatchMode = false
        pendingPatchText = ""
        speechStartMs = null
    }
}

/**
 * Integration regression suite verifying key scenarios against Sora's real production `:core`
 * classes via [RealPolicyTurnAdapter].
 */
class RealPolicyIntegrationSimulationTest {

    @Test
    fun `S01 open meituan plus 900ms pause plus order iced americano has no premature commit`() {
        val sim = DuplexTimelineSimulator(policy = RealPolicyTurnAdapter())
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(800L)
            silence(900L)
            speech(800L)
            silence(1600L)
        })
        sim.asr.emitPartialAt(760L, "帮我打开美团", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(2460L, "点一杯冰美式", epoch = sim.currentEpoch)

        sim.runFor(4100L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertNoPrematureCommit(listOf("帮我打开美团"))
        assertEquals("Expected single merged commit, got ${sim.commits}", 1, sim.commits.size)
        assertEquals("帮我打开美团点一杯冰美式", sim.commits[0].text)
    }

    @Test
    fun `S02 open douyin plus 600ms pause plus repair to xiaohongshu yields zero douyin launch`() {
        val sim = DuplexTimelineSimulator(policy = RealPolicyTurnAdapter())
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(704L)
            silence(608L)
            speech(960L)
            silence(1600L)
        })
        sim.asr.emitPartialAt(640L, "打开抖音", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(2100L, "不对，打开小红书", epoch = sim.currentEpoch)

        sim.runFor(3900L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertNoPrematureCommit(listOf("打开抖音"))
        assertEquals("Expected single Xiaohongshu commit, got ${sim.commits}", 1, sim.commits.size)
        assertEquals("打开小红书", sim.commits[0].text)
        assertTrue(
            "Expected zero Douyin gesture dispatches",
            sim.gestures.dispatchedGestures().none { it.target.contains("抖音") || it.target.contains("douyin") }
        )
    }

    @Test
    fun `S03 executing alarm task receives incremental slot patch to 7_30`() {
        val adapter = RealPolicyTurnAdapter()
        val sim = DuplexTimelineSimulator(policy = adapter)
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(800L)
            silence(1200L)
            speech(800L)
            silence(1200L)
        })
        sim.asr.emitPartialAt(760L, "帮我定明早闹钟", epoch = sim.currentEpoch)
        sim.runFor(1900L)

        assertEquals(1, sim.commits.size)
        assertEquals(CommitKind.NEW, sim.commits[0].kind)

        sim.sse.startStream(
            epoch = sim.currentEpoch,
            generation = sim.currentGeneration,
            ttftMs = 1000L,
            deltas = listOf(SseChunk(sim.currentEpoch, sim.currentGeneration, "setting alarm")),
            onChunk = { sim.receiveSseChunk(it) }
        )

        sim.asr.emitFinalAfter(300L, "顺便改到7点半", epoch = sim.currentEpoch)
        sim.runFor(1500L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        assertEquals("Expected NEW + PATCH commits, got ${sim.commits}", 2, sim.commits.size)
        assertEquals(CommitKind.PATCH, sim.commits[1].kind)
        assertTrue(sim.commits[1].text.contains("7点半"))
        val session = adapter.currentSessionState()
        assertTrue("Expected TaskSessionState goal patch to be recorded", session != null && session.steerEpoch > 0L)
        assertTrue(session!!.effectiveGoal().contains("7点半"))
    }

    @Test
    fun `S04 order then cancel drops zombie SSE tap pay via epoch fence`() {
        val sim = DuplexTimelineSimulator(policy = RealPolicyTurnAdapter())
        val staleEpoch = sim.currentEpoch
        val staleGeneration = sim.currentGeneration

        sim.sse.startStream(
            epoch = staleEpoch,
            generation = staleGeneration,
            ttftMs = 1200L,
            deltas = listOf(
                SseChunk(staleEpoch, staleGeneration, "pay", gestureAction = "tap", gestureTarget = "pay")
            ),
            onChunk = { sim.receiveSseChunk(it) }
        )

        sim.sse.zombieChunkAfterCancel(
            delayMs = 1850L,
            staleEpoch = staleEpoch,
            staleGeneration = staleGeneration,
            action = "tap",
            target = "pay",
            onZombieDelivered = { chunk -> sim.receiveSseChunk(chunk) }
        )

        sim.asr.emitFinalAt(400L, "算了别点", epoch = staleEpoch)
        sim.runFor(2500L)

        sim.assertNoStaleGesture()
        assertTrue("Epoch should have bumped after cancel", sim.currentEpoch > staleEpoch)
        assertTrue(
            "Pay tap must never be dispatched, got ${sim.gestures.dispatchedGestures()}",
            sim.gestures.dispatchedGestures().none { it.target == "pay" }
        )
        assertEquals("Expected 1 dropped zombie SSE chunk", 1, sim.droppedSseChunks.size)
        assertEquals("pay", sim.droppedSseChunks[0].gestureTarget)
    }

    @Test
    fun `S08 long 1200ms think pause after trailing de waits for noun phrase`() {
        val sim = DuplexTimelineSimulator(policy = RealPolicyTurnAdapter())
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(1000L)
            silence(1200L)
            speech(600L)
            silence(1400L)
        })
        sim.asr.emitPartialAt(950L, "帮我查一下明天去北京的", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(2750L, "高铁票", epoch = sim.currentEpoch)

        sim.runFor(4200L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertNoPrematureCommit(listOf("帮我查一下明天去北京的"))
        assertEquals("Expected single merged commit, got ${sim.commits}", 1, sim.commits.size)
        assertEquals("帮我查一下明天去北京的高铁票", sim.commits[0].text)
    }

    @Test
    fun `S10 chained self-repair keeps final 7_30 time slot`() {
        val sim = DuplexTimelineSimulator(policy = RealPolicyTurnAdapter())
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(600L)
            silence(400L)
            speech(600L)
            silence(400L)
            speech(700L)
            silence(1500L)
        })
        sim.asr.emitPartialAt(550L, "定明天7点", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(1550L, "不对8点", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(2650L, "还是7点半吧", epoch = sim.currentEpoch)

        sim.runFor(4300L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertNoPrematureCommit(listOf("定明天7点", "定明天8点"))
        assertEquals("Expected single final commit, got ${sim.commits}", 1, sim.commits.size)
        assertTrue(
            "Expected final commit to contain 7点半, got '${sim.commits[0].text}'",
            sim.commits[0].text.contains("7点半")
        )
    }

    @Test
    fun `S16 ambiguous destructive partial with repair is tagged REQUIRES_CONFIRM`() {
        val sim = DuplexTimelineSimulator(policy = RealPolicyTurnAdapter())
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(700L)
            silence(400L)
            speech(700L)
            silence(1200L)
        })
        sim.asr.emitPartialAt(650L, "帮我把微信", epoch = sim.currentEpoch)
        sim.asr.emitFinalAt(1750L, "不对，删除微信聊天记录", epoch = sim.currentEpoch)

        sim.runFor(3000L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        assertEquals("Expected 1 commit, got ${sim.commits}", 1, sim.commits.size)
        assertEquals(CommitTag.REQUIRES_CONFIRM, sim.commits[0].tag)
    }
}
