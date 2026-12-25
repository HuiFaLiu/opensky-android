package app.opensky.android

import app.opensky.android.agent.StepExecResult
import app.opensky.android.agent.TurnObservation
import app.opensky.core.TreeHealthReport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryNonIntrusiveV600Test {

    @Test
    fun turnObservation_defaultTimingFieldsAreZeroWhenOmitted() {
        val report = TreeHealthReport(
            score = 0.9f,
            isEmptyTree = false,
            hasDominantWebView = false,
            hasDominantSurfaceView = false,
            hasSensitiveContent = false,
            shouldForceScreenshot = false,
            summary = "healthy"
        )
        val obs = TurnObservation(
            packageName = "app.opensky.sample",
            controls = emptyList(),
            visibleText = "Hello",
            uiFingerprint = 123L,
            treeHealth = report,
            screenshotBase64 = null,
            frameHash = 0L,
            captureChannel = CaptureChannel.TREE_ONLY_API26_29
        )

        assertEquals(0L, obs.observeMs)
        assertEquals(0L, obs.a11yMs)
        assertEquals(0L, obs.captureMs)
    }

    @Test
    fun stepExecResult_defaultTimingFieldsAreZeroWhenOmitted() {
        val result = StepExecResult(
            ok = true,
            summary = "Clicked button"
        )

        assertEquals(0L, result.execMs)
        assertEquals(0L, result.settleMs)
    }

    @Test
    fun visionAiClientSystemPrompt_isDeterministicByteIdenticalAndBrandClean() {
        val first = VisionAiClient.buildSystemPromptText()
        val second = VisionAiClient.buildSystemPromptText()
        val third = VisionAiClient.buildSystemPromptText()

        assertTrue(first.isNotBlank())
        assertEquals(first, second)
        assertEquals(second, third)
        assertArrayEquals(first.toByteArray(Charsets.UTF_8), second.toByteArray(Charsets.UTF_8))
        assertArrayEquals(second.toByteArray(Charsets.UTF_8), third.toByteArray(Charsets.UTF_8))
        assertFalse(
            "System prompt must not contain legacy brand string",
            first.contains("浮光")
        )
    }
}
