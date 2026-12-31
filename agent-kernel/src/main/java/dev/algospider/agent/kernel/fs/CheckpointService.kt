package dev.algospider.agent.kernel.fs

import dev.algospider.agent.workspace.GitSnapshotStore
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Workspace checkpoint and deterministic rollback manager stored inside `kernel-state/checkpoints/`. Automatically
 * snapshots targeted files before approved mutating edits (`captureAutoBeforeEdit`) and supports manual snapshots and
 * exact byte-level restores (`restoreCheckpoint`), even when the workspace is not a Git repository.
 */
class CheckpointService(
    private val workspaceRootProvider: () -> File,
    private val checkpointsRoot: File,
    private val fileObservationTracker: FileObservationTracker = FileObservationTracker(),
    private val snapshotStore: GitSnapshotStore? = null,
) {
    @Serializable
    data class CheckpointFileState(
        val relativePath: String,
        val existedBefore: Boolean,
        val blobFileName: String? = null,
        val byteCount: Long = 0L,
    )

    @Serializable
    data class CheckpointEntry(
        val id: String,
        val label: String,
        val timestampMs: Long,
        val isAuto: Boolean,
        val files: List<CheckpointFileState>,
    )

    @Serializable private data class Manifest(val entries: List<CheckpointEntry> = emptyList())

    data class RestoreResult(
        val checkpointId: String,
        val label: String,
        val restoredFiles: List<String>,
        val deletedNewFiles: List<String>,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val manifestFile = File(checkpointsRoot, "manifest.json")

    @Synchronized
    fun captureAutoBeforeEdit(toolName: String, paths: List<String>, summary: String): CheckpointEntry? {
        if (paths.isEmpty()) return null
        return runCatching {
                createCheckpoint(label = "Pre-$toolName: ${summary.take(48)}", paths = paths, isAuto = true)
            }
            .getOrNull()
    }

    /**
     * Captures a workspace snapshot immediately before a prompt turn starts so Rewind/Fork can roll back atomically.
     */
    @Synchronized
    fun createTurnSnapshot(turnIndex: Int, promptPreview: String): CheckpointEntry? =
        runCatching {
                createCheckpoint(
                    label = "Turn #${turnIndex + 1}: ${promptPreview.take(44)}",
                    paths = emptyList(),
                    isAuto = true,
                )
            }
            .getOrNull()

    /** Copies checkpoint manifest & blobs to a forked mission's checkpoint directory. */
    @Synchronized
    fun cloneTo(targetCheckpointsRoot: File, upToTimestampMs: Long = Long.MAX_VALUE) {
        val entries = loadManifest().entries.filter { it.timestampMs <= upToTimestampMs }
        targetCheckpointsRoot.mkdirs()
        for (cp in entries) {
            val srcBlobs = File(checkpointsRoot, "blobs/${cp.id}")
            if (srcBlobs.isDirectory) {
                srcBlobs.copyRecursively(File(targetCheckpointsRoot, "blobs/${cp.id}"), overwrite = true)
            }
        }
        File(targetCheckpointsRoot, "manifest.json").writeText(json.encodeToString(Manifest(entries)))
    }

    @Synchronized
    fun createCheckpoint(label: String, paths: List<String> = emptyList(), isAuto: Boolean = false): CheckpointEntry {
        val root = workspaceRootProvider()
        val id = "cp_${System.currentTimeMillis().toString().takeLast(6)}_${UUID.randomUUID().toString().take(4)}"
        val blobDir = File(checkpointsRoot, "blobs/$id").apply { mkdirs() }

        val targetFiles: List<Pair<String, File>> =
            if (paths.isNotEmpty()) {
                paths
                    .mapNotNull { raw ->
                        PathSafety.resolveSafePath(root, raw)?.let { PathSafety.relativePath(root, it) to it }
                    }
                    .distinctBy { it.first }
            } else {
                WorkspaceDiscovery.globFiles(root, "**/*", respectIgnoreFiles = true, maxResults = 140)
                    .filter { it.isFile && it.length() <= 512_000 }
                    .map { PathSafety.relativePath(root, it) to it }
            }

        val states =
            targetFiles.mapIndexed { idx, (rel, file) ->
                if (file.exists() && file.isFile && file.length() <= 2_000_000) {
                    val blobName = "${idx}_${file.name.take(32)}"
                    val blobFile = File(blobDir, blobName)
                    file.copyTo(blobFile, overwrite = true)
                    CheckpointFileState(rel, existedBefore = true, blobFileName = blobName, byteCount = file.length())
                } else {
                    CheckpointFileState(rel, existedBefore = file.exists(), blobFileName = null, byteCount = 0L)
                }
            }

        val entry =
            CheckpointEntry(
                id = id,
                label = label.ifBlank { "Manual checkpoint" },
                timestampMs = System.currentTimeMillis(),
                isAuto = isAuto,
                files = states,
            )

        val current = loadManifest().entries.toMutableList()
        current.add(entry)
        val pruned = pruneOverflow(current)
        saveManifest(Manifest(pruned))
        return entry
    }

    @Synchronized
    fun listCheckpoints(): List<CheckpointEntry> = loadManifest().entries.sortedByDescending { it.timestampMs }

    fun formatCheckpointList(): String {
        val entries = listCheckpoints()
        if (entries.isEmpty()) return "No checkpoints recorded yet for this mission."
        return buildString {
                append("Checkpoints (").append(entries.size).append("):\n")
                entries.forEach { cp ->
                    val tag = if (cp.isAuto) "auto" else "manual"
                    val ts = TIME_FMT.format(Instant.ofEpochMilli(cp.timestampMs).atZone(ZoneId.systemDefault()))
                    append("- ")
                        .append(cp.id)
                        .append(" [")
                        .append(tag)
                        .append(" ")
                        .append(ts)
                        .append("] ")
                        .append(cp.label)
                        .append(" (")
                        .append(cp.files.size)
                        .append(" file(s))\n")
                }
            }
            .trimEnd()
    }

    @Synchronized
    fun restoreCheckpoint(checkpointId: String): RestoreResult {
        val entries = loadManifest().entries
        val cp = entries.firstOrNull { it.id == checkpointId.trim() } ?: error("Checkpoint '$checkpointId' not found.")
        val root = workspaceRootProvider()
        val blobDir = File(checkpointsRoot, "blobs/${cp.id}")
        val restored = mutableListOf<String>()
        val deleted = mutableListOf<String>()

        for (state in cp.files) {
            val target = PathSafety.resolveSafePath(root, state.relativePath) ?: continue
            if (!state.existedBefore) {
                if (target.exists() && target.delete()) {
                    fileObservationTracker.recordObserved(target)
                    deleted.add(state.relativePath)
                }
            } else if (state.blobFileName != null) {
                val blob = File(blobDir, state.blobFileName)
                if (blob.exists()) {
                    target.parentFile?.mkdirs()
                    blob.copyTo(target, overwrite = true)
                    fileObservationTracker.recordObserved(target)
                    restored.add(state.relativePath)
                }
            }
        }
        return RestoreResult(
            checkpointId = cp.id,
            label = cp.label,
            restoredFiles = restored,
            deletedNewFiles = deleted,
        )
    }

    private fun pruneOverflow(entries: MutableList<CheckpointEntry>): List<CheckpointEntry> {
        val maxTotal = 20
        while (entries.size > maxTotal) {
            val autoIdx = entries.indexOfFirst { it.isAuto }
            val dropIdx = if (autoIdx >= 0) autoIdx else 0
            val removed = entries.removeAt(dropIdx)
            File(checkpointsRoot, "blobs/${removed.id}").deleteRecursively()
        }
        return entries
    }

    private fun loadManifest(): Manifest {
        if (!manifestFile.exists() || !manifestFile.isFile) return Manifest()
        return runCatching { json.decodeFromString<Manifest>(manifestFile.readText()) }.getOrDefault(Manifest())
    }

    private fun saveManifest(manifest: Manifest) {
        checkpointsRoot.mkdirs()
        manifestFile.writeText(json.encodeToString(manifest))
    }

    suspend fun captureGitSnapshotIfSupported(scopeKey: String = "mission") =
        snapshotStore?.capture(workspaceRootProvider(), scopeKey)

    companion object {
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }
}
