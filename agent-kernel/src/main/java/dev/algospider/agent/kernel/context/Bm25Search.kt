package dev.algospider.agent.kernel.context

import kotlin.math.ln

/**
 * Zero-dependency Okapi BM25 + identifier-aware tokenizer shared across workspace code search, project memory lookup,
 * and archived conversation recall. Splits `camelCase`, `PascalCase`, `snake_case`, and path separators so natural
 * language queries match symbol identifiers accurately without heavyweight native vector dependencies.
 */
object Bm25Search {
    data class Document<T>(val item: T, val text: String, val titleBoostText: String = "")

    data class ScoredDocument<T>(val item: T, val score: Double, val matchedTerms: Set<String>)

    private val STOP_WORDS =
        setOf(
            "the",
            "is",
            "are",
            "was",
            "were",
            "be",
            "been",
            "have",
            "has",
            "had",
            "do",
            "does",
            "did",
            "will",
            "would",
            "could",
            "should",
            "can",
            "may",
            "to",
            "of",
            "in",
            "for",
            "on",
            "with",
            "at",
            "by",
            "from",
            "as",
            "or",
            "and",
            "not",
            "this",
            "that",
            "it",
            "its",
            "an",
            "all",
            "any",
        )

    private val RAW_TOKEN_REGEX = Regex("""[A-Za-z0-9_]+""")
    private val CAMEL_SPLIT_REGEX = Regex("""(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])""")

    fun tokenize(input: String, dropStopWords: Boolean = true): List<String> {
        if (input.isBlank()) return emptyList()
        val out = mutableListOf<String>()
        for (match in RAW_TOKEN_REGEX.findAll(input)) {
            val raw = match.value
            val fullLower = raw.lowercase()
            if (fullLower.length >= 2 && (!dropStopWords || fullLower !in STOP_WORDS)) {
                out.add(fullLower)
            }
            val subParts =
                raw.split('_').flatMap { part -> if (part.isBlank()) emptyList() else part.split(CAMEL_SPLIT_REGEX) }
            if (subParts.size > 1) {
                for (sub in subParts) {
                    val lower = sub.lowercase()
                    if (lower.length >= 2 && lower != fullLower && (!dropStopWords || lower !in STOP_WORDS)) {
                        out.add(lower)
                    }
                }
            }
        }
        if (out.isEmpty()) {
            RAW_TOKEN_REGEX.findAll(input)
                .map { it.value.lowercase() }
                .filter { it.isNotEmpty() }
                .forEach { out.add(it) }
        }
        return out
    }

    fun <T> rankDocuments(
        query: String,
        documents: List<Document<T>>,
        limit: Int = 8,
        k1: Double = 1.5,
        b: Double = 0.75,
    ): List<ScoredDocument<T>> {
        if (query.isBlank() || documents.isEmpty()) return emptyList()
        val rawQueryTerms = tokenize(query, dropStopWords = true).ifEmpty { tokenize(query, dropStopWords = false) }
        val queryTerms = rawQueryTerms.distinct()
        if (queryTerms.isEmpty()) return emptyList()

        val tokenizedDocs =
            documents.map { doc ->
                val body = tokenize(doc.text, dropStopWords = false)
                val title = tokenize(doc.titleBoostText, dropStopWords = false)
                // Boost title/path matches 2x cleanly without mutating original document weights harshly.
                body + title + title
            }

        val docCount = documents.size
        val avgLen = tokenizedDocs.sumOf { it.size }.toDouble() / docCount.coerceAtLeast(1)
        val safeAvgLen = if (avgLen <= 0.0) 1.0 else avgLen

        val termFreqs =
            tokenizedDocs.map { tokens ->
                val tf = HashMap<String, Int>(tokens.size)
                for (t in tokens) tf[t] = (tf[t] ?: 0) + 1
                tf to tokens.size
            }

        val docFreq = HashMap<String, Int>(queryTerms.size)
        for (q in queryTerms) {
            docFreq[q] = termFreqs.count { (tf, _) -> q in tf }
        }

        val scored = ArrayList<ScoredDocument<T>>(documents.size)
        for (i in documents.indices) {
            val (tf, dl) = termFreqs[i]
            if (dl == 0) continue
            var bm25 = 0.0
            val matched = LinkedHashSet<String>()
            for (q in queryTerms) {
                val freq = tf[q] ?: 0
                if (freq == 0) continue
                matched.add(q)
                val df = docFreq[q] ?: 0
                val idf = ln(((docCount - df + 0.5) / (df + 0.5)) + 1.0).coerceAtLeast(0.1)
                val norm = (1.0 - b) + b * (dl.toDouble() / safeAvgLen)
                bm25 += idf * ((freq * (k1 + 1.0)) / (freq + k1 * norm))
            }
            if (matched.isNotEmpty()) {
                val coverageBonus = 0.35 * (matched.size.toDouble() / queryTerms.size)
                scored.add(ScoredDocument(documents[i].item, bm25 + coverageBonus, matched))
            }
        }

        return scored.sortedByDescending { it.score }.take(limit.coerceIn(1, 50))
    }
}
