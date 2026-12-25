package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TurnLatencyTelemetryV600Test {

    @Test
    fun emptyTelemetry_returnsZeroSummaryWithoutNaN() {
        val telemetry = TurnLatencyTelemetry()
        val summary = telemetry.summarize()

        assertEquals(0, summary.turnCount)
        assertEquals(LatencyPercentiles.EMPTY, summary.total)
        assertEquals(LatencyPercentiles.EMPTY, summary.observe)
        assertEquals(LatencyPercentiles.EMPTY, summary.a11y)
        assertEquals(LatencyPercentiles.EMPTY, summary.capture)
        assertEquals(LatencyPercentiles.EMPTY, summary.prompt)
        assertEquals(LatencyPercentiles.EMPTY, summary.ttft)
        assertEquals(LatencyPercentiles.EMPTY, summary.decode)
        assertEquals(LatencyPercentiles.EMPTY, summary.exec)
        assertEquals(LatencyPercentiles.EMPTY, summary.settle)
        assertEquals(0L, summary.totalCacheHitTokens)
        assertEquals(0L, summary.totalPromptTokens)
        assertEquals(0L, summary.totalCompletionTokens)
        assertEquals(0.0, summary.cacheHitRate, 0.0)
        assertFalse(summary.cacheHitRate.isNaN())
        for (tier in ExecutionTier.values()) {
            assertEquals(0, summary.tierCounts[tier])
        }
        assertTrue(summary.formatCompactLog().isNotBlank())
    }

    @Test
    fun exactPercentileMath_forTenOrderedSamples() {
        val telemetry = TurnLatencyTelemetry()
        for (i in 1..10) {
            val ms = i * 100L
            telemetry.record(
                TurnLatencySample(
                    turn = i,
                    tier = ExecutionTier.TIER_2_VISION,
                    observeMs = ms,
                    a11yMs = ms / 2L,
                    captureMs = ms,
                    promptMs = ms,
                    ttftMs = ms,
                    decodeMs = ms,
                    execMs = ms,
                    settleMs = ms,
                    totalMs = ms
                )
            )
        }

        val summary = telemetry.summarize()
        assertEquals(10, summary.turnCount)
        assertEquals(10, summary.total.count)
        assertEquals(550.0, summary.total.meanMs, 0.0001)
        assertEquals(500L, summary.total.p50Ms)
        assertEquals(900L, summary.total.p90Ms)
        assertEquals(1000L, summary.total.maxMs)

        assertEquals(275.0, summary.a11y.meanMs, 0.0001)
        assertEquals(250L, summary.a11y.p50Ms)
        assertEquals(450L, summary.a11y.p90Ms)
        assertEquals(500L, summary.a11y.maxMs)
    }

    @Test
    fun negativeDurationsAndTokenCounts_areClampedToZero() {
        val telemetry = TurnLatencyTelemetry()
        telemetry.record(
            TurnLatencySample(
                turn = 1,
                tier = ExecutionTier.TIER_3_RECOVERY,
                observeMs = -10L,
                a11yMs = -20L,
                captureMs = -30L,
                promptMs = -40L,
                ttftMs = -50L,
                decodeMs = -60L,
                execMs = -70L,
                settleMs = -80L,
                totalMs = -90L,
                cacheHitTokens = -100,
                promptTokens = -200,
                completionTokens = -300,
                speculativeStep0Used = false,
                actionCount = -5
            )
        )

        val recorded = telemetry.samples().single()
        assertEquals(0L, recorded.observeMs)
        assertEquals(0L, recorded.a11yMs)
        assertEquals(0L, recorded.captureMs)
        assertEquals(0L, recorded.promptMs)
        assertEquals(0L, recorded.ttftMs)
        assertEquals(0L, recorded.decodeMs)
        assertEquals(0L, recorded.execMs)
        assertEquals(0L, recorded.settleMs)
        assertEquals(0L, recorded.totalMs)
        assertEquals(0, recorded.cacheHitTokens)
        assertEquals(0, recorded.promptTokens)
        assertEquals(0, recorded.completionTokens)
        assertEquals(0, recorded.actionCount)

        val summary = telemetry.summarize()
        assertEquals(0.0, summary.total.meanMs, 0.0)
        assertEquals(0L, summary.totalCacheHitTokens)
        assertEquals(0L, summary.totalPromptTokens)
        assertEquals(0L, summary.totalCompletionTokens)
        assertEquals(0.0, summary.cacheHitRate, 0.0)
    }

    @Test
    fun tierCountsAndCacheHitRate_areCalculatedAccurately() {
        val telemetry = TurnLatencyTelemetry()
        telemetry.record(
            TurnLatencySample(
                turn = 1,
                tier = ExecutionTier.TIER_0_LOCAL,
                totalMs = 50L,
                cacheHitTokens = 0,
                promptTokens = 0,
                completionTokens = 0
            )
        )
        assertEquals(0.0, telemetry.summarize().cacheHitRate, 0.0)

        telemetry.record(
            TurnLatencySample(
                turn = 2,
                tier = ExecutionTier.TIER_1_TEXT,
                totalMs = 200L,
                cacheHitTokens = 300,
                promptTokens = 400,
                completionTokens = 50
            )
        )
        telemetry.record(
            TurnLatencySample(
                turn = 3,
                tier = ExecutionTier.TIER_2_VISION,
                totalMs = 600L,
                cacheHitTokens = 500,
                promptTokens = 600,
                completionTokens = 100
            )
        )
        telemetry.record(
            TurnLatencySample(
                turn = 4,
                tier = ExecutionTier.TIER_2_VISION,
                totalMs = 500L,
                cacheHitTokens = 0,
                promptTokens = 0,
                completionTokens = 0
            )
        )

        val summary = telemetry.summarize()
        assertEquals(4, summary.turnCount)
        assertEquals(1, summary.tierCounts[ExecutionTier.TIER_0_LOCAL])
        assertEquals(1, summary.tierCounts[ExecutionTier.TIER_1_TEXT])
        assertEquals(2, summary.tierCounts[ExecutionTier.TIER_2_VISION])
        assertEquals(0, summary.tierCounts[ExecutionTier.TIER_3_RECOVERY])
        assertEquals(800L, summary.totalCacheHitTokens)
        assertEquals(1000L, summary.totalPromptTokens)
        assertEquals(150L, summary.totalCompletionTokens)
        assertEquals(0.8, summary.cacheHitRate, 0.0001)
    }

    @Test
    fun clearResetsStateAndSamplesReturnsImmutableSnapshot() {
        val telemetry = TurnLatencyTelemetry()
        val sample1 = TurnLatencySample(turn = 1, tier = ExecutionTier.TIER_1_TEXT, totalMs = 120L)
        telemetry.record(sample1)

        val snapshotBefore = telemetry.samples()
        assertEquals(1, snapshotBefore.size)

        telemetry.record(TurnLatencySample(turn = 2, tier = ExecutionTier.TIER_2_VISION, totalMs = 300L))
        assertEquals(1, snapshotBefore.size)
        assertEquals(2, telemetry.samples().size)

        val logLine = telemetry.formatTurnLog(sample1)
        assertTrue(logLine.contains("[TurnLatency]"))
        assertTrue(logLine.contains("t=1"))
        assertTrue(logLine.contains("tier=T1"))

        telemetry.clear()
        assertTrue(telemetry.samples().isEmpty())
        assertEquals(0, telemetry.summarize().turnCount)
        assertEquals(1, snapshotBefore.size)
    }

    @Test
    fun concurrentRecordAndRead_hasNoExceptionsAndNoLostSamples() {
        val telemetry = TurnLatencyTelemetry()
        val writerCount = 8
        val samplesPerWriter = 250
        val readerCount = 4
        val pool = Executors.newFixedThreadPool(writerCount + readerCount)
        val startGate = CountDownLatch(1)
        val writersDone = CountDownLatch(writerCount)
        val allDone = CountDownLatch(writerCount + readerCount)
        val keepReading = AtomicBoolean(true)
        val errors = ConcurrentLinkedQueue<Throwable>()

        for (w in 0 until writerCount) {
            pool.submit {
                try {
                    startGate.await()
                    val tier = ExecutionTier.values()[w % ExecutionTier.values().size]
                    for (i in 0 until samplesPerWriter) {
                        telemetry.record(
                            TurnLatencySample(
                                turn = w * samplesPerWriter + i,
                                tier = tier,
                                observeMs = (i % 50).toLong(),
                                a11yMs = (i % 20).toLong(),
                                captureMs = (i % 40).toLong(),
                                promptMs = (i % 15).toLong(),
                                ttftMs = (i % 200).toLong(),
                                decodeMs = (i % 150).toLong(),
                                execMs = (i % 60).toLong(),
                                settleMs = (i % 80).toLong(),
                                totalMs = (100 + i % 500).toLong(),
                                cacheHitTokens = 10,
                                promptTokens = 20,
                                completionTokens = 5
                            )
                        )
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    writersDone.countDown()
                    allDone.countDown()
                }
            }
        }

        for (r in 0 until readerCount) {
            pool.submit {
                try {
                    startGate.await()
                    while (keepReading.get()) {
                        val snap = telemetry.samples()
                        val summary = telemetry.summarize()
                        assertTrue(summary.turnCount >= snap.size - writerCount * samplesPerWriter)
                        assertFalse(summary.cacheHitRate.isNaN())
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    allDone.countDown()
                }
            }
        }

        startGate.countDown()
        assertTrue("Writers timed out", writersDone.await(10, TimeUnit.SECONDS))
        keepReading.set(false)
        assertTrue("Readers timed out", allDone.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
        val finalSummary = telemetry.summarize()
        assertEquals(writerCount * samplesPerWriter, finalSummary.turnCount)
        assertEquals(writerCount * samplesPerWriter, telemetry.samples().size)
        assertEquals(0.5, finalSummary.cacheHitRate, 0.0001)
    }

    @Test
    fun overheadSanityCheck_thousandSamplesAndSummarizeCompletesFast() {
        val telemetry = TurnLatencyTelemetry()
        val startNs = System.nanoTime()
        for (i in 1..1000) {
            telemetry.record(
                TurnLatencySample(
                    turn = i,
                    tier = ExecutionTier.TIER_2_VISION,
                    observeMs = 80L,
                    a11yMs = 20L,
                    captureMs = 60L,
                    promptMs = 10L,
                    ttftMs = 300L,
                    decodeMs = 200L,
                    execMs = 40L,
                    settleMs = 90L,
                    totalMs = (800 + (i % 400)).toLong(),
                    cacheHitTokens = 400,
                    promptTokens = 800,
                    completionTokens = 64
                )
            )
        }
        val summary = telemetry.summarize()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertEquals(1000, summary.turnCount)
        assertTrue(
            "Expected 1000 records + summarize() < 200ms, took ${elapsedMs}ms",
            elapsedMs < 200L
        )
    }
}
