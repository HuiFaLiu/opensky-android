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

    private val compoundMarkers = listOf(
        "并",
        "并且",
        "然后",
        "再",
        "接着",
        "顺便",
        "以及",
        "之后",
        "按价格",
        "按销量",
        "排序",
        "筛选",
        "点赞",
        "收藏",
        "评论",
        "转发",
        "发送",
        "购买",
        "下单",
        "支付",
        "截图",
        "and then",
        "then ",
        "sort by",
        "filter by"
    )

    data class NormalizedGoal(
        val template: String,
        val parameter: String?
    )

    fun isCompoundGoal(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return compoundMarkers.any { marker -> lower.contains(marker) }
    }

    fun normalize(goal: String): NormalizedGoal {
        val trimmed = goal.trim().replace(whitespaceRegex, " ")
        if (trimmed.isEmpty()) {
            return NormalizedGoal(template = "", parameter = null)
        }

        if (isCompoundGoal(trimmed)) {
            return NormalizedGoal(template = trimmed, parameter = null)
        }

        val match = searchPattern.matchEntire(trimmed) ?: navigationPattern.matchEntire(trimmed)
        if (match != null) {
            val prefix = match.groupValues[1]
            val param = match.groupValues[2]
            val suffix = match.groupValues[3]
            if (isCompoundGoal(param) || isCompoundGoal(suffix)) {
                return NormalizedGoal(template = trimmed, parameter = null)
            }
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
    private val consecutiveMismatchCounts = HashMap<String, Int>()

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
            val removedKey = iterator.next().key
            iterator.remove()
            consecutiveMismatchCounts.remove(removedKey)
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
            consecutiveMismatchCounts.remove(key)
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

    /**
     * Verifies the post-replay UI state against [edge] and updates its consecutive
     * mismatch circuit breaker.
     *
     * Checks:
     *  (a) UI progressed (`afterUiSignature` is non-blank and differs from `beforeUiSignature`)
     *  (b) If [TransitionEdge.expectedNextSignature] is non-blank, `afterPackage` matches
     *      [TransitionEdge.packageName] and token Jaccard similarity >= [EXPECTED_SIGNATURE_JACCARD_THRESHOLD] (0.6).
     *
     * On mismatch, increments `consecutiveMismatchCount` for the edge key and
     * auto-invalidates the edge when `invalidateOnSingleMismatch` is true or
     * when `>= [MAX_CONSECUTIVE_MISMATCHES]` consecutive mismatches occur.
     */
    fun verifyPostReplayTransition(
        edge: TransitionEdge,
        afterPackage: String,
        afterUiSignature: String,
        beforeUiSignature: String,
        invalidateOnSingleMismatch: Boolean = false
    ): Boolean {
        val progressed = afterUiSignature.isNotBlank() && afterUiSignature != beforeUiSignature
        val expected = edge.expectedNextSignature
        val signatureOk = if (!expected.isNullOrBlank()) {
            val packageMatches = afterPackage.isNotBlank() &&
                afterPackage.equals(edge.packageName, ignoreCase = true)
            val similarity = computeSignatureJaccardSimilarity(expected, afterUiSignature)
            packageMatches && similarity >= EXPECTED_SIGNATURE_JACCARD_THRESHOLD
        } else {
            true
        }

        val matched = progressed && signatureOk
        val key = buildKey(edge.packageName, edge.normalizedGoalTemplate, edge.structuralUiSignature)
        synchronized(lock) {
            if (matched) {
                consecutiveMismatchCounts.remove(key)
            } else {
                val count = (consecutiveMismatchCounts[key] ?: 0) + 1
                consecutiveMismatchCounts[key] = count
                if (invalidateOnSingleMismatch || count >= MAX_CONSECUTIVE_MISMATCHES) {
                    entries.remove(key)
                    consecutiveMismatchCounts.remove(key)
                }
            }
            Unit
        }
        return matched
    }

    fun consecutiveMismatchCount(edge: TransitionEdge): Int {
        val key = buildKey(edge.packageName, edge.normalizedGoalTemplate, edge.structuralUiSignature)
        return synchronized(lock) { consecutiveMismatchCounts[key] ?: 0 }
    }

    fun invalidate(
        packageName: String,
        normalizedGoalTemplate: String,
        structuralUiSignature: String
    ): Boolean {
        val key = buildKey(packageName, normalizedGoalTemplate, structuralUiSignature)
        synchronized(lock) {
            consecutiveMismatchCounts.remove(key)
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
            consecutiveMismatchCounts.clear()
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
            consecutiveMismatchCounts.clear()
        }
    }

    companion object {
        const val EXPECTED_SIGNATURE_JACCARD_THRESHOLD = 0.6
        const val MAX_CONSECUTIVE_MISMATCHES = 2

        private val signatureTokenSplitRegex = Regex("[\\s|,;:/]+")

        fun computeSignatureJaccardSimilarity(sigA: String, sigB: String): Double {
            val tokensA = tokenizeSignature(sigA)
            val tokensB = tokenizeSignature(sigB)
            if (tokensA.isEmpty() && tokensB.isEmpty()) return 1.0
            if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
            val intersectionSize = tokensA.count { it in tokensB }
            val unionSize = tokensA.size + tokensB.size - intersectionSize
            return if (unionSize == 0) 0.0 else intersectionSize.toDouble() / unionSize.toDouble()
        }

        private fun tokenizeSignature(sig: String): Set<String> =
            sig.lowercase()
                .split(signatureTokenSplitRegex)
                .filter { it.isNotBlank() }
                .toSet()
    }
}
