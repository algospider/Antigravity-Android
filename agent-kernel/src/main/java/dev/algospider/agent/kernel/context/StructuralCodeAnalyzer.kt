package dev.algospider.agent.kernel.context

import java.io.File

data class StructuralNode(
    val kind: String,
    val name: String,
    val signature: String,
    val startLine: Int,
    val endLine: Int,
    val parentName: String? = null,
)

data class StructuralChunk(
    val filePath: String,
    val startLine: Int,
    val endLine: Int,
    val symbolHint: String,
    val text: String,
)

/**
 * Pure-Kotlin multi-language structural code analyzer implementing `cAST`-style split-then-merge chunking
 * (`arXiv:2506.15655v2`) and accurate block/scope extraction without fragile native JNI `.so` dependencies inside host
 * JVM unit tests.
 */
object StructuralCodeAnalyzer {
    private val BRACE_LANGUAGES =
        setOf("kt", "kts", "java", "js", "jsx", "ts", "tsx", "rs", "go", "c", "h", "cpp", "hpp", "cs")
    private val INDENT_LANGUAGES = setOf("py", "pyi")

    private val BRACE_DECL_REGEX =
        Regex(
            """^\s*(?:(?:public|private|protected|internal|open|abstract|sealed|data|value|inline|suspend|override|final|static|async|export|default|pub)\s+)*(class|interface|object|enum\s+class|enum|struct|trait|impl|type|function|fun|fn|def|func|namespace|module|package|val|var|const)\s+([A-Za-z_][A-Za-z0-9_<>.]*)"""
        )
    private val TS_ARROW_REGEX =
        Regex(
            """^\s*(?:export\s+)?(?:const|let|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:async\s+)?(?:\([^)]*\)|[A-Za-z_][A-Za-z0-9_]*)\s*=>"""
        )
    private val PYTHON_DECL_REGEX = Regex("""^([ \t]*)(?:async\s+)?(class|def)\s+([A-Za-z_][A-Za-z0-9_]*)""")
    private val IMPORT_REGEX = Regex("""^\s*(import|from|using|use|require\(|#include)\b.*""")

    fun extractNodes(file: File, source: String): List<StructuralNode> {
        val ext = file.extension.lowercase()
        val lines = source.replace("\r\n", "\n").split("\n")
        return when {
            ext in INDENT_LANGUAGES -> extractPythonNodes(lines)
            ext in BRACE_LANGUAGES -> extractBraceNodes(lines)
            else -> emptyList()
        }
    }

