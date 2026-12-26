package dev.algospider.agent.workspace

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Path

/**
 * Discovers project memory files, JIT subdirectory instructions, agent skills, custom markdown subagents, glob matches
 * sorted by mtime, bounded folder structures, and filesystem snapshots across the active Android workspace and user
 * home directories.
 */
object WorkspaceDiscovery {
    val CONTEXT_FILE_NAMES = listOf("GEMINI.md", "AGENTS.md", "CLAUDE.md")
    val DEFAULT_EXCLUDED_DIRS =
        setOf(
            ".git",
            ".gradle",
            "build",
            "dist",
            "node_modules",
            "__pycache__",
            ".venv",
            ".idea",
            ".vscode",
            ".dsh",
            "out",
            "target",
        )

    private val FRONTMATTER_REGEX = Regex("""^\uFEFF?---[ \t]*\r?\n([\s\S]*?)\r?\n---[ \t]*(?:\r?\n([\s\S]*))?$""")

    data class DiscoveredSkill(
        val name: String,
        val description: String,
        val location: String,
        val body: String,
        val isBuiltin: Boolean = false,
    )

    data class DiscoveredSubagent(
        val name: String,
        val displayName: String,
        val description: String,
        val systemPrompt: String,
        val tools: List<String> = emptyList(),
        val model: String? = null,
        val maxTurns: Int? = null,
        val maxTimeMinutes: Int? = null,
        val location: String,
    )

    data class MemoryFileEntry(val filePath: String, val content: String, val scope: MemoryScope)

    enum class MemoryScope {
        GLOBAL,
        EXTENSION,
        PROJECT,
        JIT_SUBDIRECTORY,
        PRIVATE_INDEX,
    }

    data class FileStamp(val size: Long, val modifiedMs: Long)

    data class WorkspaceChange(val relativePath: String, val size: Long, val created: Boolean)

    /** Glob search sorted newest-modified first, matching gemini-cli's `glob` tool semantics. */
    fun globFiles(
        rootDir: File,
        pattern: String,
        caseSensitive: Boolean = false,
        respectIgnoreFiles: Boolean = true,
        maxResults: Int = 500,
    ): List<File> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val normalizedPattern = pattern.trim().removePrefix("./")
        val ignoreMatchers =
            if (respectIgnoreFiles) {
                loadIgnoreMatchers(rootDir)
            } else {
                emptyList()
            }
        val pathMatcher = buildGlobMatcher(normalizedPattern, caseSensitive)

