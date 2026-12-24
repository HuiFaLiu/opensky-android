package app.opensky.core

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

interface MemoryEmbeddingBackend {
    val name: String
    fun embed(text: String): FloatArray?
}

object NoOpEmbeddingBackend : MemoryEmbeddingBackend {
    override val name: String = "noop"
    override fun embed(text: String): FloatArray? = null
}

data class ScoredMemory(
    val fact: MemoryFact,
    val score: Double,
    val lexicalScore: Double,
    val semanticScore: Double,
    val boostScore: Double
)

object CjkBigramTokenizer {
    private fun isCjk(ch: Char): Boolean {
        return ch in '\u4E00'..'\u9FFF'
    }

    private fun isAsciiWordChar(ch: Char): Boolean {
        return ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'
    }

    fun tokenize(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val tokens = ArrayList<String>()
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            when {
                isAsciiWordChar(ch) -> {
                    val start = i
                    while (i < n && isAsciiWordChar(text[i])) {
                        i++
                    }
                    tokens.add(text.substring(start, i).lowercase())
                }
                isCjk(ch) -> {
                    val start = i
                    while (i < n && isCjk(text[i])) {
                        i++
                    }
                    val run = text.substring(start, i)
                    val len = run.length
                    // Emit unigrams so single-char and short CJK keywords (e.g. "辣", "拿铁", "花生") match accurately.
                    for (j in 0 until len) {
                        tokens.add(run[j].toString())
                    }
                    // Emit character bigrams for contiguous CJK runs of length >= 2 for stronger phrase specificity.
                    if (len >= 2) {
                        for (j in 0 until len - 1) {
                            tokens.add(run.substring(j, j + 2))
                        }
                    }
                }
                else -> {
                    i++
                }
            }
        }
        return tokens
    }
}

