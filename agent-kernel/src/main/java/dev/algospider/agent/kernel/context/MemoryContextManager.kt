package dev.algospider.agent.kernel.context

import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Phase-structured episodic experience card following `REM` (`arXiv:2610.27377v1`) & `Verified Experience`
 * (`arXiv:2612.07455`): ~300-tok problem -> root_cause -> verified_solution cards indexed by concise header, with full
 * implementation steps retrieved on demand.
 */
@Serializable
data class ExperienceCard(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val problem: String,
    val rootCause: String,
    val verifiedSolution: String,
    val tags: List<String> = emptyList(),
    val verified: Boolean = true,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Manages tiered memory (`GLOBAL`, `PROJECT`, `PRIVATE_INDEX`, `JIT_SUBDIRECTORY`) and verified episodic experience
 * cards without duplicating facts.
 */
class MemoryContextManager(
    private val workspaceRootProvider: () -> File,
    private val globalConfigDir: File? = null,
    private val privateMemoryDir: File? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    data class InstructionChange(
        val before: WorkspaceDiscovery.MemoryFileEntry,
        val after: WorkspaceDiscovery.MemoryFileEntry,
    )

    data class InstructionDelta(
        val added: List<WorkspaceDiscovery.MemoryFileEntry> = emptyList(),
        val changed: List<InstructionChange> = emptyList(),
        val removed: List<WorkspaceDiscovery.MemoryFileEntry> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = added.isEmpty() && changed.isEmpty() && removed.isEmpty()

        /** Formats a compact delta notice instead of re-sending full instruction files on mid-session edits. */
        fun formatForModel(): String {
            val parts = mutableListOf<String>()
            removed.forEach { parts += "The instructions from ${it.filePath} no longer apply." }
            added.forEach { entry ->
                parts += "New instructions apply from:\nInstructions from: ${entry.filePath}\n${entry.content.trim()}"
            }
            changed.forEach { change ->
                val replacement =
                    "The instructions changed:\nInstructions from: ${change.after.filePath}\n${change.after.content.trim()}"
                val diff = InstructionDiff.unified(change.after.filePath, change.before.content, change.after.content)
                val diffBlock =
                    if (diff.isNotBlank()) {
                        "The instructions from ${change.after.filePath} changed. Here's the diff:\n```diff\n$diff\n```"
                    } else {
                        ""
                    }
                parts += if (diffBlock.isNotBlank() && diffBlock.length < replacement.length) diffBlock else replacement
            }
            return parts.joinToString("\n\n")
        }
    }

    private val loadedPaths = LinkedHashSet<String>()
    private var cachedEntries: List<WorkspaceDiscovery.MemoryFileEntry> = emptyList()
    private var lastInstructionSnapshot: LinkedHashMap<String, WorkspaceDiscovery.MemoryFileEntry>? = null

    private fun experiencesFile(): File =
        File(globalConfigDir ?: privateMemoryDir ?: workspaceRootProvider(), "experiences.jsonl")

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

    /**
     * Refreshes instructions and returns a delta against the last snapshot (null on initial priming or no change)
     * so mid-session edits surface as concise notices.
     */
    @Synchronized
    fun refreshWithChanges(): InstructionDelta? {
        val entries = refresh()
        val current = LinkedHashMap<String, WorkspaceDiscovery.MemoryFileEntry>()
        entries.forEach { current[it.filePath] = it }
        val previous = lastInstructionSnapshot
        lastInstructionSnapshot = current
        if (previous == null) return null
        val added = current.values.filter { it.filePath !in previous }
        val removed = previous.values.filter { it.filePath !in current }
        val changed =
            current.values.mapNotNull { cur ->
                val before = previous[cur.filePath] ?: return@mapNotNull null
                if (before.content != cur.content) InstructionChange(before, cur) else null
            }
        val delta = InstructionDelta(added = added, changed = changed, removed = removed)
        return delta.takeUnless { it.isEmpty }
    }

    fun formatForPrompt(): String {
        val entries = getLoadedEntries()
        val expHeaders = listExperienceCards().takeLast(8)
        val memBudgetChars = DEFAULT_PROJECT_DOC_MAX_BYTES
        val memPart = buildString {
            var used = 0
            for (entry in entries) {
                val section = "### [${entry.scope}] ${entry.filePath}\n${entry.content.trim()}"
                val sep = if (isNotEmpty()) 2 else 0
                if (used + sep + section.length > memBudgetChars) {
                    val remaining = (memBudgetChars - used - sep - 80).coerceAtLeast(0)
                    if (sep > 0) append("\n\n")
                    if (remaining > 120) {
                        append(section.take(remaining)).append("\n...[instructions truncated at 32 KiB limit]")
                    } else {
                        append("...[additional instruction files truncated at 32 KiB limit]")
                    }
                    break
                }
                if (sep > 0) append("\n\n")
                append(section)
                used += sep + section.length
            }
        }
        val expPart =
            if (expHeaders.isEmpty()) {
                ""
            } else {
                buildString {
                        appendLine("### [VERIFIED_EXPERIENCE_INDEX] (use `recall_memory` for full fix recipe)")
                        expHeaders.forEach { c ->
                            append("- **").append(c.title).append("**")
                            if (c.tags.isNotEmpty()) append(" [").append(c.tags.joinToString(", ")).append("]")
                            append(": ").append(c.problem.take(90)).append('\n')
                        }
                    }
                    .trim()
            }
        return listOf(memPart, expPart).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    private companion object {
        private const val DEFAULT_PROJECT_DOC_MAX_BYTES = 32 * 1024
    }

    @Synchronized
    fun listExperienceCards(): List<ExperienceCard> {
        val file = experiencesFile()
        if (!file.isFile) return emptyList()
        return runCatching {
                file.readLines().mapNotNull { line ->
                    val t = line.trim()
                    if (t.isEmpty()) null else runCatching { json.decodeFromString<ExperienceCard>(t) }.getOrNull()
                }
            }
            .getOrDefault(emptyList())
    }

    @Synchronized
    fun saveExperienceCard(card: ExperienceCard): ExperienceCard {
        val file = experiencesFile()
        file.parentFile?.mkdirs()
        file.appendText(json.encodeToString(card) + "\n")
        return card
    }

    fun searchExperienceCards(query: String, limit: Int = 5): List<Bm25Search.ScoredDocument<ExperienceCard>> {
        val cards = listExperienceCards()
        if (cards.isEmpty()) return emptyList()
        val docs =
            cards.map { c ->
                Bm25Search.Document(
                    item = c,
                    text =
                        "${c.title}\n${c.problem}\n${c.rootCause}\n${c.verifiedSolution}\n${c.tags.joinToString(" ")}",
                    titleBoostText = c.title,
                )
            }
        return Bm25Search.rankDocuments(query, docs, limit = limit)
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
