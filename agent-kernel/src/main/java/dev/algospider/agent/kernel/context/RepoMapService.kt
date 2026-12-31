package dev.algospider.agent.kernel.context

import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import kotlin.math.abs

/**
 * Personalized PageRank Repository Map & Multi-Language Structural Symbol Indexer in pure Kotlin.
 * Extracts classes, interfaces, objects, structs, and function declarations across Kotlin, Java, Python, TS/JS, Rust,
 * Go, C/C++, and Shell sources, builds a cross-file identifier dependency graph, ranks files using Personalized
 * PageRank biased toward active focus files, and packs top architectural signatures inside compact character budgets.
 */
class RepoMapService(private val workspaceRootProvider: () -> File) {
    data class SymbolDeclaration(
        val kind: String,
        val name: String,
        val signature: String,
        val line: Int,
        val endLineHint: Int = line,
    )

    data class FileOutline(
        val relativePath: String,
        val totalLines: Int,
        val imports: List<String>,
        val symbols: List<SymbolDeclaration>,
    )

    data class ReferenceMatch(val file: String, val line: Int, val preview: String, val isDefinition: Boolean)

    private data class IndexedFile(
        val relativePath: String,
        val declarations: List<SymbolDeclaration>,
        val identifiers: Set<String>,
    )

    private data class CachedSnapshot(
        val fingerprint: Long,
        val rootPath: String,
        val files: List<IndexedFile>,
        val symbolToDefiningFiles: Map<String, Set<String>>,
    )

    private var cachedSnapshot: CachedSnapshot? = null

    @Synchronized
    fun invalidate() {
        cachedSnapshot = null
    }

    /** Builds a PageRank-weighted structural map bounded to [maxChars] characters. */
    fun generateRepoMap(dirPath: String? = null, focusFiles: List<String> = emptyList(), maxChars: Int = 2400): String {
        val root = workspaceRootProvider()
        val snap = getOrBuildSnapshot(root)
        if (snap.files.isEmpty()) {
            return "No indexable source files found in workspace '${root.name}'."
        }

        val normDir =
            dirPath
                ?.trim()
                ?.trimStart('.')
                ?.trim('/')
                ?.takeIf { it.isNotEmpty() }
                ?.let { raw ->
                    PathSafety.resolveSafePath(root, raw)
                        ?.let { PathSafety.relativePath(root, it).trim('/') }
                        ?.takeIf { it != "." && it.isNotEmpty() } ?: raw
                }

        val filteredFiles =
            if (normDir.isNullOrBlank()) snap.files
            else snap.files.filter { it.relativePath == normDir || it.relativePath.startsWith("$normDir/") }

        if (filteredFiles.isEmpty()) {
            return "No indexed source files under '$dirPath'."
        }

        val normalizedFocus =
            focusFiles
                .mapNotNull { raw ->
                    PathSafety.resolveSafePath(root, raw)?.let { PathSafety.relativePath(root, it) } ?: raw.trim()
                }
                .map { it.replace('\\', '/') }
                .toSet()

        val scores = computePersonalizedPageRank(filteredFiles, snap.symbolToDefiningFiles, normalizedFocus)
        val ranked = filteredFiles.sortedByDescending { scores[it.relativePath] ?: 0.0 }
        val budget = maxChars.coerceIn(400, 16_000)

        return buildString {
                append("# Repository Map (").append(filteredFiles.size).append(" files ranked by PageRank)\n")
                var includedFiles = 0
                for (entry in ranked) {
                    if (entry.declarations.isEmpty() && includedFiles >= 8) continue
                    val block = formatFileEntry(entry, maxDecls = if (length > budget * 0.65) 5 else 12)
                    if (length + block.length > budget && includedFiles > 0) break
                    append(block)
                    includedFiles++
                }
                val omitted = filteredFiles.size - includedFiles
                if (omitted > 0 && length + 64 <= budget) {
                    append("\n... (")
                        .append(omitted)
                        .append(" additional files omitted; pass dir_path or higher max_chars)\n")
                }
            }
            .trimEnd()
    }

