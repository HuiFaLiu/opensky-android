package app.opensky.android

import app.opensky.android.agent.TurnObservationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V750FreshFrameAndJsonSchemaTest {

    @Test
    fun step1ReusesHotPreCapturedFrameWithinMaxAgeEvenWithoutLastAction() {
        val nowMs = 10_000L
        val frameCapturedAtMs = nowMs - 800L
        assertTrue(
            TurnObservationManager.isPreCapturedFrameFresh(
                stepIndex = 1,
                frameCapturedAtMs = frameCapturedAtMs,
                lastActionCompletedAtMs = 0L,
                nowMs = nowMs,
            )
        )
    }

    @Test
    fun step2RejectsStaleFrameCapturedBeforeLastActionCompleted() {
        val nowMs = 10_000L
        val lastActionCompletedAtMs = nowMs - 500L
        val frameCapturedAtMs = lastActionCompletedAtMs - 100L // pre-action stale frame
        assertFalse(
            TurnObservationManager.isPreCapturedFrameFresh(
                stepIndex = 2,
                frameCapturedAtMs = frameCapturedAtMs,
                lastActionCompletedAtMs = lastActionCompletedAtMs,
                nowMs = nowMs,
            )
        )
    }

    @Test
    fun step2AcceptsFrameCapturedAfterLastActionWithinMaxAge() {
        val nowMs = 10_000L
        val lastActionCompletedAtMs = nowMs - 700L
        val frameCapturedAtMs = lastActionCompletedAtMs + 200L // post-action fresh frame
        assertTrue(
            TurnObservationManager.isPreCapturedFrameFresh(
                stepIndex = 2,
                frameCapturedAtMs = frameCapturedAtMs,
                lastActionCompletedAtMs = lastActionCompletedAtMs,
                nowMs = nowMs,
            )
        )
    }

    @Test
    fun expiredFrameIsRejected() {
        val nowMs = 10_000L
        val frameCapturedAtMs = nowMs - 1_501L // exceeds default 1_500L ms maxAgeMs
        assertFalse(
            TurnObservationManager.isPreCapturedFrameFresh(
                stepIndex = 1,
                frameCapturedAtMs = frameCapturedAtMs,
                lastActionCompletedAtMs = 0L,
                nowMs = nowMs,
            )
        )
    }

    @Test
    fun buildStrictJsonResponseFormatSlimFastSchemaSetsStrictContract() {
        val format = VisionAiClient.buildStrictJsonResponseFormat(slimFastSchema = true)
        assertEquals("json_schema", format.getString("type"))

        val jsonSchema = format.optJSONObject("json_schema")
        assertNotNull(jsonSchema)
        assertEquals("sora_step", jsonSchema!!.getString("name"))
        assertTrue(jsonSchema.getBoolean("strict"))

        val schema = jsonSchema.optJSONObject("schema")
        assertNotNull(schema)
        assertFalse(schema!!.getBoolean("additionalProperties"))
    }
}
