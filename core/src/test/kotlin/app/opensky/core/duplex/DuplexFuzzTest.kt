package app.opensky.core.duplex

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Deterministic 200-seed fuzz suite exercising [DuplexTimelineSimulator] across randomized
 * pauses, dangling connectors, single/chained self-repairs, mid-task constraint patches,
 * VLM SSE delays (800-2500 ms), zombie SSE chunks after cancel, and transient noise/cough
 * spikes during TTS.
 *
 * Pure JVM, zero Android imports, zero `Thread.sleep()`. Runs in well under 500 ms.
 */
class DuplexFuzzTest {

    private val baseCommands = listOf(
        "打开美团",
        "帮我打开美团",
        "定明天7点",
        "帮我定明早闹钟",
        "打开淘宝",
        "今天天气怎么样",
        "给张三",
        "帮我查一下明天去北京的"
    )

    private val trailingConnectors = listOf(
        "的", "把", "给", "在", "去", "和", "跟", "帮我打开", "发微信"
    )

    private val singleRepairs = listOf(
        "不对，打开小红书",
        "不对8点",
        "不是，换成冰美式",
        "不对，打开高德导航"
    )

    private val chainedRepairs = listOf(
        "还是7点半吧",
        "不对，还是8点",
        "不是，还是打开小红书"
    )

    private val midTaskPatches = listOf(
        "顺便改到7点半",
        "改到8点",
        "改成少冰",
        "换成冰美式"
    )

    private val cancelPhrases = listOf(
        "算了别点",
        "取消",
        "停一下",
        "等等"
    )

