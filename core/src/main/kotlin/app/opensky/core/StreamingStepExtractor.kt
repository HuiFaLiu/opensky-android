package app.opensky.core

/**
 * Hardened incremental JSON step extractor for streaming SSE `tool_calls` and text deltas
 * (Qwen3/3.8-flash, DeepSeek-V3/V4.1, and generic OpenAI-compatible streams).
 *
 * Key hardening guarantees:
 * 1. Ignores `<think>...</think>` reasoning blocks (even split across 1-char deltas) so unmatched
 *    quotes or example `{"steps":[...]}` inside reasoning never hijack extraction.
 * 2. Tracks JSON key-vs-value position at root object depth (`expectingKey`) and decodes `\uXXXX`
 *    escapes in key names (e.g., `"\u0073teps"`).
 * 3. Sanitizes raw unescaped control characters (`\n`, `\r`, `\t`) inside JSON string values when
 *    emitting step objects so downstream `JSONObject(stepJson)` never silently drops them.
 * 4. Enforces a hard buffer cap (`MAX_BUFFER_CHARS = 131_072`) with `truncated = true` on overflow.
 */
class StreamingStepExtractor {
    companion object {
        const val MAX_BUFFER_CHARS = 131_072
        private const val OPEN_THINK = "<think>"
        private const val CLOSE_THINK = "</think>"
    }

    private val buffer = StringBuilder()
    private var scanPos = 0
    private var foundStepsArray = false
    private var arrayEnded = false
    private var inString = false
    private var escaped = false
    private var objectDepth = 0
    private var currentObjStart = -1

    // Top-level "steps" key tracking (strictly key position at brace depth 1)
    private var keySearchPos = 0
    private var keyInString = false
    private var keyEscaped = false
    private var keyDepth = 0
    private var keyStart = -1
    private var expectingKey = false
    private var expectingKeyValueColon = false
    private var expectingStepsArrayBracket = false

    // Streaming `<think>...</think>` filter state (active before JSON steps array starts)
    private var inThinkBlock = false
    private val thinkTail = StringBuilder()

    var truncated: Boolean = false
        private set

