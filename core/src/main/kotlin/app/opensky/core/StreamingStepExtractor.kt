package app.opensky.core

/**
 * Incremental JSON step extractor for streaming SSE `tool_calls` deltas.
 *
 * Parses the top-level `"steps":[ {...}, {...} ]` array on the fly as delta chunks arrive,
 * yielding each completed JSON object string the millisecond its closing `}` arrives—
 * without waiting for the entire VLM SSE stream to finish.
 */
class StreamingStepExtractor {
    private val buffer = StringBuilder()
    private var scanPos = 0
    private var foundStepsArray = false
    private var arrayEnded = false
    private var inString = false
    private var escaped = false
    private var objectDepth = 0
    private var currentObjStart = -1

    // Top-level "steps" key tracking (ignores "steps" inside string values or nested objects)
    private var keySearchPos = 0
    private var keyInString = false
    private var keyEscaped = false
    private var keyDepth = 0
    private var keyStart = -1
    private var expectingKeyValueColon = false
    private var expectingStepsArrayBracket = false

    fun feedDelta(delta: String): List<String> {
        if (delta.isEmpty() || arrayEnded) return emptyList()
        buffer.append(delta)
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
                        if (keyDepth == 1 && keyStart >= 0) {
                            val keyName = buffer.substring(keyStart, keySearchPos)
                            expectingKeyValueColon = (keyName == "steps")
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
                                    when (ch) {
                                        '{' -> keyDepth++
                                        '}' -> if (keyDepth > 0) keyDepth--
                                        '"' -> {
                                            keyInString = true
                                            keyStart = keySearchPos + 1
                                        }
                                    }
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
                                    when (ch) {
                                        '{' -> keyDepth++
                                        '}' -> if (keyDepth > 0) keyDepth--
                                        '"' -> {
                                            keyInString = true
                                            keyStart = keySearchPos + 1
                                        }
                                    }
                                }
                            }
                        }
                        ch == '"' -> {
                            keyInString = true
                            keyStart = keySearchPos + 1
                        }
                        ch == '{' -> keyDepth++
                        ch == '}' -> if (keyDepth > 0) keyDepth--
                    }
                }
                keySearchPos++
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
                                completed.add(buffer.substring(currentObjStart, scanPos + 1))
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
        expectingKeyValueColon = false
        expectingStepsArrayBracket = false
    }
}
