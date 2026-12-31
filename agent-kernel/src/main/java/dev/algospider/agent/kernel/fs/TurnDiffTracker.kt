package dev.algospider.agent.kernel.fs

import dev.algospider.agent.workspace.NativeWorkspaceBridge
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File
import kotlinx.serialization.Serializable

@Serializable
data class TurnDiffFileEntry(
    val relativePath: String,
    val status: String,
    val renamedFrom: String? = null,
    val addedLines: Int = 0,
    val removedLines: Int = 0,
)

data class TurnDiffSummary(
    val files: List<TurnDiffFileEntry>,
    val totalAdded: Int,
    val totalRemoved: Int,
    val unifiedDiff: String,
)

/**
 * In-memory net turn diff tracker (modeled on desktop TurnDiffTracker): records baseline & latest content across
 * `write_file`, `replace`, `apply_patch`, and `delete_file` calls in a single agent turn, eliding edits that revert
 * back to baseline and rendering one unified turn diff via `NativeWorkspaceBridge.computeNetTurnDiff`.
 */
class TurnDiffTracker(private val workspaceRoot: File) {
    private val lock = Any()
    private val baselineByPath = LinkedHashMap<String, String?>()
    private val currentByPath = LinkedHashMap<String, String?>()
    private val originByCurrentPath = LinkedHashMap<String, String>()

    fun recordEdit(file: File, beforeExisted: Boolean, beforeContent: String, afterContent: String) {
        val rel = PathSafety.relativePath(workspaceRoot, file)
        if (rel.startsWith("..") || File(rel).isAbsolute) return
        synchronized(lock) {
            if (!baselineByPath.containsKey(rel)) {
                baselineByPath[rel] = if (beforeExisted) beforeContent else null
            }
            currentByPath[rel] = afterContent
        }
    }

    fun recordMove(fromFile: File, toFile: File, beforeContent: String, afterContent: String) {
        val fromRel = PathSafety.relativePath(workspaceRoot, fromFile)
        val toRel = PathSafety.relativePath(workspaceRoot, toFile)
        if (fromRel.startsWith("..") || toRel.startsWith("..")) return
        if (fromRel == toRel) {
            recordEdit(toFile, beforeExisted = true, beforeContent = beforeContent, afterContent = afterContent)
            return
        }
        synchronized(lock) {
            val originalPath = originByCurrentPath.remove(fromRel) ?: fromRel
            if (!baselineByPath.containsKey(originalPath)) {
                baselineByPath[originalPath] = beforeContent
            }
            currentByPath.remove(fromRel)
            originByCurrentPath[toRel] = originalPath
            currentByPath[toRel] = afterContent
        }
    }

    fun recordDelete(file: File, beforeContent: String) {
        val rel = PathSafety.relativePath(workspaceRoot, file)
        if (rel.startsWith("..") || File(rel).isAbsolute) return
        synchronized(lock) {
            val origin = originByCurrentPath.remove(rel)
            if (origin != null) {
                currentByPath[origin] = null
                currentByPath.remove(rel)
            } else {
                if (!baselineByPath.containsKey(rel)) {
                    baselineByPath[rel] = beforeContent
                }
                currentByPath[rel] = null
            }
        }
    }

    fun buildSummary(): TurnDiffSummary? {
        val inputs =
            synchronized(lock) {
                if (currentByPath.isEmpty()) return null
                val out = mutableListOf<NativeWorkspaceBridge.TurnFileChangeInput>()
                val consumedBaselines = HashSet<String>()

                for ((curPath, afterText) in currentByPath) {
                    val origin = originByCurrentPath[curPath]
                    val baselineKey = origin ?: curPath
                    consumedBaselines.add(baselineKey)
                    val beforeText = baselineByPath[baselineKey]
                    out.add(
                        NativeWorkspaceBridge.TurnFileChangeInput(
                            relativePath = curPath,
                            renamedFrom = origin?.takeIf { it != curPath },
                            beforeContent = beforeText,
                            afterContent = afterText,
                        )
                    )
                }

                // Anything moved/deleted whose baseline wasn't matched as a current key
                for ((origPath, beforeText) in baselineByPath) {
                    if (origPath !in consumedBaselines && !currentByPath.containsKey(origPath)) {
                        val afterMoved = currentByPath.entries.any { originByCurrentPath[it.key] == origPath }
                        if (!afterMoved) {
                            out.add(
                                NativeWorkspaceBridge.TurnFileChangeInput(
                                    relativePath = origPath,
                                    renamedFrom = null,
                                    beforeContent = beforeText,
                                    afterContent = null,
                                )
                            )
                        }
                    }
                }
                out
            }

        if (inputs.isEmpty()) return null

        val native = NativeWorkspaceBridge.computeNetTurnDiff(inputs, contextRadius = 3)
        if (native != null && native.ok) {
            if (native.files.isEmpty()) return null
            return TurnDiffSummary(
                files =
                    native.files.map { f ->
                        TurnDiffFileEntry(
                            relativePath = f.relativePath,
                            status = f.status,
                            renamedFrom = f.renamedFrom,
                            addedLines = f.addedLines,
                            removedLines = f.removedLines,
                        )
                    },
                totalAdded = native.totalAdded,
                totalRemoved = native.totalRemoved,
                unifiedDiff = native.unifiedDiff,
            )
        }

        // Kotlin fallback when host native lib is unavailable.
        val entries = mutableListOf<TurnDiffFileEntry>()
        val diffBlocks = mutableListOf<String>()
        var totalAdded = 0
        var totalRemoved = 0
        for (item in inputs.sortedBy { it.relativePath }) {
            val before = item.beforeContent
            val after = item.afterContent
            if (before == null && after == null) continue
            if (before == after && item.renamedFrom == null) continue
            val status =
                when {
                    before == null -> "added"
                    after == null -> "deleted"
                    item.renamedFrom != null -> "renamed"
                    else -> "modified"
                }
            val (diff, adds, dels) =
                WorkspaceFiles.computeUnifiedDiff(item.relativePath, before.orEmpty(), after.orEmpty())
            totalAdded += adds
            totalRemoved += dels
            entries.add(
                TurnDiffFileEntry(
                    relativePath = item.relativePath,
                    status = status,
                    renamedFrom = item.renamedFrom,
                    addedLines = adds,
                    removedLines = dels,
                )
            )
            if (diff.isNotBlank()) diffBlocks.add(diff)
        }
        if (entries.isEmpty()) return null
        return TurnDiffSummary(
            files = entries,
            totalAdded = totalAdded,
            totalRemoved = totalRemoved,
            unifiedDiff = diffBlocks.joinToString("\n\n"),
        )
    }
}
