package app.opensky.android.net

import android.os.Build
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class TransportProtocol {
    OKHTTP_HTTP2
}

data class TransportCapabilities(
    val selectedProtocol: TransportProtocol,
    val androidSdkInt: Int,
    val httpEngineAvailable: Boolean,
    val quicEnabled: Boolean
)

/**
 * Honest runtime report of the active network transport stack.
 * Production requests execute over OkHttp HTTP/2 (with HTTP/1.1 fallback);
 * HTTP/3 via Android HttpEngine is not wired in this release.
 */
data class TransportCapabilityReport(
    val activeProtocol: String = ACTIVE_PROTOCOL_LABEL,
    val http3Enabled: Boolean = false,
    val http3Reason: String = HTTP3_DEFERRED_REASON,
    val androidSdkInt: Int = Build.VERSION.SDK_INT
) {
    companion object {
        const val ACTIVE_PROTOCOL_LABEL = "HTTP/2 (OkHttp)"
        const val HTTP3_DEFERRED_REASON = "Reserved for v7.3.0 optional HttpEngine streaming A/B"
    }
}

object AdaptiveHttpTransport {
    private const val WARMUP_COOLDOWN_MS = 30_000L
    private const val CONNECTION_POOL_MAX_IDLE = 8
    private const val CONNECTION_POOL_KEEP_ALIVE_MINUTES = 5L
    private const val HTTP2_PING_INTERVAL_SECONDS = 25L

    private val warmupTimestamps = ConcurrentHashMap<String, Long>()

    fun capabilityReport(sdkInt: Int = Build.VERSION.SDK_INT): TransportCapabilityReport {
        return TransportCapabilityReport(
            activeProtocol = TransportCapabilityReport.ACTIVE_PROTOCOL_LABEL,
            http3Enabled = false,
            http3Reason = TransportCapabilityReport.HTTP3_DEFERRED_REASON,
            androidSdkInt = sdkInt
        )
    }

    enum class TransportProfile {
        STANDARD_H2,
        WEAK_NET_HTTP3_EXPERIMENTAL,
    }

    fun selectTransportProfile(
        experimentalWeakNetEnabled: Boolean,
        isWeakNetwork: Boolean,
        httpEngineAvailable: Boolean,
    ): TransportProfile =
        if (experimentalWeakNetEnabled && isWeakNetwork && httpEngineAvailable) {
            TransportProfile.WEAK_NET_HTTP3_EXPERIMENTAL
        } else {
            TransportProfile.STANDARD_H2
        }

    fun detectCapabilities(sdkInt: Int = Build.VERSION.SDK_INT): TransportCapabilities {
        return TransportCapabilities(
            selectedProtocol = TransportProtocol.OKHTTP_HTTP2,
            androidSdkInt = sdkInt,
            httpEngineAvailable = false,
            quicEnabled = false
        )
    }

    fun createOkHttpClient(
        connectTimeoutSec: Long = 10L,
        readTimeoutSec: Long = 30L,
        writeTimeoutSec: Long = 15L
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .connectionPool(
                ConnectionPool(
                    CONNECTION_POOL_MAX_IDLE,
                    CONNECTION_POOL_KEEP_ALIVE_MINUTES,
                    TimeUnit.MINUTES
                )
            )
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .pingInterval(HTTP2_PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(writeTimeoutSec, TimeUnit.SECONDS)
            .build()
    }

    fun warmupEndpoint(client: OkHttpClient, endpointUrl: String) {
        val origin = extractOrigin(endpointUrl) ?: return
        val now = System.currentTimeMillis()
        var shouldWarmup = false

        warmupTimestamps.compute(origin) { _, lastWarmupMs ->
            if (lastWarmupMs == null || now - lastWarmupMs >= WARMUP_COOLDOWN_MS) {
                shouldWarmup = true
                now
            } else {
                lastWarmupMs
            }
        }

        if (!shouldWarmup) return

        runCatching {
            val req = Request.Builder()
                .url(origin)
                .head()
                .build()
            client.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Best-effort warmup: silently ignore weak-network failures.
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }
    }

    internal fun resetWarmupCooldownForTest() {
        warmupTimestamps.clear()
    }

    private fun extractOrigin(endpointUrl: String): String? {
        val trimmed = endpointUrl.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase() ?: return null
        if (host.isEmpty()) return null
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://$host$portPart/"
    }
}
