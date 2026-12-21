package app.opensky.android.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * Pure Kotlin JSON-RPC 2.0 MCP Client (v3.0 M3 Protocol-First fast lane).
 * Connects only to user-configured generic MCP endpoints stored in `PrefsStore.mcpServersJson`.
 */
class McpJsonRpcClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val reqId = AtomicInteger(1)

    fun parseServerConfigs(json: String): List<McpServerConfig> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name", "").trim()
                val url = o.optString("url", "").trim()
                if (name.isEmpty() || !url.startsWith("http")) return@mapNotNull null
                McpServerConfig(name = name, url = url, authToken = o.optString("token", "").trim())
            }
        }.getOrDefault(emptyList())
    }

    suspend fun callTool(
        server: McpServerConfig,
        toolName: String,
        arguments: JSONObject = JSONObject()
    ): McpToolResult = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", reqId.getAndIncrement())
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", toolName).put("arguments", arguments))
            .toString()

        val reqBuilder = Request.Builder()
            .url(server.url)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (server.authToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${server.authToken}")
        }

        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext McpToolResult(false, "", "HTTP ${resp.code}: ${body.take(160)}")
                }
                val root = JSONObject(body)
                val err = root.optJSONObject("error")
                if (err != null) {
                    return@withContext McpToolResult(false, "", err.optString("message", "mcp_error"))
                }
                val res = root.optJSONObject("result")?.toString() ?: body
                McpToolResult(true, res)
            }
        }.getOrElse { t ->
            McpToolResult(false, "", t.message ?: "network_error")
        }
    }
}
