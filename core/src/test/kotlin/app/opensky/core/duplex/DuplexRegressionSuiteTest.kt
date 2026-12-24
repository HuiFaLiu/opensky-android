package app.opensky.core.duplex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 18-scenario deterministic adversarial regression suite (S01-S18) for Sora v4.6.0 full-duplex voice.
 *
 * Pure JVM, zero Android imports, zero `Thread.sleep()`. Runs in well under 500 ms.
 */
class DuplexRegressionSuiteTest {

    @Test
    fun `S01 open meituan plus 900ms pause plus order iced americano has no premature commit`() {
        val sim = DuplexTimelineSimulator()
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
        val sim = DuplexTimelineSimulator()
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
        val sim = DuplexTimelineSimulator()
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

        // Start in-flight execution for the committed alarm turn.
        sim.sse.startStream(
            epoch = sim.currentEpoch,
            generation = sim.currentGeneration,
            ttftMs = 1000L,
            deltas = listOf(SseChunk(sim.currentEpoch, sim.currentGeneration, "setting alarm")),
            onChunk = { sim.receiveSseChunk(it) }
        )

        // User adds an incremental slot patch while executing.
        sim.asr.emitFinalAfter(300L, "顺便改到7点半", epoch = sim.currentEpoch)
        sim.runFor(1500L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        assertEquals("Expected NEW + PATCH commits, got ${sim.commits}", 2, sim.commits.size)
        assertEquals(CommitKind.PATCH, sim.commits[1].kind)
        assertTrue(sim.commits[1].text.contains("7点半"))
    }

    @Test
    fun `S04 order then cancel drops zombie SSE tap pay via epoch fence`() {
        val sim = DuplexTimelineSimulator()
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

        // Schedule a zombie SSE chunk that arrives 1850ms later after cancel.
        sim.sse.zombieChunkAfterCancel(
            delayMs = 1850L,
            staleEpoch = staleEpoch,
            staleGeneration = staleGeneration,
            action = "tap",
            target = "pay",
            onZombieDelivered = { chunk -> sim.receiveSseChunk(chunk) }
        )

        // User aborts at t+400ms.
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
    fun `S05 commit followed 64ms later by hold on has zero deaf window`() {
        val sim = DuplexTimelineSimulator()
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(800L)
            silence(1200L)
            speech(500L)
            silence(600L)
        })
        sim.asr.emitPartialAt(760L, "今天天气怎么样", epoch = sim.currentEpoch)
        while (sim.commits.isEmpty() && sim.clock.nowMs < 2000L) {
            sim.runFor(32L)
        }

        assertEquals(1, sim.commits.size)
        val commitAtMs = sim.commits[0].atMs
        val epochAtCommit = sim.currentEpoch

        // Start execution immediately on commit and emit "等等" 64ms after commit.
        sim.sse.startStream(
            epoch = sim.currentEpoch,
            generation = sim.currentGeneration,
            ttftMs = 900L,
            deltas = emptyList(),
            onChunk = { sim.receiveSseChunk(it) }
        )
        val targetMs = maxOf(commitAtMs + 64L, sim.clock.nowMs + 32L)
        sim.asr.emitFinalAt(targetMs, "等等", epoch = epochAtCommit)
        sim.runFor(1000L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        assertTrue("Expected epoch bump after follow-up '等等'", sim.currentEpoch > epochAtCommit)
    }

    @Test
    fun `S06 TTS active ignores 160ms cough and 224ms noise spike`() {
        val sim = DuplexTimelineSimulator()
        sim.tts.speak("好的，正在为您查询明天的天气预报", durationMs = 3000L)
        sim.loadTrack(ScriptedAudioTrack.build {
            silence(500L)
            noiseSpike(160L, rmsDb = -8f, vadProb = 0.78f, speechBandRatio = 0.22f, label = "cough")
            silence(600L)
            noiseSpike(224L, rmsDb = -12f, vadProb = 0.70f, speechBandRatio = 0.18f, label = "noise_spike")
            silence(1600L)
        })

        sim.runFor(3100L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertTtsOutcome(expectedStoppedByBargeIn = false)
        assertTrue("Expected zero barge-in events", sim.bargeInEventsMs.isEmpty())
    }

    @Test
    fun `S07 three-part multi-pause message command commits once`() {
        val sim = DuplexTimelineSimulator()
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(500L)
            silence(300L)
            speech(500L)
            silence(700L)
            speech(700L)
            silence(1500L)
        })
        sim.asr.emitPartialAt(450L, "给张三", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(1200L, "发微信", epoch = sim.currentEpoch)
        sim.asr.emitPartialAt(2600L, "说我晚点到", epoch = sim.currentEpoch)

        sim.runFor(4200L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertNoPrematureCommit(listOf("给张三", "给张三发微信"))
        assertEquals("Expected single commit, got ${sim.commits}", 1, sim.commits.size)
        assertEquals("给张三发微信说我晚点到", sim.commits[0].text)
    }

    @Test
    fun `S08 long 1200ms think pause after trailing de waits for noun phrase`() {
        val sim = DuplexTimelineSimulator()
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
    fun `S09 clean weather query commits within 650 to 1250 ms silence`() {
        val sim = DuplexTimelineSimulator()
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(960L)
            silence(2000L)
        })
        sim.asr.emitPartialAt(900L, "今天天气怎么样", epoch = sim.currentEpoch)

        sim.runFor(3000L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        assertEquals("Expected single commit, got ${sim.commits}", 1, sim.commits.size)
        assertEquals("今天天气怎么样", sim.commits[0].text)
        val waitMs = sim.commits[0].silenceWaitMs
        assertTrue(
            "Expected silenceWaitMs in [650, 1250] ms, got ${waitMs}ms",
            waitMs in 650L..1250L
        )
    }

    @Test
    fun `S10 chained self-repair keeps final 7_30 time slot`() {
        val sim = DuplexTimelineSimulator()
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
    fun `S11 slow 2500ms SSE plus repeated open taobao dedupes to single launch`() {
        val sim = DuplexTimelineSimulator()
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(700L)
            silence(1500L)
            speech(700L)
            silence(2000L)
        })
        sim.asr.emitPartialAt(650L, "打开淘宝", epoch = sim.currentEpoch)
        sim.runFor(2000L)

        assertEquals(1, sim.commits.size)
        assertEquals("打开淘宝", sim.commits[0].text)

        sim.sse.startStream(
            epoch = sim.currentEpoch,
            generation = sim.currentGeneration,
            ttftMs = 2500L,
            deltas = listOf(
                SseChunk(sim.currentEpoch, sim.currentGeneration, "launch taobao", gestureAction = "launch", gestureTarget = "com.taobao.taobao")
            ),
            onChunk = { sim.receiveSseChunk(it) }
        )

        // User repeats the exact same command while slow SSE is still in-flight.
        sim.asr.emitFinalAfter(800L, "打开淘宝", epoch = sim.currentEpoch)
        sim.runFor(3200L)

        sim.assertNoStaleGesture()
        assertEquals("Expected 1 deduped drop", 1, sim.dedupeDrops.size)
        assertEquals(
            "Expected exactly 1 Taobao launch gesture, got ${sim.gestures.dispatchedGestures()}",
            1,
            sim.gestures.dispatchedGestures().size
        )
    }

    @Test
    fun `S12 late ASR final arriving 180ms after epoch cancel is discarded`() {
        val sim = DuplexTimelineSimulator()
        val oldEpoch = sim.currentEpoch

        sim.clock.scheduleAt(500L) {
            sim.bumpEpochAndCancel("user_cancel")
        }
        // Late ASR final from oldEpoch arrives 180ms after cancel.
        sim.asr.emitFinalAt(680L, "打开支付宝", epoch = oldEpoch)

        sim.runFor(1500L)

        assertTrue("Expected zero commits from late ASR final, got ${sim.commits}", sim.commits.isEmpty())
        assertEquals("Expected 1 discarded stale ASR event", 1, sim.discardedEvents.size)
        assertEquals(oldEpoch, sim.discardedEvents[0].eventEpoch)
        assertTrue(sim.discardedEvents[0].currentEpoch > oldEpoch)
    }

    @Test
    fun `S13 TTS echo leak with 0_82 correlation causes zero self-barge-in`() {
        val sim = DuplexTimelineSimulator()
        sim.tts.speak("好的，已为您打开导航", durationMs = 2500L, enableEchoLeak = true)
        sim.loadTrack(ScriptedAudioTrack.build {
            silence(300L)
            echoLeak(1200L, rmsDb = -18f, vadProb = 0.90f, speechBandRatio = 0.80f, echoCorrelation = 0.82f)
            silence(1000L)
        })

        sim.runFor(2600L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertTtsOutcome(expectedStoppedByBargeIn = false)
        assertTrue("Echo leak must not trigger barge-in", sim.bargeInEventsMs.isEmpty())
    }

    @Test
    fun `S14 real user barge-in during TTS stops within 160ms`() {
        val sim = DuplexTimelineSimulator()
        sim.tts.speak("明天北京晴转多云，最高气温二十四度，适合外出活动", durationMs = 3000L)
        sim.loadTrack(ScriptedAudioTrack.build {
            silence(640L)
            speech(640L, rmsDb = -16f, vadProb = 0.95f, speechBandRatio = 0.85f, echoCorrelation = 0.05f)
            silence(1000L)
        })
        sim.asr.emitPartialAt(800L, "停一下", epoch = sim.currentEpoch)

        sim.runFor(2300L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertTtsOutcome(expectedStoppedByBargeIn = true, maxStopLatencyMs = 160L)
        assertFalse("Expected barge-in event timestamp", sim.bargeInEventsMs.isEmpty())
    }

    @Test
    fun `S15 queued gesture with 150ms delay aborted at t+50ms is CANCELLED_BEFORE_DISPATCH`() {
        val sim = DuplexTimelineSimulator()
        val epoch = sim.currentEpoch
        val gen = sim.currentGeneration

        sim.clock.scheduleAt(100L) {
            sim.gestures.enqueue(
                action = "tap",
                target = "send",
                epoch = epoch,
                generation = gen,
                dispatchDelayMs = 150L
            )
        }
        // Abort arrives 50ms after enqueue (100ms before dispatch deadline).
        sim.clock.scheduleAt(150L) {
            sim.bumpEpochAndCancel("user_abort")
        }

        sim.runFor(500L)

        sim.assertNoStaleGesture()
        assertTrue("No gesture should have dispatched", sim.gestures.dispatchedGestures().isEmpty())
        assertEquals(1, sim.gestures.cancelledBeforeDispatchGestures().size)
        assertEquals(GestureStatus.CANCELLED_BEFORE_DISPATCH, sim.gestures.records[0].status)
    }

    @Test
    fun `S16 ambiguous destructive partial with repair is tagged REQUIRES_CONFIRM`() {
        val sim = DuplexTimelineSimulator()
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

    @Test
    fun `S17 rapid slot append 200ms after navigation commit appends incrementally`() {
        val sim = DuplexTimelineSimulator()
        sim.loadTrack(ScriptedAudioTrack.build {
            speech(800L)
            silence(1500L)
            speech(500L)
            silence(1000L)
        })
        sim.asr.emitPartialAt(750L, "打开高德导航", epoch = sim.currentEpoch)
        sim.runFor(2200L)

        assertEquals(1, sim.commits.size)
        assertEquals(CommitKind.NEW, sim.commits[0].kind)
        assertEquals("打开高德导航", sim.commits[0].text)

        sim.asr.emitFinalAfter(200L, "去公司", epoch = sim.currentEpoch)
        sim.runFor(600L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        assertEquals("Expected NEW + APPEND commits, got ${sim.commits}", 2, sim.commits.size)
        assertEquals(CommitKind.APPEND, sim.commits[1].kind)
        assertEquals("去公司", sim.commits[1].text)
    }

    @Test
    fun `S18 three 96ms door clap bursts separated by 400ms during TTS keep TTS playing`() {
        val sim = DuplexTimelineSimulator()
        sim.tts.speak("正在为您朗读今天的新闻摘要", durationMs = 3200L)
        sim.loadTrack(ScriptedAudioTrack.build {
            silence(300L)
            noiseSpike(96L, rmsDb = -6f, vadProb = 0.80f, speechBandRatio = 0.15f, label = "clap_1")
            silence(400L)
            noiseSpike(96L, rmsDb = -6f, vadProb = 0.82f, speechBandRatio = 0.14f, label = "clap_2")
            silence(400L)
            noiseSpike(96L, rmsDb = -5f, vadProb = 0.79f, speechBandRatio = 0.16f, label = "clap_3")
            silence(1800L)
        })

        sim.runFor(3250L)

        sim.assertNoDeafWindow(maxGapMs = 32L)
        sim.assertTtsOutcome(expectedStoppedByBargeIn = false)
        assertTrue("Door/clap bursts must not trigger barge-in", sim.bargeInEventsMs.isEmpty())
    }
}