    /** Extracts imports, line spans, and declarations cleanly without dumping an entire large source file. */
    fun extractFileOutline(file: File, root: File): FileOutline {
        val rel = PathSafety.relativePath(root, file)
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        val imports = mutableListOf<String>()
        val decls = parseDeclarations(file.extension.lowercase(), lines) { imp -> imports.add(imp) }
        return FileOutline(relativePath = rel, totalLines = lines.size, imports = imports.distinct(), symbols = decls)
    }

    /** Finds exact word-boundary definitions and call-site references for [symbol] across the workspace. */
    fun findReferences(
        symbol: String,
        dirPath: String? = null,
        includePattern: String? = null,
        maxResults: Int = 80,
    ): List<ReferenceMatch> {
        val clean = symbol.trim()
        if (clean.isEmpty()) return emptyList()
        val root = workspaceRootProvider()
        val searchRoot = if (!dirPath.isNullOrBlank()) PathSafety.resolveSafePath(root, dirPath) ?: root else root
        val glob = includePattern?.takeIf { it.isNotBlank() } ?: "**/*"
        val candidates =
            WorkspaceDiscovery.globFiles(searchRoot, glob, respectIgnoreFiles = true, maxResults = 1200).filter {
                it.isFile && it.length() <= 350_000 && it.extension.lowercase() in CODE_EXTENSIONS
            }

        val wordRegex = Regex("""\b${Regex.escape(clean)}\b""")
        val defs = mutableListOf<ReferenceMatch>()
        val refs = mutableListOf<ReferenceMatch>()
        val snap = getOrBuildSnapshot(root)
        val defLinesByFile =
            snap.files.associate { f ->
                f.relativePath to f.declarations.filter { it.name == clean }.map { it.line }.toSet()
            }

        for (file in candidates) {
            if (defs.size + refs.size >= maxResults) break
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            val rel = PathSafety.relativePath(root, file)
            val fileDefLines = defLinesByFile[rel].orEmpty()
            for ((idx, lineText) in lines.withIndex()) {
                val lineNo = idx + 1
                if (wordRegex.containsMatchIn(lineText)) {
                    val match =
                        ReferenceMatch(
                            file = rel,
                            line = lineNo,
                            preview = lineText.trim().take(200),
                            isDefinition = lineNo in fileDefLines,
                        )
                    if (match.isDefinition) defs.add(match) else refs.add(match)
                    if (defs.size + refs.size >= maxResults) break
                }
            }
        }
        return (defs + refs).take(maxResults)
    }

