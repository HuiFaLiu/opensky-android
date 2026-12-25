package app.opensky.android

import app.opensky.android.net.AdaptiveHttpTransport
import app.opensky.android.net.TransportProtocol
import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportAndWarmupV620Test {

    @Test
    fun visionAiClientSsePostFinishDrainMsIs60() {
        assertEquals(60L, VisionAiClient.SSE_POST_FINISH_DRAIN_MS)
    }

    @Test
    fun detectCapabilitiesOnSdk33UsesOkHttpHttp2() {
        val caps = AdaptiveHttpTransport.detectCapabilities(sdkInt = 33)
        assertEquals(TransportProtocol.OKHTTP_HTTP2, caps.selectedProtocol)
        assertFalse(caps.httpEngineAvailable)
        assertFalse(caps.quicEnabled)
    }

    @Test
    fun createOkHttpClientSupportsHttp2() {
        val client = AdaptiveHttpTransport.createOkHttpClient()
        assertNotNull(client)
        assertTrue(
            "Expected OkHttpClient protocols (${client.protocols}) to include HTTP_2",
            client.protocols.contains(Protocol.HTTP_2)
        )
    }

    @Test
    fun warmupEndpointHandlesBlankAndMalformedUrlsGracefully() {
        val client = AdaptiveHttpTransport.createOkHttpClient()
        AdaptiveHttpTransport.warmupEndpoint(client, "")
        AdaptiveHttpTransport.warmupEndpoint(client, "not-a-valid-url")
    }
}
