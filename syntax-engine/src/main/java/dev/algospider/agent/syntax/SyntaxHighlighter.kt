package dev.algospider.agent.syntax

import java.util.Locale

enum class SyntaxTokenRole {
    PLAIN,
    KEYWORD,
    CONTROL_FLOW,
    TYPE,
    STRING,
    NUMBER,
    COMMENT,
    TAG,
    ATTRIBUTE,
    FUNCTION,
    OPERATOR,
    REGEXP,
    ANNOTATION,
    VARIABLE,
    DELIMITER,
    DIFF_ADDED,
    DIFF_REMOVED,
    DIFF_HEADER,
}

data class SyntaxSpan(val start: Int, val end: Int, val role: SyntaxTokenRole)

data class HighlightedLine(val text: String, val spans: List<SyntaxSpan>)

data class HighlightedDocument(
    val language: SyntaxLanguageSpec,
    val lines: List<HighlightedLine>,
    val truncated: Boolean = false,
)

/**
 * Pure Kotlin multi-language Monarch lexer/cache engine with bounded per-file budgets and semantic token role mapping.
 */
object SyntaxHighlighter {
    private const val MAX_LINES = 3_000
    private const val MAX_TOTAL_CHARS = 220_000
    private const val CACHE_SIZE = 48

    private val docCache =
        object : LinkedHashMap<String, HighlightedDocument>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HighlightedDocument>?): Boolean =
                size > CACHE_SIZE
        }

    fun highlight(code: String, fileNameOrPath: String? = null, languageHint: String? = null): HighlightedDocument {
        val spec = SyntaxLanguageRegistry.detectLanguage(fileNameOrPath, languageHint)
        return highlight(code, spec)
    }

    fun highlight(code: String, language: SyntaxLanguageSpec): HighlightedDocument {
        if (code.isEmpty()) {
            return HighlightedDocument(language = language, lines = emptyList(), truncated = false)
        }
        val key = "${language.id}|${code.length}|${code.hashCode()}"
        synchronized(docCache) {
            docCache[key]?.let {
                return it
            }
        }

        val doc = computeHighlight(code, language)
        synchronized(docCache) { docCache[key] = doc }
        return doc
    }

    private fun computeHighlight(code: String, language: SyntaxLanguageSpec): HighlightedDocument {
        val rawLines = code.split('\n')
        val lineCount = rawLines.size
        val truncatedByCount = lineCount > MAX_LINES || code.length > MAX_TOTAL_CHARS

        if (language.id == SyntaxLanguageRegistry.PlainText.id || code.length > MAX_TOTAL_CHARS) {
            val cappedLines = rawLines.take(MAX_LINES).map { HighlightedLine(it, emptyList()) }
            return HighlightedDocument(language, cappedLines, truncatedByCount)
        }

        val tokenizer = SyntaxLanguageRegistry.getOrCreateTokenizer(language)
        if (tokenizer == null) {
            val plain = rawLines.take(MAX_LINES).map { HighlightedLine(it, emptyList()) }
            return HighlightedDocument(language, plain, truncatedByCount)
        }

        val outLines = ArrayList<HighlightedLine>(minOf(lineCount, MAX_LINES))
        var state = runCatching { tokenizer.getInitialState() }.getOrNull()
        val limit = minOf(lineCount, MAX_LINES)

        for (i in 0 until limit) {
            val line = rawLines[i]
            if (line.isEmpty() || state == null) {
                outLines.add(HighlightedLine(line, emptyList()))
                continue
            }
            val result = runCatching { tokenizer.tokenize(line, true, state) }.getOrNull()
            if (result == null) {
                outLines.add(HighlightedLine(line, emptyList()))
                continue
            }
            state = result.endState
            val spans = ArrayList<SyntaxSpan>(result.tokens.size)
            val tokens = result.tokens
            for (idx in tokens.indices) {
                val tok = tokens[idx]
                val start = tok.offset.coerceIn(0, line.length)
                val end =
                    if (idx + 1 < tokens.size) tokens[idx + 1].offset.coerceIn(start, line.length) else line.length
                if (end <= start) continue
                val role = mapTokenType(tok.type)
                if (role != SyntaxTokenRole.PLAIN) {
                    spans.add(SyntaxSpan(start, end, role))
                }
            }
            outLines.add(HighlightedLine(line, spans))
        }
        return HighlightedDocument(language, outLines, truncatedByCount)
    }

    fun mapTokenType(rawType: String): SyntaxTokenRole {
        if (rawType.isBlank()) return SyntaxTokenRole.PLAIN
        val t = rawType.lowercase(Locale.US)
        return when {
            t.contains("diff.inserted") -> SyntaxTokenRole.DIFF_ADDED
            t.contains("diff.deleted") -> SyntaxTokenRole.DIFF_REMOVED
            t.contains("diff.header") || t.contains("diff.hunk") -> SyntaxTokenRole.DIFF_HEADER
            t.startsWith("comment") || ".comment" in t -> SyntaxTokenRole.COMMENT
            t.startsWith("string.key") || t.startsWith("attribute") || t.endsWith(".key") -> SyntaxTokenRole.ATTRIBUTE
            t.startsWith("string") || ".string" in t -> SyntaxTokenRole.STRING
            t.startsWith("regexp") || ".regexp" in t -> SyntaxTokenRole.REGEXP
            t.startsWith("number") || ".number" in t -> SyntaxTokenRole.NUMBER
            t.startsWith("keyword.flow") || t.startsWith("keyword.control") -> SyntaxTokenRole.CONTROL_FLOW
            t.startsWith("keyword") -> SyntaxTokenRole.KEYWORD
            t.startsWith("annotation") || t.startsWith("metatag") -> SyntaxTokenRole.ANNOTATION
            t.startsWith("tag") || ".tag" in t -> SyntaxTokenRole.TAG
            t.startsWith("type") || "constructor" in t || "namespace" in t -> SyntaxTokenRole.TYPE
            t.startsWith("function") || t.startsWith("support.function") -> SyntaxTokenRole.FUNCTION
            t.startsWith("variable") || t.startsWith("predefined") -> SyntaxTokenRole.VARIABLE
            t.startsWith("operator") -> SyntaxTokenRole.OPERATOR
            t.startsWith("delimiter") || t.startsWith("bracket") -> SyntaxTokenRole.DELIMITER
            else -> SyntaxTokenRole.PLAIN
        }
    }
}
