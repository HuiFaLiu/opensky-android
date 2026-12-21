package app.opensky.core

/**
 * Incremental JSON step extractor for streaming SSE `tool_calls` deltas.
 *
 * Parses the `"steps":[ {...}, {...} ]` array on the fly as delta chunks arrive,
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

    /**
     * Feeds a new SSE tool-arguments delta chunk and returns any newly completed
     * step JSON objects (raw `{...}` strings) finished in this chunk.
     */
    fun feedDelta(delta: String): List<String> {
        if (delta.isEmpty() || arrayEnded) return emptyList()
        buffer.append(delta)
        val completed = mutableListOf<String>()

        if (!foundStepsArray) {
            val idx = buffer.indexOf("\"steps\"")
            if (idx < 0) return emptyList()
            val bracket = buffer.indexOf("[", idx + 7)
            if (bracket < 0) return emptyList()
            foundStepsArray = true
            scanPos = bracket + 1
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
    }
}
