package dev.antigravity.mobile.workspace

import java.io.File

data class SearchHit(val file: String, val absolutePath: String, val line: Int, val preview: String)

data class SymbolHit(val name: String, val kind: String, val file: String, val line: Int)

data class FileEditResult(
    val path: String,
    val relativePath: String,
    val oldContent: String,
    val newContent: String,
    val diffPreview: String,
    val addedLines: Int,
    val removedLines: Int,
)

data class WorkspaceInspection(
    val rootPath: String,
    val fileCount: Int,
    val techStack: List<String>,
    val treeSummary: String,
    val instructionsText: String?,
    val skills: List<SkillDescriptor>,
)

data class SkillDescriptor(val name: String, val description: String, val path: String, val body: String)

object WorkspaceFiles {

    private val IGNORED_DIRS =
        setOf(".git", ".gradle", ".idea", "build", "node_modules", ".dart_tool", "__pycache__", ".venv", "dist")

    private val SYMBOL_PATTERNS =
        listOf(
            Regex(
                """^\s*(?:public|private|internal|protected|open|abstract|sealed|data|suspend|\s)*\b(class|interface|object|enum\s+class|fun|struct|type|def|function|const|export\s+(?:default\s+)?(?:function|class|const))\s+([A-Za-z_][A-Za-z0-9_]*)"""
            ),
            Regex("""^\s*(?:async\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\([^)]*\)\s*(?::\s*[^\{=]+)?\s*\{"""),
        )

    fun listFiles(directory: File, recursive: Boolean, maxFiles: Int = 300): List<File> {
        if (!directory.exists() || !directory.isDirectory) return emptyList()
        val results = mutableListOf<File>()
        fun walk(dir: File) {
            if (results.size >= maxFiles) return
            val children =
                dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: return
            for (child in children) {
                if (results.size >= maxFiles) break
                if (child.isDirectory && child.name in IGNORED_DIRS) continue
                results.add(child)
                if (recursive && child.isDirectory) walk(child)
            }
        }
        walk(directory)
        return results
    }

    fun readFileSlice(workspaceRoot: File, rawPath: String, startLine: Int? = null, endLine: Int? = null): String? {
        val file = PathSafety.resolveSafePath(workspaceRoot, rawPath) ?: return null
        if (!file.isFile) return null
        val allLines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (startLine == null && endLine == null) return allLines.joinToString("\n")
        val fromIdx = ((startLine ?: 1) - 1).coerceIn(0, allLines.size)
        val toIdx = (endLine ?: allLines.size).coerceIn(fromIdx, allLines.size)
        return allLines.subList(fromIdx, toIdx).mapIndexed { i, line -> "${fromIdx + i + 1}: $line" }.joinToString("\n")
    }

    fun prepareWrite(workspaceRoot: File, rawPath: String, newContent: String): FileEditResult? {
        val target = PathSafety.resolveSafePath(workspaceRoot, rawPath) ?: return null
        val oldContent = if (target.isFile) runCatching { target.readText() }.getOrDefault("") else ""
        val (diff, adds, dels) =
            computeUnifiedDiff(PathSafety.relativePath(workspaceRoot, target), oldContent, newContent)
        return FileEditResult(
            path = target.absolutePath,
            relativePath = PathSafety.relativePath(workspaceRoot, target),
            oldContent = oldContent,
            newContent = newContent,
            diffPreview = diff,
            addedLines = adds,
            removedLines = dels,
        )
    }

