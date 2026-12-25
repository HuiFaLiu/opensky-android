package app.opensky.android.net

import android.content.Context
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
    HTTP3_QUIC_ENGINE,
    OKHTTP_HTTP2
}

data class TransportCapabilities(
    val selectedProtocol: TransportProtocol,
    val androidSdkInt: Int,
    val httpEngineAvailable: Boolean,
    val quicEnabled: Boolean
)

object AdaptiveHttpTransport {
    private const val MIN_HTTP_ENGINE_SDK = 34
    private const val HTTP_ENGINE_CLASS = "android.net.http.HttpEngine"
    private const val HTTP_ENGINE_BUILDER_CLASS = "android.net.http.HttpEngine\$Builder"
    private const val WARMUP_COOLDOWN_MS = 30_000L

    private val warmupTimestamps = ConcurrentHashMap<String, Long>()

    fun isHttp3EngineUsable(sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (sdkInt < MIN_HTTP_ENGINE_SDK) return false
        return runCatching {
            Class.forName(HTTP_ENGINE_CLASS)
        }.isSuccess
    }

    fun detectCapabilities(sdkInt: Int = Build.VERSION.SDK_INT): TransportCapabilities {
        val available = isHttp3EngineUsable(sdkInt)
        return TransportCapabilities(
            selectedProtocol = if (available) {
                TransportProtocol.HTTP3_QUIC_ENGINE
            } else {
                TransportProtocol.OKHTTP_HTTP2
            },
            androidSdkInt = sdkInt,
            httpEngineAvailable = available,
            quicEnabled = available
        )
    }

    fun createOkHttpClient(
        connectTimeoutSec: Long = 10L,
        readTimeoutSec: Long = 30L,
        writeTimeoutSec: Long = 15L
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .pingInterval(25, TimeUnit.SECONDS)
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

    fun tryCreateHttpEngine(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Any? {
        if (sdkInt < MIN_HTTP_ENGINE_SDK) return null
        return runCatching {
            val builderClass = Class.forName(HTTP_ENGINE_BUILDER_CLASS)
            val constructor = builderClass.getConstructor(Context::class.java)
            val builder = constructor.newInstance(context)

            runCatching {
                builderClass
                    .getMethod("setEnableQuic", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
            }
            runCatching {
                builderClass
                    .getMethod("setEnableHttp2", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
            }

            builderClass.getMethod("build").invoke(builder)
        }.getOrNull()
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