        val matches = mutableListOf<File>()
        walkFiltered(rootDir, rootDir, ignoreMatchers, respectIgnoreFiles) { file ->
            if (!file.isFile) return@walkFiltered
            val rel = file.relativeTo(rootDir).invariantSeparatorsPath
            if (pathMatcher.matches(Path.of(rel))) {
                matches.add(file)
            }
        }
        return matches.sortedByDescending { it.lastModified() }.take(maxResults)
    }

    /** Discovers root/ancestor and top-level memory files (GEMINI.md, AGENTS.md, CLAUDE.md) for a workspace. */
    fun discoverProjectMemory(
        workspaceRoot: File,
        globalConfigDir: File? = null,
        privateProjectMemoryDir: File? = null,
    ): List<MemoryFileEntry> {
        val seenCanonical = LinkedHashSet<String>()
        val result = mutableListOf<MemoryFileEntry>()

        fun addFile(file: File, scope: MemoryScope) {
            if (!file.exists() || !file.isFile) return
            val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (!seenCanonical.add(canonical)) return
            val raw = runCatching { file.readText() }.getOrNull() ?: return
            if (raw.isBlank()) return
            val resolved = resolveMarkdownImports(raw, file.parentFile ?: workspaceRoot, mutableSetOf(canonical))
            result.add(MemoryFileEntry(canonical, resolved, scope))
        }

        if (globalConfigDir != null) {
            CONTEXT_FILE_NAMES.forEach { name -> addFile(File(globalConfigDir, name), MemoryScope.GLOBAL) }
        }

        if (workspaceRoot.exists() && workspaceRoot.isDirectory) {
            CONTEXT_FILE_NAMES.forEach { name ->
                addFile(File(workspaceRoot, name), MemoryScope.PROJECT)
                addFile(File(workspaceRoot, ".gemini/$name"), MemoryScope.PROJECT)
            }
        }

        if (privateProjectMemoryDir != null) {
            addFile(File(privateProjectMemoryDir, "MEMORY.md"), MemoryScope.PRIVATE_INDEX)
        }

        return result
    }

    /** Discovers JIT subdirectory instruction files from the workspace root down to [accessedPath]. */
    fun discoverJitSubdirectoryMemory(
        workspaceRoot: File,
        accessedPath: File,
        alreadyLoadedPaths: MutableSet<String>,
    ): List<MemoryFileEntry> {
        val rootCanonical = runCatching { workspaceRoot.canonicalFile }.getOrNull() ?: return emptyList()
        val targetDir =
            runCatching {
                    val f = accessedPath.canonicalFile
                    if (f.isDirectory) f else (f.parentFile ?: f)
                }
                .getOrNull() ?: return emptyList()

        if (!targetDir.path.startsWith(rootCanonical.path)) return emptyList()
        val dirs = mutableListOf<File>()
        var cursor: File? = targetDir
        while (cursor != null && cursor.path.startsWith(rootCanonical.path) && cursor.path != rootCanonical.path) {
            dirs.add(cursor)
            cursor = cursor.parentFile
        }
        dirs.reverse()

        val discovered = mutableListOf<MemoryFileEntry>()
        for (dir in dirs) {
            for (name in CONTEXT_FILE_NAMES) {
                val candidate = File(dir, name)
                if (candidate.exists() && candidate.isFile) {
                    val canonical = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
                    if (alreadyLoadedPaths.add(canonical)) {
                        val content = runCatching { candidate.readText() }.getOrNull()
                        if (!content.isNullOrBlank()) {
                            val expanded = resolveMarkdownImports(content, dir, mutableSetOf(canonical))
                            discovered.add(MemoryFileEntry(canonical, expanded, MemoryScope.JIT_SUBDIRECTORY))
                        }
                    }
                }
            }
        }
        return discovered
    }

    /** Recursively loads SKILL.md manifests from standard user & workspace skill directories. */
    fun discoverSkills(workspaceRoot: File, globalConfigDir: File? = null): List<DiscoveredSkill> {
        val dirs = buildList {
            if (globalConfigDir != null) {
                add(File(globalConfigDir, "skills"))
                add(File(globalConfigDir.parentFile ?: globalConfigDir, ".agents/skills"))
                add(File(globalConfigDir.parentFile ?: globalConfigDir, ".agent/skills"))
            }
            add(File(workspaceRoot, ".gemini/skills"))
            add(File(workspaceRoot, ".agents/skills"))
            add(File(workspaceRoot, ".agent/skills"))
            add(File(workspaceRoot, ".botix/skills"))
        }

        val byName = LinkedHashMap<String, DiscoveredSkill>()
        for (dir in dirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.walkTopDown()
                .maxDepth(4)
                .filter { it.isFile && it.name == "SKILL.md" }
                .sortedBy { it.path }
                .forEach { file -> parseSkillFile(file)?.let { skill -> byName[skill.name] = skill } }
        }
        return byName.values.toList()
    }

    fun parseSkillFile(file: File): DiscoveredSkill? {
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val match = FRONTMATTER_REGEX.find(raw) ?: return null
        val frontmatter = parseFrontmatterMap(match.groupValues[1])
        val name = frontmatter["name"]?.trim().orEmpty()
        val description = frontmatter["description"]?.trim().orEmpty()
        if (name.isEmpty() || description.isEmpty()) return null
        val body = match.groupValues.getOrNull(2)?.trim().orEmpty()
        return DiscoveredSkill(name = name, description = description, location = file.absolutePath, body = body)
    }

    /** Discovers custom subagent markdown definitions in `.gemini/agents/` and `.agent/agents/`. */
    fun discoverSubagents(workspaceRoot: File, globalConfigDir: File? = null): List<DiscoveredSubagent> {
        val dirs = buildList {
            if (globalConfigDir != null) {
                add(File(globalConfigDir, "agents"))
            }
            add(File(workspaceRoot, ".gemini/agents"))
            add(File(workspaceRoot, ".agent/agents"))
        }

        val byName = LinkedHashMap<String, DiscoveredSubagent>()
        for (dir in dirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.listFiles()
                ?.filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?.forEach { file -> parseSubagentFile(file)?.let { agent -> byName[agent.name] = agent } }
        }
        return byName.values.toList()
    }

    fun parseSubagentFile(file: File): DiscoveredSubagent? {
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val match = FRONTMATTER_REGEX.find(raw) ?: return null
        val fm = parseFrontmatterMap(match.groupValues[1])
        val name = fm["name"]?.trim().orEmpty()
        val description = fm["description"]?.trim().orEmpty()
        if (name.isEmpty() || description.isEmpty()) return null
        val displayName = fm["display_name"]?.trim().orEmpty().ifEmpty { name }
        val tools =
            fm["tools"]
                ?.split(',', '\n')
                ?.map { it.trim().trim('-', '[', ']', '"', '\'').trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        return DiscoveredSubagent(
            name = name,
            displayName = displayName,
            description = description,
            systemPrompt = match.groupValues.getOrNull(2)?.trim().orEmpty(),
            tools = tools,
            model = fm["model"]?.trim()?.takeIf { it.isNotEmpty() },
            maxTurns = fm["max_turns"]?.trim()?.toIntOrNull(),
            maxTimeMinutes = fm["max_time_minutes"]?.trim()?.toIntOrNull(),
            location = file.absolutePath,
        )
    }

    /** Bounded ASCII directory tree matching gemini-cli `getFolderStructure`. */
    fun renderFolderStructure(rootDir: File, maxItems: Int = 160): String {
        if (!rootDir.exists() || !rootDir.isDirectory) {
            return "(directory not found: ${rootDir.absolutePath})"
        }
        val lines = mutableListOf("${rootDir.name}/")
        var count = 0

        fun visit(dir: File, prefix: String, depth: Int) {
            if (depth > 5 || count >= maxItems) return
            val children =
                dir.listFiles()
                    ?.filter { it.name !in DEFAULT_EXCLUDED_DIRS && !it.name.startsWith(".DS_Store") }
                    ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                    .orEmpty()
            for ((idx, child) in children.withIndex()) {
                if (count >= maxItems) {
                    lines.add("${prefix}└── ...")
                    return
                }
                count++
                val isLast = idx == children.lastIndex
                val connector = if (isLast) "└── " else "├── "
                val suffix = if (child.isDirectory) "/" else ""
                lines.add("$prefix$connector${child.name}$suffix")
                if (child.isDirectory) {
                    val nextPrefix = prefix + if (isLast) "    " else "│   "
                    visit(child, nextPrefix, depth + 1)
                }
            }
        }

        visit(rootDir, "", 0)
        return lines.joinToString("\n")
    }

    /** Before/after workspace file stamp diff (from Andee DshPlan.snapshot/diff) to verify actual deliverables. */
    fun snapshotWorkspace(rootDir: File, maxFiles: Int = 4000): Map<String, FileStamp> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, FileStamp>()
        val queue = ArrayDeque<File>().apply { add(rootDir) }
        while (queue.isNotEmpty() && out.size < maxFiles) {
            val dir = queue.removeFirst()
            val children = dir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                if (child.name in DEFAULT_EXCLUDED_DIRS || child.name == ".DS_Store") continue
                if (child.isDirectory) {
                    queue.add(child)
                } else if (child.isFile) {
                    out[child.relativeTo(rootDir).invariantSeparatorsPath] =
                        FileStamp(child.length(), child.lastModified())
                    if (out.size >= maxFiles) break
                }
            }
        }
        return out
    }

    fun diffSnapshots(before: Map<String, FileStamp>, after: Map<String, FileStamp>): List<WorkspaceChange> {
        val created =
            after
                .filterKeys { it !in before }
                .map { (path, stamp) -> WorkspaceChange(path, stamp.size, created = true) }
                .sortedBy { it.relativePath }
        val changed =
            after
                .filter { (path, stamp) -> before[path] != null && before[path] != stamp }
                .map { (path, stamp) -> WorkspaceChange(path, stamp.size, created = false) }
                .sortedBy { it.relativePath }
        return created + changed
    }

    internal fun resolveMarkdownImports(
        content: String,
        baseDir: File,
        visitedCanonicalPaths: MutableSet<String>,
        depth: Int = 0,
    ): String {
        if (depth >= 4) return content
        val importRegex = Regex("""^@(\S+\.md)\s*$""", RegexOption.MULTILINE)
        return importRegex.replace(content) { match ->
            val targetRel = match.groupValues[1].trim()
            val targetFile = File(baseDir, targetRel)
            val canonical = runCatching { targetFile.canonicalPath }.getOrNull()
            if (targetFile.exists() && targetFile.isFile && canonical != null && visitedCanonicalPaths.add(canonical)) {
                val imported = runCatching { targetFile.readText() }.getOrDefault("")
                resolveMarkdownImports(imported, targetFile.parentFile ?: baseDir, visitedCanonicalPaths, depth + 1)
            } else {
                match.value
            }
        }
    }

    internal fun parseFrontmatterMap(frontmatter: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val lines = frontmatter.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0 && !line.startsWith(" ") && !line.startsWith("\t") && !line.trimStart().startsWith("-")) {
                val key = line.substring(0, colonIdx).trim().lowercase()
                val rest = line.substring(colonIdx + 1).trim()
                if (rest == "|" || rest == ">" || rest.isEmpty()) {
                    val block = mutableListOf<String>()
                    var j = i + 1
                    while (j < lines.size) {
                        val next = lines[j]
                        if (next.isBlank() || next.startsWith(" ") || next.startsWith("\t")) {
                            block.add(next.trim())
                            j++
                        } else {
                            break
                        }
                    }
                    map[key] = block.joinToString("\n").trim()
                    i = j
                    continue
                } else {
                    map[key] = rest.trim('"', '\'')
                }
            }
            i++
        }
        return map
    }

    private fun walkFiltered(
        dir: File,
        rootDir: File,
        ignoreMatchers: List<Regex>,
        respectIgnore: Boolean,
        onEntry: (File) -> Unit,
    ) {
        val children = dir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (respectIgnore && child.isDirectory && child.name in DEFAULT_EXCLUDED_DIRS) continue
            val rel = child.relativeTo(rootDir).invariantSeparatorsPath
            if (respectIgnore && ignoreMatchers.any { it.matches(rel) || it.matches("$rel/") }) continue
            onEntry(child)
            if (child.isDirectory) {
                walkFiltered(child, rootDir, ignoreMatchers, respectIgnore, onEntry)
            }
        }
    }

    private fun loadIgnoreMatchers(rootDir: File): List<Regex> {
        val files = listOf(File(rootDir, ".gitignore"), File(rootDir, ".geminiignore"))
        val rules = mutableListOf<Regex>()
        for (f in files) {
            if (!f.exists() || !f.isFile) continue
            runCatching { f.readLines() }
                .getOrNull()
                ?.forEach { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) return@forEach
                    rules.add(ignorePatternToRegex(line))
                }
        }
        return rules
    }

    private fun ignorePatternToRegex(pattern: String): Regex {
        val trimmed = pattern.trim().removePrefix("/")
        val escaped = buildString {
            if (!trimmed.contains('/')) append("(?:.*/)?")
            var idx = 0
            while (idx < trimmed.length) {
                val ch = trimmed[idx]
                if (ch == '*' && idx + 1 < trimmed.length && trimmed[idx + 1] == '*') {
                    append(".*")
                    idx += 2
                    if (idx < trimmed.length && trimmed[idx] == '/') idx++
                    continue
                }
                when (ch) {
                    '*' -> append("[^/]*")
                    '?' -> append("[^/]")
                    '.',
                    '(',
                    ')',
                    '+',
                    '|',
                    '^',
                    '$',
                    '@',
                    '%',
                    '{',
                    '}',
                    '[',
                    ']' -> append("\\$ch")
                    else -> append(ch)
                }
                idx++
            }
            if (trimmed.endsWith('/')) append(".*") else append("(?:/.*)?")
        }
        return Regex("^$escaped$")
    }

    private fun buildGlobMatcher(pattern: String, caseSensitive: Boolean): java.nio.file.PathMatcher {
        val clean = pattern.trim().removePrefix("./")
        val fs = FileSystems.getDefault()
        val expandedPatterns =
            buildList {
                    add(clean)
                    if (clean.contains("**/")) {
                        // Treat leading/nested `**/` as zero-or-more directories so `**/*` and `**/*.py` match root
                        // files.
                        add(clean.replace("**/", ""))
                    }
                    if (clean == "**/*") {
                        add("*")
                        add("**")
                    }
                }
                .distinct()
        val matchers =
            expandedPatterns.map { pat ->
                val raw = if (caseSensitive) pat else pat.lowercase()
                fs.getPathMatcher("glob:$raw")
            }
        return java.nio.file.PathMatcher { path ->
            val target = if (caseSensitive) path else Path.of(path.toString().lowercase())
            matchers.any { it.matches(target) }
        }
    }
}