    /**
     * Searches workspace files using `cAST`-style AST split-then-merge structural chunking (`arXiv:2506.15655v2`) +
     * Okapi BM25 ranking so code search preserves complete function/class boundaries rather than arbitrary line cuts.
     */
    fun semanticSearch(
        query: String,
        dirPath: String? = null,
        limit: Int = 8,
    ): List<Bm25Search.ScoredDocument<String>> {
        val root = workspaceRootProvider()
        val searchRoot = if (!dirPath.isNullOrBlank()) PathSafety.resolveSafePath(root, dirPath) ?: root else root
        val files =
            WorkspaceDiscovery.globFiles(searchRoot, "**/*", respectIgnoreFiles = true, maxResults = 600).filter {
                it.isFile && it.length() <= 200_000 && isTextSearchable(it.extension.lowercase(), it.name)
            }
        if (files.isEmpty()) return emptyList()

        val queryTokens = Bm25Search.tokenize(query).toSet()
        val docs = mutableListOf<Bm25Search.Document<String>>()
        for (file in files) {
            val rel = PathSafety.relativePath(root, file)
            val raw = runCatching { file.readText() }.getOrNull() ?: continue
            if (raw.isBlank()) continue
            val chunks = StructuralCodeAnalyzer.chunkFileWithAst(rel, raw, maxChunkChars = 2_200)
            for (chunk in chunks.take(24)) {
                val chunkLines = chunk.text.lines()
                val bestLines =
                    chunkLines
                        .mapIndexedNotNull { idx, line ->
                            val tokens = Bm25Search.tokenize(line)
                            val overlap = tokens.count { it in queryTokens }
                            if (overlap > 0) overlap to "L${chunk.startLine + idx}: ${line.trim().take(160)}" else null
                        }
                        .sortedByDescending { it.first }
                        .take(5)
                        .map { it.second }
                val header =
                    if (chunk.symbolHint.isNotBlank() && chunk.symbolHint != rel) {
                        "$rel (L${chunk.startLine}-L${chunk.endLine} · ${chunk.symbolHint})"
                    } else {
                        "$rel (L${chunk.startLine}-L${chunk.endLine})"
                    }
                val preview =
                    buildString {
                            append(header)
                            if (bestLines.isNotEmpty()) {
                                append('\n')
                                bestLines.forEach { append("  ").append(it).append('\n') }
                            }
                        }
                        .trimEnd()
                docs.add(
                    Bm25Search.Document(item = preview, text = chunk.text, titleBoostText = "$rel ${chunk.symbolHint}")
                )
            }
        }
        return Bm25Search.rankDocuments(query, docs, limit = limit)
    }

    @Synchronized
    private fun getOrBuildSnapshot(root: File): CachedSnapshot {
        val candidateFiles =
            WorkspaceDiscovery.globFiles(root, "**/*", respectIgnoreFiles = true, maxResults = 600).filter {
                it.isFile && it.length() <= 250_000 && it.extension.lowercase() in CODE_EXTENSIONS
            }
        var fp = candidateFiles.size.toLong() * 31L
        candidateFiles.forEach { fp = fp xor (it.lastModified() + it.length() * 17L) }
        val existing = cachedSnapshot
        if (existing != null && existing.rootPath == root.absolutePath && existing.fingerprint == fp) {
            return existing
        }

        val indexed = mutableListOf<IndexedFile>()
        val symToFiles = HashMap<String, MutableSet<String>>()
        for (file in candidateFiles) {
            val rel = PathSafety.relativePath(root, file)
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            val decls = parseDeclarations(file.extension.lowercase(), lines) {}
            val ids = LinkedHashSet<String>()
            val joined = lines.joinToString("\n")
            for (m in IDENTIFIER_REGEX.findAll(joined)) {
                val id = m.value
                if (id.length >= 3 && id !in NOISE_IDENTIFIERS) ids.add(id)
            }
            for (d in decls) {
                if (d.name.length >= 2) {
                    symToFiles.getOrPut(d.name) { LinkedHashSet() }.add(rel)
                }
            }
            indexed.add(IndexedFile(rel, decls, ids))
        }
        return CachedSnapshot(fp, root.absolutePath, indexed, symToFiles).also { cachedSnapshot = it }
    }

