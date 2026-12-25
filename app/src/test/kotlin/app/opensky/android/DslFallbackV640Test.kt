package app.opensky.android

import app.opensky.core.ActionStep
import app.opensky.core.MobileAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DslFallbackV640Test {

    @Test
    fun parseActionsWithDslFallbackParsesValidDslWithoutInvokingFallback() {
        var fallbackInvoked = false
        val fallback: (String) -> List<ActionStep> = {
            fallbackInvoked = true
            emptyList()
        }

        val steps = VisionAiClient.parseActionsWithDslFallback(
            rawContent = "c 7 | sw 500 750 500 250",
            jsonFallback = fallback
        )

        assertFalse("Fallback must not be invoked for valid DSL input", fallbackInvoked)
        assertEquals(2, steps.size)
        assertEquals(MobileAction.CLICK_NUMBER, steps[0].action)
        assertEquals(7, steps[0].number)
        assertEquals(MobileAction.SWIPE, steps[1].action)
        assertEquals(500, steps[1].x)
        assertEquals(750, steps[1].y)
        assertEquals(500, steps[1].x2)
        assertEquals(250, steps[1].y2)
    }

    @Test
    fun parseActionsWithDslFallbackInvokesFallbackForJsonPayload() {
        val sentinel = listOf(ActionStep(action = MobileAction.TAP, x = 123, y = 456))
        var receivedInput: String? = null
        val jsonInput = """{"steps":[{"action":"tap","x":123,"y":456}]}"""

        val steps = VisionAiClient.parseActionsWithDslFallback(
            rawContent = jsonInput,
            jsonFallback = { raw ->
                receivedInput = raw
                sentinel
            }
        )

        assertEquals(jsonInput, receivedInput)
        assertEquals(sentinel, steps)
    }

    @Test
    fun parseActionsWithDslFallbackInvokesFallbackCleanlyForUnclosedQuote() {
        val sentinel = listOf(ActionStep(action = MobileAction.WAIT, durationMs = 500))
        var fallbackInvoked = false
        val malformedInput = """t "unclosed"""

        val steps = VisionAiClient.parseActionsWithDslFallback(
            rawContent = malformedInput,
            jsonFallback = {
                fallbackInvoked = true
                sentinel
            }
        )

        assertTrue("Fallback must be invoked for malformed DSL input", fallbackInvoked)
        assertEquals(sentinel, steps)
    }
}
