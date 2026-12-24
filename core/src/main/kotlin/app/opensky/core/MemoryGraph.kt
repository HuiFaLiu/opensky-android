package app.opensky.core

import org.json.JSONArray
import java.util.UUID

data class UpsertOutcome(
    val accepted: Boolean,
    val fact: MemoryFact?,
    val supersededFactId: String? = null,
    val reason: String
)

/**
 * Bi-temporal personal memory graph supporting trust-gated updates,
 * superseding history chains, true cascading deletion, JSON persistence,
 * and PII-redacted Markdown export.
 */
class MemoryGraph {

    private val lock = Any()
    private val facts = LinkedHashMap<String, MemoryFact>()

    private fun normalizedKey(subject: String, predicate: String): Pair<String, String> {
        return subject.trim().lowercase() to predicate.trim().lowercase()
    }

    fun upsert(
        subject: String = "user",
        predicate: String,
        objectValue: String,
        kind: FactKind = FactKind.PREFERENCE,
        source: MemorySource = MemorySource.USER_EXPLICIT,
        confidence: Float = 1.0f,
        nowMs: Long = System.currentTimeMillis(),
        pinned: Boolean = false,
        rawSnippet: String = ""
    ): UpsertOutcome {
        synchronized(lock) {
            if (source == MemorySource.UNTRUSTED_SCREEN) {
                return UpsertOutcome(
                    accepted = false,
                    fact = null,
                    supersededFactId = null,
                    reason = "untrusted_screen_rejected"
                )
            }

            val cleanSubject = subject.trim().ifEmpty { "user" }
            val cleanPredicate = predicate.trim()
            val cleanObject = objectValue.trim()
            val key = normalizedKey(cleanSubject, cleanPredicate)

            val existing = facts.values.firstOrNull {
                it.isActive() && normalizedKey(it.subject, it.predicate) == key
            }

            if (existing != null) {
                if (existing.objectValue.trim() == cleanObject) {
                    val upgradedSource = if (source.trustLevel > existing.source.trustLevel) {
                        source
                    } else {
                        existing.source
                    }
                    val upgradedConfidence = if (source.trustLevel > existing.source.trustLevel) {
                        confidence
                    } else {
                        maxOf(existing.confidence, confidence)
                    }
                    val refreshed = existing.copy(
                        source = upgradedSource,
                        confidence = upgradedConfidence,
                        lastUsedAtMs = maxOf(existing.lastUsedAtMs, nowMs),
                        usageCount = existing.usageCount + 1,
                        pinned = existing.pinned || pinned,
                        rawSnippet = rawSnippet.ifBlank { existing.rawSnippet }
                    )
                    facts[existing.id] = refreshed
                    return UpsertOutcome(
                        accepted = true,
                        fact = refreshed,
                        supersededFactId = null,
                        reason = "refreshed_duplicate"
                    )
                }

                if (source.trustLevel < existing.source.trustLevel) {
                    return UpsertOutcome(
                        accepted = false,
                        fact = existing,
                        supersededFactId = null,
                        reason = "lower_trust_cannot_overwrite"
                    )
                }

                val newId = UUID.randomUUID().toString()
                val superseded = existing.copy(
                    validToMs = nowMs,
                    supersededById = newId
                )
                facts[existing.id] = superseded

                val newFact = MemoryFact(
                    id = newId,
                    subject = cleanSubject,
                    predicate = cleanPredicate,
                    objectValue = cleanObject,
                    kind = kind,
                    source = source,
                    confidence = confidence,
                    validFromMs = nowMs,
                    validToMs = null,
                    supersededById = null,
                    lastUsedAtMs = nowMs,
                    usageCount = 1,
                    pinned = pinned,
                    rawSnippet = rawSnippet
                )
                facts[newId] = newFact
                return UpsertOutcome(
                    accepted = true,
                    fact = newFact,
                    supersededFactId = existing.id,
                    reason = "superseded_previous"
                )
            }

            val newId = UUID.randomUUID().toString()
            val newFact = MemoryFact(
                id = newId,
                subject = cleanSubject,
                predicate = cleanPredicate,
                objectValue = cleanObject,
                kind = kind,
                source = source,
                confidence = confidence,
                validFromMs = nowMs,
                validToMs = null,
                supersededById = null,
                lastUsedAtMs = nowMs,
                usageCount = 1,
                pinned = pinned,
                rawSnippet = rawSnippet
            )
            facts[newId] = newFact
            return UpsertOutcome(
                accepted = true,
                fact = newFact,
                supersededFactId = null,
                reason = "inserted"
            )
        }
    }

