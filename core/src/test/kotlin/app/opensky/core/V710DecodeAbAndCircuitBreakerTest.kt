package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V710DecodeAbAndCircuitBreakerTest {

    private fun makeControl(index: Int): NormalizedControl = NormalizedControl(
        id = "ctrl_$index",
        role = "button",
        name = "Button $index",
        left = 0.0,
        top = (index * 50).toDouble(),
        width = 200.0,
        height = 48.0,
        centerX = 100,
        centerY = index * 50 + 24,
        clickable = true,
        enabled = true
    )

    @Test
    fun compactActionDslValidRoundTripAndMalformedZeroExceptionFallback() {
        val validDsl = "click(3)\ntype(\"奶茶\",submit=1)"
        var fallbackInvoked = false
        val validOutcome = CompactActionDsl.parseWithFallbackStats(
            rawText = validDsl,
            jsonFallbackParser = {
                fallbackInvoked = true
                listOf(ActionStep(action = MobileAction.DONE, text = "fallback"))
            }
        )
        assertFalse("Valid DSL must not fall back to JSON", validOutcome.fellBackToJson)
        assertFalse("Fallback parser must not be invoked on valid DSL", fallbackInvoked)
        assertEquals(2, validOutcome.steps.size)
        assertEquals(MobileAction.CLICK_NUMBER, validOutcome.steps[0].action)
        assertEquals(3, validOutcome.steps[0].number)
        assertEquals(MobileAction.TYPE, validOutcome.steps[1].action)
        assertEquals("奶茶", validOutcome.steps[1].text)
        assertTrue(validOutcome.steps[1].submit)

        val fallbackStep = ActionStep(action = MobileAction.WAIT, durationMs = 200)
        fallbackInvoked = false
        val malformedOutcome = CompactActionDsl.parseWithFallbackStats(
            rawText = "<<<INVALID>>>",
            jsonFallbackParser = {
                fallbackInvoked = true
                listOf(fallbackStep)
            }
        )
        assertTrue("Malformed DSL must trigger JSON fallback", malformedOutcome.fellBackToJson)
        assertTrue("Fallback parser must be invoked on malformed DSL", fallbackInvoked)
        assertEquals(listOf(fallbackStep), malformedOutcome.steps)
        assertNotNull(malformedOutcome.fallbackReason)
    }

    @Test
    fun telemetryCircuitBreakerTripsWhenDslFallbackRateExceedsThreshold() {
        assertEquals(0.25, TurnLatencyTelemetry.DSL_FALLBACK_CIRCUIT_THRESHOLD, 1e-6)
        assertEquals(4, TurnLatencyTelemetry.DSL_CIRCUIT_MIN_SAMPLES)

        val telemetry = TurnLatencyTelemetry()
        // 3 normal + 1 fallback = 4 samples, 25% fallback rate (not strictly > 0.25)
        repeat(3) { idx ->
            telemetry.record(
                TurnLatencySample(
                    turn = idx + 1,
                    decodeMode = DecodeProtocolMode.COMPACT_DSL,
                    parseFallback = false,
                    completionTokens = 20
                )
            )
        }
        telemetry.record(
            TurnLatencySample(
                turn = 4,
                decodeMode = DecodeProtocolMode.COMPACT_DSL,
                parseFallback = true,
                completionTokens = 30
            )
        )
        assertEquals(0.25, telemetry.dslFallbackRate(), 1e-6)
        assertFalse(
            "25% fallback rate must not break circuit when threshold is strictly > 0.25",
            telemetry.isDslCircuitBroken()
        )
        assertEquals(
            DecodeProtocolMode.COMPACT_DSL,
            telemetry.effectiveDecodeMode(DecodeProtocolMode.COMPACT_DSL)
        )

        // 2nd fallback -> 2 / 5 = 40% > 25%, circuit trips
        telemetry.record(
            TurnLatencySample(
                turn = 5,
                decodeMode = DecodeProtocolMode.COMPACT_DSL,
                parseFallback = true,
                completionTokens = 35
            )
        )
        assertEquals(0.40, telemetry.dslFallbackRate(), 1e-6)
        assertTrue("40% fallback rate must break DSL circuit", telemetry.isDslCircuitBroken())
        assertEquals(
            DecodeProtocolMode.FAST_JSON,
            telemetry.effectiveDecodeMode(DecodeProtocolMode.COMPACT_DSL)
        )

        val summary = telemetry.summarize()
        assertEquals(125L, summary.totalCompletionTokens)
        assertEquals(5, summary.decodeModeCounts[DecodeProtocolMode.COMPACT_DSL])
    }

    @Test
    fun candidateActionCoderEnforces30ControlCapAndRejectsOutOfBounds() {
        assertEquals(30, CandidateActionCoder.MAX_ELIGIBLE_CONTROLS)

        val fiveControls = (1..5).map(::makeControl)
        val thirtyOneControls = (1..31).map(::makeControl)

        assertTrue(
            "5 Tier-1 controls must be eligible",
            CandidateActionCoder.isEligible(isTier1TextOnly = true, controls = fiveControls)
        )
        assertFalse(
            "31 controls must exceed 30-control cap",
            CandidateActionCoder.isEligible(isTier1TextOnly = true, controls = thirtyOneControls)
        )
        assertFalse(
            "Non-Tier-1 text-only turn must not be eligible",
            CandidateActionCoder.isEligible(isTier1TextOnly = false, controls = fiveControls)
        )

        val encoded = CandidateActionCoder.encode(fiveControls)
        assertNotNull(encoded)
        val codebook = encoded!!
        val decodedOne = CandidateActionCoder.decode(1, codebook)
        assertNotNull("decode(1) must succeed for 5-control table", decodedOne)

        assertNull("decode(0) must return null", CandidateActionCoder.decode(0, codebook))
        assertNull("decode(-1) must return null", CandidateActionCoder.decode(-1, codebook))
        assertNull("decode(99) must return null", CandidateActionCoder.decode(99, codebook))
        assertNull(
            "decodeFromText(\"C99\") must return null",
            CandidateActionCoder.decodeFromText("C99", codebook)
        )
        assertNull(
            "decodeFromText(\"not_a_code\") must return null",
            CandidateActionCoder.decodeFromText("not_a_code", codebook)
        )
    }

    @Test
    fun shadowReplayEvaluatorComparesThreeDecodeModesWithoutSyntheticLatency() {
        val sampleControls = (1..5).map(::makeControl)
        val turns = listOf(
            ShadowTraceTurn(
                turnIndex = 1,
                packageName = "com.android.settings",
                goal = "点击第3个设置项",
                controls = sampleControls,
                isTier1Native = true,
                rawFastJsonOutput = """{"steps":[{"action":"click_number","number":3}]}""",
                rawCompactDslOutput = "click(3)",
                rawVDroidOutput = "C3"
            ),
            ShadowTraceTurn(
                turnIndex = 2,
                packageName = "com.android.settings",
                goal = "输入奶茶",
                controls = sampleControls,
                isTier1Native = true,
                rawFastJsonOutput = """{"steps":[{"action":"type","text":"奶茶","submit":true}]}""",
                rawCompactDslOutput = "type(\"奶茶\",submit=1)",
                rawVDroidOutput = "C2"
            ),
            ShadowTraceTurn(
                turnIndex = 3,
                packageName = "com.android.settings",
                goal = "完成",
                controls = sampleControls,
                isTier1Native = true,
                rawFastJsonOutput = """{"steps":[{"action":"done","text":"ok"}]}""",
                rawCompactDslOutput = "<<<INVALID_DSL>>>",
                rawVDroidOutput = "C99"
            )
        )

        val comparison = ShadowReplayEvaluator.evaluate("v710-ab-smoke", turns)
        assertEquals(3, comparison.reports.size)
        val fastJsonReport = comparison.reports[DecodeProtocolMode.FAST_JSON]
        val compactDslReport = comparison.reports[DecodeProtocolMode.COMPACT_DSL]
        val vdroidReport = comparison.reports[DecodeProtocolMode.VDROID_SHORT]

        assertNotNull("FAST_JSON report must exist", fastJsonReport)
        assertNotNull("COMPACT_DSL report must exist", compactDslReport)
        assertNotNull("VDROID_SHORT report must exist", vdroidReport)

        assertTrue(
            "COMPACT_DSL output tokens (${compactDslReport!!.totalOutputTokens}) must be fewer than FAST_JSON (${fastJsonReport!!.totalOutputTokens})",
            compactDslReport.totalOutputTokens < fastJsonReport.totalOutputTokens
        )
        assertEquals(
            "Malformed DSL turn must increment fallbackCount",
            1,
            compactDslReport.fallbackCount
        )

        val markdown = ShadowReplayEvaluator.formatMarkdownReport(comparison)
        assertTrue(
            "Markdown report must contain 'L1 Shadow Replay'",
            markdown.contains("L1 Shadow Replay")
        )
    }

    @Test
    fun decodeModeTailNeverMutatesStaticCoreSystemPrompt() {
        val before = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        val fastTail = SystemPromptComposer.buildDecodeModeTail(DecodeProtocolMode.FAST_JSON)
        val dslTail = SystemPromptComposer.buildDecodeModeTail(DecodeProtocolMode.COMPACT_DSL)
        val vdroidTail = SystemPromptComposer.buildDecodeModeTail(DecodeProtocolMode.VDROID_SHORT)
        val after = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT

        assertEquals("STATIC_CORE_SYSTEM_PROMPT must remain byte-stable", before, after)
        assertEquals("FAST_JSON tail must be empty", "", fastTail)
        assertTrue(
            "COMPACT_DSL tail must include EXPLICIT_DSL_SYNTAX_GUIDE",
            dslTail.contains(CompactActionDsl.EXPLICIT_DSL_SYNTAX_GUIDE)
        )
        assertTrue("VDROID_SHORT tail must be non-empty", vdroidTail.isNotBlank())
    }
}
