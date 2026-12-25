package app.opensky.core

enum class ReplayRoute {
    ROUTE_A_EXACT,
    ROUTE_B_PARAM_SUBSTITUTED,
    ROUTE_C_CLOUD_FALLBACK
}

data class ReplayControlFingerprint(
    val text: String,
    val role: String,
    val packageName: String
)

data class TransitionEdge(
    val packageName: String,
    val normalizedGoalTemplate: String,
    val structuralUiSignature: String,
    val actionTemplate: ActionStep,
    val targetControlFingerprint: ReplayControlFingerprint? = null,
    val expectedNextSignature: String? = null,
    val parameterPlaceholder: String? = null,
    val hitCount: Int = 1,
    val lastUsedEpochMs: Long = 0L
)

data class ReplayLookupResult(
    val route: ReplayRoute,
    val resolvedStep: ActionStep?,
    val matchedEdge: TransitionEdge?,
    val reason: String
)

object GoalTemplateNormalizer {
    const val PARAM_TOKEN = "{PARAM}"

    private val whitespaceRegex = Regex("\\s+")

    private val searchPattern = Regex(
        pattern = """(.*?(?:搜索|查找|搜一下|搜|search\s+for|search)\s*)([^\s，,。；;]{1,32})(.*)$""",
        option = RegexOption.IGNORE_CASE
    )

    private val navigationPattern = Regex(
        pattern = """(.*?(?:导航去|导航到|去往|navigate\s+to)\s*)([^\s，,。；;]{1,32})(.*)$""",
        option = RegexOption.IGNORE_CASE
    )

    data class NormalizedGoal(
        val template: String,
        val parameter: String?
    )

    fun normalize(goal: String): NormalizedGoal {
        val trimmed = goal.trim().replace(whitespaceRegex, " ")
        if (trimmed.isEmpty()) {
            return NormalizedGoal(template = "", parameter = null)
        }

        val match = searchPattern.matchEntire(trimmed) ?: navigationPattern.matchEntire(trimmed)
        if (match != null) {
            val prefix = match.groupValues[1]
            val param = match.groupValues[2]
            val suffix = match.groupValues[3]
            return NormalizedGoal(
                template = "${prefix}${PARAM_TOKEN}${suffix}",
                parameter = param
            )
        }

        return NormalizedGoal(template = trimmed, parameter = null)
    }
}