    private fun computePersonalizedPageRank(
        files: List<IndexedFile>,
        symToFiles: Map<String, Set<String>>,
        focusFiles: Set<String>,
    ): Map<String, Double> {
        val n = files.size
        if (n == 0) return emptyMap()
        val pathSet = files.map { it.relativePath }.toSet()
        val adj = HashMap<String, MutableMap<String, Double>>(n)
        for (src in files) {
            val targets = HashMap<String, Double>()
            for (ident in src.identifiers) {
                val owners = symToFiles[ident] ?: continue
                for (dst in owners) {
                    if (dst != src.relativePath && dst in pathSet) {
                        targets[dst] = (targets[dst] ?: 0.0) + 1.0
                    }
                }
            }
            adj[src.relativePath] = targets
        }

        val personal = HashMap<String, Double>(n)
        var totalPersonal = 0.0
        for (f in files) {
            val isFocus = f.relativePath in focusFiles || focusFiles.any { f.relativePath.endsWith("/$it") }
            val declWeight = (f.declarations.size.coerceAtMost(20) * 0.08)
            val w = (if (isFocus) 4.0 else 1.0) + declWeight
            personal[f.relativePath] = w
            totalPersonal += w
        }
        if (totalPersonal > 0.0) {
            for (k in personal.keys.toList()) {
                personal[k] = (personal[k] ?: 0.0) / totalPersonal
            }
        }

        var rank = personal.toMutableMap()
        val damping = 0.85
        repeat(15) {
            val next = HashMap<String, Double>(n)
            for (f in files) {
                next[f.relativePath] = (1.0 - damping) * (personal[f.relativePath] ?: 0.0)
            }
            var danglingMass = 0.0
            for (src in files) {
                val r = rank[src.relativePath] ?: 0.0
                val outMap = adj[src.relativePath].orEmpty()
                val outSum = outMap.values.sum()
                if (outSum <= 0.0) {
                    danglingMass += r
                } else {
                    for ((dst, w) in outMap) {
                        next[dst] = (next[dst] ?: 0.0) + damping * r * (w / outSum)
                    }
                }
            }
            if (danglingMass > 0.0) {
                for (f in files) {
                    next[f.relativePath] =
                        (next[f.relativePath] ?: 0.0) + damping * danglingMass * (personal[f.relativePath] ?: 0.0)
                }
            }
            var diff = 0.0
            for (f in files) {
                diff += abs((next[f.relativePath] ?: 0.0) - (rank[f.relativePath] ?: 0.0))
            }
            rank = next
            if (diff < 1e-5) return@repeat
        }
        return rank
    }

    private fun formatFileEntry(file: IndexedFile, maxDecls: Int): String = buildString {
        append(file.relativePath).append(":\n")
        if (file.declarations.isEmpty()) {
            append("  (file)\n")
        } else {
            file.declarations.take(maxDecls).forEach { decl ->
                val spanSuffix =
                    if (decl.endLineHint > decl.startLineHintSafe(decl.line)) "-${decl.endLineHint}" else ""
                append("  L").append(decl.line).append(spanSuffix).append(": ").append(decl.signature).append('\n')
            }
            if (file.declarations.size > maxDecls) {
                append("  ... +").append(file.declarations.size - maxDecls).append(" more symbols\n")
            }
        }
    }

    private fun SymbolDeclaration.startLineHintSafe(line: Int): Int = line

    private fun parseDeclarations(
        ext: String,
        lines: List<String>,
        onImport: (String) -> Unit,
    ): List<SymbolDeclaration> {
        val result = mutableListOf<SymbolDeclaration>()
        // Extract structural AST nodes first so comments, string literals, and nested block spans are accurate.
        val joined = lines.joinToString("\n")
        val astNodes = StructuralCodeAnalyzer.extractNodes(File("sample.$ext"), joined)
        for ((idx, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (IMPORT_REGEX.matches(trimmed)) onImport(trimmed)
        }
        if (astNodes.isNotEmpty()) {
            return astNodes.map { n ->
                val qualifiedSig =
                    if (n.parentName != null && !n.signature.contains(n.parentName))
                        "${n.parentName}.${n.name} — ${n.signature}"
                    else n.signature
                SymbolDeclaration(
                    kind = n.kind,
                    name = n.name,
                    signature = qualifiedSig.take(115),
                    line = n.startLine,
                    endLineHint = n.endLine,
                )
            }
        }
        for ((idx, rawLine) in lines.withIndex()) {
            val lineNo = idx + 1
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#") || trimmed.startsWith("*")) {
                continue
            }
            if (IMPORT_REGEX.matches(trimmed)) continue
            val match =
                when (ext) {
                    "py" -> PYTHON_DECL_REGEX.find(trimmed)
                    "js",
                    "jsx",
                    "ts",
                    "tsx",
                    "mjs",
                    "cjs" -> JS_TS_DECL_REGEX.find(trimmed)
                    "rs" -> RUST_DECL_REGEX.find(trimmed)
                    "go" -> GO_DECL_REGEX.find(trimmed)
                    "sh",
                    "bash" -> SHELL_DECL_REGEX.find(trimmed)
                    else -> JVM_C_DECL_REGEX.find(trimmed)
                }
            if (match != null) {
                val kind = match.groupValues[1].trim()
                val symName = match.groupValues[2].trim()
                if (symName.isNotBlank() && symName !in KEYWORD_EXCLUSIONS) {
                    val sig =
                        trimmed.substringBefore('{').trimEnd().let { if (it.length > 110) "${it.take(107)}..." else it }
                    result.add(SymbolDeclaration(kind, symName, sig, lineNo))
                }
            }
        }
        return result
    }

