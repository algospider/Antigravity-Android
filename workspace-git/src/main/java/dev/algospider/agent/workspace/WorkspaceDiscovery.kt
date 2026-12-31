package dev.algospider.agent.workspace

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Paths

/**
 * Discovers project memory files, JIT subdirectory instructions, agent skills, custom markdown subagents, glob matches
 * sorted by mtime, bounded folder structures, and filesystem snapshots across the active Android workspace and user
 * home directories.
 */
object WorkspaceDiscovery {
    /** Priority order within a directory: AGENTS.override.md > AGENTS.md > GEMINI.md > CLAUDE.md. */
    val CONTEXT_FILE_NAMES = listOf("AGENTS.override.md", "AGENTS.md", "GEMINI.md", "CLAUDE.md")

    /**
     * Guidance larger than this is not instruction material and is skipped.
     */
    const val MAX_INSTRUCTION_BYTES = 512 * 1024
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
        val isolation: String? = null,
    )

    data class DiscoveredWorkflowCommand(
        val command: String,
        val title: String,
        val description: String,
        val promptTemplate: String,
        val sourcePath: String,
        val sourceKind: String,
    )

    data class DiscoveredHookEntry(
        val event: String,
        val matcher: String = "*",
        val type: String = "command",
        val command: String = "",
        val pattern: String = "",
        val timeoutMs: Long = 15_000L,
        val description: String = "",
        val sourcePath: String = "",
    )

    data class DiscoveredRuleEntry(val name: String, val path: String, val content: String)

    data class MemoryFileEntry(val filePath: String, val content: String, val scope: MemoryScope)

    enum class MemoryScope {
        GLOBAL,
        EXTENSION,
        PROJECT,
        JIT_SUBDIRECTORY,
        PRIVATE_INDEX,
    }

    data class FileStamp(val size: Long, val modifiedMs: Long)

    data class WorkspaceChange(
        val relativePath: String,
        val size: Long,
        val created: Boolean,
        val deleted: Boolean = false,
    )

    /** Glob search sorted newest-modified first, backed natively by Rust parallel walk when available. */
    fun globFiles(
        rootDir: File,
        pattern: String,
        caseSensitive: Boolean = false,
        respectIgnoreFiles: Boolean = true,
        maxResults: Int = 500,
    ): List<File> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val normalizedPattern = pattern.trim().removePrefix("./")
        val native =
            NativeWorkspaceBridge.globFiles(
                rootPath = rootDir.absolutePath,
                pattern = normalizedPattern,
                caseSensitive = caseSensitive,
                respectIgnore = respectIgnoreFiles,
                maxResults = maxResults,
            )
        if (native != null && native.ok) {
            return native.paths.map(::File)
        }

        val ignoreMatcher = if (respectIgnoreFiles) GitIgnoreMatcher.forRoot(rootDir) else null
        val pathMatcher = buildGlobMatcher(normalizedPattern, caseSensitive)

        val matches = mutableListOf<File>()
        GitIgnoreMatcher.walkFilteredSafe(rootDir, ignoreMatcher, respectIgnoreFiles) { file ->
            if (!file.isFile) return@walkFilteredSafe
            val rel = file.relativeTo(rootDir).invariantSeparatorsPath
            if (pathMatcher.matches(Paths.get(rel))) {
                matches.add(file)
            }
        }
        return matches.sortedByDescending { it.lastModified() }.take(maxResults)
    }

    /**
     * Fuzzy-ranks workspace files using the native `ignore` + `nucleo` matcher when loaded, falling back to substring
     * search on unconfigured host JVMs.
     */
    fun fuzzySearchFiles(
        rootDir: File,
        query: String,
        respectIgnoreFiles: Boolean = true,
        maxResults: Int = 40,
    ): List<File> {
        if (!rootDir.exists() || !rootDir.isDirectory || maxResults <= 0) return emptyList()
        val native =
            NativeWorkspaceBridge.fuzzySearchFiles(
                rootPath = rootDir.absolutePath,
                query = query,
                respectIgnore = respectIgnoreFiles,
                maxResults = maxResults,
            )
        if (native != null && native.ok) {
            return native.matches.mapNotNull { hit -> PathSafety.resolveSafePath(rootDir, hit.relativePath) }
        }
        return WorkspaceFiles.findFiles(rootDir, query, limit = maxResults)
    }

    /** Discovers Starlark `.rules` execution policy files from global and workspace `.agent/rules` directories. */
    fun discoverExecutionPolicyRuleFiles(
        workspaceRoot: File,
        globalConfigDir: File? = null,
    ): List<NativeWorkspaceBridge.StarlarkRuleFileInput> {
        val out = mutableListOf<NativeWorkspaceBridge.StarlarkRuleFileInput>()
        val seen = HashSet<String>()
        val candidateDirs = buildList {
            if (globalConfigDir != null) add(File(globalConfigDir, "rules"))
            add(File(workspaceRoot, ".agent/rules"))
        }
        for (dir in candidateDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.listFiles()
                ?.filter { it.isFile && it.extension.equals("rules", ignoreCase = true) && it.length() in 1..262_144 }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                    if (seen.add(canonical)) {
                        val content = runCatching { file.readText() }.getOrNull()
                        if (!content.isNullOrBlank()) {
                            out.add(NativeWorkspaceBridge.StarlarkRuleFileInput(canonical, content))
                        }
                    }
                }
        }
        return out
    }

    private fun readInstructionFile(file: File): String? {
        if (!file.exists() || !file.isFile) return null
        if (file.length() <= 0L || file.length() > MAX_INSTRUCTION_BYTES) return null
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        if (raw.isBlank() || raw.toByteArray().size > MAX_INSTRUCTION_BYTES) return null
        return raw
    }

    /** Picks the highest-priority instruction file present in [dir] (AGENTS.md > GEMINI.md > CLAUDE.md). */
    private fun firstInstructionInDir(dir: File): File? =
        CONTEXT_FILE_NAMES.asSequence()
            .map { File(dir, it) }
            .firstOrNull { it.isFile && it.length() in 1..MAX_INSTRUCTION_BYTES }

    /** Nearest ancestor containing `.git`, falling back to [start]. */
    private fun findProjectRoot(start: File): File {
        val canonicalStart = runCatching { start.canonicalFile }.getOrDefault(start.absoluteFile)
        var cursor: File? = canonicalStart
        var depth = 0
        while (cursor != null && depth < 10) {
            if (File(cursor, ".git").exists()) return cursor
            val parent = cursor.parentFile
            if (parent == null || parent == cursor) break
            cursor = parent
            depth++
        }
        return canonicalStart
    }

    /** Walks from [start] up to [stop] inclusively, nearest directory first. */
    private fun ancestorsNearestFirst(start: File, stop: File): List<File> {
        val startCanonical = runCatching { start.canonicalFile }.getOrDefault(start.absoluteFile)
        val stopCanonical = runCatching { stop.canonicalFile }.getOrDefault(stop.absoluteFile)
        val dirs = mutableListOf<File>()
        var cursor: File? = startCanonical
        while (cursor != null) {
            dirs.add(cursor)
            if (cursor == stopCanonical) break
            val parent = cursor.parentFile ?: break
            if (parent == cursor) break
            cursor = parent
        }
        return dirs
    }

    /**
     * Discovers global and project instruction files (AGENTS.md, GEMINI.md, CLAUDE.md) for a workspace: selects the
     * highest-priority instruction file per directory, walking from the workspace up to the git project root,
     * nearest-to-farthest, with a 512 KiB size cap.
     */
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
            val raw = readInstructionFile(file) ?: return
            val resolved = resolveMarkdownImports(raw, file.parentFile ?: workspaceRoot, mutableSetOf(canonical))
            result.add(MemoryFileEntry(canonical, resolved, scope))
        }

        if (globalConfigDir != null) {
            firstInstructionInDir(globalConfigDir)?.let { addFile(it, MemoryScope.GLOBAL) }
            addRuleDirectory(File(globalConfigDir, "rules"), MemoryScope.GLOBAL, ::addFile)
        }

        if (workspaceRoot.exists() && workspaceRoot.isDirectory) {
            val rootCanonical = runCatching { workspaceRoot.canonicalFile }.getOrDefault(workspaceRoot.absoluteFile)
            val projectRoot = findProjectRoot(workspaceRoot)
            for (dir in ancestorsNearestFirst(workspaceRoot, projectRoot)) {
                firstInstructionInDir(dir)?.let { addFile(it, MemoryScope.PROJECT) }
                if (dir == rootCanonical) {
                    CONTEXT_FILE_NAMES.forEach { name ->
                        addFile(File(workspaceRoot, ".gemini/$name"), MemoryScope.PROJECT)
                    }
                }
            }
            listOf(".agent/rules", ".clinerules", ".cline/rules", ".claude/rules").forEach { dirRel ->
                addRuleDirectory(File(workspaceRoot, dirRel), MemoryScope.PROJECT, ::addFile)
            }
        }

        if (privateProjectMemoryDir != null) {
            addFile(File(privateProjectMemoryDir, "MEMORY.md"), MemoryScope.PRIVATE_INDEX)
        }

        return result
    }

    private fun addRuleDirectory(dir: File, scope: MemoryScope, addFile: (File, MemoryScope) -> Unit) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()
            ?.filter { it.isFile && (it.extension.equals("md", true) || it.extension.equals("txt", true)) }
            ?.sortedBy { it.name }
            ?.forEach { file -> addFile(file, scope) }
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
            val candidate = firstInstructionInDir(dir) ?: continue
            val canonical = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
            if (!alreadyLoadedPaths.add(canonical)) continue
            val content = readInstructionFile(candidate) ?: continue
            val expanded = resolveMarkdownImports(content, dir, mutableSetOf(canonical))
            discovered.add(MemoryFileEntry(canonical, expanded, MemoryScope.JIT_SUBDIRECTORY))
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
            isolation = fm["isolation"]?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /**
     * Discovers user & workspace slash workflows/commands across `.agent/workflows/`, `.clinerules/workflows/`,
     * `.claude/commands/`, and `.gemini/commands/**/*.toml` (`/` + namespace:name).
     */
    fun discoverCustomCommands(workspaceRoot: File, globalConfigDir: File? = null): List<DiscoveredWorkflowCommand> {
        val byCmd = LinkedHashMap<String, DiscoveredWorkflowCommand>()

        fun scanMarkdownDir(dir: File, kind: String) {
            if (!dir.exists() || !dir.isDirectory) return
            dir.walkTopDown()
                .maxDepth(4)
                .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                .sortedBy { it.path }
                .forEach { file ->
                    val rel = file.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".md").removeSuffix(".MD")
                    val cmdName = "/" + rel.replace('/', ':').lowercase().replace(Regex("[^a-z0-9_:-]+"), "-")
                    val raw = runCatching { file.readText() }.getOrNull()?.trim().orEmpty()
                    if (raw.isEmpty()) return@forEach
                    val fmMatch = FRONTMATTER_REGEX.find(raw)
                    val fm = fmMatch?.let { parseFrontmatterMap(it.groupValues[1]) }.orEmpty()
                    val body = fmMatch?.groupValues?.getOrNull(2)?.trim().takeIf { !it.isNullOrEmpty() } ?: raw
                    val title =
                        fm["title"]?.takeIf { it.isNotBlank() }
                            ?: file.nameWithoutExtension.replace('-', ' ').replace('_', ' ').replaceFirstChar {
                                it.uppercase()
                            }
                    val desc =
                        fm["description"]?.takeIf { it.isNotBlank() }
                            ?: body.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.take(100)
                            ?: "Custom $kind workflow"
                    byCmd[cmdName] =
                        DiscoveredWorkflowCommand(
                            command = cmdName,
                            title = title,
                            description = desc,
                            promptTemplate = body,
                            sourcePath = file.absolutePath,
                            sourceKind = kind,
                        )
                }
        }

        fun scanTomlCommandsDir(dir: File, kind: String) {
            if (!dir.exists() || !dir.isDirectory) return
            dir.walkTopDown()
                .maxDepth(4)
                .filter { it.isFile && it.extension.equals("toml", ignoreCase = true) }
                .sortedBy { it.path }
                .forEach { file ->
                    val rel = file.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".toml").removeSuffix(".TOML")
                    val cmdName = "/" + rel.replace('/', ':').lowercase().replace(Regex("[^a-z0-9_:-]+"), "-")
                    val raw = runCatching { file.readText() }.getOrNull().orEmpty()
                    val parsed = parseSimpleTomlCommand(raw) ?: return@forEach
                    val title =
                        parsed.first.ifBlank {
                            rel.replace('/', ' ').replace('-', ' ').replaceFirstChar { it.uppercase() }
                        }
                    byCmd[cmdName] =
                        DiscoveredWorkflowCommand(
                            command = cmdName,
                            title = title,
                            description = parsed.second.ifBlank { "TOML command (${file.name})" },
                            promptTemplate = parsed.third,
                            sourcePath = file.absolutePath,
                            sourceKind = kind,
                        )
                }
        }

        if (globalConfigDir != null) {
            scanMarkdownDir(File(globalConfigDir, "workflows"), "Global")
            scanTomlCommandsDir(File(globalConfigDir, "commands"), "Gemini CLI")
        }
        scanMarkdownDir(File(workspaceRoot, ".agent/workflows"), "Workspace")
        scanMarkdownDir(File(workspaceRoot, ".clinerules/workflows"), "Cline")
        scanMarkdownDir(File(workspaceRoot, ".claude/commands"), "Claude")
        scanTomlCommandsDir(File(workspaceRoot, ".gemini/commands"), "Gemini CLI")

        return byCmd.values.toList()
    }

    /** Discovers lifecycle hook definitions from `.agent/hooks.json`, `.gemini/hooks.json`, or `.claude/hooks.json`. */
    fun discoverHooks(workspaceRoot: File, globalConfigDir: File? = null): List<DiscoveredHookEntry> {
        val candidates = buildList {
            if (globalConfigDir != null) {
                add(File(globalConfigDir, "hooks.json"))
            }
            add(File(workspaceRoot, ".agent/hooks.json"))
            add(File(workspaceRoot, ".gemini/hooks.json"))
            add(File(workspaceRoot, ".claude/hooks.json"))
        }
        val out = mutableListOf<DiscoveredHookEntry>()
        for (file in candidates) {
            if (!file.exists() || !file.isFile) continue
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            runCatching {
                val rootEl = kotlinx.serialization.json.Json.parseToJsonElement(text)
                val obj = rootEl as? kotlinx.serialization.json.JsonObject ?: return@runCatching
                val hooksObj = (obj["hooks"] as? kotlinx.serialization.json.JsonObject) ?: obj
                for ((rawEvent, value) in hooksObj) {
                    val normEvent = normalizeHookEventName(rawEvent)
                    val arr = value as? kotlinx.serialization.json.JsonArray ?: continue
                    for (entryEl in arr) {
                        val entryObj = entryEl as? kotlinx.serialization.json.JsonObject ?: continue
                        val groupMatcher =
                            (entryObj["matcher"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf {
                                it.isNotBlank()
                            } ?: "*"
                        val nestedHooks = entryObj["hooks"] as? kotlinx.serialization.json.JsonArray
                        val items =
                            nestedHooks?.mapNotNull { it as? kotlinx.serialization.json.JsonObject } ?: listOf(entryObj)
                        for (item in items) {
                            val type = (item["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "command"
                            val cmd = (item["command"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                            val pattern =
                                (item["pattern"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                            if (cmd.isBlank() && pattern.isBlank()) continue
                            val timeout =
                                (item["timeout"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                                    ?: 15_000L
                            val desc =
                                (item["description"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                                    ?: (item["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                            val matcher =
                                (item["matcher"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: groupMatcher
                            out.add(
                                DiscoveredHookEntry(
                                    event = normEvent,
                                    matcher = matcher,
                                    type = type,
                                    command = cmd,
                                    pattern = pattern,
                                    timeoutMs = timeout.coerceIn(500L, 60_000L),
                                    description = desc,
                                    sourcePath = file.absolutePath,
                                )
                            )
                        }
                    }
                }
            }
        }
        return out
    }

    private fun normalizeHookEventName(raw: String): String =
        when (raw.trim().lowercase()) {
            "pretooluse",
            "beforetool",
            "before_tool" -> "BeforeTool"
            "posttooluse",
            "aftertool",
            "after_tool" -> "AfterTool"
            "userpromptsubmit",
            "beforeagent",
            "before_agent" -> "BeforeAgent"
            "stop",
            "afteragent",
            "after_agent" -> "AfterAgent"
            "precompact",
            "precompress",
            "pre_compress" -> "PreCompress"
            else -> raw.trim()
        }

    private fun parseSimpleTomlCommand(raw: String): Triple<String, String, String>? {
        val multiTriple = Regex("""prompt\s*=\s*\"\"\"([\s\S]*?)\"\"\"|prompt\s*=\s*'''([\s\S]*?)'''""").find(raw)
        val prompt =
            if (multiTriple != null) {
                (multiTriple.groupValues[1].ifEmpty { multiTriple.groupValues[2] }).trim()
            } else {
                Regex("""(?m)^prompt\s*=\s*["']([^"'\n]+)["']""").find(raw)?.groupValues?.get(1)?.trim() ?: ""
            }
        if (prompt.isBlank()) return null
        val desc =
            Regex("""(?m)^description\s*=\s*["']([^"'\n]+)["']""").find(raw)?.groupValues?.get(1)?.trim().orEmpty()
        val title = Regex("""(?m)^title\s*=\s*["']([^"'\n]+)["']""").find(raw)?.groupValues?.get(1)?.trim().orEmpty()
        return Triple(title, desc, prompt)
    }

    /** Bounded ASCII directory tree renderer for workspace structure previews. */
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

    /** Before/after workspace file stamp diff to verify actual deliverables. */
    fun snapshotWorkspace(rootDir: File, maxFiles: Int = 4000): Map<String, FileStamp> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, FileStamp>()
        val queue = ArrayDeque<File>().apply { add(rootDir) }
        val visited = HashSet<String>()
        while (queue.isNotEmpty() && out.size < maxFiles) {
            val dir = queue.removeFirst()
            val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: continue
            if (!visited.add(canonical)) continue
            val children = dir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                if (child.name in DEFAULT_EXCLUDED_DIRS || child.name == ".DS_Store") continue
                if (child.isDirectory) {
                    if (!java.nio.file.Files.isSymbolicLink(child.toPath())) {
                        queue.add(child)
                    }
                } else if (child.isFile) {
                    out[child.relativeTo(rootDir).invariantSeparatorsPath] =
                        FileStamp(child.length(), child.lastModified())
                    if (out.size >= maxFiles) break
                }
            }
        }
        return out
    }

    fun diffSnapshots(
        before: Map<String, FileStamp>,
        after: Map<String, FileStamp>,
        includeDeletes: Boolean = false,
    ): List<WorkspaceChange> {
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
        if (!includeDeletes) return created + changed
        val deleted =
            before
                .filterKeys { it !in after }
                .keys
                .map { path -> WorkspaceChange(path, size = 0L, created = false, deleted = true) }
                .sortedBy { it.relativePath }
        return created + changed + deleted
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
            val target = if (caseSensitive) path else Paths.get(path.toString().lowercase())
            matchers.any { it.matches(target) }
        }
    }
}