    fun feedDelta(delta: String): List<String> {
        if (delta.isEmpty() || arrayEnded || truncated) return emptyList()

        val filtered = if (!foundStepsArray) filterThinkBlocks(delta) else delta
        if (filtered.isEmpty()) return emptyList()

        if (buffer.length + filtered.length > MAX_BUFFER_CHARS) {
            truncated = true
            return emptyList()
        }
        buffer.append(filtered)
        val completed = mutableListOf<String>()

        if (!foundStepsArray) {
            while (keySearchPos < buffer.length && !foundStepsArray) {
                val ch = buffer[keySearchPos]
                if (keyInString) {
                    if (keyEscaped) {
                        keyEscaped = false
                    } else if (ch == '\\') {
                        keyEscaped = true
                    } else if (ch == '"') {
                        keyInString = false
                        if (keyDepth == 1 && expectingKey && keyStart >= 0) {
                            val rawKey = buffer.substring(keyStart, keySearchPos)
                            val decodedKey = decodeJsonKeyEscapes(rawKey)
                            expectingKeyValueColon = (decodedKey == "steps")
                            expectingKey = false
                        }
                        keyStart = -1
                    }
                } else {
                    when {
                        expectingStepsArrayBracket -> {
                            when {
                                ch.isWhitespace() -> Unit
                                ch == '[' -> {
                                    foundStepsArray = true
                                    scanPos = keySearchPos + 1
                                }
                                else -> {
                                    expectingStepsArrayBracket = false
                                    handleKeySearchToken(ch)
                                }
                            }
                        }
                        expectingKeyValueColon -> {
                            when {
                                ch.isWhitespace() -> Unit
                                ch == ':' -> {
                                    expectingKeyValueColon = false
                                    expectingStepsArrayBracket = true
                                }
                                else -> {
                                    expectingKeyValueColon = false
                                    handleKeySearchToken(ch)
                                }
                            }
                        }
                        else -> handleKeySearchToken(ch)
                    }
                }
                keySearchPos++
            }
            // Compact scanned preamble safely if we haven't found `"steps"` yet and aren't inside a key string
            if (!foundStepsArray && !keyInString && keyDepth == 0 && keySearchPos > 4096) {
                buffer.delete(0, keySearchPos)
                keySearchPos = 0
            }
            if (!foundStepsArray) return emptyList()
        }

        while (scanPos < buffer.length && !arrayEnded) {
            val ch = buffer[scanPos]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> {
                        if (objectDepth == 0) currentObjStart = scanPos
                        objectDepth++
                    }
                    '}' -> {
                        if (objectDepth > 0) {
                            objectDepth--
                            if (objectDepth == 0 && currentObjStart >= 0) {
                                val rawStep = buffer.substring(currentObjStart, scanPos + 1)
                                completed.add(sanitizeJsonStringControlChars(rawStep))
                                currentObjStart = -1
                            }
                        }
                    }
                    ']' -> {
                        if (objectDepth == 0) {
                            arrayEnded = true
                        }
                    }
                }
            }
            scanPos++
        }
        if (foundStepsArray && objectDepth == 0 && scanPos > 4096) {
            buffer.delete(0, scanPos)
            scanPos = 0
        }
        return completed
    }

    private fun handleKeySearchToken(ch: Char) {
        when (ch) {
            '{' -> {
                keyDepth++
                if (keyDepth == 1) expectingKey = true
            }
            '}' -> {
                if (keyDepth > 0) keyDepth--
                if (keyDepth == 0) expectingKey = false
            }
            ',' -> {
                if (keyDepth == 1) expectingKey = true
            }
            ':' -> {
                if (keyDepth == 1) expectingKey = false
            }
            '"' -> {
                if (keyDepth > 0) {
                    keyInString = true
                    keyStart = keySearchPos + 1
                }
            }
        }
    }

    /**
     * Filters `<think>...</think>` blocks across arbitrary chunk boundaries (including 1-char deltas)
     * while holding back only the minimum suffix that could be a partial `<think>` or `</think>` tag.
     */
    private fun filterThinkBlocks(delta: String): String {
        thinkTail.append(delta)
        val out = StringBuilder()
        var idx = 0
        val src = thinkTail.toString()
        while (idx < src.length) {
            if (inThinkBlock) {
                val closeIdx = src.indexOf(CLOSE_THINK, idx, ignoreCase = true)
                if (closeIdx >= 0) {
                    inThinkBlock = false
                    idx = closeIdx + CLOSE_THINK.length
                } else {
                    // Keep only up to CLOSE_THINK.length - 1 trailing chars in case `</think>` is split
                    val keepFrom = maxOf(idx, src.length - (CLOSE_THINK.length - 1))
                    thinkTail.setLength(0)
                    thinkTail.append(src, keepFrom, src.length)
                    return out.toString()
                }
            } else {
                val openIdx = if (keyDepth == 0) src.indexOf(OPEN_THINK, idx, ignoreCase = true) else -1
                if (openIdx >= 0 && src.indexOf('{', idx).let { brace -> brace < 0 || openIdx < brace }) {
                    out.append(src, idx, openIdx)
                    inThinkBlock = true
                    idx = openIdx + OPEN_THINK.length
                } else {
                    // Check if the tail could be a prefix of `<think>`
                    val partialLen = longestTagPrefixAtEnd(src, idx, OPEN_THINK)
                    val flushEnd = src.length - partialLen
                    if (flushEnd > idx) {
                        out.append(src, idx, flushEnd)
                    }
                    thinkTail.setLength(0)
                    if (partialLen > 0) {
                        thinkTail.append(src, flushEnd, src.length)
                    }
                    return out.toString()
                }
            }
        }
        thinkTail.setLength(0)
        return out.toString()
    }

    private fun longestTagPrefixAtEnd(src: String, startIdx: Int, tag: String): Int {
        val avail = src.length - startIdx
        val maxCheck = minOf(avail, tag.length - 1)
        for (len in maxCheck downTo 1) {
            if (src.regionMatches(src.length - len, tag, 0, len, ignoreCase = true)) {
                return len
            }
        }
        return 0
    }

    private fun decodeJsonKeyEscapes(raw: String): String {
        if (!raw.contains('\\')) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                if (next == 'u' && i + 5 < raw.length) {
                    val hex = raw.substring(i + 2, i + 6)
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 6
                        continue
                    }
                }
                sb.append(next)
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun sanitizeJsonStringControlChars(rawJson: String): String {
        var needsSanitize = false
        for (c in rawJson) {
            if (c.code < 0x20) {
                needsSanitize = true
                break
            }
        }
        if (!needsSanitize) return rawJson
        val sb = StringBuilder(rawJson.length + 8)
        var str = false
        var esc = false
        for (c in rawJson) {
            if (str) {
                if (esc) {
                    sb.append(c)
                    esc = false
                } else if (c == '\\') {
                    sb.append(c)
                    esc = true
                } else if (c == '"') {
                    sb.append(c)
                    str = false
                } else if (c == '\n') {
                    sb.append("\\n")
                } else if (c == '\r') {
                    sb.append("\\r")
                } else if (c == '\t') {
                    sb.append("\\t")
                } else if (c.code < 0x20) {
                    sb.append(String.format("\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            } else {
                if (c == '"') str = true
                sb.append(c)
            }
        }
        return sb.toString()
    }

    fun reset() {
        buffer.setLength(0)
        scanPos = 0
        foundStepsArray = false
        arrayEnded = false
        inString = false
        escaped = false
        objectDepth = 0
        currentObjStart = -1
        keySearchPos = 0
        keyInString = false
        keyEscaped = false
        keyDepth = 0
        keyStart = -1
        expectingKey = false
        expectingKeyValueColon = false
        expectingStepsArrayBracket = false
        inThinkBlock = false
        thinkTail.setLength(0)
        truncated = false
    }
}