    fun prepareReplace(
        workspaceRoot: File,
        rawPath: String,
        targetSnippet: String,
        replacement: String,
        replaceAll: Boolean = false,
    ): Result<FileEditResult> = runCatching {
        val target =
            PathSafety.resolveSafePath(workspaceRoot, rawPath) ?: error("Path outside workspace boundaries: $rawPath")
        if (!target.isFile) error("File not found: $rawPath")
        val current = target.readText()
        val updated =
            when {
                current.contains(targetSnippet) -> {
                    if (replaceAll) current.replace(targetSnippet, replacement)
                    else {
                        val first = current.indexOf(targetSnippet)
                        val second = current.indexOf(targetSnippet, first + targetSnippet.length)
                        if (second >= 0) {
                            error(
                                "Target snippet matches multiple locations in ${target.name}; supply more context or set replaceAll=true."
                            )
                        }
                        current.replaceFirst(targetSnippet, replacement)
                    }
                }
                else -> {
                    // Fallback: trimmed-line flexible match
                    val curLines = current.lines()
                    val targetLines = targetSnippet.lines().map { it.trimEnd() }
                    if (targetLines.isEmpty()) error("Empty target snippet")
                    var matchStart = -1
                    for (i in 0..(curLines.size - targetLines.size)) {
                        val matched = targetLines.indices.all { j -> curLines[i + j].trim() == targetLines[j].trim() }
                        if (matched) {
                            matchStart = i
                            break
                        }
                    }
                    if (matchStart < 0) error("Target snippet not found in ${target.name}")
                    val merged = buildList {
                        addAll(curLines.subList(0, matchStart))
                        addAll(replacement.lines())
                        addAll(curLines.subList(matchStart + targetLines.size, curLines.size))
                    }
                    merged.joinToString("\n")
                }
            }
        val rel = PathSafety.relativePath(workspaceRoot, target)
        val (diff, adds, dels) = computeUnifiedDiff(rel, current, updated)
        FileEditResult(
            path = target.absolutePath,
            relativePath = rel,
            oldContent = current,
            newContent = updated,
            diffPreview = diff,
            addedLines = adds,
            removedLines = dels,
        )
    }

    fun applyEdit(edit: FileEditResult) {
        val file = File(edit.path)
        file.parentFile?.mkdirs()
        file.writeText(edit.newContent)
    }

    fun deletePath(workspaceRoot: File, rawPath: String): String {
        val target =
            PathSafety.resolveSafePath(workspaceRoot, rawPath)
                ?: return "error: path outside workspace boundaries: $rawPath"
        if (!target.exists()) return "error: not found: $rawPath"
        if (target.canonicalFile == workspaceRoot.canonicalFile) {
            return "error: cannot delete workspace root"
        }
        val ok = if (target.isDirectory) target.deleteRecursively() else target.delete()
        return if (ok) "deleted ${PathSafety.relativePath(workspaceRoot, target)}" else "error: delete failed"
    }

    fun grepSearch(
        workspaceRoot: File,
        query: String,
        limit: Int = 80,
        subPath: String? = null,
        isRegex: Boolean = false,
    ): List<SearchHit> {
        if (query.isBlank() || limit <= 0) return emptyList()
        val root =
            if (subPath.isNullOrBlank()) workspaceRoot
            else PathSafety.resolveSafePath(workspaceRoot, subPath) ?: return emptyList()
        val regex = if (isRegex) runCatching { Regex(query) }.getOrNull() ?: return emptyList() else null
        val hits = mutableListOf<SearchHit>()
        val files = collectSearchableFiles(root, maxFiles = 2500)
        for (file in files) {
            if (hits.size >= limit) break
            if (!isProbablyTextFile(file)) continue
            runCatching {
                file.useLines { lines ->
                    var lineNum = 0
                    for (line in lines) {
                        lineNum++
                        val matched =
                            if (regex != null) regex.containsMatchIn(line) else line.contains(query, ignoreCase = true)
                        if (matched) {
                            hits.add(
                                SearchHit(
                                    file = PathSafety.relativePath(workspaceRoot, file),
                                    absolutePath = file.absolutePath,
                                    line = lineNum,
                                    preview = line.trim().take(200),
                                )
                            )
                            if (hits.size >= limit) break
                        }
                    }
                }
            }
        }
        return hits
    }

    fun findFiles(workspaceRoot: File, query: String, limit: Int = 100, subPath: String? = null): List<File> {
        val root =
            if (subPath.isNullOrBlank()) workspaceRoot
            else PathSafety.resolveSafePath(workspaceRoot, subPath) ?: return emptyList()
        return collectSearchableFiles(root, maxFiles = 4000)
            .filter { query.isBlank() || PathSafety.relativePath(workspaceRoot, it).contains(query, ignoreCase = true) }
            .take(limit)
    }

