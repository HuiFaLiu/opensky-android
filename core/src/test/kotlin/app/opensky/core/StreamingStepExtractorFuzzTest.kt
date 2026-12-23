package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Adversarial SSE & StreamingStepExtractor Fuzz Suite (Pillar 1).
 *
 * Covers real-world Qwen3/3.8-flash and DeepSeek-V3/V4.1 OpenAI-compatible SSE failure modes:
 *  - `<think>...</think>` reasoning blocks containing fake `{"steps":[...]}` or unmatched quotes
 *  - Markdown ```json fences and prose preambles
 *  - Escaped quotes/backslashes split across chunk boundaries
 *  - Raw unescaped control characters (`\n`, `\r`, `\t`) inside JSON string values
 *  - Unicode-escaped `"steps"` key (`\u0073teps`) and value-position `"steps"` decoys
 *  - Multi-byte Chinese + emoji payloads split at 1/2/3/5/7-char chunk sizes
 *  - Buffer overflow ceiling (`MAX_BUFFER_CHARS`)
 *  - 50-seed randomized chunking fuzz test
 *  - StreamGuard Step-0 divergence suppression on `finish_reason="length"`
 */
class StreamingStepExtractorFuzzTest {

    private fun feedChunked(payload: String, chunkSize: Int): List<String> {
        val ext = StreamingStepExtractor()
        val out = mutableListOf<String>()
        var i = 0
        while (i < payload.length) {
            val end = minOf(payload.length, i + chunkSize)
            out.addAll(ext.feedDelta(payload.substring(i, end)))
            i = end
        }
        return out
    }

    @Test
    fun ignoresExampleStepsInsideThinkBlockAcrossAllChunkSizes() {
        val payload = """<think>Example: {"steps":[{"action":"tap","x":1,"y":1}]}\nWait, check screen.</think>{"note":"ok","steps":[{"action":"done","evidence":"verified"}]}"""
        for (sz in listOf(1, 2, 3, 5, 7, 13, payload.length)) {
            val steps = feedChunked(payload, sz)
            assertEquals("chunkSize=$sz should yield exactly 1 real step", 1, steps.size)
            assertTrue("chunkSize=$sz must yield done, got ${steps[0]}", steps[0].contains("\"done\""))
            assertFalse("chunkSize=$sz must not leak think example", steps[0].contains("\"tap\""))
        }
    }

    @Test
    fun ignoresUnmatchedQuoteInsideThinkBlock() {
        val payload = """<think>Check the 5" display layout and don't tap top bar</think>{"steps":[{"action":"tap","x":500,"y":500}]}"""
        for (sz in listOf(1, 2, 3, 7)) {
            val steps = feedChunked(payload, sz)
            assertEquals("chunkSize=$sz", 1, steps.size)
            assertEquals("""{"action":"tap","x":500,"y":500}""", steps[0])
        }
    }

    @Test
    fun extractsStepsWrappedInMarkdownJsonFenceAndProse() {
        val payload = "Sure! Here is the plan:\n```json\n{\"steps\":[{\"action\":\"tap\",\"x\":200,\"y\":300},{\"action\":\"type\",\"text\":\"hello\"}]}\n```"
        for (sz in listOf(1, 3, 5)) {
            val steps = feedChunked(payload, sz)
            assertEquals("chunkSize=$sz", 2, steps.size)
            assertTrue(steps[0].contains("\"tap\""))
            assertTrue(steps[1].contains("\"hello\""))
        }
    }

    @Test
    fun preservesChineseAndEmojiAcrossArbitraryChunkBoundaries() {
        val payload = """{"steps":[{"action":"type","text":"你好世界✅🚀测试"},{"action":"click_control","text":"发送按钮"}]}"""
        val expected0 = """{"action":"type","text":"你好世界✅🚀测试"}"""
        val expected1 = """{"action":"click_control","text":"发送按钮"}"""
        for (sz in listOf(1, 2, 3, 5, 7)) {
            val steps = feedChunked(payload, sz)
            assertEquals(2, steps.size)
            assertEquals(expected0, steps[0])
            assertEquals(expected1, steps[1])
            assertFalse(steps[0].contains('\uFFFD'))
        }
    }

    @Test
    fun handlesEscapedQuotesBackslashesAndRawNewlinesInText() {
        val payload = "{\"steps\":[{\"action\":\"type\",\"text\":\"He said \\\"hi\\\"\\\\path\nline2\tcol2\"}]}"
        for (sz in listOf(1, 2, 3)) {
            val steps = feedChunked(payload, sz)
            assertEquals("chunkSize=$sz", 1, steps.size)
            assertTrue(steps[0].contains("\\\"hi\\\""))
            assertTrue("raw newline must be escaped to \\n", steps[0].contains("\\nline2"))
            assertTrue("raw tab must be escaped to \\t", steps[0].contains("\\tcol2"))
            assertFalse("must not contain raw newline", steps[0].contains('\n'))
        }
    }

    @Test
    fun decodesUnicodeEscapedStepsKeyAndIgnoresValuePositionDecoy() {
        val payload = """{"note":"steps","desc":"[{\"action\":\"tap\"}]","\u0073teps":[{"action":"click_number","number":3}]}"""
        for (sz in listOf(1, 4, payload.length)) {
            val steps = feedChunked(payload, sz)
            assertEquals("chunkSize=$sz", 1, steps.size)
            assertEquals("""{"action":"click_number","number":3}""", steps[0])
        }
    }

    @Test
    fun singleDeltaEmitsMultipleStepsInExactOrder() {
        val ext = StreamingStepExtractor()
        val payload = """{"steps":[{"action":"click_number","number":3},{"action":"type","text":"hi"},{"action":"click_control","text":"发送"}]}"""
        val steps = ext.feedDelta(payload)
        assertEquals(3, steps.size)
        assertTrue(steps[0].contains("\"click_number\""))
        assertTrue(steps[1].contains("\"type\""))
        assertTrue(steps[2].contains("\"click_control\""))
    }

    @Test
    fun enforcesHardBufferCeilingWithoutOom() {
        val ext = StreamingStepExtractor()
        ext.feedDelta("""{"x":""" + "\"")
        val hugeChunk = "a".repeat(32_768)
        repeat(6) { ext.feedDelta(hugeChunk) }
        assertTrue("Buffer overflow must trip truncated flag", ext.truncated)
        assertTrue(ext.feedDelta("""{"steps":[{"action":"tap","x":1,"y":1}]}""").isEmpty())
    }

    @Test
    fun fiftySeedRandomizedChunkingFuzzMatchesSingleShotReference() {
        val payload = """<think>Let's analyze "steps": [{"action":"tap","x":0,"y":0}] on 6.7" OLED.</think>""" +
            """{"note":"2/4 -> search","steps":[""" +
            """{"action":"click_control","text":"搜索框"},""" +
            """{"action":"type","text":"美团 \"奶茶\" \\ 少冰"},""" +
            """{"action":"tap","x":880,"y":120},""" +
            """{"action":"done","evidence":"已打开搜索结果页"}]}"""
        val reference = feedChunked(payload, payload.length)
        assertEquals(4, reference.size)

        for (seed in 1..50) {
            val rng = Random(seed)
            val ext = StreamingStepExtractor()
            val out = mutableListOf<String>()
            var pos = 0
            while (pos < payload.length) {
                val stepLen = rng.nextInt(1, 12)
                val end = minOf(payload.length, pos + stepLen)
                out.addAll(ext.feedDelta(payload.substring(pos, end)))
                pos = end
            }
            assertEquals("Fuzz seed=$seed mismatch", reference, out)
        }
    }

    @Test
    fun streamGuardSuppressesPostLengthTruncationChunksAndOutOfOrderDeltas() {
        val emitted = mutableListOf<ActionStep>()
        val sg = StreamGuard(7L, onOrderedStep = { _, s -> emitted.add(s) })
        val s0 = ActionStep(MobileAction.TAP, x = 300, y = 400)
        val s1 = ActionStep(MobileAction.TYPE, text = "pay")
        // Out-of-order arrival: chunk 1 before chunk 0
        sg.onChunk(1, s1, 7L)
        assertEquals(0, emitted.size)
        sg.onChunk(0, s0, 7L)
        assertEquals(2, emitted.size)
        assertEquals(MobileAction.TAP, emitted[0].action)
        assertEquals(MobileAction.TYPE, emitted[1].action)

        // Now test length truncation suppression on a new attempt
        val emitted2 = mutableListOf<ActionStep>()
        val sg2 = StreamGuard(8L, onOrderedStep = { _, s -> emitted2.add(s) })
        sg2.onChunk(0, s0, 8L)
        sg2.onFinishReason("length")
        sg2.onChunk(1, s1, 8L)
        assertEquals("No step after length truncation should emit", 1, emitted2.size)
    }
}
