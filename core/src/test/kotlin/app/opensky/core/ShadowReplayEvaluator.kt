package app.opensky.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure-JVM L1 Shadow Replay trace turn model for deterministic A/B evaluation
 * across [DecodeProtocolMode] variants.
 *
 * NOTE: `:core` defines [NormalizedControl] in `ControlNormalizer.kt` (there is no `UiControl`
 * class in `Protocol.kt`).
 */
data class ShadowTraceTurn(
    val turnIndex: Int,
    val packageName: String,
    val goal: String,
    val controls: List<NormalizedControl>,
    val isTier1Native: Boolean = true,
    val rawFastJsonOutput: String,
    val rawCompactDslOutput: String,
    val rawVDroidOutput: String = ""
)

/**
 * Deterministic token & parse-fallback report for a single [DecodeProtocolMode].
 * Intentionally excludes any synthetic millisecond latency estimates.
 */
data class DecodeProtocolReport(
    val mode: DecodeProtocolMode,
    val turnsEvaluated: Int,
    val totalPromptDeltaTokens: Int,
    val totalOutputTokens: Int,
    val avgOutputTokens: Double,
    val parseSuccessCount: Int,
    val fallbackCount: Int,
    val fallbackRate: Double
)

/**
 * Side-by-side L1 replay comparison across all [DecodeProtocolMode] variants on the same trace.
 */
data class ShadowReplayComparison(
    val traceName: String,
    val reports: Map<DecodeProtocolMode, DecodeProtocolReport>
)

/**
 * L1 Shadow Replay Evaluator Framework — deterministic token count & parse fallback A/B harness.
 *
 * Evaluates [DecodeProtocolMode.FAST_JSON], [DecodeProtocolMode.COMPACT_DSL], and
 * [DecodeProtocolMode.VDROID_SHORT] over the exact same recorded [ShadowTraceTurn] list.
 * Never fabricates or estimates synthetic millisecond latencies.
 */
object ShadowReplayEvaluator {
    const val REPORT_FOOTER_NOTE: String =
        "Note: L1 Shadow Replay measures deterministic token counts & parse fallback rates only; real-device latency (ms) requires on-device A/B telemetry."

    fun evaluate(
        traceName: String,
        turns: List<ShadowTraceTurn>,
        jsonFallbackParser: (String) -> List<ActionStep> = ::defaultLightweightJsonParser
    ): ShadowReplayComparison {
        val reports = linkedMapOf<DecodeProtocolMode, DecodeProtocolReport>()
        reports[DecodeProtocolMode.FAST_JSON] = evaluateFastJson(turns, jsonFallbackParser)
        reports[DecodeProtocolMode.COMPACT_DSL] = evaluateCompactDsl(turns, jsonFallbackParser)
        reports[DecodeProtocolMode.VDROID_SHORT] = evaluateVDroidShort(turns)
        return ShadowReplayComparison(traceName = traceName, reports = reports)
    }

    private fun evaluateFastJson(
        turns: List<ShadowTraceTurn>,
        jsonParser: (String) -> List<ActionStep>
    ): DecodeProtocolReport {
        if (turns.isEmpty()) return emptyReport(DecodeProtocolMode.FAST_JSON)

        var totalOutputTokens = 0
        var parseSuccessCount = 0
        var fallbackCount = 0

        for (turn in turns) {
            totalOutputTokens += PrefixCacheSession.estimateTextTokens(turn.rawFastJsonOutput)
            val parsed = runCatching { jsonParser(turn.rawFastJsonOutput) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty() && parsed.all { ActionValidator.validate(it) == null }) {
                parseSuccessCount++
            } else {
                fallbackCount++
            }
        }

        return buildReport(
            mode = DecodeProtocolMode.FAST_JSON,
            turnsEvaluated = turns.size,
            totalPromptDeltaTokens = 0,
            totalOutputTokens = totalOutputTokens,
            parseSuccessCount = parseSuccessCount,
            fallbackCount = fallbackCount
        )
    }

    private fun evaluateCompactDsl(
        turns: List<ShadowTraceTurn>,
        jsonFallbackParser: (String) -> List<ActionStep>
    ): DecodeProtocolReport {
        if (turns.isEmpty()) return emptyReport(DecodeProtocolMode.COMPACT_DSL)

        val dslTailTokens = PrefixCacheSession.estimateTextTokens(
            SystemPromptComposer.buildDecodeModeTail(DecodeProtocolMode.COMPACT_DSL)
        )
        var totalPromptDeltaTokens = 0
        var totalOutputTokens = 0
        var parseSuccessCount = 0
        var fallbackCount = 0

        for (turn in turns) {
            totalPromptDeltaTokens += dslTailTokens
            totalOutputTokens += PrefixCacheSession.estimateTextTokens(turn.rawCompactDslOutput)
            val outcome = CompactActionDsl.parseWithFallbackStats(
                rawText = turn.rawCompactDslOutput,
                jsonFallbackParser = jsonFallbackParser
            )
            if (!outcome.fellBackToJson &&
                outcome.steps.isNotEmpty() &&
                outcome.steps.all { ActionValidator.validate(it) == null }
            ) {
                parseSuccessCount++
            } else {
                fallbackCount++
            }
        }

        return buildReport(
            mode = DecodeProtocolMode.COMPACT_DSL,
            turnsEvaluated = turns.size,
            totalPromptDeltaTokens = totalPromptDeltaTokens,
            totalOutputTokens = totalOutputTokens,
            parseSuccessCount = parseSuccessCount,
            fallbackCount = fallbackCount
        )
    }

