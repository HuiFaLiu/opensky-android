package app.opensky.core

enum class MobileAction(val wire: String) {
    TAP("tap"),
    LONG_PRESS("long_press"),
    SWIPE("swipe"),
    SCROLL("scroll"),
    TYPE("type"),
    OPEN_APP("open_app"),
    SYSTEM_ACTION("system_action"),
    SHOW_NUMBERS("show_numbers"),
    HIDE_NUMBERS("hide_numbers"),
    CLICK_NUMBER("click_number"),
    CLICK_CONTROL("click_control"),
    POINT_CONTROL("point_control"),
    LABEL("label"),
    ZOOM("zoom"),
    PINCH("pinch"),
    WAIT("wait"),
    ASK_USER("ask_user"),
    RECALL_SCREEN("recall_screen"),
    DONE("done");

    companion object {
        fun fromWire(value: String): MobileAction? = when (value.lowercase().trim()) {
            "tap", "click" -> TAP
            "long_press", "longpress" -> LONG_PRESS
            "swipe", "drag" -> SWIPE
            "scroll" -> SCROLL
            "type", "input", "write" -> TYPE
            "open_app", "open" -> OPEN_APP
            "system_action", "key", "press" -> SYSTEM_ACTION
            "show_numbers", "numbers" -> SHOW_NUMBERS
            "hide_numbers" -> HIDE_NUMBERS
            "click_number" -> CLICK_NUMBER
            "click_control" -> CLICK_CONTROL
            "point_control", "point" -> POINT_CONTROL
            "label" -> LABEL
            "zoom" -> ZOOM
            "pinch", "pinch_zoom", "multi_touch_pinch" -> PINCH
            "wait" -> WAIT
            "ask_user", "ask", "clarify", "handoff" -> ASK_USER
            "recall_screen", "recall", "rewind" -> RECALL_SCREEN
            "done", "finish", "complete" -> DONE
            else -> null
        }
    }
}

enum class RiskEffect(val wire: String, val priority: Int) {
    NONE("none", 0),
    AGREE("agree", 1),
    MOVE("move", 2),
    RECORD("record", 3),
    SEND("send", 4),
    RUN("run", 5),
    DELETE("delete", 6),
    PAY("pay", 7);

    companion object {
        fun fromWire(value: String?): RiskEffect =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: NONE
    }
}

enum class ApprovalMode(val wire: String, val labelZh: String, val descZh: String) {
    FULL_AUTO("full_auto", "仅高危", "仅支付/删除/系统指令需确认"),
    NEVER("never", "关闭", "所有操作直接执行"),
    BALANCED("balanced", "平衡", "发送、提交、支付、删除需确认"),
    STRICT("strict", "严格", "所有交互操作前均确认");

    val displayName: String get() = labelZh

    companion object {
        fun fromWire(value: String?): ApprovalMode =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: FULL_AUTO
    }
}

enum class VoiceReplyMode(val wire: String, val labelZh: String, val descZh: String) {
    OFF("off", "静音", "仅文字显示"),
    VOICE_INPUT_ONLY("voice_only", "仅语音", "语音提问时播报"),
    ALWAYS("always", "始终", "始终语音播报");

    val displayName: String get() = labelZh

    companion object {
        fun fromWire(value: String?): VoiceReplyMode =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: OFF
    }
}

enum class IslandDisplayMode(val wire: String, val labelZh: String) {
    AUTO("auto", "自动灵动岛"),
    TOP_ISLAND("top_island", "顶部灵动岛"),
    EDGE_ORB("edge_orb", "侧边悬浮球");

    val displayName: String get() = labelZh

    companion object {
        fun fromWire(value: String?): IslandDisplayMode =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class ProviderPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String,
    val defaultLiveModel: String,
    val keyHint: String
) {
    BAILIAN(
        id = "bailian",
        displayName = "阿里百炼 Qwen",
        baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        defaultModel = "qwen3.8-flash",
        defaultLiveModel = "",
        keyHint = "sk-..."
    ),
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
        defaultLiveModel = "gemini-2.5-flash-native-audio-preview-09-2025",
        keyHint = "AIza..."
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        baseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        defaultLiveModel = "",
        keyHint = "sk-..."
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.5-flash",
        defaultLiveModel = "",
        keyHint = "sk-or-..."
    ),
    DEEPSEEK(
        id = "deepseek",
        displayName = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek4.1-flash-1214",
        defaultLiveModel = "",
        keyHint = "sk-..."
    ),
    OLLAMA(
        id = "ollama",
        displayName = "Ollama 本地",
        baseUrl = "http://127.0.0.1:11434/v1",
        defaultModel = "qwen2.5vl:7b",
        defaultLiveModel = "",
        keyHint = "ollama (本地可留空)"
    ),
    CUSTOM(
        id = "custom",
        displayName = "自定义接口",
        baseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        defaultLiveModel = "",
        keyHint = "输入兼容 API Key"
    );

