package dev.algospider.agent.kernel.fs

import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.json.Json

/**
 * Automatic zero-latency post-edit structural & syntax verifier: runs immediately inside `write_file` / `replace` /
 * `apply_patch` so broken braces, unclosed quotes/tags, or invalid JSON/XML are surfaced immediately in tool output
 * rather than lingering until final build verification.
 */
object InlinePostEditVerifier {
    data class VerificationReport(val passed: Boolean, val diagnostics: List<String>) {
        fun formatToolSuffix(): String =
            if (passed || diagnostics.isEmpty()) {
                ""
            } else {
                "\n\nInline syntax diagnostics detected in edited file (please fix before moving on):\n" +
                    diagnostics.joinToString("\n") { "- $it" }
            }
    }

    private val DELIMITER_LANGS =
        setOf("kt", "kts", "java", "js", "jsx", "ts", "tsx", "rs", "go", "c", "h", "cpp", "css", "scss")
    private val jsonValidator = Json { isLenient = false }

    fun verifyFile(file: File): VerificationReport {
        if (!file.exists() || !file.isFile || file.length() > 512_000L) {
            return VerificationReport(passed = true, diagnostics = emptyList())
        }
        val text = runCatching { file.readText() }.getOrNull() ?: return VerificationReport(true, emptyList())
        return verifyText(file.name, text)
    }

    /**
     * Compares pre-edit vs post-edit diagnostics so only NEWLY introduced syntax/delimiter errors are surfaced in tool
     * output (avoiding noise from pre-existing legacy issues).
     */
    fun verifyEdit(fileName: String, beforeText: String, afterText: String): VerificationReport {
        if (afterText.length > 512_000) return VerificationReport(passed = true, diagnostics = emptyList())
        val after = verifyText(fileName, afterText)
        if (after.passed || beforeText.isEmpty()) return after
        val beforeSet =
            verifyText(fileName, beforeText).diagnostics.mapTo(HashSet()) { it.replace(Regex(""":\d+:"""), ":<line>:") }
        val newlyIntroduced =
            after.diagnostics.filter { diag -> diag.replace(Regex(""":\d+:"""), ":<line>:") !in beforeSet }
        return VerificationReport(passed = newlyIntroduced.isEmpty(), diagnostics = newlyIntroduced)
    }

    fun verifyText(fileName: String, content: String): VerificationReport {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val issues = mutableListOf<String>()

        when {
            ext == "json" -> {
                runCatching { jsonValidator.parseToJsonElement(content) }
                    .onFailure { err ->
                        issues.add("Invalid JSON in $fileName: ${err.message?.lines()?.firstOrNull()}")
                    }
            }
            ext == "xml" -> {
                runCatching {
                        val factory =
                            DocumentBuilderFactory.newInstance().apply {
                                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                                setFeature("http://xml.org/sax/features/external-general-entities", false)
                                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                                isXIncludeAware = false
                                isExpandEntityReferences = false
                            }
                        factory.newDocumentBuilder().parse(ByteArrayInputStream(content.toByteArray(Charsets.UTF_8)))
                    }
                    .onFailure { err ->
                        issues.add("Malformed XML in $fileName: ${err.message?.lines()?.firstOrNull()}")
                    }
            }
            ext in DELIMITER_LANGS || ext == "py" -> {
                issues.addAll(checkDelimitersAndLiterals(fileName, content, isPython = ext == "py"))
            }
        }

        return VerificationReport(passed = issues.isEmpty(), diagnostics = issues)
    }

    private fun checkDelimitersAndLiterals(fileName: String, content: String, isPython: Boolean): List<String> {
        val issues = mutableListOf<String>()
        val stack = ArrayDeque<Pair<Char, Int>>() // char to 1-based line
        var line = 1
        var inLineComment = false
        var inBlockComment = false
        var inTripleDouble = false
        var inTripleSingle = false
        var inDouble = false
        var inSingle = false
        var inBacktick = false

        var i = 0
        while (i < content.length) {
            val ch = content[i]
            val next = if (i + 1 < content.length) content[i + 1] else '\u0000'
            val next3 = if (i + 2 < content.length) content.substring(i, i + 3) else ""

            if (ch == '\n') {
                line++
                inLineComment = false
                if (!isPython && (inDouble || inSingle)) {
                    // Single-line literal left unclosed on a line (rare valid C/Rust cases use \ continuation)
                    val prev = if (i > 0) content[i - 1] else '\u0000'
                    if (prev != '\\') {
                        issues.add("$fileName:${line - 1}: Unclosed string literal before end of line")
                        inDouble = false
                        inSingle = false
                    }
                }
                i++
                continue
            }

            if (inLineComment) {
                i++
                continue
            }
            if (inBlockComment) {
                if (ch == '*' && next == '/') {
                    inBlockComment = false
                    i += 2
                    continue
                }
                i++
                continue
            }
            if (inTripleDouble) {
                if (next3 == "\"\"\"") {
                    inTripleDouble = false
                    i += 3
                    continue
                }
                i++
                continue
            }
            if (inTripleSingle) {
                if (next3 == "'''") {
                    inTripleSingle = false
                    i += 3
                    continue
                }
                i++
                continue
            }
            if (inDouble) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '"') inDouble = false
                i++
                continue
            }
            if (inSingle) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '\'') inSingle = false
                i++
                continue
            }
            if (inBacktick) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == '`') inBacktick = false
                i++
                continue
            }

            if (isPython && ch == '#') {
                inLineComment = true
                i++
                continue
            }
            if (!isPython && ch == '/' && next == '/') {
                inLineComment = true
                i += 2
                continue
            }
            if (!isPython && ch == '/' && next == '*') {
                inBlockComment = true
                i += 2
                continue
            }
            if (next3 == "\"\"\"") {
                inTripleDouble = true
                i += 3
                continue
            }
            if (isPython && next3 == "'''") {
                inTripleSingle = true
                i += 3
                continue
            }

            when (ch) {
                '"' -> inDouble = true
                '\'' -> inSingle = true
                '`' -> if (!isPython) inBacktick = true
                '{',
                '(',
                '[' -> stack.addLast(ch to line)
                '}',
                ')',
                ']' -> {
                    val expectedOpen =
                        when (ch) {
                            '}' -> '{'
                            ')' -> '('
                            else -> '['
                        }
                    if (stack.isEmpty()) {
                        issues.add("$fileName:$line: Unexpected closing '$ch' with no matching '$expectedOpen'")
                        break
                    }
                    val (topChar, openLine) = stack.removeLast()
                    if (topChar != expectedOpen) {
                        issues.add(
                            "$fileName:$line: Mismatched delimiter '$ch' (expected match for '$topChar' opened at line $openLine)"
                        )
                        break
                    }
                }
            }
            i++
        }

        if (inBlockComment) issues.add("$fileName:$line: Unclosed block comment /* ... */")
        if (inTripleDouble || inTripleSingle) issues.add("$fileName:$line: Unclosed multiline string literal")
        if (stack.isNotEmpty() && issues.isEmpty()) {
            val (ch, openLine) = stack.last()
            issues.add("$fileName:$openLine: Unclosed '$ch' before end of file")
        }
        return issues.take(5)
    }
}