    @Test
    fun `200 seeded randomized full-duplex timelines preserve core invariants under 500ms`() {
        val startNanos = System.nanoTime()

        for (seed in 1..200) {
            val rng = Random(seed.toLong())
            val sim = DuplexTimelineSimulator()
            var lastEpoch = sim.currentEpoch

            fun checkMonotonicEpoch(stepLabel: String) {
                assertTrue(
                    "seed=$seed ($stepLabel): epoch regressed from $lastEpoch to ${sim.currentEpoch}",
                    sim.currentEpoch >= lastEpoch
                )
                lastEpoch = sim.currentEpoch
            }

            // Randomized timing parameters within the specified bounds.
            val speech1Ms = 384L + rng.nextInt(12) * 32L
            val pause1Ms = 200L + rng.nextInt(2001).toLong() // 200..2200 ms
            val speech2Ms = 384L + rng.nextInt(12) * 32L
            val pause2Ms = 200L + rng.nextInt(2001).toLong() // 200..2200 ms
            val trailingSilenceMs = 900L + rng.nextInt(600).toLong()

            val useConnector = rng.nextBoolean()
            val useRepair = rng.nextBoolean()
            val useChainedRepair = useRepair && rng.nextBoolean()
            val useMidTaskPatch = rng.nextBoolean()
            val useCancelWithZombie = rng.nextBoolean()
            val useTtsNoiseSpike = rng.nextBoolean()
            val sseDelayMs = 800L + rng.nextInt(1701).toLong() // 800..2500 ms

            val initialText = if (useConnector) {
                val base = baseCommands[rng.nextInt(baseCommands.size)]
                val conn = trailingConnectors[rng.nextInt(trailingConnectors.size)]
                if (base.endsWith(conn)) base else "$base$conn"
            } else {
                baseCommands[rng.nextInt(baseCommands.size)]
            }

            // Optional TTS playback starting during pause1 with transient cough/noise spike (no overlapping user speech).
            val spikeDurationMs = 96L + rng.nextInt(5) * 32L // 96..224 ms
            val preSpike = maxOf(64L, pause1Ms / 3L)
            val actualSpikeDur = minOf(spikeDurationMs, maxOf(32L, pause1Ms - preSpike))
            val spikeStartMs = speech1Ms + preSpike
            val spikeEndMs = spikeStartMs + actualSpikeDur
            if (useTtsNoiseSpike) {
                sim.clock.scheduleAt(speech1Ms + 32L) {
                    sim.tts.speak("正在为您处理请求", durationMs = maxOf(320L, pause1Ms - 32L))
                }
            }

            val track = ScriptedAudioTrack.build {
                speech(speech1Ms)
                if (useTtsNoiseSpike) {
                    silence(preSpike)
                    noiseSpike(
                        durationMs = actualSpikeDur,
                        rmsDb = -10f + rng.nextFloat() * 4f,
                        vadProb = 0.68f + rng.nextFloat() * 0.16f,
                        speechBandRatio = 0.14f + rng.nextFloat() * 0.15f,
                        echoCorrelation = 0.05f,
                        label = "fuzz_cough_or_noise"
                    )
                    val remaining = pause1Ms - preSpike - actualSpikeDur
                    if (remaining > 0L) silence(remaining)
                } else {
                    silence(pause1Ms)
                }
                speech(speech2Ms)
                silence(pause2Ms)
                speech(480L)
                silence(trailingSilenceMs)
            }
            sim.loadTrack(track)

            // Emit initial ASR partial.
            val initialEpoch = sim.currentEpoch
            val firstEmitAt = maxOf(32L, speech1Ms - 64L)
            sim.asr.emitPartialAt(firstEmitAt, initialText, epoch = initialEpoch)

            // Emit single and optionally chained self-repair.
            val secondEmitAt = speech1Ms + pause1Ms + maxOf(32L, speech2Ms - 64L)
            if (useRepair) {
                val repairText = singleRepairs[rng.nextInt(singleRepairs.size)]
                sim.asr.emitPartialAt(secondEmitAt, repairText, epoch = initialEpoch)
                if (useChainedRepair) {
                    val chainedText = chainedRepairs[rng.nextInt(chainedRepairs.size)]
                    val chainedEmitAt = secondEmitAt + 224L
                    sim.asr.emitPartialAt(chainedEmitAt, chainedText, epoch = initialEpoch)
                }
            }

            // Advance into the conversation timeline.
            val phase1EndMs = speech1Ms + pause1Ms + speech2Ms + 640L
            sim.runFor(phase1EndMs)
            checkMonotonicEpoch("phase1")

            // Start a VLM SSE stream with randomized 800..2500 ms TTFT.
            val activeEpoch = sim.currentEpoch
            val activeGen = sim.currentGeneration
            val chunkAction = if (rng.nextBoolean()) "tap" else "launch"
            val chunkTarget = if (useCancelWithZombie) "pay" else "target_$seed"
            sim.sse.startStream(
                epoch = activeEpoch,
                generation = activeGen,
                ttftMs = sseDelayMs,
                deltas = listOf(
                    SseChunk(
                        epoch = activeEpoch,
                        generation = activeGen,
                        textDelta = "{\"action\":\"$chunkAction\",\"target\":\"$chunkTarget\"}",
                        gestureAction = chunkAction,
                        gestureTarget = chunkTarget
                    )
                ),
                onChunk = { chunk -> sim.receiveSseChunk(chunk) }
            )

            // Optionally apply mid-task constraint patch.
            if (useMidTaskPatch) {
                val patch = midTaskPatches[rng.nextInt(midTaskPatches.size)]
                sim.asr.emitFinalAfter(120L + rng.nextInt(250).toLong(), patch, epoch = activeEpoch)
            }

            // Optionally cancel and inject a zombie SSE chunk carrying stale (epoch, generation).
            if (useCancelWithZombie) {
                val cancelDelayMs = 200L + rng.nextInt(400).toLong()
                val zombieDelayMs = cancelDelayMs + 300L + rng.nextInt(1500).toLong()
                val cancelPhrase = cancelPhrases[rng.nextInt(cancelPhrases.size)]
                sim.sse.zombieChunkAfterCancel(
                    delayMs = zombieDelayMs,
                    staleEpoch = activeEpoch,
                    staleGeneration = activeGen,
                    action = "tap",
                    target = "pay",
                    onZombieDelivered = { chunk -> sim.receiveSseChunk(chunk) }
                )
                sim.asr.emitFinalAfter(cancelDelayMs, cancelPhrase, epoch = activeEpoch)
                sim.runFor(zombieDelayMs + 320L)
            } else {
                sim.runFor(sseDelayMs + 320L)
            }

            checkMonotonicEpoch("phase2")

            // Mandatory invariants on EVERY seed.
            sim.assertNoDeafWindow(maxGapMs = 32L)
            sim.assertNoStaleGesture()

            // Confirm no TTS false barge-in occurred during the non-speech noise spike window.
            if (useTtsNoiseSpike) {
                val falseSpikeBargeIns = sim.bargeInEventsMs.filter { it in spikeStartMs..spikeEndMs }
                assertTrue(
                    "seed=$seed: transient noise spike [$spikeStartMs..$spikeEndMs] triggered false barge-in at $falseSpikeBargeIns",
                    falseSpikeBargeIns.isEmpty()
                )
            }
        }

        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("200 fuzz seeds took ${elapsedMs}ms (expected < 500ms)", elapsedMs < 500L)
    }
}