class MemoryRetriever(
    private val embeddingBackend: MemoryEmbeddingBackend = NoOpEmbeddingBackend
) {
    private companion object {
        const val BM25_K1 = 1.2
        const val BM25_B = 0.75
        const val RRF_K = 60.0
        const val SEMANTIC_NOISE_THRESHOLD = 0.05
        const val MS_PER_DAY = 86_400_000.0
        const val RECENCY_HALF_SCALE_DAYS = 30.0
        const val MAX_PINNED_BOOST = 0.08
        const val MAX_TRUST_BOOST = 0.05
        const val MAX_RECENCY_BOOST = 0.03
        const val RRF_BOOST_SCALE = 0.001
        const val SUBSTRING_OBJECT_BONUS = 2.0
        const val SUBSTRING_PREDICATE_BONUS = 1.5
        const val SUBSTRING_TOKEN_OBJECT_BONUS = 0.35
        const val SUBSTRING_TOKEN_PREDICATE_BONUS = 0.25
        const val SUBSTRING_TOKEN_OBJECT_CAP = 1.05
        const val SUBSTRING_TOKEN_PREDICATE_CAP = 0.75
    }

    fun retrieve(
        query: String,
        facts: List<MemoryFact>,
        topK: Int = 5,
        nowMs: Long = System.currentTimeMillis(),
        excludePinnedInSegment2: Boolean = false
    ): List<ScoredMemory> {
        if (query.isBlank() || facts.isEmpty() || topK <= 0) return emptyList()

        val candidates = facts.filter { fact ->
            fact.isActive() && (!excludePinnedInSegment2 || !fact.pinned)
        }
        if (candidates.isEmpty()) return emptyList()

        val queryTokens = CjkBigramTokenizer.tokenize(query)
        val uniqueQueryTokens = queryTokens.toSet()
        val normQuery = normalizeForSubstring(query)
        val compactQuery = normQuery.replace(" ", "")

        val docTexts = candidates.map { buildDocumentText(it) }
        val docTokenLists = docTexts.map { CjkBigramTokenizer.tokenize(it) }
        val docTermFreqs = docTokenLists.map { tokens ->
            val counts = HashMap<String, Int>(tokens.size)
            for (tok in tokens) {
                counts[tok] = (counts[tok] ?: 0) + 1
            }
            counts
        }

        val numDocs = candidates.size
        val avgDocLen = max(1.0, docTokenLists.sumOf { it.size }.toDouble() / numDocs.toDouble())

        val docFreq = HashMap<String, Int>(uniqueQueryTokens.size)
        for (term in uniqueQueryTokens) {
            var df = 0
            for (tfMap in docTermFreqs) {
                if (tfMap.containsKey(term)) df++
            }
            docFreq[term] = df
        }

        val idf = HashMap<String, Double>(uniqueQueryTokens.size)
        for (term in uniqueQueryTokens) {
            val df = docFreq[term] ?: 0
            if (df > 0) {
                idf[term] = ln((numDocs - df + 0.5) / (df + 0.5) + 1.0)
            }
        }

        val lexicalScores = DoubleArray(numDocs)
        for (i in 0 until numDocs) {
            val tfMap = docTermFreqs[i]
            val docLen = docTokenLists[i].size.toDouble()
            var bm25 = 0.0
            for (term in uniqueQueryTokens) {
                val tf = tfMap[term] ?: continue
                val termIdf = idf[term] ?: continue
                val tfD = tf.toDouble()
                val denom = tfD + BM25_K1 * (1.0 - BM25_B + BM25_B * (docLen / avgDocLen))
                bm25 += termIdf * (tfD * (BM25_K1 + 1.0)) / denom
            }

            val bonus = computeSubstringBonus(
                fact = candidates[i],
                normQuery = normQuery,
                compactQuery = compactQuery,
                uniqueQueryTokens = uniqueQueryTokens
            )
            lexicalScores[i] = bm25 + bonus
        }

        val queryEmbedding = embeddingBackend.embed(query)
        val useSemantic = queryEmbedding != null && queryEmbedding.isNotEmpty()
        val semanticScores = DoubleArray(numDocs)
        if (useSemantic && queryEmbedding != null) {
            for (i in 0 until numDocs) {
                val docEmbedding = embeddingBackend.embed(docTexts[i])
                if (docEmbedding != null && docEmbedding.size == queryEmbedding.size) {
                    semanticScores[i] = cosineSimilarity(queryEmbedding, docEmbedding)
                }
            }
        }

        val qualifyingIndices = ArrayList<Int>(numDocs)
        for (i in 0 until numDocs) {
            if (lexicalScores[i] > 0.0 || semanticScores[i] > SEMANTIC_NOISE_THRESHOLD) {
                qualifyingIndices.add(i)
            }
        }
        if (qualifyingIndices.isEmpty()) return emptyList()

        val scored = if (useSemantic) {
            val lexicalRanks = HashMap<Int, Int>()
            qualifyingIndices
                .filter { lexicalScores[it] > 0.0 }
                .sortedWith(
                    compareByDescending<Int> { lexicalScores[it] }
                        .thenByDescending { candidates[it].lastUsedAtMs }
                        .thenBy { candidates[it].id }
                )
                .forEachIndexed { rankIdx, docIdx ->
                    lexicalRanks[docIdx] = rankIdx + 1
                }

            val semanticRanks = HashMap<Int, Int>()
            qualifyingIndices
                .filter { semanticScores[it] > SEMANTIC_NOISE_THRESHOLD }
                .sortedWith(
                    compareByDescending<Int> { semanticScores[it] }
                        .thenByDescending { candidates[it].lastUsedAtMs }
                        .thenBy { candidates[it].id }
                )
                .forEachIndexed { rankIdx, docIdx ->
                    semanticRanks[docIdx] = rankIdx + 1
                }

            qualifyingIndices.map { i ->
                val fact = candidates[i]
                val lexRrf = lexicalRanks[i]?.let { 1.0 / (RRF_K + it) } ?: 0.0
                val semRrf = semanticRanks[i]?.let { 1.0 / (RRF_K + it) } ?: 0.0
                val boost = computeRawBoost(fact, nowMs) * RRF_BOOST_SCALE
                ScoredMemory(
                    fact = fact,
                    score = lexRrf + semRrf + boost,
                    lexicalScore = lexicalScores[i],
                    semanticScore = semanticScores[i],
                    boostScore = boost
                )
            }
        } else {
            qualifyingIndices.map { i ->
                val fact = candidates[i]
                val boost = computeRawBoost(fact, nowMs)
                ScoredMemory(
                    fact = fact,
                    score = lexicalScores[i] + boost,
                    lexicalScore = lexicalScores[i],
                    semanticScore = 0.0,
                    boostScore = boost
                )
            }
        }

        return scored
            .sortedWith(
                compareByDescending<ScoredMemory> { it.score }
                    .thenByDescending { it.fact.lastUsedAtMs }
                    .thenBy { it.fact.id }
            )
            .take(topK)
    }

    private fun buildDocumentText(fact: MemoryFact): String {
        return buildString {
            append(fact.subject)
            append(' ')
            append(fact.predicate)
            append(' ')
            append(fact.objectValue)
            if (fact.rawSnippet.isNotBlank()) {
                append(' ')
                append(fact.rawSnippet)
            }
        }
    }

    private fun normalizeForSubstring(text: String): String {
        return text.lowercase()
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun computeSubstringBonus(
        fact: MemoryFact,
        normQuery: String,
        compactQuery: String,
        uniqueQueryTokens: Set<String>
    ): Double {
        var bonus = 0.0
        val normObj = normalizeForSubstring(fact.objectValue)
        val compactObj = normObj.replace(" ", "")
        val normPred = normalizeForSubstring(fact.predicate)
        val compactPred = normPred.replace(" ", "")

        if (compactObj.length >= 2 && (normQuery.contains(normObj) || compactQuery.contains(compactObj))) {
            bonus += SUBSTRING_OBJECT_BONUS
        }
        if (compactPred.length >= 2 && (normQuery.contains(normPred) || compactQuery.contains(compactPred))) {
            bonus += SUBSTRING_PREDICATE_BONUS
        }

        var objTokenBonus = 0.0
        var predTokenBonus = 0.0
        for (tok in uniqueQueryTokens) {
            if (tok.length < 2) continue
            if (normObj.contains(tok) || compactObj.contains(tok)) {
                objTokenBonus += SUBSTRING_TOKEN_OBJECT_BONUS
            }
            if (normPred.contains(tok) || compactPred.contains(tok)) {
                predTokenBonus += SUBSTRING_TOKEN_PREDICATE_BONUS
            }
        }
        bonus += objTokenBonus.coerceAtMost(SUBSTRING_TOKEN_OBJECT_CAP)
        bonus += predTokenBonus.coerceAtMost(SUBSTRING_TOKEN_PREDICATE_CAP)
        return bonus
    }

    private fun computeRawBoost(fact: MemoryFact, nowMs: Long): Double {
        val pinnedBoost = if (fact.pinned) MAX_PINNED_BOOST else 0.0
        val trustBoost = (fact.source.trustLevel.coerceIn(0, 3) / 3.0) * MAX_TRUST_BOOST
        val ageDays = max(0.0, (nowMs - fact.lastUsedAtMs).toDouble() / MS_PER_DAY)
        val recencyBoost = exp(-ageDays / RECENCY_HALF_SCALE_DAYS) * MAX_RECENCY_BOOST
        return pinnedBoost + trustBoost + recencyBoost
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normA += av * av
            normB += bv * bv
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= 0.0) 0.0 else (dot / denom)
    }
}