    /**
     * `cAST`-inspired structural chunking (`arXiv:2506.15655v2`): builds AST declaration blocks, splits oversized
     * blocks along internal boundaries, and greedily merges small sibling nodes up to [maxChunkChars] (~2,200 chars).
     */
    fun chunkFileWithAst(relativePath: String, source: String, maxChunkChars: Int = 2_200): List<StructuralChunk> {
        val normalized = source.replace("\r\n", "\n")
        if (normalized.isBlank()) return emptyList()
        val lines = normalized.split("\n")
        if (normalized.length <= maxChunkChars) {
            return listOf(
                StructuralChunk(
                    filePath = relativePath,
                    startLine = 1,
                    endLine = lines.size,
                    symbolHint = relativePath,
                    text = normalized,
                )
            )
        }

        val nodes = extractNodes(File(relativePath), normalized)
        val topLevel = nodes.filter { it.parentName == null }.sortedBy { it.startLine }
        if (topLevel.isEmpty()) {
            return fallbackLineWindowChunks(relativePath, lines, maxChunkChars)
        }

        val rawUnits = mutableListOf<StructuralChunk>()
        var cursorLine = 1
        for (node in topLevel) {
            if (node.startLine > cursorLine) {
                val preText = lines.subList(cursorLine - 1, node.startLine - 1).joinToString("\n").trim()
                if (preText.isNotEmpty()) {
                    rawUnits.add(
                        StructuralChunk(
                            filePath = relativePath,
                            startLine = cursorLine,
                            endLine = node.startLine - 1,
                            symbolHint = "imports/header",
                            text = preText,
                        )
                    )
                }
            }
            val blockEnd = node.endLine.coerceIn(node.startLine, lines.size)
            val blockText = lines.subList(node.startLine - 1, blockEnd).joinToString("\n")
            if (blockText.length <= maxChunkChars) {
                rawUnits.add(
                    StructuralChunk(
                        filePath = relativePath,
                        startLine = node.startLine,
                        endLine = blockEnd,
                        symbolHint = "${node.kind} ${node.name}",
                        text = blockText,
                    )
                )
            } else {
                val children =
                    nodes.filter {
                        it.parentName == node.name && it.startLine >= node.startLine && it.endLine <= blockEnd
                    }
                if (children.isNotEmpty()) {
                    var childCursor = node.startLine
                    for (child in children) {
                        if (child.startLine > childCursor) {
                            val slice = lines.subList(childCursor - 1, child.startLine - 1).joinToString("\n")
                            rawUnits.addAll(
                                splitTextByLines(
                                    relativePath,
                                    slice,
                                    childCursor,
                                    "${node.kind} ${node.name}",
                                    maxChunkChars,
                                )
                            )
                        }
                        val childEnd = child.endLine.coerceIn(child.startLine, lines.size)
                        val childSlice = lines.subList(child.startLine - 1, childEnd).joinToString("\n")
                        rawUnits.addAll(
                            splitTextByLines(
                                relativePath,
                                childSlice,
                                child.startLine,
                                "${node.name}.${child.name}",
                                maxChunkChars,
                            )
                        )
                        childCursor = childEnd + 1
                    }
                    if (childCursor <= blockEnd) {
                        val tailSlice = lines.subList(childCursor - 1, blockEnd).joinToString("\n")
                        rawUnits.addAll(
                            splitTextByLines(relativePath, tailSlice, childCursor, node.name, maxChunkChars)
                        )
                    }
                } else {
                    rawUnits.addAll(
                        splitTextByLines(
                            relativePath,
                            blockText,
                            node.startLine,
                            "${node.kind} ${node.name}",
                            maxChunkChars,
                        )
                    )
                }
            }
            cursorLine = blockEnd + 1
        }
        if (cursorLine <= lines.size) {
            val tail = lines.subList(cursorLine - 1, lines.size).joinToString("\n")
            rawUnits.addAll(splitTextByLines(relativePath, tail, cursorLine, relativePath, maxChunkChars))
        }

        // Greedy sibling merge step (cAST merge phase)
        val merged = mutableListOf<StructuralChunk>()
        for (unit in rawUnits) {
            if (unit.text.isBlank()) continue
            val last = merged.lastOrNull()
            if (
                last != null &&
                    last.text.length + unit.text.length + 2 <= maxChunkChars &&
                    last.endLine + 4 >= unit.startLine
            ) {
                merged[merged.lastIndex] =
                    StructuralChunk(
                        filePath = relativePath,
                        startLine = last.startLine,
                        endLine = unit.endLine,
                        symbolHint = listOf(last.symbolHint, unit.symbolHint).distinct().joinToString(" + "),
                        text = last.text + "\n" + unit.text,
                    )
            } else {
                merged.add(unit)
            }
        }
        return merged.ifEmpty { fallbackLineWindowChunks(relativePath, lines, maxChunkChars) }
    }

    private fun extractBraceNodes(lines: List<String>): List<StructuralNode> {
        val nodes = mutableListOf<StructuralNode>()
        var braceDepth = 0
        var inBlockComment = false
        var inTripleQuote = false
        val openStack = ArrayDeque<Triple<Int, Int, StructuralNode>>() // depthAtOpen, startLine, draft

        for (idx in lines.indices) {
            val lineNum = idx + 1
            val raw = lines[idx]
            val trimmed = raw.trim()

            // Skip matching inside multiline block comment or triple quote
            val hadCommentOrQuote = inBlockComment || inTripleQuote
            val braceDelta =
                countCodeBracesAndUpdateLexState(raw, stateInBlock = inBlockComment, stateInTriple = inTripleQuote) {
                    nb,
                    nt ->
                    inBlockComment = nb
                    inTripleQuote = nt
                }

            if (
                !hadCommentOrQuote &&
                    trimmed.isNotEmpty() &&
                    !trimmed.startsWith("//") &&
                    !trimmed.startsWith("/*") &&
                    !trimmed.startsWith("*")
            ) {
                val match = BRACE_DECL_REGEX.find(raw)
                val arrow = if (match == null) TS_ARROW_REGEX.find(raw) else null
                if (match != null || arrow != null) {
                    val kind = match?.groupValues?.get(1)?.trim() ?: "function"
                    val name = match?.groupValues?.get(2)?.trim() ?: arrow?.groupValues?.get(1)?.trim().orEmpty()
                    val parent = openStack.lastOrNull()?.third?.name
                    val sig = trimmed.replace(Regex("""\s+"""), " ").take(120)
                    val draft =
                        StructuralNode(
                            kind = kind,
                            name = name,
                            signature = sig,
                            startLine = lineNum,
                            endLine = lineNum,
                            parentName = parent,
                        )
                    if (braceDelta.opens > 0) {
                        openStack.addLast(Triple(braceDepth, lineNum, draft))
                    } else if (
                        kind in
                            setOf("class", "interface", "object", "fun", "fn", "function", "struct", "trait", "impl")
                    ) {
                        nodes.add(draft)
                    }
                }
            }

            braceDepth = (braceDepth + braceDelta.opens - braceDelta.closes).coerceAtLeast(0)
            while (openStack.isNotEmpty() && braceDepth <= openStack.last().first) {
                val (_, _, completed) = openStack.removeLast()
                nodes.add(completed.copy(endLine = lineNum))
            }
        }
        while (openStack.isNotEmpty()) {
            val (_, _, dangling) = openStack.removeLast()
            nodes.add(dangling.copy(endLine = lines.size.coerceAtLeast(dangling.startLine)))
        }
        return nodes.sortedBy { it.startLine }
    }