    private fun evaluateVDroidShort(turns: List<ShadowTraceTurn>): DecodeProtocolReport {
        if (turns.isEmpty()) return emptyReport(DecodeProtocolMode.VDROID_SHORT)

        val modeTail = SystemPromptComposer.buildDecodeModeTail(DecodeProtocolMode.VDROID_SHORT)
        var totalPromptDeltaTokens = 0
        var totalOutputTokens = 0
        var parseSuccessCount = 0
        var fallbackCount = 0

        for (turn in turns) {
            val eligible = CandidateActionCoder.isEligible(turn.isTier1Native, turn.controls)
            if (!eligible) {
                totalOutputTokens += PrefixCacheSession.estimateTextTokens(
                    turn.rawVDroidOutput.ifBlank { turn.rawFastJsonOutput }
                )
                fallbackCount++
                continue
            }

            val encoded = CandidateActionCoder.encode(turn.controls)
            if (encoded == null) {
                totalOutputTokens += PrefixCacheSession.estimateTextTokens(
                    turn.rawVDroidOutput.ifBlank { turn.rawFastJsonOutput }
                )
                fallbackCount++
                continue
            }
            totalPromptDeltaTokens += PrefixCacheSession.estimateTextTokens(encoded.promptBlock + modeTail)
            totalOutputTokens += PrefixCacheSession.estimateTextTokens(turn.rawVDroidOutput)

            val decoded = runCatching {
                CandidateActionCoder.decodeFromText(turn.rawVDroidOutput, encoded)
            }.getOrNull()

            if (decoded != null && decoded.controlNumber > 0) {
                parseSuccessCount++
            } else {
                fallbackCount++
            }
        }

        return buildReport(
            mode = DecodeProtocolMode.VDROID_SHORT,
            turnsEvaluated = turns.size,
            totalPromptDeltaTokens = totalPromptDeltaTokens,
            totalOutputTokens = totalOutputTokens,
            parseSuccessCount = parseSuccessCount,
            fallbackCount = fallbackCount
        )
    }

    private fun emptyReport(mode: DecodeProtocolMode): DecodeProtocolReport = DecodeProtocolReport(
        mode = mode,
        turnsEvaluated = 0,
        totalPromptDeltaTokens = 0,
        totalOutputTokens = 0,
        avgOutputTokens = 0.0,
        parseSuccessCount = 0,
        fallbackCount = 0,
        fallbackRate = 0.0
    )

    private fun buildReport(
        mode: DecodeProtocolMode,
        turnsEvaluated: Int,
        totalPromptDeltaTokens: Int,
        totalOutputTokens: Int,
        parseSuccessCount: Int,
        fallbackCount: Int
    ): DecodeProtocolReport {
        val avgOut = if (turnsEvaluated <= 0) 0.0 else totalOutputTokens.toDouble() / turnsEvaluated.toDouble()
        val fbRate = if (turnsEvaluated <= 0) 0.0 else fallbackCount.toDouble() / turnsEvaluated.toDouble()
        return DecodeProtocolReport(
            mode = mode,
            turnsEvaluated = turnsEvaluated,
            totalPromptDeltaTokens = totalPromptDeltaTokens,
            totalOutputTokens = totalOutputTokens,
            avgOutputTokens = avgOut,
            parseSuccessCount = parseSuccessCount,
            fallbackCount = fallbackCount,
            fallbackRate = fbRate
        )
    }

    /**
     * Parses a recorded shadow-replay trace JSON string using `org.json` (declared by `:core`).
     * Supports either a top-level JSON array of turn objects or `{"turns": [...]}`.
     */
    fun parseTraceJson(json: String): List<ShadowTraceTurn> {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) return emptyList()

