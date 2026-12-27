package app.opensky.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Result of a deterministic local computation executed by [LocalComputeSandbox].
 */
data class ComputeResult(
    val ok: Boolean,
    val value: Double? = null,
    val formatted: String = "",
    val error: String? = null,
    val operationsUsed: Int = 0,
)

/**
 * Structured UI/data item used by [LocalComputeSandbox.filterAndSortItems].
 */
data class StructuredItem(
    val title: String,
    val price: Double? = null,
    val score: Double? = null,
    val metadata: String = "",
)

/**
 * Deterministic ordering strategies for [LocalComputeSandbox.filterAndSortItems].
 */
enum class SortOrder {
    NONE,
    PRICE_ASC,
    PRICE_DESC,
    SCORE_DESC,
}

/**
 * Strictly sandboxed, zero-side-effect, zero-reflection, zero-I/O, deterministic
 * local micro-execution engine in pure Kotlin for unrooted Android smartphones.
 *
 * Designed to offload arithmetic evaluation, structured item filtering/sorting,
 * and linear-time numeric extraction from LLM reasoning loops without adding
 * APK bloat, scripting runtimes, or arbitrary code execution risk.
 */
object LocalComputeSandbox {
    const val MAX_EXPRESSION_LENGTH = 2048
    const val MAX_AST_DEPTH = 32
    const val MAX_OPERATIONS = 500

    private const val MIN_LIMIT = 1
    private const val MAX_LIMIT = 200
    private const val MAX_FORMAT_INTEGER_MAGNITUDE = 1e15

    /**
     * Evaluates an arithmetic expression using a bounded recursive-descent parser.
     *
     * Supported operators: `+`, `-`, `*`, `/`, `%`, `^` (right-associative),
     * parentheses, and unary `+`/`-`.
     * Supported built-in functions (case-insensitive):
     * `abs`, `round`, `floor`, `ceil`, `min`, `max`, `sqrt`, `sum`, `avg`.
     *
     * Never throws uncaught exceptions; rejects empty/oversized inputs, unknown
     * identifiers, division/modulo by zero, `NaN`/`Infinity`, or exceeded budgets.
     */
    fun evalMath(expression: String): ComputeResult {
        if (expression.isBlank()) {
            return ComputeResult(ok = false, error = "Expression is empty")
        }
        if (expression.length > MAX_EXPRESSION_LENGTH) {
            return ComputeResult(
                ok = false,
                error = "Expression length ${expression.length} exceeds limit $MAX_EXPRESSION_LENGTH",
            )
        }

        val parser = MathParser(expression)
        return try {
            val raw = parser.parse()
            if (!raw.isFinite()) {
                return ComputeResult(
                    ok = false,
                    error = "Result is not finite ($raw)",
                    operationsUsed = parser.operationsUsed,
                )
            }
            val normalized = if (raw == 0.0) 0.0 else raw
            ComputeResult(
                ok = true,
                value = normalized,
                formatted = formatNumber(normalized),
                operationsUsed = parser.operationsUsed,
            )
        } catch (e: SandboxException) {
            ComputeResult(
                ok = false,
                error = e.message ?: "Evaluation error",
                operationsUsed = parser.operationsUsed,
            )
        } catch (e: Throwable) {
            ComputeResult(
                ok = false,
                error = e.message ?: "Unexpected evaluation failure",
                operationsUsed = parser.operationsUsed,
            )
        }
    }