    private fun extractPythonNodes(lines: List<String>): List<StructuralNode> {
        val nodes = mutableListOf<StructuralNode>()
        val stack = ArrayDeque<Pair<Int, StructuralNode>>() // indentSpaces, draft

        for (idx in lines.indices) {
            val lineNum = idx + 1
            val raw = lines[idx]
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = raw.takeWhile { it == ' ' || it == '\t' }.replace("\t", "    ").length

            while (stack.isNotEmpty() && indent <= stack.last().first) {
                val (_, prev) = stack.removeLast()
                nodes.add(prev.copy(endLine = (lineNum - 1).coerceAtLeast(prev.startLine)))
            }

            val m = PYTHON_DECL_REGEX.find(raw)
            if (m != null) {
                val kind = m.groupValues[2]
                val name = m.groupValues[3]
                val parent = stack.lastOrNull()?.second?.name
                stack.addLast(
                    indent to
                        StructuralNode(
                            kind = kind,
                            name = name,
                            signature = trimmed.take(120),
                            startLine = lineNum,
                            endLine = lineNum,
                            parentName = parent,
                        )
                )
            }
        }
        while (stack.isNotEmpty()) {
            val (_, prev) = stack.removeLast()
            nodes.add(prev.copy(endLine = lines.size.coerceAtLeast(prev.startLine)))
        }
        return nodes.sortedBy { it.startLine }
    }

    private data class BraceDelta(val opens: Int, val closes: Int)

    private inline fun countCodeBracesAndUpdateLexState(
        line: String,
        stateInBlock: Boolean,
        stateInTriple: Boolean,
        updateState: (Boolean, Boolean) -> Unit,
    ): BraceDelta {
        var inBlock = stateInBlock
        var inTriple = stateInTriple
        var inSingle = false
        var inDouble = false
        var opens = 0
        var closes = 0
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            val next = if (i + 1 < line.length) line[i + 1] else '\u0000'
            val next3 = if (i + 2 < line.length) line.substring(i, i + 3) else ""
            if (inBlock) {
                if (ch == '*' && next == '/') {
                    inBlock = false
                    i += 2
                    continue
                }
                i++
                continue
            }
            if (inTriple) {
                if (next3 == "\"\"\"") {
                    inTriple = false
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
            if (next3 == "\"\"\"") {
                inTriple = true
                i += 3
                continue
            }
            if (ch == '/' && next == '/') break
            if (ch == '/' && next == '*') {
                inBlock = true
                i += 2
                continue
            }
            when (ch) {
                '"' -> inDouble = true
                '\'' -> inSingle = true
                '{' -> opens++
                '}' -> closes++
            }
            i++
        }
        updateState(inBlock, inTriple)
        return BraceDelta(opens, closes)
    }

    private fun splitTextByLines(
        relativePath: String,
        text: String,
        baseLine: Int,
        symbolHint: String,
        maxChunkChars: Int,
    ): List<StructuralChunk> {
        val lines = text.split("\n")
        val out = mutableListOf<StructuralChunk>()
        val buf = StringBuilder()
        var start = baseLine
        for (i in lines.indices) {
            val line = lines[i]
            if (buf.isNotEmpty() && buf.length + line.length + 1 > maxChunkChars) {
                out.add(StructuralChunk(relativePath, start, baseLine + i - 1, symbolHint, buf.toString()))
                buf.clear()
                start = baseLine + i
            }
            if (buf.isNotEmpty()) buf.append('\n')
            buf.append(line)
        }
        if (buf.isNotEmpty()) {
            out.add(StructuralChunk(relativePath, start, baseLine + lines.lastIndex, symbolHint, buf.toString()))
        }
        return out
    }

    private fun fallbackLineWindowChunks(
        relativePath: String,
        lines: List<String>,
        maxChunkChars: Int,
    ): List<StructuralChunk> = splitTextByLines(relativePath, lines.joinToString("\n"), 1, relativePath, maxChunkChars)
}
