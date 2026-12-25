package app.opensky.android.agent

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.opensky.android.PrefsStore
import app.opensky.core.ActionStep
import app.opensky.core.DeepLinkRouter
import app.opensky.core.IntentActionKind
import app.opensky.core.IntentGateClass
import app.opensky.core.IntentGateContext
import app.opensky.core.IntentGatePolicy
import app.opensky.core.FastVerbKind
import app.opensky.core.LocalCommandRouter
import app.opensky.core.MobileAction
import app.opensky.core.SavedWorkflow
import app.opensky.core.SessionMode
import app.opensky.core.WorkflowCommand
import app.opensky.core.WorkflowEngine

sealed interface ProtocolRouteDecision {
    data class WorkflowAction(val command: WorkflowCommand, val matchedWorkflow: SavedWorkflow? = null) : ProtocolRouteDecision
    data class McpHandled(val serverName: String, val toolName: String, val output: String) : ProtocolRouteDecision
    data class LocalAction(val steps: List<ActionStep>, val summary: String) : ProtocolRouteDecision
    data class PureChat(val prompt: String) : ProtocolRouteDecision
    data class SilentDrop(val reason: String) : ProtocolRouteDecision
    data class ConfirmImplicit(
        val originalText: String,
        val suggestedPrompt: String,
        val reason: String
    ) : ProtocolRouteDecision
    object EscalateToVision : ProtocolRouteDecision
}

/**
 * Protocol-First Tier-0 Router (v3.0 M3):
 * 1. Saved Workflows (0-token deterministic execution)
 * 2. User-configured generic MCP JSON-RPC tools (0-UI-interaction fast lane)
 * 3. Standard AOSP LocalCommandRouter (0-hardcoded-app-schemes)
 * 4. Pure chat detection -> text-only reply without screenshot
 * 5. Otherwise escalate to hybrid A11y + on-demand SoM Vision loop
 */
