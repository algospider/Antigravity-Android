package dev.algospider.agent.workspace

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Manages an isolated sidecar Git object store (`snapshotsRoot/<key>.git`) completely separate from the user's `.git`,
 * providing immutable tree handles (`write-tree`), tracked+untracked+deleted diffs (`diff-tree`), selective rollback
 * (`checkout`), `tooBroad` directory guards, and periodic repacking.
 */
class GitSnapshotStore(
    private val snapshotsRoot: File,
    private val gitCliRunnerProvider: () -> GitCliRunner = { DefaultGitCliRunner },
) {
    data class SnapshotHandle(val key: String, val treeSha: String, val capturedAtMs: Long)

    data class SnapshotFileDelta(
        val relativePath: String,
        val status: String, // "added" | "modified" | "deleted"
        val additions: Int = 0,
        val deletions: Int = 0,
    )

    data class SnapshotDiff(val treeSha: String, val changes: List<SnapshotFileDelta>, val patch: String)

    private val captureCounters = ConcurrentHashMap<String, AtomicInteger>()

    fun isTooBroad(worktreeDir: File): Boolean {
        val canonical = runCatching { worktreeDir.canonicalFile }.getOrDefault(worktreeDir.absoluteFile)
        val path = canonical.path.trimEnd('/')
        if (path.isEmpty() || path == "/") return true
        val home = System.getProperty("user.home")?.let { runCatching { File(it).canonicalPath }.getOrNull() }
        if (home != null && canonical.path == home) return true
        if (path == "/data" || path == "/sdcard" || path == "/storage" || path == "/storage/emulated/0") return true
        // Never snapshot a parent directory that encloses snapshotsRoot itself.
        val snapCanonical = runCatching { snapshotsRoot.canonicalFile }.getOrDefault(snapshotsRoot.absoluteFile)
        if (PathSafety.isWithinRoot(snapCanonical, canonical)) return true
        return false
    }

    suspend fun capture(worktreeDir: File, scopeKey: String = workspaceKey(worktreeDir)): SnapshotHandle? =
        withContext(Dispatchers.IO) {
            if (!worktreeDir.exists() || !worktreeDir.isDirectory || isTooBroad(worktreeDir)) {
                return@withContext null
            }
            val gitDir = ensureInitializedRepo(scopeKey) ?: return@withContext null
            val runner = gitCliRunnerProvider()

            // Stage working tree into isolated sidecar index (leaving user's .git untouched).
            val addRes = runner.run(worktreeDir, gitArgs(gitDir, worktreeDir, "add", "-A"), 30L)
            if (addRes.exitCode != 0) return@withContext null

            val treeRes = runner.run(worktreeDir, gitArgs(gitDir, worktreeDir, "write-tree"), 20L)
            val sha = treeRes.stdout.trim()
            if (treeRes.exitCode != 0 || sha.length < 7) return@withContext null

            val count = captureCounters.computeIfAbsent(scopeKey) { AtomicInteger(0) }.incrementAndGet()
            if (count % PACK_EVERY_N_CAPTURES == 0) {
                runCatching { runner.run(worktreeDir, listOf("--git-dir", gitDir.absolutePath, "gc", "--auto"), 30L) }
            }
            SnapshotHandle(key = scopeKey, treeSha = sha, capturedAtMs = System.currentTimeMillis())
        }

    suspend fun diffSince(worktreeDir: File, handle: SnapshotHandle, maxPatchChars: Int = 24_000): SnapshotDiff =
        withContext(Dispatchers.IO) {
            val empty = SnapshotDiff(handle.treeSha, emptyList(), "")
            if (!worktreeDir.exists() || isTooBroad(worktreeDir)) return@withContext empty
            val gitDir = repoDir(handle.key)
            if (!gitDir.exists()) return@withContext empty
            val runner = gitCliRunnerProvider()

            runner.run(worktreeDir, gitArgs(gitDir, worktreeDir, "add", "-A"), 30L)
            val numStat =
                runner.run(
                    worktreeDir,
                    gitArgs(gitDir, worktreeDir, "diff-index", "--cached", "--numstat", handle.treeSha),
                    20L,
                )
            val nameStatus =
                runner.run(
                    worktreeDir,
                    gitArgs(gitDir, worktreeDir, "diff-index", "--cached", "--name-status", handle.treeSha),
                    20L,
                )
            if (nameStatus.exitCode != 0) return@withContext empty

            val counts = HashMap<String, Pair<Int, Int>>()
            numStat.stdout.lines().forEach { line ->
                val parts = line.split('\t')
                if (parts.size >= 3) {
                    val add = parts[0].toIntOrNull() ?: 0
                    val del = parts[1].toIntOrNull() ?: 0
                    counts[parts[2].trim()] = add to del
                }
            }
            val deltas =
                nameStatus.stdout.lines().mapNotNull { line ->
                    val tab = line.split('\t')
                    if (tab.size < 2) return@mapNotNull null
                    val code = tab[0].trim()
                    val rel = tab.last().trim()
                    val status =
                        when {
                            code.startsWith("A") -> "added"
                            code.startsWith("D") -> "deleted"
                            else -> "modified"
                        }
                    val (add, del) = counts[rel] ?: (0 to 0)
                    SnapshotFileDelta(rel, status, add, del)
                }

            val rawPatch =
                runner.run(
                    worktreeDir,
                    gitArgs(gitDir, worktreeDir, "diff-index", "--cached", "-p", "--no-color", handle.treeSha),
                    20L,
                )
            val patch =
                if (rawPatch.stdout.length <= maxPatchChars) rawPatch.stdout.trimEnd()
                else rawPatch.stdout.take(maxPatchChars) + "\n... [snapshot patch truncated]"
            SnapshotDiff(handle.treeSha, deltas, patch)
        }

    suspend fun restore(worktreeDir: File, handle: SnapshotHandle, onlyPaths: List<String>? = null): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(worktreeDir.exists() && worktreeDir.isDirectory) { "Workspace does not exist" }
                require(!isTooBroad(worktreeDir)) { "Refusing snapshot restore on broad root: ${worktreeDir.path}" }
                val gitDir = repoDir(handle.key)
                require(gitDir.exists()) { "Snapshot repository not initialized for ${handle.key}" }
                val runner = gitCliRunnerProvider()

                // Stage current state first so we accurately detect files created after handle.treeSha.
                runner.run(worktreeDir, gitArgs(gitDir, worktreeDir, "add", "-A"), 30L)
                val addedRes =
                    runner.run(
                        worktreeDir,
                        gitArgs(
                            gitDir,
                            worktreeDir,
                            "diff-index",
                            "--cached",
                            "--name-only",
                            "--diff-filter=A",
                            handle.treeSha,
                        ),
                        20L,
                    )
                val createdSince = addedRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

                val targetSet = onlyPaths?.map { it.trimStart('/') }?.filter { it.isNotEmpty() }?.toSet()
                var touched = 0
                for (createdRel in createdSince) {
                    if (targetSet != null && createdRel !in targetSet) continue
                    val target = PathSafety.resolveSafePath(worktreeDir, createdRel) ?: continue
                    if (target.isFile && target.delete()) touched++
                }

                val checkoutArgs = buildList {
                    addAll(gitArgs(gitDir, worktreeDir, "checkout", handle.treeSha, "--"))
                    if (targetSet.isNullOrEmpty()) {
                        add(".")
                    } else {
                        targetSet.filter { it !in createdSince }.forEach { add(it) }
                    }
                }
                if (targetSet == null || targetSet.any { it !in createdSince }) {
                    val checkoutRes = runner.run(worktreeDir, checkoutArgs, 30L)
                    if (checkoutRes.exitCode != 0 && checkoutRes.stderr.contains("did not match").not()) {
                        error("Snapshot checkout failed: ${checkoutRes.stderr.ifBlank { checkoutRes.stdout }}")
                    }
                    touched += targetSet?.size ?: 1
                }
                touched
            }
        }

    private suspend fun ensureInitializedRepo(scopeKey: String): File? {
        val gitDir = repoDir(scopeKey)
        val runner = gitCliRunnerProvider()
        if (!File(gitDir, "HEAD").exists()) {
            gitDir.mkdirs()
            val init = runner.run(snapshotsRoot, listOf("--git-dir", gitDir.absolutePath, "init", "--bare"), 15L)
            if (init.exitCode != 0) return null
            runner.run(snapshotsRoot, listOf("--git-dir", gitDir.absolutePath, "config", "core.autocrlf", "false"), 10L)
            runner.run(
                snapshotsRoot,
                listOf("--git-dir", gitDir.absolutePath, "config", "core.quotepath", "false"),
                10L,
            )
        }
        return gitDir
    }

    private fun repoDir(scopeKey: String): File = File(snapshotsRoot, "${sanitizeKey(scopeKey)}.git")

    private fun gitArgs(gitDir: File, workTree: File, vararg subcommand: String): List<String> =
        listOf("--git-dir", gitDir.absolutePath, "--work-tree", workTree.absolutePath) + subcommand

    private fun sanitizeKey(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "default" }

    companion object {
        private const val PACK_EVERY_N_CAPTURES = 30

        fun workspaceKey(workspaceDir: File): String {
            val path = runCatching { workspaceDir.canonicalPath }.getOrDefault(workspaceDir.absolutePath)
            val digest = MessageDigest.getInstance("SHA-1").digest(path.toByteArray()).take(6)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