    fun searchSymbols(workspaceRoot: File, query: String, limit: Int = 80): List<SymbolHit> {
        val files = collectSearchableFiles(workspaceRoot, maxFiles = 1500)
        val hits = mutableListOf<SymbolHit>()
        for (file in files) {
            if (hits.size >= limit) break
            if (!isProbablyTextFile(file)) continue
            runCatching {
                file.useLines { lines ->
                    var lineNum = 0
                    for (line in lines) {
                        lineNum++
                        for (pattern in SYMBOL_PATTERNS) {
                            val match = pattern.find(line) ?: continue
                            val name = match.groupValues.lastOrNull()?.trim().orEmpty()
                            if (name.isEmpty()) continue
                            if (query.isBlank() || name.contains(query, ignoreCase = true)) {
                                hits.add(
                                    SymbolHit(
                                        name = name,
                                        kind = match.groupValues.getOrNull(1)?.trim().orEmpty(),
                                        file = PathSafety.relativePath(workspaceRoot, file),
                                        line = lineNum,
                                    )
                                )
                                break
                            }
                        }
                        if (hits.size >= limit) break
                    }
                }
            }
        }
        return hits
    }

    fun inspectWorkspace(workspaceRoot: File): WorkspaceInspection {
        val files = collectSearchableFiles(workspaceRoot, maxFiles = 1000)
        val stack = buildList {
            if (File(workspaceRoot, "package.json").exists()) add("Node/Web")
            if (File(workspaceRoot, "build.gradle.kts").exists() || File(workspaceRoot, "build.gradle").exists())
                add("Gradle/JVM")
            if (File(workspaceRoot, "pyproject.toml").exists() || File(workspaceRoot, "requirements.txt").exists())
                add("Python")
            if (File(workspaceRoot, "Cargo.toml").exists()) add("Rust")
            if (File(workspaceRoot, "go.mod").exists()) add("Go")
            if (File(workspaceRoot, "index.html").exists()) add("HTML/JS")
            if (File(workspaceRoot, ".git").exists()) add("Git")
        }
        val tree = buildTreeSummary(workspaceRoot, maxDepth = 3, maxItems = 120)
        val instructionsFile =
            listOf("AGENTS.md", "CLAUDE.md", ".agent/AGENTS.md", ".botix/AGENTS.md")
                .map { File(workspaceRoot, it) }
                .firstOrNull { it.isFile }
        val instructionsText = instructionsFile?.let { runCatching { it.readText().take(8000) }.getOrNull() }
        val skills = discoverSkills(workspaceRoot)
        return WorkspaceInspection(
            rootPath = workspaceRoot.absolutePath,
            fileCount = files.size,
            techStack = stack,
            treeSummary = tree,
            instructionsText = instructionsText,
            skills = skills,
        )
    }

    fun discoverSkills(workspaceRoot: File): List<SkillDescriptor> {
        val roots = listOf(File(workspaceRoot, ".agent/skills"), File(workspaceRoot, ".botix/skills"))
        val out = mutableListOf<SkillDescriptor>()
        roots
            .filter { it.isDirectory }
            .forEach { dir ->
                dir.listFiles()
                    ?.filter { it.isDirectory }
                    ?.forEach { skillDir ->
                        val md = File(skillDir, "SKILL.md")
                        if (md.isFile) {
                            val content = runCatching { md.readText() }.getOrDefault("")
                            val name =
                                Regex("""^name:\s*(.+)$""", RegexOption.MULTILINE)
                                    .find(content)
                                    ?.groupValues
                                    ?.getOrNull(1)
                                    ?.trim() ?: skillDir.name
                            val desc =
                                Regex("""^description:\s*(.+)$""", RegexOption.MULTILINE)
                                    .find(content)
                                    ?.groupValues
                                    ?.getOrNull(1)
                                    ?.trim() ?: ""
                            out.add(
                                SkillDescriptor(
                                    name = name,
                                    description = desc,
                                    path = md.absolutePath,
                                    body = content.take(4000),
                                )
                            )
                        }
                    }
            }
        return out.distinctBy { it.name }
    }