    /**
     * Deterministically filters [items] by optional price bounds and case-insensitive
     * keyword (matching `title` or `metadata`), sorts per [sortBy], and caps output
     * length to `limit.coerceIn(1, 200)`.
     */
    fun filterAndSortItems(
        items: List<StructuredItem>,
        minPrice: Double? = null,
        maxPrice: Double? = null,
        keyword: String? = null,
        sortBy: SortOrder = SortOrder.NONE,
        limit: Int = 20,
    ): List<StructuredItem> {
        val safeLimit = limit.coerceIn(MIN_LIMIT, MAX_LIMIT)
        if (items.isEmpty()) return emptyList()

        val normalizedKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        val hasMin = minPrice != null && minPrice.isFinite()
        val hasMax = maxPrice != null && maxPrice.isFinite()

        val filtered = ArrayList<StructuredItem>(items.size)
        for (item in items) {
            if (hasMin) {
                val p = item.price
                if (p == null || !p.isFinite() || p < minPrice!!) continue
            }
            if (hasMax) {
                val p = item.price
                if (p == null || !p.isFinite() || p > maxPrice!!) continue
            }
            if (normalizedKeyword != null) {
                val inTitle = item.title.lowercase(Locale.ROOT).contains(normalizedKeyword)
                val inMeta = item.metadata.lowercase(Locale.ROOT).contains(normalizedKeyword)
                if (!inTitle && !inMeta) continue
            }
            filtered.add(item)
        }

        val sorted: List<StructuredItem> = when (sortBy) {
            SortOrder.NONE -> filtered
            SortOrder.PRICE_ASC -> filtered.sortedWith(
                compareBy<StructuredItem>(
                    { it.price == null || !it.price.isFinite() },
                    { it.price ?: Double.POSITIVE_INFINITY },
                ),
            )
            SortOrder.PRICE_DESC -> filtered.sortedWith(
                compareBy<StructuredItem>(
                    { it.price == null || !it.price.isFinite() },
                    { -(it.price ?: Double.NEGATIVE_INFINITY) },
                ),
            )
            SortOrder.SCORE_DESC -> filtered.sortedWith(
                compareBy<StructuredItem>(
                    { it.score == null || !it.score.isFinite() },
                    { -(it.score ?: Double.NEGATIVE_INFINITY) },
                ),
            )
        }

        return if (sorted.size <= safeLimit) sorted else sorted.subList(0, safeLimit).toList()
    }

    /**
     * Safe linear-time O(n) scanner extracting numeric/price values (e.g. `299.50`,
     * `199.00`, `100.5`, `1,299.99`) from UI text without regex backtracking.
     * Returns at most `maxMatches` finite values.
     */
    fun extractNumbers(text: String, maxMatches: Int = 50): List<Double> {
        if (text.isEmpty() || maxMatches <= 0) return emptyList()

        val results = ArrayList<Double>(minOf(maxMatches, 16))
        val len = text.length
        var i = 0

        while (i < len && results.size < maxMatches) {
            val ch = text[i]
            val isLeadingMinus = ch == '-' &&
                i + 1 < len &&
                (text[i + 1].isDigit() || (text[i + 1] == '.' && i + 2 < len && text[i + 2].isDigit())) &&
                !isPartOfWordOrNumber(if (i > 0) text[i - 1] else null)

            val isLeadingDot = ch == '.' &&
                i + 1 < len &&
                text[i + 1].isDigit()

            if (!ch.isDigit() && !isLeadingMinus && !isLeadingDot) {
                i++
                continue
            }

            val token = StringBuilder(16)
            if (isLeadingMinus) {
                token.append('-')
                i++
            }

            var hasDigits = false
            var hasDot = false

            while (i < len) {
                val c = text[i]
                when {
                    c.isDigit() -> {
                        token.append(c)
                        hasDigits = true
                        i++
                    }
                    c == ',' && hasDigits && !hasDot && isThousandsSeparator(text, i) -> {
                        // Skip thousands separator (e.g. 1,299.50 -> 1299.50).
                        i++
                    }
                    c == '.' && !hasDot && i + 1 < len && text[i + 1].isDigit() -> {
                        token.append('.')
                        hasDot = true
                        i++
                    }
                    else -> break
                }
            }

            if (hasDigits) {
                val parsed = token.toString().toDoubleOrNull()
                if (parsed != null && parsed.isFinite()) {
                    results.add(if (parsed == 0.0) 0.0 else parsed)
                }
            }
        }

        return results
    }

    private fun isPartOfWordOrNumber(prev: Char?): Boolean =
        prev != null && (prev.isLetterOrDigit() || prev == '.')