    companion object {
        fun fromId(id: String?): ProviderPreset =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: GEMINI
    }
}

data class ZoomRegion(val x: Int, val y: Int, val w: Int, val h: Int)

enum class BatchGuardPolicy(val wire: String) {
    ABORT_ON_UI_CHANGE("abort_on_ui_change"),
    ABORT_ON_PKG_CHANGE("abort_on_pkg_change"),
    CONTINUE("continue");

    companion object {
        fun fromWire(value: String?): BatchGuardPolicy? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

data class ActionStep(
    val action: MobileAction,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val w: Int? = null,
    val h: Int? = null,
    val dy: Int? = null,
    val text: String? = null,
    val options: List<String> = emptyList(),
    val number: Int? = null,
    val submit: Boolean = false,
    val durationMs: Int? = null,
    val effect: RiskEffect = RiskEffect.NONE,
    val reason: String? = null,
    val evidence: String? = null,
    val abortPolicy: BatchGuardPolicy? = null,
    val scale: Float? = null
)

data class RiskAssessment(
    val effect: RiskEffect,
    val requiresApproval: Boolean,
    val reason: String
)

data class ConversationTurn(
    val role: String,
    val content: String,
    val timestampMs: Long = System.currentTimeMillis()
)

data class SavedWorkflow(
    val name: String,
    val commands: List<String>,
    val description: String = ""
)

object ActionValidator {
    fun toPixel(normalized: Int, dimensionPx: Int): Int {
        if (dimensionPx <= 0) return 0
        val clamped = normalized.coerceIn(0, 1000)
        return Math.round((clamped / 1000.0) * (dimensionPx - 1)).toInt().coerceIn(0, dimensionPx - 1)
    }

    fun validate(step: ActionStep): String? = when (step.action) {
        MobileAction.TAP, MobileAction.LONG_PRESS ->
            if (step.x !in 0..1000 || step.y !in 0..1000) "Coordinates out of 0..1000 range" else null
        MobileAction.SWIPE ->
            if (step.x !in 0..1000 || step.y !in 0..1000 || step.x2 !in 0..1000 || step.y2 !in 0..1000)
                "Swipe coordinates out of 0..1000 range" else null
        MobileAction.ZOOM ->
            if (ZoomMapper.fromStep(step) == null) "Invalid zoom region" else null
        MobileAction.PINCH -> when {
            (step.x != null && step.x !in 0..1000) || (step.y != null && step.y !in 0..1000) ->
                "Pinch coordinates out of 0..1000 range"
            step.scale != null && (step.scale <= 0f || step.scale.isNaN() || step.scale.isInfinite()) ->
                "Pinch scale must be positive"
            else -> null
        }
        MobileAction.SYSTEM_ACTION ->
            if (step.text.isNullOrBlank()) "Missing system action name" else null
        MobileAction.TYPE, MobileAction.OPEN_APP, MobileAction.CLICK_CONTROL, MobileAction.POINT_CONTROL, MobileAction.LABEL, MobileAction.ASK_USER ->
            if (step.text.isNullOrBlank()) "Missing text argument" else null
        MobileAction.CLICK_NUMBER ->
            if (step.number !in 1..ControlNormalizer.MAX_HINTS_CEILING) "Number must be 1..${ControlNormalizer.MAX_HINTS_CEILING}" else null
        else -> null
    }

    fun shouldSkipRedundantWait(prevAction: MobileAction?, step: ActionStep): Boolean =
        step.action == MobileAction.WAIT && prevAction in setOf(
            MobileAction.SWIPE,
            MobileAction.SCROLL,
            MobileAction.CLICK_NUMBER,
            MobileAction.CLICK_CONTROL,
            MobileAction.SYSTEM_ACTION
        )
}

/**
 * Explicit outcome of a single VLM planning round (B-01 fix).
 * Distinguishes normal completion from mid-think barge-in, human takeover, cancellation,
 * and transport failure so an interrupted plan is NEVER misclassified as an empty plan / task done.
 */
sealed interface PlanOutcome<out T> {
    data class Completed<T>(
        val plan: T,
        val executedDuringStream: List<ActionStep> = emptyList()
    ) : PlanOutcome<T>

    data class InterruptedByBargeIn(
        val hint: String,
        val executedDuringStream: List<ActionStep> = emptyList()
    ) : PlanOutcome<Nothing>

    data class InterruptedByHumanTakeover(
        val reason: TakeoverReason,
        val executedDuringStream: List<ActionStep> = emptyList()
    ) : PlanOutcome<Nothing>

    data class Cancelled(
        val executedDuringStream: List<ActionStep> = emptyList()
    ) : PlanOutcome<Nothing>

    data class Failed(
        val error: Throwable,
        val executedDuringStream: List<ActionStep> = emptyList()
    ) : PlanOutcome<Nothing>
}
