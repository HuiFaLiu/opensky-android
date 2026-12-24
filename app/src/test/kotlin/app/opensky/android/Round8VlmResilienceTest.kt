package app.opensky.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Round8VlmResilienceTest {

    @Test
    fun `R8-04 retryable HTTP codes and decimal Retry-After parsing`() {
        val retryable = listOf(408, 429, 500, 502, 503, 504, 520, 522, 524, 529)
        for (code in retryable) {
            assertTrue("Expected $code retryable", VisionAiClient.isRetryableHttpCode(code))
        }
        val nonRetryable = listOf(200, 400, 401, 403, 404, 422)
        for (code in nonRetryable) {
            assertFalse("Expected $code non-retryable", VisionAiClient.isRetryableHttpCode(code))
        }

        assertEquals(2, VisionAiClient.parseRetryAfterSeconds("1.5", null))
        assertEquals(5, VisionAiClient.parseRetryAfterSeconds(null, "Rate limit exceeded, retry in 3.2 seconds"))
        assertEquals(11, VisionAiClient.parseRetryAfterSeconds(null, "请 9.4 秒后重试"))
    }

    @Test
    fun `R8-05 SseStreamAssembler detects mid-stream disconnect before tool_calls and preserves maxOf usage`() {
        // Case A: Mid-stream disconnect after partial text without [DONE] or finish_reason
        val disconnected = VisionAiClient.SseStreamAssembler(onStreamText = null, onStepPreview = null)
        disconnected.feedLine("""data: {"choices":[{"delta":{"content":"正在分析当前页面"}}]}""")
        val resDisconnected = disconnected.finish()
        assertTrue("Mid-stream EOF without finish_reason must flag truncatedToolJson", resDisconnected.truncatedToolJson)
        assertTrue(resDisconnected.steps.isEmpty())

        // Case B: Streaming usage chunks merge with maxOf so trailing 0-usage chunk doesn't clobber cached tokens
        val merged = VisionAiClient.SseStreamAssembler(onStreamText = null, onStepPreview = null)
        merged.feedLine("""data: {"usage":{"prompt_tokens":1800,"completion_tokens":45,"prompt_tokens_details":{"cached_tokens":1200}}}""")
        merged.feedLine("""data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":0,"completion_tokens":48,"prompt_tokens_details":{"cached_tokens":0}}}""")
        merged.feedLine("data: [DONE]")
        val resMerged = merged.finish()
        assertFalse(resMerged.truncatedToolJson)
        val usage = resMerged.tokenUsage
        assertNotNull(usage)
        assertEquals(1800, usage!!.promptTokens)
        assertEquals(48, usage.completionTokens)
        assertEquals(1200, usage.cachedPromptTokens)
    }
}