    private fun isTextSearchable(ext: String, name: String): Boolean =
        ext in CODE_EXTENSIONS ||
            ext in setOf("md", "txt", "json", "yaml", "yml", "xml", "toml", "gradle", "properties", "sql") ||
            name.lowercase() in setOf("makefile", "dockerfile", "gemini.md", "agents.md", "readme.md")

    companion object {
        private val CODE_EXTENSIONS =
            setOf(
                "kt",
                "kts",
                "java",
                "py",
                "ts",
                "tsx",
                "js",
                "jsx",
                "mjs",
                "cjs",
                "rs",
                "go",
                "c",
                "cpp",
                "cc",
                "h",
                "hpp",
                "sh",
                "bash",
            )

        private val IDENTIFIER_REGEX = Regex("""\b[A-Za-z_][A-Za-z0-9_]{2,}\b""")
        private val IMPORT_REGEX = Regex("""^(?:import|from\s+\S+\s+import|use\s+|#include\s+).*""")

        private val JVM_C_DECL_REGEX =
            Regex(
                """^(?:(?:public|private|internal|protected|open|abstract|sealed|data|value|enum|annotation|inner|override|suspend|inline|tailrec|operator|infix|external|static|final|synchronized)\s+)*(class|interface|object|enum\s+class|fun|struct|union|enum)\s+(?:<[^>]+>\s+)?([A-Za-z_][A-Za-z0-9_]*)"""
            )
        private val PYTHON_DECL_REGEX = Regex("""^(?:async\s+)?(def|class)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val JS_TS_DECL_REGEX =
            Regex(
                """^(?:export\s+(?:default\s+)?)?(?:declare\s+)?(?:async\s+)?(class|interface|type|enum|function|const|let)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*(?:=|\(|<|\{|:)"""
            )
        private val RUST_DECL_REGEX =
            Regex(
                """^(?:pub(?:\([^)]*\))?\s+)?(?:async\s+|unsafe\s+)?(struct|enum|trait|impl|fn|mod|type)\s+(?:<[^>]+>\s+)?([A-Za-z_][A-Za-z0-9_]*)"""
            )
        private val GO_DECL_REGEX = Regex("""^(func|type)\s+(?:\([^)]+\)\s+)?([A-Za-z_][A-Za-z0-9_]*)""")
        private val SHELL_DECL_REGEX =
            Regex("""^(function)\s+([A-Za-z_][A-Za-z0-9_]*)|^([A-Za-z_][A-Za-z0-9_]*)\s*\(\)\s*\{""")

        private val KEYWORD_EXCLUSIONS =
            setOf("if", "else", "for", "while", "when", "switch", "return", "catch", "try", "run", "let", "apply")

        private val NOISE_IDENTIFIERS =
            setOf(
                "val",
                "var",
                "fun",
                "class",
                "object",
                "return",
                "true",
                "false",
                "null",
                "this",
                "super",
                "import",
                "package",
                "private",
                "public",
                "internal",
                "override",
                "suspend",
                "String",
                "Int",
                "Boolean",
                "Long",
                "Unit",
                "List",
                "Map",
                "Set",
                "File",
            )
    }
}
