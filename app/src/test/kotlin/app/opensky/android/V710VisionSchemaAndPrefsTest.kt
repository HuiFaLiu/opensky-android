package app.opensky.android

import app.opensky.core.DecodeProtocolMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V710VisionSchemaAndPrefsTest {

    @Test
    fun slimFastJsonSchemaIsValidAndSmallerThanFullSchema() {
        val fullSchema = VisionAiClient.buildParamsSchema(slimFastSchema = false)
        val slimSchema = VisionAiClient.buildParamsSchema(slimFastSchema = true)

        val fullStr = fullSchema.toString()
        val slimStr = slimSchema.toString()

        assertTrue(
            "Slim schema (${slimStr.length}) must be strictly smaller than full schema (${fullStr.length})",
            slimStr.length < fullStr.length
        )

        val properties = slimSchema.optJSONObject("properties")
        assertNotNull("Slim schema must define properties object", properties)
        assertTrue("Slim schema must retain 'steps' property", properties!!.has("steps"))

        val actionEnum = properties
            .optJSONObject("steps")
            ?.optJSONObject("items")
            ?.optJSONObject("properties")
            ?.optJSONObject("action")
            ?.optJSONArray("enum")
            ?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }
            ?: emptyList()
        assertTrue("Slim schema must retain 'done' action", actionEnum.contains("done"))
    }

    @Test
    fun prefsStoreParseDecodeProtocolModeHandlesAllModesAndFallback() {
        assertEquals(
            DecodeProtocolMode.FAST_JSON,
            PrefsStore.parseDecodeProtocolMode("FAST_JSON")
        )
        assertEquals(
            DecodeProtocolMode.COMPACT_DSL,
            PrefsStore.parseDecodeProtocolMode("COMPACT_DSL")
        )
        assertEquals(
            DecodeProtocolMode.VDROID_SHORT,
            PrefsStore.parseDecodeProtocolMode("VDROID_SHORT")
        )
        assertEquals(
            DecodeProtocolMode.FAST_JSON,
            PrefsStore.parseDecodeProtocolMode(null)
        )
        assertEquals(
            DecodeProtocolMode.FAST_JSON,
            PrefsStore.parseDecodeProtocolMode("UNKNOWN_GARBAGE")
        )
    }
}