class TransitionReplayCache(
    val maxEntries: Int = 256,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, TransitionEdge>(64, 0.75f, true)

    private fun buildKey(
        packageName: String,
        normalizedGoalTemplate: String,
        structuralUiSignature: String
    ): String = "${packageName.lowercase()}|${normalizedGoalTemplate}|${structuralUiSignature}"

    private fun evictIfNeededLocked() {
        val limit = maxEntries.coerceAtLeast(0)
        while (entries.size > limit) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    fun recordTransition(edge: TransitionEdge): Boolean {
        if (edge.packageName.isBlank() ||
            edge.normalizedGoalTemplate.isBlank() ||
            edge.structuralUiSignature.isBlank()
        ) {
            return false
        }

        val key = buildKey(edge.packageName, edge.normalizedGoalTemplate, edge.structuralUiSignature)
        val now = clock()
        synchronized(lock) {
            val existing = entries[key]
            val updated = edge.copy(
                hitCount = (existing?.hitCount ?: 0) + 1,
                lastUsedEpochMs = now
            )
            entries[key] = updated
            evictIfNeededLocked()
        }
        return true
    }

    fun lookup(
        packageName: String,
        goal: String,
        structuralUiSignature: String
    ): ReplayLookupResult {
        if (packageName.isBlank() || goal.isBlank() || structuralUiSignature.isBlank()) {
            return ReplayLookupResult(
                route = ReplayRoute.ROUTE_C_CLOUD_FALLBACK,
                resolvedStep = null,
                matchedEdge = null,
                reason = "blank_lookup_input"
            )
        }

        val pkg = packageName.lowercase()
        val trimmedGoal = goal.trim()
        val exactKey = "${pkg}|${trimmedGoal}|${structuralUiSignature}"

        synchronized(lock) {
            val exactEdge = entries[exactKey]
            if (exactEdge != null &&
                exactEdge.parameterPlaceholder == null &&
                exactEdge.actionTemplate.text?.contains(GoalTemplateNormalizer.PARAM_TOKEN) != true
            ) {
                val updated = exactEdge.copy(
                    hitCount = exactEdge.hitCount + 1,
                    lastUsedEpochMs = clock()
                )
                entries[exactKey] = updated
                return ReplayLookupResult(
                    route = ReplayRoute.ROUTE_A_EXACT,
                    resolvedStep = updated.actionTemplate,
                    matchedEdge = updated,
                    reason = "exact_structural_match"
                )
            }

            val norm = GoalTemplateNormalizer.normalize(goal)
            val templateKey = "${pkg}|${norm.template}|${structuralUiSignature}"
            val templateEdge = entries[templateKey]
            if (templateEdge != null) {
                val templateText = templateEdge.actionTemplate.text
                if (templateText?.contains(GoalTemplateNormalizer.PARAM_TOKEN) == true) {
                    val param = norm.parameter
                    val safeToSubstitute =
                        templateEdge.actionTemplate.action == MobileAction.TYPE &&
                            !templateEdge.actionTemplate.submit &&
                            !param.isNullOrBlank()
                    if (safeToSubstitute) {
                        val substitutedStep = templateEdge.actionTemplate.copy(
                            text = templateText.replace(GoalTemplateNormalizer.PARAM_TOKEN, param!!)
                        )
                        val updated = templateEdge.copy(
                            hitCount = templateEdge.hitCount + 1,
                            lastUsedEpochMs = clock()
                        )
                        entries[templateKey] = updated
                        return ReplayLookupResult(
                            route = ReplayRoute.ROUTE_B_PARAM_SUBSTITUTED,
                            resolvedStep = substitutedStep,
                            matchedEdge = updated,
                            reason = "template_param_substituted"
                        )
                    }
                } else {
                    val updated = templateEdge.copy(
                        hitCount = templateEdge.hitCount + 1,
                        lastUsedEpochMs = clock()
                    )
                    entries[templateKey] = updated
                    return ReplayLookupResult(
                        route = ReplayRoute.ROUTE_A_EXACT,
                        resolvedStep = updated.actionTemplate,
                        matchedEdge = updated,
                        reason = "template_exact_step_match"
                    )
                }
            }
        }

        return ReplayLookupResult(
            route = ReplayRoute.ROUTE_C_CLOUD_FALLBACK,
            resolvedStep = null,
            matchedEdge = null,
            reason = "cache_miss"
        )
    }

    fun invalidate(
        packageName: String,
        normalizedGoalTemplate: String,
        structuralUiSignature: String
    ): Boolean {
        val key = buildKey(packageName, normalizedGoalTemplate, structuralUiSignature)
        synchronized(lock) {
            return entries.remove(key) != null
        }
    }

    fun invalidateEdge(edge: TransitionEdge): Boolean =
        invalidate(edge.packageName, edge.normalizedGoalTemplate, edge.structuralUiSignature)

    fun snapshot(): List<TransitionEdge> = synchronized(lock) {
        entries.values.toList()
    }

    fun restore(edges: List<TransitionEdge>) {
        synchronized(lock) {
            entries.clear()
            for (edge in edges) {
                if (edge.packageName.isBlank() ||
                    edge.normalizedGoalTemplate.isBlank() ||
                    edge.structuralUiSignature.isBlank()
                ) {
                    continue
                }
                val key = buildKey(edge.packageName, edge.normalizedGoalTemplate, edge.structuralUiSignature)
                entries[key] = edge
            }
            evictIfNeededLocked()
        }
    }

    fun size(): Int = synchronized(lock) {
        entries.size
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }
}
