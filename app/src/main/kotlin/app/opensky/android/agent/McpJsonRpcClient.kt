package app.opensky.android.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class McpServerConfig(
    val name: String,
    val url: String,
    val authToken: String = ""
)

data class McpToolResult(
    val ok: Boolean,
    val content: String,
    val error: String = ""
)

/**
 * Lightweight, zero-SDK MCP JSON-RPC 2.0 HTTP client for Protocol-First tool routing.
 * Supports generic user-configured MCP endpoints without app-specific hardcoding.
 */
class McpJsonRpcClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) {
    private val reqId = AtomicInteger(1)

    companion object {
        private const val MAX_RESPONSE_BYTES = 256L * 1024L
    }

    fun parseServerConfigs(rawJson: String): List<McpServerConfig> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(rawJson)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name", "").trim()
                val url = o.optString("url", "").trim()
                val parsedUrl = url.toHttpUrlOrNull()
                val isLocalHost = parsedUrl?.host in setOf("localhost", "127.0.0.1", "10.0.2.2", "10.0.3.2")
                if (name.isEmpty() || parsedUrl == null || (!parsedUrl.isHttps && !isLocalHost)) return@mapNotNull null
                McpServerConfig(
                    name = name,
                    url = parsedUrl.toString(),
                    authToken = o.optString("token", "").trim()
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun callTool(
        server: McpServerConfig,
        toolName: String,
        arguments: JSONObject
    ): McpToolResult = withContext(Dispatchers.IO) {
        val expectedId = reqId.getAndIncrement()
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", expectedId)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", toolName).put("arguments", arguments))
            .toString()

        runCatching {
            val httpUrl = server.url.toHttpUrlOrNull()
                ?: return@withContext McpToolResult(false, "", "invalid_mcp_url")
            val isLocalHost = httpUrl.host in setOf("localhost", "127.0.0.1", "10.0.2.2", "10.0.3.2")
            if (!httpUrl.isHttps && !isLocalHost) {
                return@withContext McpToolResult(false, "", "insecure_mcp_url")
            }
            val reqBuilder = Request.Builder()
                .url(httpUrl)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (server.authToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${server.authToken}")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val src = resp.body?.source()
                val body = if (src != null) {
                    src.request(MAX_RESPONSE_BYTES + 1L)
                    if (src.buffer.size > MAX_RESPONSE_BYTES) {
                        return@withContext McpToolResult(false, "", "response_too_large")
                    }
                    src.buffer.readUtf8()
                } else ""
                if (!resp.isSuccessful) {
                    return@withContext McpToolResult(false, "", "HTTP ${resp.code}")
                }
                val root = JSONObject(body)
                val respId = root.opt("id")
                if ((respId !is Int && respId !is Long) || (respId as Number).toLong() != expectedId.toLong()) {
                    return@withContext McpToolResult(false, "", "jsonrpc_id_mismatch")
                }
                val err = root.optJSONObject("error")
                if (err != null) {
                    return@withContext McpToolResult(false, "", err.optString("message", "mcp_error").take(240))
                }
                val res = root.optJSONObject("result")?.toString() ?: body
                McpToolResult(true, res)
            }
        }.getOrElse { t ->
            if (t is kotlinx.coroutines.CancellationException) throw t
            McpToolResult(false, "", (t.message ?: "network_error").take(200))
        }
    }
}