class ProtocolFirstRouter(
    private val localRouter: LocalCommandRouter,
    private val prefs: PrefsStore,
    private val mcpClient: McpJsonRpcClient = McpJsonRpcClient()
) {
    private val workflowEngine = WorkflowEngine(localRouter)

    private val pureChatCue = Regex(
        """^(解释|翻译|总结|写一首|写一段|什么是|为什么|怎么理解|帮我算|计算一下|讲个笑话|你好|你是谁|explain|translate|summarize|what is|why is|who are you)""",
        RegexOption.IGNORE_CASE
    )
    private val deviceActionCue = Regex(
        """(打开|点击|点一下|滑动|上滑|下滑|输入|搜索|发给|发送|截图|截屏|放入|保存|复制|粘贴|写进|记下|切换|返回|回到主页|调亮度|调音量|开手电筒|关手电筒|打开设置|改设置|设闹钟|定闹钟|定时提醒|open|tap|click|scroll|swipe|type|search)""",
        RegexOption.IGNORE_CASE
    )

    suspend fun route(
        rawInput: String,
        fromVoice: Boolean = false,
        sessionMode: SessionMode = SessionMode.IDLE,
        foregroundPackage: String? = null,
        musicActive: Boolean = false,
        snrDb: Float = 15f,
        hasWakeWord: Boolean = false
    ): ProtocolRouteDecision {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ProtocolRouteDecision.SilentDrop("empty_input")

        val stripped = localRouter.stripGreeting(trimmed)

        // 1. Saved Workflows
        val workflows = prefs.getWorkflows()
        val wfCmd = workflowEngine.parseCommand(stripped)
        if (wfCmd != null) {
            val matched = workflows.firstOrNull { it.name.equals(wfCmd.name, ignoreCase = true) }
            return ProtocolRouteDecision.WorkflowAction(wfCmd, matched)
        }

        // 2. Generic MCP JSON-RPC Tools (explicit "mcp:<server>/<tool>" or "@mcp <tool> <arg>")
        val mcpMatch = Regex("""^(?:mcp:|@mcp\s+)([a-zA-Z0-9_\-.]+)(?:/([a-zA-Z0-9_\-.]+))?(?:\s+(.*))?$""", RegexOption.IGNORE_CASE)
            .matchEntire(stripped)
        if (mcpMatch != null) {
            val servers = mcpClient.parseServerConfigs(prefs.mcpServersJson)
            val first = mcpMatch.groupValues[1]
            val second = mcpMatch.groupValues[2]
            val argText = mcpMatch.groupValues[3].trim()
            val server = if (second.isNotEmpty()) {
                servers.firstOrNull { it.name.equals(first, ignoreCase = true) }
            } else {
                servers.firstOrNull()
            }
            val toolName = if (second.isNotEmpty()) second else first
            if (server == null) {
                return ProtocolRouteDecision.McpHandled(
                    serverName = if (second.isNotEmpty()) first else "unconfigured",
                    toolName = toolName,
                    output = "MCP 调用失败：未找到已配置的 MCP 服务"
                )
            }
            val args = org.json.JSONObject().apply { if (argText.isNotEmpty()) put("query", argText) }
            val res = mcpClient.callTool(server, toolName, args)
            return if (res.ok) {
                ProtocolRouteDecision.McpHandled(server.name, toolName, res.content)
            } else {
                ProtocolRouteDecision.McpHandled(
                    serverName = server.name,
                    toolName = toolName,
                    output = "MCP 调用失败：${res.error.ifBlank { "unknown_error" }}"
                )
            }
        }

        // 2.5. Deterministic 0-LLM local fast-verb fast path (v6.9.0)
        val fastVerbStep = resolveFastVerbStep(stripped)
        if (fastVerbStep != null) {
            return ProtocolRouteDecision.LocalAction(
                steps = listOf(fastVerbStep),
                summary = StepDescriber.describe(fastVerbStep)
            )
        }

        // 3. Standard AOSP LocalCommandRouter (zero per-app private schemes)
        val localStep = localRouter.route(trimmed)
        if (localStep != null) {
            return ProtocolRouteDecision.LocalAction(
                steps = listOf(localStep),
                summary = StepDescriber.describe(localStep)
            )
        }

        // 4. Pure conversational query (no device/UI intent)
        if (pureChatCue.containsMatchIn(stripped) && !deviceActionCue.containsMatchIn(stripped)) {
            return ProtocolRouteDecision.PureChat(trimmed)
        }

        // 4.5. IntentGatePolicy (ambient ignore / bystander / Douyin traps / implicit confirm / QA)
        val effectiveMode = if (!fromVoice && sessionMode == SessionMode.IDLE) SessionMode.ARMED else sessionMode
        val gate = IntentGatePolicy.evaluate(
            rawText = stripped,
            ctx = IntentGateContext(
                mode = effectiveMode,
                foregroundPackage = foregroundPackage,
                isAgentRunning = false,
                musicPlaybackActive = musicActive,
                ttsSpeaking = false,
                snrDb = snrDb,
                isFinal = true,
                hasWakeWord = hasWakeWord
            )
        )
        when (gate.intent) {
            IntentGateClass.AMBIENT_IGNORE,
            IntentGateClass.WAIT_MORE -> {
                return ProtocolRouteDecision.SilentDrop(gate.reason)
            }
            IntentGateClass.CHITCHAT_QA -> {
                return ProtocolRouteDecision.PureChat(trimmed)
            }
            IntentGateClass.CONFIRM_IMPLICIT_TASK -> {
                return ProtocolRouteDecision.ConfirmImplicit(
                    originalText = trimmed,
                    suggestedPrompt = gate.suggestedPrompt?.takeIf { it.isNotBlank() }
                        ?: "你是想让我「$trimmed」吗？",
                    reason = gate.reason
                )
            }
            IntentGateClass.GUI_TASK,
            IntentGateClass.BARGE_IN_CONTROL -> Unit
        }

        // 5. Hybrid A11y + Vision loop
        return ProtocolRouteDecision.EscalateToVision
    }

    /**
     * Resolves a safe Tier-0 intent spec directly without altering [ProtocolRouteDecision].
     */
    fun resolveFastVerbKind(rawInput: String): FastVerbKind? =
        localRouter.matchFastVerb(localRouter.stripGreeting(rawInput.trim()))

    private fun resolveFastVerbStep(stripped: String): ActionStep? = when (localRouter.matchFastVerb(stripped)) {
        FastVerbKind.SCROLL_DOWN -> ActionStep(MobileAction.SCROLL, dy = 600)
        FastVerbKind.SCROLL_UP -> ActionStep(MobileAction.SCROLL, dy = -600)
        FastVerbKind.SWIPE_LEFT -> ActionStep(MobileAction.SWIPE, x = 820, y = 500, x2 = 180, y2 = 500, durationMs = 240)
        FastVerbKind.SWIPE_RIGHT -> ActionStep(MobileAction.SWIPE, x = 180, y = 500, x2 = 820, y2 = 500, durationMs = 240)
        FastVerbKind.GO_BACK -> ActionStep(MobileAction.SYSTEM_ACTION, text = "back")
        FastVerbKind.GO_HOME -> ActionStep(MobileAction.SYSTEM_ACTION, text = "home")
        FastVerbKind.PAUSE_AGENT, FastVerbKind.STOP_AGENT, null -> null
    }

    fun resolveSafeIntentDecision(rawInput: String): DeepLinkRouter.DeepLinkSpec? =
        DeepLinkRouter.resolveSafeIntent(localRouter.stripGreeting(rawInput.trim()))

    /**
     * Launches a safe Tier-0 [DeepLinkRouter.DeepLinkSpec] immediately using standard Android
     * intents. Returns `false` with zero delay on any missing handler, security exception, or
     * landing-package mismatch so the caller can fall back to UI automation.
     */
    fun launchSafeIntent(
        context: Context,
        spec: DeepLinkRouter.DeepLinkSpec,
        foregroundPackageProvider: () -> String? = { null }
    ): Boolean {
        return try {
            val intent = when (spec.actionKind) {
                IntentActionKind.DIAL -> {
                    if (spec.uri.isBlank()) return false
                    Intent(Intent.ACTION_DIAL, Uri.parse(spec.uri))
                }
                IntentActionKind.SENDTO -> {
                    if (spec.uri.isBlank()) return false
                    Intent(Intent.ACTION_SENDTO, Uri.parse(spec.uri))
                }
                IntentActionKind.VIEW -> {
                    if (spec.uri.isBlank()) return false
                    Intent(Intent.ACTION_VIEW, Uri.parse(spec.uri))
                }
                IntentActionKind.SETTINGS -> {
                    val action = spec.settingsAction?.takeIf { it in ALLOWED_SETTINGS_ACTIONS } ?: return false
                    Intent(action)
                }
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!spec.preferredPackage.isNullOrBlank()) {
                    setPackage(spec.preferredPackage)
                }
            }

            if (intent.resolveActivity(context.packageManager) == null) return false

            context.startActivity(intent)
            if (!spec.preferredPackage.isNullOrBlank()) {
                val landed = foregroundPackageProvider()
                if (landed != null && !DeepLinkRouter.validateLandingPackage(spec, landed)) {
                    return false
                }
            }
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    companion object {
        val ALLOWED_SETTINGS_ACTIONS: Set<String> = setOf(
            "android.settings.WIFI_SETTINGS",
            "android.settings.BLUETOOTH_SETTINGS",
            "android.settings.DISPLAY_SETTINGS",
            "android.settings.SOUND_SETTINGS",
            "android.settings.LOCATION_SOURCE_SETTINGS",
            "android.settings.SETTINGS"
        )
    }
}