        val turnsArray: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("turns") ?: JSONArray()
            else -> return emptyList()
        }

        val out = ArrayList<ShadowTraceTurn>(turnsArray.length())
        for (i in 0 until turnsArray.length()) {
            val obj = turnsArray.optJSONObject(i) ?: continue
            val controlsArr = obj.optJSONArray("controls") ?: JSONArray()
            val controls = ArrayList<NormalizedControl>(controlsArr.length())
            for (j in 0 until controlsArr.length()) {
                val c = controlsArr.optJSONObject(j) ?: continue
                controls.add(
                    NormalizedControl(
                        id = c.optString("id", "c_${j + 1}"),
                        role = c.optString("role", "button"),
                        name = c.optString("name", ""),
                        left = c.optDouble("left", 0.0),
                        top = c.optDouble("top", 0.0),
                        width = c.optDouble("width", 0.0),
                        height = c.optDouble("height", 0.0),
                        centerX = c.optInt("centerX", 0),
                        centerY = c.optInt("centerY", 0),
                        clickable = c.optBoolean("clickable", true),
                        checked = if (c.has("checked") && !c.isNull("checked")) c.optBoolean("checked") else null,
                        enabled = c.optBoolean("enabled", true),
                        selected = c.optBoolean("selected", false),
                        className = c.optString("className", ""),
                        isPassword = c.optBoolean("isPassword", false)
                    )
                )
            }
            out.add(
                ShadowTraceTurn(
                    turnIndex = obj.optInt("turnIndex", i),
                    packageName = obj.optString("packageName", ""),
                    goal = obj.optString("goal", ""),
                    controls = controls,
                    isTier1Native = obj.optBoolean("isTier1Native", true),
                    rawFastJsonOutput = obj.optString("rawFastJsonOutput", ""),
                    rawCompactDslOutput = obj.optString("rawCompactDslOutput", ""),
                    rawVDroidOutput = obj.optString("rawVDroidOutput", "")
                )
            )
        }
        return out
    }

    /**
     * Lightweight JSON action-step parser backed by `org.json` for replay evaluation.
     * Accepts `{"steps": [...]}`, `[...]`, or a single step object `{"action": ...}`,
     * with optional surrounding markdown code fences.
     */
    fun defaultLightweightJsonParser(rawText: String): List<ActionStep> {
        val cleaned = stripCodeFences(rawText).trim()
        if (cleaned.isEmpty()) return emptyList()

        val stepsArray: JSONArray = when {
            cleaned.startsWith("[") -> runCatching { JSONArray(cleaned) }.getOrNull() ?: return emptyList()
            cleaned.startsWith("{") -> {
                val obj = runCatching { JSONObject(cleaned) }.getOrNull() ?: return emptyList()
                when {
                    obj.has("steps") -> obj.optJSONArray("steps") ?: return emptyList()
                    obj.has("action") -> JSONArray().put(obj)
                    else -> return emptyList()
                }
            }
            else -> return emptyList()
        }

        val out = ArrayList<ActionStep>(stepsArray.length())
        for (i in 0 until stepsArray.length()) {
            val obj = stepsArray.optJSONObject(i) ?: return emptyList()
            val actionWire = obj.optString("action", "")
            val action = MobileAction.fromWire(actionWire) ?: return emptyList()
            val optionsArr = obj.optJSONArray("options")
            val options = if (optionsArr != null) {
                (0 until optionsArr.length()).mapNotNull { idx -> optionsArr.optString(idx).takeIf { it.isNotEmpty() } }
            } else {
                emptyList()
            }
            val scale = if (obj.has("scale") && !obj.isNull("scale")) obj.optDouble("scale").toFloat() else null
            val step = ActionStep(
                action = action,
                x = obj.optNullableInt("x"),
                y = obj.optNullableInt("y"),
                x2 = obj.optNullableInt("x2"),
                y2 = obj.optNullableInt("y2"),
                w = obj.optNullableInt("w"),
                h = obj.optNullableInt("h"),
                dy = obj.optNullableInt("dy"),
                text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text") else null,
                options = options,
                number = obj.optNullableInt("number"),
                submit = obj.optBoolean("submit", false),
                durationMs = obj.optNullableInt("durationMs"),
                effect = RiskEffect.fromWire(obj.optString("effect", null)),
                reason = if (obj.has("reason") && !obj.isNull("reason")) obj.optString("reason") else null,
                evidence = if (obj.has("evidence") && !obj.isNull("evidence")) obj.optString("evidence") else null,
                abortPolicy = BatchGuardPolicy.fromWire(
                    if (obj.has("abort_policy")) obj.optString("abort_policy", null) else obj.optString("abortPolicy", null)
                ),
                scale = scale
            )
            out.add(step)
        }
        return out
    }

    /**
     * Formats a clean Markdown comparison table for a [ShadowReplayComparison].
     */
    fun formatMarkdownReport(comparison: ShadowReplayComparison): String = buildString {
        appendLine("## Shadow Replay Comparison: ${comparison.traceName}")
        appendLine()
        appendLine("| Mode | Turns | Prompt Delta Tok | Output Tok | Avg Output Tok | Parse OK | Fallbacks | Fallback Rate |")
        appendLine("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        for (mode in DecodeProtocolMode.entries) {
            val r = comparison.reports[mode] ?: continue
            val avgOut = String.format(Locale.US, "%.2f", r.avgOutputTokens)
            val fbPct = String.format(Locale.US, "%.1f%%", r.fallbackRate * 100.0)
            appendLine(
                "| ${r.mode.name} | ${r.turnsEvaluated} | ${r.totalPromptDeltaTokens} | ${r.totalOutputTokens} | $avgOut | ${r.parseSuccessCount} | ${r.fallbackCount} | $fbPct |"
            )
        }
        appendLine()
        append(REPORT_FOOTER_NOTE)
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline == -1) return trimmed
        val withoutOpen = trimmed.substring(firstNewline + 1)
        val closeIdx = withoutOpen.lastIndexOf("```")
        return if (closeIdx == -1) withoutOpen else withoutOpen.substring(0, closeIdx)
    }

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null
}
