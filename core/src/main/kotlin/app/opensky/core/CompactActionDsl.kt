package app.opensky.core

/**
 * Compact single-line pipe-separated action DSL (v6.4.0) with strict validation
 * and a streaming incremental parser for low-latency action dispatch.
 *
 * Grammar (unquoted `|` separates steps; `"..."` supports `\"` and `\\` escapes;
 * pipes inside quotes are literal characters):
 * - `c <num>` -> CLICK_NUMBER
 * - `cc "<label>"` -> CLICK_CONTROL
 * - `t "<text>" [0|1]` -> TYPE (optional submit flag; also accepts false/true)
 * - `tap <x> <y>` -> TAP
 * - `lp <x> <y> [ms]` -> LONG_PRESS
 * - `sw <x1> <y1> <x2> <y2> [ms]` -> SWIPE
 * - `sc <dir>` -> SCROLL (`down`/`up`/`left`/`right` or non-zero int `dy`)
 * - `p <x> <y> <scale> [ms]` -> PINCH
 * - `open "<app>"` -> OPEN_APP
 * - `sys <name>` -> SYSTEM_ACTION
 * - `w [ms]` -> WAIT
 * - `ask "<msg>"` -> ASK_USER
 * - `done "<msg>"` -> DONE
 */
data class DslParseOutcome(
    val steps: List<ActionStep>,
    val fellBackToJson: Boolean,
    val fallbackReason: String? = null
)

object CompactActionDsl {
    private const val DEFAULT_SCROLL_DY = 600

    /**
     * Crisp syntax specification for explicit `tool_choice="none"` DSL decode mode.
     */
    const val EXPLICIT_DSL_SYNTAX_GUIDE: String =
        "Output ONLY actions in compact DSL (one action per line, no markdown fences or prose):\n" +
            "- tap(x,y) | click(n) | type(\"txt\",submit=1)\n" +
            "- swipe(x1,y1,x2,y2) | scroll(dy)\n" +
            "- open(\"app\") | sys(\"back|home|enter\")\n" +
            "- done(\"summary\") | ask(\"question\")\n" +
            "Coords use 0..1000 normalized range. Omit submit=1 or set submit=0 when not submitting."

    private val KNOWN_VERBS = setOf(
        "c", "cc", "t", "tap", "lp", "sw", "sc", "p", "open", "sys", "w", "ask", "done"
    )

    private val CALL_REGEX = Regex("""^([a-zA-Z_]+)\s*\((.*)\)\s*$""")

