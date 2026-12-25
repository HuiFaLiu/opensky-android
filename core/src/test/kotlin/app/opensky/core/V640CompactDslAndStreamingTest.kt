package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class V640CompactDslAndStreamingTest {

    companion object {
        val V610_LOCAL_PIPELINE = StageLatencyProfile.V570_BASELINE.copy(
            name = "v6.1.0-local",
            a11yMs = 65L,
            frameHashCollisionMs = 0L,
            swipePreSleepMs = 0L,
            pinchDurationMs = 280L,
            preCaptureSavingsMs = 120L
        )
        val V620_TRANSPORT = V610_LOCAL_PIPELINE.copy(
            name = "v6.2.0-transport",
            promptMs = 22L,
            sseDrainMs = 60L,
            preCaptureSavingsMs = 140L
        )
        val V630_PROMPT_CACHE = V620_TRANSPORT.copy(
            name = "v6.3.0-prompt-cache",
            promptMs = 14L,
            ttftMs = 680L,
            decodeMs = 460L
        )
        val V640_DSL_STREAMING = V630_PROMPT_CACHE.copy(
            name = "v6.4.0-dsl-streaming",
            decodeMs = 190L,
            settleMs = 155L
        )
    }

    @Test
    fun compactDslParsesAllVerbsEscapesChineseAndPipesInsideQuotes() {
        val line = """c 5 | t "搜索 \"Sora|AI\" 中文" 0 | cc "搜索" | sw 500 800 500 200 | tap 412 830 | p 500 500 1.8 | sys back | done "已完成""""
        assertTrue(CompactActionDsl.isLikelyDsl(line))

        val steps = CompactActionDsl.parseLine(line)
        assertNotNull("Expected valid DSL line to parse", steps)
        steps!!
        assertEquals(8, steps.size)

        // 0: c 5
        assertEquals(MobileAction.CLICK_NUMBER, steps[0].action)
        assertEquals(5, steps[0].number)

        // 1: t "搜索 \"Sora|AI\" 中文" 0
        assertEquals(MobileAction.TYPE, steps[1].action)
        assertEquals("搜索 \"Sora|AI\" 中文", steps[1].text)
        assertFalse(steps[1].submit)

        // 2: cc "搜索"
        assertEquals(MobileAction.CLICK_CONTROL, steps[2].action)
        assertEquals("搜索", steps[2].text)

        // 3: sw 500 800 500 200
        assertEquals(MobileAction.SWIPE, steps[3].action)
        assertEquals(500, steps[3].x)
        assertEquals(800, steps[3].y)
        assertEquals(500, steps[3].x2)
        assertEquals(200, steps[3].y2)

        // 4: tap 412 830
        assertEquals(MobileAction.TAP, steps[4].action)
        assertEquals(412, steps[4].x)
        assertEquals(830, steps[4].y)

        // 5: p 500 500 1.8
        assertEquals(MobileAction.PINCH, steps[5].action)
        assertEquals(500, steps[5].x)
        assertEquals(500, steps[5].y)
        assertNotNull(steps[5].scale)
        assertEquals(1.8f, steps[5].scale!!, 0.001f)

        // 6: sys back
        assertEquals(MobileAction.SYSTEM_ACTION, steps[6].action)
        assertEquals("back", steps[6].text)

        // 7: done "已完成"
        assertEquals(MobileAction.DONE, steps[7].action)
        assertEquals("已完成", steps[7].text)
    }

    @Test
    fun compactDslAchievesOver60PercentCompressionVsJson() {
        val dsl = """c 5 | t "搜索天气" 0 | cc "搜索""""
        val json = """{"steps":[{"action":"click_number","number":5},{"action":"type","text":"搜索天气","submit":false},{"action":"click_control","text":"搜索"}]}"""

        val dslBytes = dsl.toByteArray(Charsets.UTF_8).size
        val jsonBytes = json.toByteArray(Charsets.UTF_8).size
        val compression = 1.0 - (dslBytes.toDouble() / jsonBytes.toDouble())

        assertTrue(
            "Expected DSL compression (${String.format(Locale.US, "%.2f%%", compression * 100.0)}) >= 60.0% (dsl=$dslBytes B, json=$jsonBytes B)",
            compression >= 0.60
        )

        val parsed = CompactActionDsl.parseLine(dsl)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.size)
        val formatted = CompactActionDsl.formatToDsl(parsed)
        assertEquals(dsl, formatted)
    }

    @Test
    fun streamingDslParserEmitsStepsIncrementallyAcrossArbitraryChunks() {
        val stream = """c 3 | t "你好世界" 1 | sw 500 750 500 250"""
        val parser = StreamingDslParser()
        val emitted = mutableListOf<ActionStep>()
        var step0EmittedAt = -1
        var step1EmittedAt = -1

        val step1EndIndex = stream.indexOf("\" 1") + 3
        val step2StartIndex = stream.indexOf("sw ")

        var cursor = 0
        while (cursor < stream.length) {
            val end = (cursor + 2).coerceAtMost(stream.length)
            val delta = stream.substring(cursor, end)
            val chunkSteps = parser.feedDelta(delta)
            for (step in chunkSteps) {
                emitted.add(step)
                if (emitted.size == 1) step0EmittedAt = end
                if (emitted.size == 2) step1EmittedAt = end
            }
            cursor = end
        }

        val flushed = parser.flush()
        emitted.addAll(flushed)

        assertFalse("Valid streaming DSL must not set malformed flag", parser.malformed)
        assertEquals(3, emitted.size)

        assertTrue(
            "Step 0 must emit before Step 1 finishes streaming (emittedAt=$step0EmittedAt, step1End=$step1EndIndex)",
            step0EmittedAt in 1 until step1EndIndex
        )
        assertTrue(
            "Step 1 must emit before Step 2 finishes streaming (emittedAt=$step1EmittedAt, totalLen=${stream.length}, step2Start=$step2StartIndex)",
            step1EmittedAt in 1 until stream.length
        )
        assertEquals(
            "flush() should emit final Step 2",
            1,
            flushed.size
        )

        assertEquals(MobileAction.CLICK_NUMBER, emitted[0].action)
        assertEquals(3, emitted[0].number)

        assertEquals(MobileAction.TYPE, emitted[1].action)
        assertEquals("你好世界", emitted[1].text)
        assertTrue(emitted[1].submit)

        assertEquals(MobileAction.SWIPE, emitted[2].action)
        assertEquals(500, emitted[2].x)
        assertEquals(750, emitted[2].y)
        assertEquals(500, emitted[2].x2)
        assertEquals(250, emitted[2].y2)
    }

    @Test
    fun malformedAndJsonInputsReturnNullForSafeFallback() {
        val jsonInput = """{ "steps": [] }"""
        assertFalse(CompactActionDsl.isLikelyDsl(jsonInput))
        assertNull(CompactActionDsl.parseLine(jsonInput))

        val truncatedQuote = """t "未闭合"""
        assertNull(CompactActionDsl.parseLine(truncatedQuote))
        val parser = StreamingDslParser()
        val deltaSteps = parser.feedDelta(truncatedQuote)
        val flushedSteps = parser.flush()
        assertTrue(deltaSteps.isEmpty())
        assertTrue(flushedSteps.isEmpty())
        assertTrue(
            "StreamingDslParser must mark malformed=true on flush() for unclosed quote",
            parser.malformed
        )

        val unknownVerb = "foo 123"
        assertNull(CompactActionDsl.parseLine(unknownVerb))
    }

    @Test
    fun multiStepSpeculativeGateAllowsSafeChainsAndBlocksRiskOrCrossApp() {
        assertEquals(3, PipelineEligibilityGate.MAX_SPECULATIVE_CHAIN_STEPS)

        val clickNum = ActionStep(action = MobileAction.CLICK_NUMBER, number = 5)
        val typeNoSubmit = ActionStep(action = MobileAction.TYPE, text = "hi", submit = false)
        val typeWithSubmit = ActionStep(action = MobileAction.TYPE, text = "hi", submit = true)
        val clickControl = ActionStep(action = MobileAction.CLICK_CONTROL, text = "搜索")
        val swipe = ActionStep(action = MobileAction.SWIPE, x = 500, y = 800, x2 = 500, y2 = 200)
        val openApp = ActionStep(action = MobileAction.OPEN_APP, text = "com.example.app")
        val sendRisk = ActionStep(action = MobileAction.CLICK_CONTROL, text = "发送", effect = RiskEffect.SEND)
        val payRisk = ActionStep(action = MobileAction.CLICK_CONTROL, text = "立即支付", effect = RiskEffect.PAY)

        // Safe 3-step chain: CLICK_NUMBER(5) -> TYPE("hi", submit=false) -> CLICK_CONTROL("搜索")
        assertTrue(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 0,
                step = clickNum,
                previousStep = null,
                isTargetVerified = true
            )
        )
        assertTrue(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = typeNoSubmit,
                previousStep = clickNum,
                isTargetVerified = true
            )
        )
        assertTrue(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 2,
                step = clickControl,
                previousStep = typeNoSubmit,
                isTargetVerified = true
            )
        )

        // Safe 2-step chain: CLICK_NUMBER(5) -> SWIPE
        assertTrue(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = swipe,
                previousStep = clickNum,
                isTargetVerified = true
            )
        )

        // Risk effects blocked
        assertFalse(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = sendRisk,
                previousStep = typeNoSubmit,
                isTargetVerified = true
            )
        )
        assertFalse(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = payRisk,
                previousStep = clickNum,
                isTargetVerified = true
            )
        )

        // Package change & stale frame blocked
        assertFalse(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = typeNoSubmit,
                previousStep = clickNum,
                isTargetVerified = true,
                packageChanged = true
            )
        )
        assertFalse(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = typeNoSubmit,
                previousStep = clickNum,
                isTargetVerified = true,
                staleFrameDetected = true
            )
        )

        // Chaining after OPEN_APP blocked
        assertFalse(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = clickControl,
                previousStep = openApp,
                isTargetVerified = true
            )
        )

        // TYPE(submit=true) at step 1 blocked
        assertFalse(
            PipelineEligibilityGate.canSpeculativelyExecuteSequenceStep(
                stepIndex = 1,
                step = typeWithSubmit,
                previousStep = clickNum,
                isTargetVerified = true
            )
        )
    }

    @Test
    fun benchmarkV640DslAndStreamingImprovesOverV630WithZeroAccuracyRegression() {
        val scenarios = LatencyAccuracyHarness.defaultScenarios()
        assertEquals("Expected all 22 benchmark scenarios", 22, scenarios.size)

        val baselineReport = LatencyAccuracyHarness.runSuite(
            profile = StageLatencyProfile.V570_BASELINE,
            scenarios = scenarios
        )
        val v610Report = LatencyAccuracyHarness.runSuite(
            profile = V610_LOCAL_PIPELINE,
            scenarios = scenarios
        )
        val v620Report = LatencyAccuracyHarness.runSuite(
            profile = V620_TRANSPORT,
            scenarios = scenarios
        )
        val v630Report = LatencyAccuracyHarness.runSuite(
            profile = V630_PROMPT_CACHE,
            scenarios = scenarios
        )
        val v640Report = LatencyAccuracyHarness.runSuite(
            profile = V640_DSL_STREAMING,
            scenarios = scenarios
        )

        fun formatSummary(report: HarnessSuiteReport): String = String.format(
            Locale.US,
            "[%s] SR=%.1f%% (%d/%d) | meanTurn=%.1fms | p50=%dms | p90=%dms",
            report.profileName,
            report.successRate * 100.0,
            report.passedScenarios,
            report.totalScenarios,
            report.meanTurnMs,
            report.p50TurnMs,
            report.p90TurnMs
        )

        val deltaVsV630 = String.format(
            Locale.US,
            "[delta v6.4.0 vs v6.3.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v640Report.meanTurnMs - v630Report.meanTurnMs,
            v640Report.p50TurnMs - v630Report.p50TurnMs,
            v640Report.p90TurnMs - v630Report.p90TurnMs
        )
        val deltaVsV570 = String.format(
            Locale.US,
            "[delta v6.4.0 vs v5.7.0] meanTurn=%.1fms | p50=%dms | p90=%dms",
            v640Report.meanTurnMs - baselineReport.meanTurnMs,
            v640Report.p50TurnMs - baselineReport.p50TurnMs,
            v640Report.p90TurnMs - baselineReport.p90TurnMs
        )

        println(formatSummary(baselineReport))
        println(formatSummary(v610Report))
        println(formatSummary(v620Report))
        println(formatSummary(v630Report))
        println(formatSummary(v640Report))
        println(deltaVsV630)
        println(deltaVsV570)

        assertEquals(
            "v6.4.0 must achieve 100% success rate with zero accuracy regression",
            1.0,
            v640Report.successRate,
            0.0
        )
        assertTrue(
            "Expected v6.4.0 meanTurnMs (${v640Report.meanTurnMs}) < v6.3.0 (${v630Report.meanTurnMs}) - 250.0",
            v640Report.meanTurnMs < v630Report.meanTurnMs - 250.0
        )
        assertTrue(
            "Expected v6.4.0 p90TurnMs (${v640Report.p90TurnMs}) < v6.3.0 (${v630Report.p90TurnMs})",
            v640Report.p90TurnMs < v630Report.p90TurnMs
        )
    }
}