    private fun isThousandsSeparator(text: String, commaIndex: Int): Boolean {
        if (commaIndex + 3 >= text.length) return false
        if (!text[commaIndex + 1].isDigit() ||
            !text[commaIndex + 2].isDigit() ||
            !text[commaIndex + 3].isDigit()
        ) {
            return false
        }
        val afterThree = commaIndex + 4
        return afterThree >= text.length || !text[afterThree].isDigit()
    }

    private fun formatNumber(value: Double): String {
        val v = if (value == 0.0) 0.0 else value
        if (abs(v) < MAX_FORMAT_INTEGER_MAGNITUDE && v == floor(v)) {
            return v.toLong().toString()
        }
        val raw = String.format(Locale.ROOT, "%.10f", v)
        val trimmed = raw.trimEnd('0').trimEnd('.')
        return if (trimmed == "-0" || trimmed.isEmpty()) "0" else trimmed
    }

    private class SandboxException(message: String) : RuntimeException(message)

    private class MathParser(private val input: String) {
        private var pos = 0
        private var depth = 0
        var operationsUsed = 0
            private set

        fun parse(): Double {
            val result = parseAddSub()
            skipWhitespace()
            if (pos < input.length) {
                throw SandboxException("Unexpected token '${input[pos]}' at index $pos")
            }
            return result
        }

        private fun parseAddSub(): Double {
            var left = parseMulDiv()
            while (true) {
                skipWhitespace()
                val op = peek()
                if (op != '+' && op != '-') break
                pos++
                val right = parseMulDiv()
                tickOp()
                left = ensureFinite(if (op == '+') left + right else left - right, "operator '$op'")
            }
            return left
        }

        private fun parseMulDiv(): Double {
            var left = parseUnary()
            while (true) {
                skipWhitespace()
                val op = peek()
                if (op != '*' && op != '/' && op != '%') break
                pos++
                val right = parseUnary()
                tickOp()
                left = when (op) {
                    '*' -> ensureFinite(left * right, "operator '*'")
                    '/' -> {
                        if (right == 0.0) throw SandboxException("Division by zero")
                        ensureFinite(left / right, "operator '/'")
                    }
                    '%' -> {
                        if (right == 0.0) throw SandboxException("Modulo by zero")
                        ensureFinite(left % right, "operator '%'")
                    }
                    else -> left
                }
            }
            return left
        }

        private fun parseUnary(): Double {
            skipWhitespace()
            val op = peek()
            if (op == '+' || op == '-') {
                enterDepth()
                return try {
                    pos++
                    val value = parseUnary()
                    tickOp()
                    val res = if (op == '-') -value else value
                    ensureFinite(res, "unary '$op'")
                } finally {
                    depth--
                }
            }
            return parsePower()
        }

        private fun parsePower(): Double {
            val base = parsePrimary()
            skipWhitespace()
            if (peek() == '^') {
                enterDepth()
                return try {
                    pos++
                    val exponent = parseUnary()
                    tickOp()
                    ensureFinite(base.pow(exponent), "operator '^'")
                } finally {
                    depth--
                }
            }
            return base
        }

        private fun parsePrimary(): Double {
            skipWhitespace()
            val ch = peek() ?: throw SandboxException("Unexpected end of expression at index $pos")

            return when {
                ch == '(' -> {
                    enterDepth()
                    try {
                        pos++
                        val value = parseAddSub()
                        skipWhitespace()
                        if (peek() != ')') {
                            throw SandboxException("Missing closing ')' at index $pos")
                        }
                        pos++
                        value
                    } finally {
                        depth--
                    }
                }
                ch.isDigit() || ch == '.' -> parseNumber()
                ch.isLetter() || ch == '_' -> parseFunctionCall()
                else -> throw SandboxException("Unexpected character '$ch' at index $pos")
            }
        }