    fun buildTreeSummary(root: File, maxDepth: Int = 3, maxItems: Int = 120): String {
        if (!root.exists()) return ""
        val sb = StringBuilder()
        var count = 0
        fun walk(dir: File, depth: Int, indent: String) {
            if (depth > maxDepth || count >= maxItems) return
            val entries = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: return
            for (entry in entries) {
                if (count >= maxItems) return
                if (entry.isDirectory && entry.name in IGNORED_DIRS) continue
                count++
                sb.append(indent).append(entry.name).append(if (entry.isDirectory) "/" else "").append('\n')
                if (entry.isDirectory && depth < maxDepth) walk(entry, depth + 1, "$indent  ")
            }
        }
        sb.append(root.name).append("/\n")
        walk(root, 1, "  ")
        return sb.toString().trimEnd()
    }

    fun computeUnifiedDiff(label: String, oldText: String, newText: String): Triple<String, Int, Int> {
        val oldLines = if (oldText.isEmpty()) emptyList() else oldText.lines()
        val newLines = if (newText.isEmpty()) emptyList() else newText.lines()
        val m = oldLines.size
        val n = newLines.size

        // Keep Myers/DP diff fast on normal files; fall back cleanly on huge files.
        if (m * n > 250_000) {
            val sb = StringBuilder()
            sb.appendLine("--- a/$label")
            sb.appendLine("+++ b/$label")
            oldLines.take(20).forEach { sb.appendLine("-$it") }
            newLines.take(30).forEach { sb.appendLine("+$it") }
            return Triple(sb.toString().trimEnd(), newLines.size, oldLines.size)
        }

        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] =
                    if (oldLines[i] == newLines[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
            }
        }

        val sb = StringBuilder()
        sb.appendLine("--- a/$label")
        sb.appendLine("+++ b/$label")
        var i = 0
        var j = 0
        var adds = 0
        var dels = 0
        var diffLinesPrinted = 0
        while ((i < m || j < n) && diffLinesPrinted < 160) {
            when {
                i < m && j < n && oldLines[i] == newLines[j] -> {
                    if (diffLinesPrinted < 120) {
                        sb.appendLine(" ${oldLines[i]}")
                    }
                    i++
                    j++
                }
                j < n && (i == m || dp[i][j + 1] >= dp[i + 1][j]) -> {
                    sb.appendLine("+${newLines[j]}")
                    adds++
                    diffLinesPrinted++
                    j++
                }
                else -> {
                    sb.appendLine("-${oldLines[i]}")
                    dels++
                    diffLinesPrinted++
                    i++
                }
            }
        }
        return Triple(sb.toString().trimEnd(), adds, dels)
    }

    private fun collectSearchableFiles(root: File, maxFiles: Int): List<File> {
        if (root.isFile) return listOf(root)
        if (!root.isDirectory) return emptyList()
        val files = mutableListOf<File>()
        fun walk(dir: File) {
            if (files.size >= maxFiles) return
            val children = dir.listFiles()?.sortedBy { it.name.lowercase() } ?: return
            for (child in children) {
                if (files.size >= maxFiles) break
                if (child.isDirectory) {
                    if (child.name !in IGNORED_DIRS) walk(child)
                } else {
                    files.add(child)
                }
            }
        }
        walk(root)
        return files
    }

    private fun isProbablyTextFile(file: File): Boolean {
        if (!file.isFile || file.length() > 1_024 * 1_024) return false
        val name = file.name.lowercase()
        val binaryExt =
            setOf(
                ".png",
                ".jpg",
                ".jpeg",
                ".webp",
                ".gif",
                ".ico",
                ".zip",
                ".tar",
                ".gz",
                ".jar",
                ".aar",
                ".apk",
                ".so",
                ".dex",
                ".class",
                ".pdf",
                ".ttf",
                ".otf",
            )
        return !binaryExt.any { name.endsWith(it) }
    }
}
