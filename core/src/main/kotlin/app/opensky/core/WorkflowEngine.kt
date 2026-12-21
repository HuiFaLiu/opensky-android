package app.opensky.core

enum class WorkflowCommandKind { SAVE, RUN, LIST, DELETE }

data class WorkflowCommand(
    val kind: WorkflowCommandKind,
    val name: String = "",
    val steps: List<String> = emptyList(),
    val params: Map<String, String> = emptyMap()
)

data class CompiledWorkflowStep(
    val kind: String, // "local", "click_control", "wait_for", "expect", "wait"
    val localStep: ActionStep? = null,
    val targetText: String? = null,
    val fieldName: String? = null,
    val expectedState: String? = null // "checked", "unchecked", "selected", "unselected"
)

class WorkflowEngine(private val router: LocalCommandRouter = LocalCommandRouter()) {
    private val validStates = setOf("checked", "unchecked", "selected", "unselected")

    /**
     * Parses voice/text workflow management commands in English or Chinese:
     * - "list workflows" / "查看工作流" / "工作流列表"
     * - "delete workflow <name>" / "删除工作流 <name>"
     * - "run workflow <name> [key=val ...]" / "运行工作流 <name> [key=val ...]"
     * - "save workflow <name>: step1; step2; ..." / "保存工作流 <name>：步骤1；步骤2"
     */
    fun parseCommand(rawInput: String): WorkflowCommand? {
        val text = router.stripGreeting(rawInput)
        if (text.isEmpty()) return null
        val lower = text.lowercase()

        if (lower in setOf("list workflows", "show workflows", "workflows") ||
            text in setOf("查看工作流", "工作流列表", "我的工作流", "列出工作流")
        ) {
            return WorkflowCommand(WorkflowCommandKind.LIST)
        }

        Regex("""^(?:delete\s+workflow|删除工作流)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let { m ->
                return WorkflowCommand(WorkflowCommandKind.DELETE, name = m.groupValues[1].trim())
            }

        Regex("""^(?:save\s+workflow|保存工作流)\s+([^:：]+)[:：]\s*(.+)$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let { m ->
                val name = m.groupValues[1].trim()
                val steps = m.groupValues[2].split(Regex("""[;；\n]+""")).map { it.trim() }.filter { it.isNotEmpty() }
                if (name.isNotEmpty() && steps.isNotEmpty()) {
                    return WorkflowCommand(WorkflowCommandKind.SAVE, name = name, steps = steps)
                }
            }

        Regex("""^(?:run\s+workflow|运行工作流|执行工作流)\s+(.+)$""", RegexOption.IGNORE_CASE)
            .matchEntire(text)?.let { m ->
                val rest = m.groupValues[1].trim()
                val kvRegex = Regex("""([a-zA-Z][a-zA-Z0-9_]{0,31})=""")
                val matches = kvRegex.findAll(rest).toList()
                val name: String
                val params = linkedMapOf<String, String>()
                if (matches.isEmpty()) {
                    name = rest
                } else {
                    name = rest.substring(0, matches.first().range.first).trim()
                    for (i in matches.indices) {
                        val key = matches[i].groupValues[1]
                        val valStart = matches[i].range.last + 1
                        val valEnd = if (i + 1 < matches.size) matches[i + 1].range.first else rest.length
                        var rawVal = rest.substring(valStart, valEnd).trim()
                        if ((rawVal.startsWith("\"") && rawVal.endsWith("\"") && rawVal.length >= 2) ||
                            (rawVal.startsWith("'") && rawVal.endsWith("'") && rawVal.length >= 2)
                        ) {
                            rawVal = rawVal.substring(1, rawVal.length - 1)
                        }
                        if (rawVal.isNotEmpty()) params[key] = rawVal
                    }
                }
                if (name.isNotEmpty()) {
                    return WorkflowCommand(WorkflowCommandKind.RUN, name = name, params = params)
                }
            }

        return null
    }

    fun compile(lines: List<String>): List<CompiledWorkflowStep> {
        require(lines.isNotEmpty() && lines.size <= 24) { "工作流需包含 1-24 个步骤" }
        return lines.map { raw ->
            val cmd = raw.trim()
            if (cmd.equals("wait", ignoreCase = true) || cmd == "等待") {
                return@map CompiledWorkflowStep(kind = "wait")
            }
            val targetMatch = Regex("""^(click|wait for|expect|等待出现|检查)\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(cmd)
            if (targetMatch != null) {
                val rawKind = targetMatch.groupValues[1].lowercase()
                val kind = when (rawKind) {
                    "click" -> "click_control"
                    "wait for", "等待出现" -> "wait_for"
                    else -> "expect"
                }
                var rest = targetMatch.groupValues[2].trim()
                var expectedState: String? = null
                if (kind != "click_control") {
                    val firstWord = rest.substringBefore(' ').lowercase()
                    if (firstWord in validStates) {
                        expectedState = firstWord
                        rest = rest.substringAfter(' ', "").trim()
                    }
                }
                val field = Regex("""^\{\{([a-zA-Z][a-zA-Z0-9_]{0,31})\}\}$""").matchEntire(rest)?.groupValues?.get(1)
                return@map CompiledWorkflowStep(
                    kind = kind,
                    targetText = rest,
                    fieldName = field,
                    expectedState = expectedState
                )
            }
            val step = router.route(cmd) ?: throw IllegalArgumentException("无法识别的工作流步骤: $cmd")
            val field = step.text?.let { Regex("""^\{\{([a-zA-Z][a-zA-Z0-9_]{0,31})\}\}$""").matchEntire(it)?.groupValues?.get(1) }
            CompiledWorkflowStep(
                kind = "local",
                localStep = step,
                targetText = step.text,
                fieldName = field
            )
        }
    }

    private val templateVarRegex = Regex("""\{\{([a-zA-Z][a-zA-Z0-9_]{0,31})\}\}""")

    private fun interpolate(raw: String?, params: Map<String, String>): String? {
        if (raw == null || !raw.contains("{{")) return raw
        return templateVarRegex.replace(raw) { m ->
            val key = m.groupValues[1]
            params[key] ?: throw IllegalArgumentException("缺少工作流参数: $key")
        }
    }

    fun bind(compiled: List<CompiledWorkflowStep>, params: Map<String, String>): List<CompiledWorkflowStep> {
        return compiled.map { s ->
            val boundTarget = interpolate(s.targetText, params)
            val boundLocal = s.localStep?.let { step ->
                step.copy(text = interpolate(step.text, params))
            }
            if (s.fieldName != null && boundTarget == s.targetText) {
                val value = params[s.fieldName] ?: throw IllegalArgumentException("缺少工作流参数: ${s.fieldName}")
                s.copy(targetText = value, localStep = s.localStep?.copy(text = value))
            } else {
                s.copy(targetText = boundTarget, localStep = boundLocal)
            }
        }
    }
}
