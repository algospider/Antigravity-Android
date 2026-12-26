package dev.antigravity.mobile.kernel.context

import dev.antigravity.mobile.workspace.WorkspaceDiscovery
import java.io.File

/**
 * Port of gemini-cli `MemoryContextManager` + `save_memory`: manages tiered memory (`GLOBAL`, `PROJECT`,
 * `PRIVATE_INDEX`, `JIT_SUBDIRECTORY`) without duplicate loading, supports appending durable cross-project facts
 * (`GLOBAL`) or repo conventions, and discovers subdirectory GEMINI.md/AGENTS.md on file/directory reads.
 */
class MemoryContextManager(
    private val workspaceRootProvider: () -> File,
    private val globalConfigDir: File? = null,
    private val privateMemoryDir: File? = null,
) {
    private val loadedPaths = LinkedHashSet<String>()
    private var cachedEntries: List<WorkspaceDiscovery.MemoryFileEntry> = emptyList()

    @Synchronized
    fun refresh(): List<WorkspaceDiscovery.MemoryFileEntry> {
        loadedPaths.clear()
        val entries =
            WorkspaceDiscovery.discoverProjectMemory(
                workspaceRoot = workspaceRootProvider(),
                globalConfigDir = globalConfigDir,
                privateProjectMemoryDir = privateMemoryDir,
            )
        entries.forEach { loadedPaths.add(it.filePath) }
        cachedEntries = entries
        return entries
    }

    @Synchronized
    fun getLoadedEntries(): List<WorkspaceDiscovery.MemoryFileEntry> {
        if (cachedEntries.isEmpty()) refresh()
        return cachedEntries
    }

    fun formatForPrompt(): String {
        val entries = getLoadedEntries()
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n\n") { entry ->
            "### [${entry.scope}] ${entry.filePath}\n${entry.content.trim()}"
        }
    }

    @Synchronized
    fun discoverJitContext(accessedFileOrDir: File): String {
        val newlyDiscovered =
            WorkspaceDiscovery.discoverJitSubdirectoryMemory(
                workspaceRoot = workspaceRootProvider(),
                accessedPath = accessedFileOrDir,
                alreadyLoadedPaths = loadedPaths,
            )
        if (newlyDiscovered.isEmpty()) return ""
        cachedEntries = cachedEntries + newlyDiscovered
        return newlyDiscovered.joinToString("\n\n") { entry ->
            "--- From ${entry.filePath} ---\n${entry.content.trim()}"
        }
    }

    @Synchronized
    fun saveMemoryFact(fact: String, scope: String = "global"): File {
        val clean = fact.trim()
        require(clean.isNotEmpty()) { "Memory fact must not be blank" }
        val targetFile =
            when (scope.lowercase()) {
                "project",
                "repo" -> File(workspaceRootProvider(), "GEMINI.md")
                "private" -> File(privateMemoryDir ?: workspaceRootProvider(), "MEMORY.md")
                else -> File(globalConfigDir ?: workspaceRootProvider(), "GEMINI.md")
            }
        targetFile.parentFile?.mkdirs()
        val existing = if (targetFile.exists()) targetFile.readText() else ""
        val bullet = "- $clean"
        val updated =
            when {
                existing.contains(bullet) -> existing
                existing.isBlank() -> "# Agent Memory\n\n## Preferences & Facts\n$bullet\n"
                existing.contains("## Preferences & Facts") -> existing.trimEnd() + "\n$bullet\n"
                else -> existing.trimEnd() + "\n\n## Preferences & Facts\n$bullet\n"
            }
        targetFile.writeText(updated)
        refresh()
        return targetFile
    }
}