    fun activeFacts(): List<MemoryFact> {
        synchronized(lock) {
            return facts.values.filter { it.isActive() }
        }
    }

    fun allFacts(): List<MemoryFact> {
        synchronized(lock) {
            return facts.values.toList()
        }
    }

    fun activeFactFor(subject: String = "user", predicate: String): MemoryFact? {
        synchronized(lock) {
            val key = normalizedKey(subject, predicate)
            return facts.values.firstOrNull {
                it.isActive() && normalizedKey(it.subject, it.predicate) == key
            }
        }
    }

    /**
     * Removes the target fact, its entire supersededById ancestor/descendant chain,
     * and any facts sharing the exact normalized (subject, predicate) history chain.
     */
    fun forgetFactAndHistory(factId: String): Int {
        synchronized(lock) {
            val target = facts[factId] ?: return 0

            val toDelete = linkedSetOf<String>()
            val queue = ArrayDeque<String>()
            val keysToDelete = linkedSetOf<Pair<String, String>>()

            toDelete.add(target.id)
            queue.add(target.id)
            keysToDelete.add(normalizedKey(target.subject, target.predicate))

            while (queue.isNotEmpty()) {
                val currentId = queue.removeFirst()
                val current = facts[currentId] ?: continue
                keysToDelete.add(normalizedKey(current.subject, current.predicate))

                val nextId = current.supersededById
                if (nextId != null && nextId in facts && toDelete.add(nextId)) {
                    queue.add(nextId)
                }

                for (candidate in facts.values) {
                    if (candidate.id in toDelete) continue
                    val sharesChainLink = candidate.supersededById == currentId
                    val sharesKey = normalizedKey(candidate.subject, candidate.predicate) in keysToDelete
                    if (sharesChainLink || sharesKey) {
                        toDelete.add(candidate.id)
                        queue.add(candidate.id)
                    }
                }
            }

            var removed = 0
            for (id in toDelete) {
                if (facts.remove(id) != null) {
                    removed++
                }
            }
            return removed
        }
    }

    fun setPinned(factId: String, pinned: Boolean): Boolean {
        synchronized(lock) {
            val existing = facts[factId] ?: return false
            facts[factId] = existing.copy(pinned = pinned)
            return true
        }
    }

    fun touchUsage(factId: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val existing = facts[factId] ?: return
            facts[factId] = existing.copy(
                lastUsedAtMs = maxOf(existing.lastUsedAtMs, nowMs),
                usageCount = existing.usageCount + 1
            )
        }
    }

    fun clearAll() {
        synchronized(lock) {
            facts.clear()
        }
    }

    fun toJsonString(): String {
        synchronized(lock) {
            val array = JSONArray()
            for (fact in facts.values) {
                array.put(fact.toJson())
            }
            return array.toString()
        }
    }

    fun loadFromJsonString(json: String) {
        synchronized(lock) {
            facts.clear()
            if (json.isBlank()) return
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val fact = MemoryFact.fromJson(obj)
                facts[fact.id] = fact
            }
        }
    }

    fun exportMarkdown(): String {
        synchronized(lock) {
            val active = facts.values.filter { it.isActive() }
            val sections = listOf(
                FactKind.PREFERENCE to "偏好",
                FactKind.FACT to "事实",
                FactKind.CONSTRAINT to "约束",
                FactKind.ALIAS to "别名"
            )

            val sb = StringBuilder()
            sb.appendLine("# Memory Graph")
            for ((kind, label) in sections) {
                val group = active.filter { it.kind == kind }
                sb.appendLine()
                sb.appendLine("## $label")
                if (group.isEmpty()) {
                    sb.appendLine("- (无)")
                } else {
                    for (fact in group) {
                        val safeSubject = PiiScrubber.redactForLog(fact.subject)
                        val safePredicate = PiiScrubber.redactForLog(fact.predicate)
                        val safeValue = PiiScrubber.redactForLog(fact.objectValue)
                        val pinTag = if (fact.pinned) " [pinned]" else ""
                        sb.appendLine("- [$safeSubject] $safePredicate: $safeValue$pinTag")
                    }
                }
            }
            return sb.toString().trimEnd()
        }
    }
}
