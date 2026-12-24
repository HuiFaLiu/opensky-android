package app.opensky.core

import org.json.JSONObject

enum class FactKind { PREFERENCE, FACT, CONSTRAINT, ALIAS }

enum class MemorySource(val trustLevel: Int) {
    UNTRUSTED_SCREEN(0),
    INFERRED_HABIT(1),
    USER_CORRECTION(2),
    USER_EXPLICIT(3)
}

data class MemoryFact(
    val id: String,
    val subject: String = "user",
    val predicate: String,
    val objectValue: String,
    val kind: FactKind = FactKind.PREFERENCE,
    val source: MemorySource = MemorySource.USER_EXPLICIT,
    val confidence: Float = 1.0f,
    val validFromMs: Long,
    val validToMs: Long? = null,
    val supersededById: String? = null,
    val pinned: Boolean = false,
    val usageCount: Int = 0,
    val lastUsedAtMs: Long = validFromMs,
    val rawSnippet: String = ""
) {
    fun isActive(): Boolean = validToMs == null && supersededById == null

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("subject", subject)
        put("predicate", predicate)
        put("objectValue", objectValue)
        put("kind", kind.name)
        put("source", source.name)
        put("confidence", confidence.toDouble())
        put("validFromMs", validFromMs)
        put("validToMs", validToMs ?: JSONObject.NULL)
        put("supersededById", supersededById ?: JSONObject.NULL)
        put("pinned", pinned)
        put("usageCount", usageCount)
        put("lastUsedAtMs", lastUsedAtMs)
        put("rawSnippet", rawSnippet)
    }

    companion object {
        fun fromJson(obj: JSONObject): MemoryFact {
            val kindName = obj.optString("kind", FactKind.PREFERENCE.name)
            val kind = FactKind.values().firstOrNull { it.name == kindName } ?: FactKind.PREFERENCE
            val sourceName = obj.optString("source", MemorySource.USER_EXPLICIT.name)
            val source = MemorySource.values().firstOrNull { it.name == sourceName } ?: MemorySource.USER_EXPLICIT
            val validFromMs = obj.getLong("validFromMs")
            val validToMs = if (obj.isNull("validToMs")) null else obj.optLong("validToMs")
            val supersededById = if (obj.isNull("supersededById")) {
                null
            } else {
                obj.optString("supersededById").takeIf { it.isNotEmpty() }
            }
            return MemoryFact(
                id = obj.getString("id"),
                subject = obj.optString("subject", "user"),
                predicate = obj.getString("predicate"),
                objectValue = obj.getString("objectValue"),
                kind = kind,
                source = source,
                confidence = obj.optDouble("confidence", 1.0).toFloat(),
                validFromMs = validFromMs,
                validToMs = validToMs,
                supersededById = supersededById,
                pinned = obj.optBoolean("pinned", false),
                usageCount = obj.optInt("usageCount", 0),
                lastUsedAtMs = obj.optLong("lastUsedAtMs", validFromMs),
                rawSnippet = obj.optString("rawSnippet", "")
            )
        }
    }
}