        private fun parseNumber(): Double {
            val start = pos
            var hasDigits = false
            var hasDot = false

            while (pos < input.length) {
                val c = input[pos]
                when {
                    c.isDigit() -> {
                        hasDigits = true
                        pos++
                    }
                    c == '.' && !hasDot -> {
                        hasDot = true
                        pos++
                    }
                    else -> break
                }
            }

            if (!hasDigits) {
                throw SandboxException("Malformed number at index $start")
            }
            if (peek() == '.') {
                throw SandboxException("Multiple decimal points in number at index $start")
            }

            // Support simple decimal scientific notation (e.g. 1e3, 2.5e-2).
            val next = peek()
            if (next == 'e' || next == 'E') {
                val expStart = pos
                pos++
                val sign = peek()
                if (sign == '+' || sign == '-') pos++
                var expDigits = false
                while (pos < input.length && input[pos].isDigit()) {
                    expDigits = true
                    pos++
                }
                if (!expDigits) {
                    throw SandboxException("Malformed exponent at index $expStart")
                }
            }

            val raw = input.substring(start, pos)
            val value = raw.toDoubleOrNull()
                ?: throw SandboxException("Invalid number '$raw' at index $start")
            tickOp()
            return ensureFinite(value, "literal '$raw'")
        }

        private fun parseFunctionCall(): Double {
            val start = pos
            while (pos < input.length && (input[pos].isLetterOrDigit() || input[pos] == '_')) {
                pos++
            }
            val name = input.substring(start, pos).lowercase(Locale.ROOT)
            skipWhitespace()
            if (peek() != '(') {
                throw SandboxException("Unknown identifier '$name'")
            }

            enterDepth()
            return try {
                pos++ // consume '('
                val args = ArrayList<Double>()
                skipWhitespace()
                if (peek() == ')') {
                    throw SandboxException("Function '$name' requires at least one argument")
                }
                while (true) {
                    args.add(parseAddSub())
                    skipWhitespace()
                    when (peek()) {
                        ',' -> {
                            pos++
                        }
                        ')' -> {
                            pos++
                            break
                        }
                        else -> throw SandboxException("Expected ',' or ')' in call to '$name' at index $pos")
                    }
                }
                evalFunction(name, args)
            } finally {
                depth--
            }
        }

        private fun evalFunction(name: String, args: List<Double>): Double {
            tickOp()
            val value = when (name) {
                "abs" -> {
                    requireArgCount(name, args, 1)
                    abs(args[0])
                }
                "round" -> {
                    requireArgCount(name, args, 1)
                    round(args[0])
                }
                "floor" -> {
                    requireArgCount(name, args, 1)
                    floor(args[0])
                }
                "ceil" -> {
                    requireArgCount(name, args, 1)
                    ceil(args[0])
                }
                "sqrt" -> {
                    requireArgCount(name, args, 1)
                    if (args[0] < 0.0) throw SandboxException("sqrt of negative number")
                    sqrt(args[0])
                }
                "min" -> {
                    var best = args[0]
                    for (i in 1 until args.size) {
                        if (args[i] < best) best = args[i]
                    }
                    best
                }
                "max" -> {
                    var best = args[0]
                    for (i in 1 until args.size) {
                        if (args[i] > best) best = args[i]
                    }
                    best
                }
                "sum" -> {
                    var total = 0.0
                    for (arg in args) {
                        total += arg
                        ensureFinite(total, "function 'sum'")
                    }
                    total
                }
                "avg" -> {
                    var total = 0.0
                    for (arg in args) {
                        total += arg
                        ensureFinite(total, "function 'avg'")
                    }
                    total / args.size
                }
                else -> throw SandboxException("Unknown function '$name'")
            }
            return ensureFinite(value, "function '$name'")
        }

        private fun requireArgCount(name: String, args: List<Double>, expected: Int) {
            if (args.size != expected) {
                throw SandboxException("Function '$name' expects $expected argument(s), got ${args.size}")
            }
        }

        private fun ensureFinite(value: Double, context: String): Double {
            if (!value.isFinite()) {
                throw SandboxException("Non-finite value ($value) from $context")
            }
            return value
        }

        private fun enterDepth() {
            depth++
            if (depth > MAX_AST_DEPTH) {
                throw SandboxException("AST depth exceeds limit $MAX_AST_DEPTH")
            }
        }

        private fun tickOp() {
            operationsUsed++
            if (operationsUsed > MAX_OPERATIONS) {
                throw SandboxException("Operation budget exceeds limit $MAX_OPERATIONS")
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) {
                pos++
            }
        }

        private fun peek(): Char? = if (pos < input.length) input[pos] else null
    }
}