    fun isLikelyDsl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("```json", ignoreCase = true) || trimmed.startsWith("```")) {
            return false
        }
        val sep = trimmed.indexOfFirst { it.isWhitespace() }
        val head = if (sep == -1) trimmed else trimmed.substring(0, sep)
        return head.lowercase() in KNOWN_VERBS
    }

    fun parseSegment(segment: String): ActionStep? {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return null
        val tokens = tokenize(trimmed) ?: return null
        if (tokens.isEmpty()) return null

        val verb = tokens[0].lowercase()
        val step = when (verb) {
            "c" -> {
                if (tokens.size != 2) return null
                val num = tokens[1].toIntOrNull() ?: return null
                ActionStep(action = MobileAction.CLICK_NUMBER, number = num)
            }
            "cc" -> {
                if (tokens.size != 2) return null
                ActionStep(action = MobileAction.CLICK_CONTROL, text = tokens[1])
            }
            "t" -> {
                if (tokens.size !in 2..3) return null
                val submit = if (tokens.size == 3) {
                    when (tokens[2].lowercase()) {
                        "0", "false" -> false
                        "1", "true" -> true
                        else -> return null
                    }
                } else {
                    false
                }
                ActionStep(action = MobileAction.TYPE, text = tokens[1], submit = submit)
            }
            "tap" -> {
                if (tokens.size != 3) return null
                val x = tokens[1].toIntOrNull() ?: return null
                val y = tokens[2].toIntOrNull() ?: return null
                ActionStep(action = MobileAction.TAP, x = x, y = y)
            }
            "lp" -> {
                if (tokens.size !in 3..4) return null
                val x = tokens[1].toIntOrNull() ?: return null
                val y = tokens[2].toIntOrNull() ?: return null
                val ms = if (tokens.size == 4) {
                    val v = tokens[3].toIntOrNull() ?: return null
                    if (v <= 0) return null
                    v
                } else {
                    null
                }
                ActionStep(action = MobileAction.LONG_PRESS, x = x, y = y, durationMs = ms)
            }
            "sw" -> {
                if (tokens.size !in 5..6) return null
                val x1 = tokens[1].toIntOrNull() ?: return null
                val y1 = tokens[2].toIntOrNull() ?: return null
                val x2 = tokens[3].toIntOrNull() ?: return null
                val y2 = tokens[4].toIntOrNull() ?: return null
                val ms = if (tokens.size == 6) {
                    val v = tokens[5].toIntOrNull() ?: return null
                    if (v <= 0) return null
                    v
                } else {
                    null
                }
                ActionStep(action = MobileAction.SWIPE, x = x1, y = y1, x2 = x2, y2 = y2, durationMs = ms)
            }
            "sc" -> {
                if (tokens.size != 2) return null
                when (val dir = tokens[1].lowercase()) {
                    "down" -> ActionStep(action = MobileAction.SCROLL, dy = DEFAULT_SCROLL_DY)
                    "up" -> ActionStep(action = MobileAction.SCROLL, dy = -DEFAULT_SCROLL_DY)
                    "left", "right" -> ActionStep(action = MobileAction.SCROLL, text = dir)
                    else -> {
                        val dy = dir.toIntOrNull() ?: return null
                        if (dy == 0) return null
                        ActionStep(action = MobileAction.SCROLL, dy = dy)
                    }
                }
            }
            "p" -> {
                if (tokens.size !in 4..5) return null
                val x = tokens[1].toIntOrNull() ?: return null
                val y = tokens[2].toIntOrNull() ?: return null
                val scale = tokens[3].toFloatOrNull() ?: return null
                if (!scale.isFinite() || scale <= 0f) return null
                val ms = if (tokens.size == 5) {
                    val v = tokens[4].toIntOrNull() ?: return null
                    if (v <= 0) return null
                    v
                } else {
                    null
                }
                ActionStep(action = MobileAction.PINCH, x = x, y = y, scale = scale, durationMs = ms)
            }
            "open" -> {
                if (tokens.size != 2) return null
                ActionStep(action = MobileAction.OPEN_APP, text = tokens[1])
            }
            "sys" -> {
                if (tokens.size != 2) return null
                ActionStep(action = MobileAction.SYSTEM_ACTION, text = tokens[1])
            }
            "w" -> {
                if (tokens.size !in 1..2) return null
                val ms = if (tokens.size == 2) {
                    val v = tokens[1].toIntOrNull() ?: return null
                    if (v < 0) return null
                    v
                } else {
                    null
                }
                ActionStep(action = MobileAction.WAIT, durationMs = ms)
            }
            "ask" -> {
                if (tokens.size != 2) return null
                ActionStep(action = MobileAction.ASK_USER, text = tokens[1])
            }
            "done" -> {
                if (tokens.size !in 1..2) return null
                ActionStep(action = MobileAction.DONE, text = if (tokens.size == 2) tokens[1] else "")
            }
            else -> return null
        }

        return if (ActionValidator.validate(step) == null) step else null
    }

    fun parseLine(line: String): List<ActionStep>? {
        val segments = splitUnquotedPipes(line) ?: return null
        if (segments.isEmpty()) return null

        val result = ArrayList<ActionStep>(segments.size)
        for (segment in segments) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) return null
            val step = parseSegment(trimmed) ?: return null
            result.add(step)
        }
        return if (result.isEmpty()) null else result
    }

    /**
     * Parses either pipe-separated compact DSL lines or explicit one-action-per-line
     * function-call DSL ([EXPLICIT_DSL_SYNTAX_GUIDE]). Returns an empty list on invalid,
     * empty, or JSON/markdown-fenced inputs.
     */
    fun parse(rawText: String): List<ActionStep> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("```")) {
            return emptyList()
        }
        val lines = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return emptyList()

        val result = mutableListOf<ActionStep>()
        for (line in lines) {
            val lineSteps = parseLine(line)
                ?: parseFunctionCallLine(line)
                ?: return emptyList()
            result.addAll(lineSteps)
        }
        return result
    }

    /**
     * Attempts DSL parsing first without throwing. If DSL yields non-empty valid steps,
     * returns them with `fellBackToJson = false`. Otherwise invokes [jsonFallbackParser]
     * safely and records the fallback reason.
     */
    fun parseWithFallbackStats(
        rawText: String,
        jsonFallbackParser: (String) -> List<ActionStep> = { emptyList() }
    ): DslParseOutcome {
        var dslError: Throwable? = null
        val dslSteps = runCatching { parse(rawText) }
            .onFailure { dslError = it }
            .getOrNull()

        if (dslError == null && !dslSteps.isNullOrEmpty()) {
            return DslParseOutcome(steps = dslSteps, fellBackToJson = false, fallbackReason = null)
        }

        val reason = when {
            dslError != null -> "dsl_exception:${dslError!!::class.simpleName ?: "Throwable"}"
            rawText.isBlank() -> "empty_input"
            rawText.trimStart().let { it.startsWith("{") || it.startsWith("[") || it.startsWith("```") } ->
                "json_or_fenced_output"
            else -> "no_valid_dsl_steps"
        }
        val fallbackSteps = runCatching { jsonFallbackParser(rawText) }.getOrDefault(emptyList())
        return DslParseOutcome(steps = fallbackSteps, fellBackToJson = true, fallbackReason = reason)
    }

    private fun parseFunctionCallLine(line: String): List<ActionStep>? {
        val match = CALL_REGEX.matchEntire(line) ?: return null
        val name = match.groupValues[1].lowercase()
        val argsRaw = match.groupValues[2].trim()
        val args = if (argsRaw.isEmpty()) emptyList() else splitFunctionArgs(argsRaw) ?: return null

        val step = when (name) {
            "tap" -> {
                if (args.size != 2) return null
                val x = args[0].toIntOrNull() ?: return null
                val y = args[1].toIntOrNull() ?: return null
                ActionStep(action = MobileAction.TAP, x = x, y = y)
            }
            "click", "click_number" -> {
                if (args.size != 1) return null
                val num = args[0].toIntOrNull() ?: return null
                ActionStep(action = MobileAction.CLICK_NUMBER, number = num)
            }
            "click_control" -> {
                if (args.size != 1) return null
                val label = unquoteOrNull(args[0]) ?: return null
                ActionStep(action = MobileAction.CLICK_CONTROL, text = label)
            }
            "type" -> {
                if (args.size !in 1..2) return null
                val text = unquoteOrNull(args[0]) ?: return null
                val submit = if (args.size == 2) {
                    val rawSubmit = args[1].substringAfter("submit=", args[1]).trim().lowercase()
                    when (rawSubmit) {
                        "0", "false" -> false
                        "1", "true" -> true
                        else -> return null
                    }
                } else {
                    false
                }
                ActionStep(action = MobileAction.TYPE, text = text, submit = submit)
            }
            "swipe" -> {
                if (args.size !in 4..5) return null
                val x1 = args[0].toIntOrNull() ?: return null
                val y1 = args[1].toIntOrNull() ?: return null
                val x2 = args[2].toIntOrNull() ?: return null
                val y2 = args[3].toIntOrNull() ?: return null
                val ms = if (args.size == 5) {
                    val v = args[4].toIntOrNull() ?: return null
                    if (v <= 0) return null
                    v
                } else {
                    null
                }
                ActionStep(action = MobileAction.SWIPE, x = x1, y = y1, x2 = x2, y2 = y2, durationMs = ms)
            }
            "scroll" -> {
                if (args.size != 1) return null
                val unquoted = unquoteOrNull(args[0])
                val candidate = (unquoted ?: args[0]).lowercase()
                when (candidate) {
                    "down" -> ActionStep(action = MobileAction.SCROLL, dy = DEFAULT_SCROLL_DY)
                    "up" -> ActionStep(action = MobileAction.SCROLL, dy = -DEFAULT_SCROLL_DY)
                    "left", "right" -> ActionStep(action = MobileAction.SCROLL, text = candidate)
                    else -> {
                        val dy = candidate.toIntOrNull() ?: return null
                        if (dy == 0) return null
                        ActionStep(action = MobileAction.SCROLL, dy = dy)
                    }
                }
            }
            "open" -> {
                if (args.size != 1) return null
                val app = unquoteOrNull(args[0]) ?: return null
                ActionStep(action = MobileAction.OPEN_APP, text = app)
            }
            "sys" -> {
                if (args.size != 1) return null
                val action = unquoteOrNull(args[0]) ?: return null
                ActionStep(action = MobileAction.SYSTEM_ACTION, text = action)
            }
            "done" -> {
                if (args.size > 1) return null
                val summary = if (args.size == 1) unquoteOrNull(args[0]) ?: return null else ""
                ActionStep(action = MobileAction.DONE, text = summary)
            }
            "ask" -> {
                if (args.size != 1) return null
                val question = unquoteOrNull(args[0]) ?: return null
                ActionStep(action = MobileAction.ASK_USER, text = question)
            }
            else -> return null
        }

        return if (ActionValidator.validate(step) == null) listOf(step) else null
    }

    private fun splitFunctionArgs(argsRaw: String): List<String>? {
        val args = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var escaped = false

        for (ch in argsRaw) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (inQuotes) {
                when (ch) {
                    '\\' -> {
                        escaped = true
                        current.append(ch)
                    }
                    '"' -> {
                        inQuotes = false
                        current.append(ch)
                    }
                    else -> current.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        inQuotes = true
                        current.append(ch)
                    }
                    ',' -> {
                        val arg = current.toString().trim()
                        if (arg.isEmpty()) return null
                        args.add(arg)
                        current.setLength(0)
                    }
                    else -> current.append(ch)
                }
            }
        }
        if (inQuotes || escaped) return null
        val tail = current.toString().trim()
        if (tail.isEmpty()) return null
        args.add(tail)
        return args
    }

    private fun unquoteOrNull(token: String): String? {
        val trimmed = token.trim()
        if (trimmed.length < 2 || trimmed.first() != '"' || trimmed.last() != '"') return null
        val sb = StringBuilder(trimmed.length - 2)
        var i = 1
        val end = trimmed.length - 1
        while (i < end) {
            val ch = trimmed[i]
            if (ch == '\\') {
                if (i + 1 >= end) return null
                when (val next = trimmed[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(next)
                }
                i += 2
            } else if (ch == '"') {
                return null
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    fun formatToDsl(steps: List<ActionStep>): String {
        return steps.mapNotNull { formatStep(it) }.joinToString(" | ")
    }

    private fun formatStep(step: ActionStep): String? {
        return when (step.action) {
        MobileAction.CLICK_NUMBER -> step.number?.let { "c $it" }
        MobileAction.CLICK_CONTROL -> step.text?.let { "cc \"${escapeQuoted(it)}\"" }
        MobileAction.TYPE -> step.text?.let {
            val escaped = escapeQuoted(it)
            if (step.submit) "t \"$escaped\" 1" else "t \"$escaped\" 0"
        }
        MobileAction.TAP -> {
            val x = step.x ?: return null
            val y = step.y ?: return null
            "tap $x $y"
        }
        MobileAction.LONG_PRESS -> {
            val x = step.x ?: return null
            val y = step.y ?: return null
            if (step.durationMs != null) "lp $x $y ${step.durationMs}" else "lp $x $y"
        }
        MobileAction.SWIPE -> {
            val x1 = step.x ?: return null
            val y1 = step.y ?: return null
            val x2 = step.x2 ?: return null
            val y2 = step.y2 ?: return null
            if (step.durationMs != null) "sw $x1 $y1 $x2 $y2 ${step.durationMs}" else "sw $x1 $y1 $x2 $y2"
        }
        MobileAction.SCROLL -> {
            val dirText = step.text?.lowercase()
            when {
                dirText == "left" || dirText == "right" -> "sc $dirText"
                step.dy == null || step.dy == DEFAULT_SCROLL_DY -> "sc down"
                step.dy == -DEFAULT_SCROLL_DY -> "sc up"
                else -> "sc ${step.dy}"
            }
        }
        MobileAction.PINCH -> {
            val x = step.x ?: return null
            val y = step.y ?: return null
            val scale = step.scale ?: return null
            if (step.durationMs != null) "p $x $y $scale ${step.durationMs}" else "p $x $y $scale"
        }
        MobileAction.OPEN_APP -> step.text?.let { "open \"${escapeQuoted(it)}\"" }
        MobileAction.SYSTEM_ACTION -> step.text?.let { "sys $it" }
        MobileAction.WAIT -> if (step.durationMs != null) "w ${step.durationMs}" else "w"
        MobileAction.ASK_USER -> step.text?.let { "ask \"${escapeQuoted(it)}\"" }
        MobileAction.DONE -> "done \"${escapeQuoted(step.text.orEmpty())}\""
        else -> null
        }
    }

    private fun escapeQuoted(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun splitUnquotedPipes(line: String): List<String>? {
        if (line.isBlank()) return null
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var escaped = false

        for (ch in line) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (inQuotes) {
                when (ch) {
                    '\\' -> {
                        escaped = true
                        current.append(ch)
                    }
                    '"' -> {
                        inQuotes = false
                        current.append(ch)
                    }
                    else -> current.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        inQuotes = true
                        current.append(ch)
                    }
                    '|' -> {
                        segments.add(current.toString())
                        current.setLength(0)
                    }
                    else -> current.append(ch)
                }
            }
        }

        if (inQuotes || escaped) return null
        segments.add(current.toString())
        return segments
    }

    private fun tokenize(input: String): List<String>? {
        val tokens = mutableListOf<String>()
        var i = 0
        val n = input.length

        while (i < n) {
            while (i < n && input[i].isWhitespace()) i++
            if (i >= n) break

            if (input[i] == '"') {
                i++ // consume opening quote
                val sb = StringBuilder()
                var closed = false
                while (i < n) {
                    val ch = input[i]
                    if (ch == '\\') {
                        if (i + 1 >= n) return null
                        val next = input[i + 1]
                        when (next) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            else -> sb.append(next)
                        }
                        i += 2
                    } else if (ch == '"') {
                        closed = true
                        i++ // consume closing quote
                        break
                    } else {
                        sb.append(ch)
                        i++
                    }
                }
                if (!closed) return null
                // Closing quote must be followed by whitespace or end-of-string.
                if (i < n && !input[i].isWhitespace()) return null
                tokens.add(sb.toString())
            } else {
                val start = i
                while (i < n && !input[i].isWhitespace()) {
                    if (input[i] == '"') return null
                    i++
                }
                tokens.add(input.substring(start, i))
            }
        }

        return tokens
    }
}

/**
 * Incremental streaming parser for [CompactActionDsl].
 * Safe across arbitrary chunk boundaries (including 1-char deltas and split UTF-16 surrogate pairs).
 */
class StreamingDslParser {
    private val buffer = StringBuilder()
    private var inQuotes: Boolean = false
    private var escaped: Boolean = false

    var malformed: Boolean = false
        private set

    fun feedDelta(delta: String): List<ActionStep> {
        if (malformed || delta.isEmpty()) return emptyList()

        val emitted = mutableListOf<ActionStep>()
        for (ch in delta) {
            if (escaped) {
                buffer.append(ch)
                escaped = false
                continue
            }
            if (inQuotes) {
                when (ch) {
                    '\\' -> {
                        escaped = true
                        buffer.append(ch)
                    }
                    '"' -> {
                        inQuotes = false
                        buffer.append(ch)
                    }
                    else -> buffer.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        inQuotes = true
                        buffer.append(ch)
                    }
                    '|' -> {
                        val segment = buffer.toString().trim()
                        buffer.setLength(0)
                        if (segment.isEmpty()) {
                            malformed = true
                            return emitted
                        }
                        val step = CompactActionDsl.parseSegment(segment)
                        if (step == null) {
                            malformed = true
                            return emitted
                        }
                        emitted.add(step)
                    }
                    else -> buffer.append(ch)
                }
            }
        }
        return emitted
    }

    fun flush(): List<ActionStep> {
        if (malformed) return emptyList()
        if (inQuotes || escaped) {
            malformed = true
            buffer.setLength(0)
            inQuotes = false
            escaped = false
            return emptyList()
        }
        val segment = buffer.toString().trim()
        buffer.setLength(0)
        if (segment.isEmpty()) return emptyList()
        val step = CompactActionDsl.parseSegment(segment)
        if (step == null) {
            malformed = true
            return emptyList()
        }
        return listOf(step)
    }

    fun reset() {
        buffer.setLength(0)
        inQuotes = false
        escaped = false
        malformed = false
    }
}
