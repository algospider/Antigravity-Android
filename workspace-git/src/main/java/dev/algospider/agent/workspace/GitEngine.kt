package dev.algospider.agent.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.FileTreeIterator

data class GitChangeEntry(val file: String, val type: String)

data class GitWorktreeInfo(
    val path: String,
    val branch: String,
    val headSha: String = "",
    val isMain: Boolean = false,
    val isLocked: Boolean = false,
    val isShadowCopy: Boolean = false,
    val changes: List<GitChangeEntry> = emptyList(),
)

data class MergePreviewResult(
    val clean: Boolean,
    val merged: Boolean,
    val conflictFiles: List<String> = emptyList(),
    val appliedFiles: List<String> = emptyList(),
    val summary: String,
)

data class GitSummary(
    val isGitRepo: Boolean,
    val branch: String,
    val branches: List<String> = emptyList(),
    val changes: List<GitChangeEntry>,
    val diffText: String,
    val recentCommits: List<String>,
    val error: String? = null,
)

class GitEngine(
    private val gitAuthorNameProvider: () -> String = { "Botix" },
    private val gitAuthorEmailProvider: () -> String = { "botix@algospider.dev" },
    private val credentialsProvider: () -> Pair<String, String> = { "" to "" },
) {
    @Volatile private var cliRunnerOverride: GitCliRunner? = null

    fun attachCliRunner(runner: GitCliRunner) {
        cliRunnerOverride = runner
    }

    fun currentCliRunner(): GitCliRunner = cliRunnerOverride ?: DefaultGitCliRunner

    suspend fun cloneRepository(remoteUrl: String, destDir: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (destDir.exists() && destDir.listFiles()?.isNotEmpty() == true) {
                    error("Target directory already exists and is not empty: ${destDir.name}")
                }
                destDir.mkdirs()
                val monitor = CoroutineCancelMonitor(currentCoroutineContext())
                val cmd =
                    Git.cloneRepository().setURI(remoteUrl.trim()).setDirectory(destDir).setProgressMonitor(monitor)
                val (user, pass) = credentialsProvider()
                if (user.isNotBlank() || pass.isNotBlank()) {
                    cmd.setCredentialsProvider(UsernamePasswordCredentialsProvider(user, pass))
                }
                cmd.call().use { it.repository.workTree.canonicalFile }
            }
        }

    suspend fun initRepository(workspacePath: String): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val dir = File(workspacePath).canonicalFile
                    if (!dir.exists()) dir.mkdirs()
                    Git.init().setDirectory(dir).call().close()
                    "Initialized git repository at ${dir.name}"
                }
                .getOrElse { "error: ${it.message}" }
        }

    suspend fun inspectSummary(workspacePath: String, includeDiff: Boolean = true): GitSummary =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git =
                        openGit(workspacePath)
                            ?: return@withContext GitSummary(
                                isGitRepo = false,
                                branch = "",
                                changes = emptyList(),
                                diffText = "",
                                recentCommits = emptyList(),
                            )
                    git.use {
                        val status = it.status().call()
                        val entries =
                            buildList {
                                    status.added.forEach { f -> add(GitChangeEntry(f, "staged_added")) }
                                    status.changed.forEach { f -> add(GitChangeEntry(f, "staged_modified")) }
                                    status.modified.forEach { f -> add(GitChangeEntry(f, "modified")) }
                                    status.removed.forEach { f -> add(GitChangeEntry(f, "staged_removed")) }
                                    status.missing.forEach { f -> add(GitChangeEntry(f, "deleted")) }
                                    status.untracked.forEach { f -> add(GitChangeEntry(f, "untracked")) }
                                    status.conflicting.forEach { f -> add(GitChangeEntry(f, "conflict")) }
                                }
                                .sortedBy { entry -> entry.file }

                        val branches =
                            runCatching { it.branchList().call().map { ref -> Repository.shortenRefName(ref.name) } }
                                .getOrDefault(emptyList())

                        val diff = if (includeDiff) formatDiffInternal(it, entries) else ""
                        val logLines =
                            runCatching {
                                    val df = SimpleDateFormat("MM-dd HH:mm", Locale.US)
                                    it.log().setMaxCount(10).call().map { rev ->
                                        "${rev.name.take(7)} ${rev.shortMessage} (${df.format(rev.authorIdent.`when`)})"
                                    }
                                }
                                .getOrDefault(emptyList())

                        GitSummary(
                            isGitRepo = true,
                            branch = it.repository.branch ?: "HEAD",
                            branches = branches,
                            changes = entries,
                            diffText = diff,
                            recentCommits = logLines,
                        )
                    }
                }
                .getOrElse { err ->
                    GitSummary(
                        isGitRepo = false,
                        branch = "",
                        changes = emptyList(),
                        diffText = "",
                        recentCommits = emptyList(),
                        error = err.message,
                    )
                }
        }

    suspend fun getDiff(workspacePath: String): String =
        inspectSummary(workspacePath, includeDiff = true).let {
            if (!it.isGitRepo) "not a git repository" else it.diffText.ifBlank { "no changes" }
        }

    suspend fun commit(workspacePath: String, message: String, all: Boolean): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        if (all) {
                            it.add().addFilepattern(".").call()
                            it.add().setUpdate(true).addFilepattern(".").call()
                        }
                        val commit = it.commit().setMessage(message)
                        if (all) commit.setAll(true)
                        val name = gitAuthorNameProvider().ifBlank { "Botix" }
                        val email = gitAuthorEmailProvider().ifBlank { "botix@algospider.dev" }
                        val ident = PersonIdent(name, email)
                        commit.setAuthor(ident)
                        commit.setCommitter(ident)
                        val rev = commit.call()
                        "committed ${rev.name.take(7)}: $message"
                    }
                }
                .getOrElse { "error: ${it.message}" }
        }

    suspend fun checkout(workspacePath: String, target: String, createIfMissing: Boolean = false): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        val exists = it.repository.findRef(target) != null
                        if (!exists && createIfMissing) {
                            it.checkout().setCreateBranch(true).setName(target).call()
                        } else {
                            it.checkout().setName(target).call()
                        }
                        "checked out $target"
                    }
                }
                .getOrElse { "error: ${it.message}" }
        }

    suspend fun log(workspacePath: String, maxCount: Int = 10, branch: String? = null): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        val cmd = it.log().setMaxCount(maxCount)
                        if (branch != null) {
                            val ref = it.repository.findRef(branch) ?: return@withContext "branch not found: $branch"
                            cmd.add(ref.objectId)
                        }
                        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                        cmd.call()
                            .joinToString("\n") { rev ->
                                "${rev.name.take(7)} ${rev.shortMessage} (${rev.authorIdent.name}, ${df.format(rev.authorIdent.`when`)})"
                            }
                            .ifEmpty { "no commits found" }
                    }
                }
                .getOrElse { "error: ${it.message}" }
        }

    suspend fun branch(workspacePath: String, action: String, branchName: String?): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        when (action) {
                            "list" -> {
                                val current = it.repository.branch ?: "HEAD"
                                it.branchList().call().joinToString("\n") { ref ->
                                    val short = Repository.shortenRefName(ref.name)
                                    if (short == current) "* $short" else "  $short"
                                }
                            }
                            "create" -> {
                                if (branchName.isNullOrBlank()) return@withContext "error: branchName required"
                                it.branchCreate().setName(branchName).call()
                                "created branch $branchName"
                            }
                            "delete" -> {
                                if (branchName.isNullOrBlank()) return@withContext "error: branchName required"
                                it.branchDelete().setBranchNames(branchName).setForce(false).call()
                                "deleted branch $branchName"
                            }
                            else -> "error: unknown action '$action'"
                        }
                    }
                }
                .getOrElse { "error: ${it.message}" }
        }

    suspend fun push(
        workspacePath: String,
        remote: String = "origin",
        branch: String? = null,
        force: Boolean = false,
    ): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        val branchName = branch ?: it.repository.branch ?: return@withContext "error: detached HEAD"
                        val (user, pass) = credentialsProvider()
                        val monitor = CoroutineCancelMonitor(currentCoroutineContext())
                        val cmd =
                            it.push()
                                .setRemote(remote)
                                .setForce(force)
                                .setProgressMonitor(monitor)
                                .add("refs/heads/$branchName:refs/heads/$branchName")
                        if (user.isNotBlank() || pass.isNotBlank()) {
                            cmd.setCredentialsProvider(UsernamePasswordCredentialsProvider(user, pass))
                        }
                        val results = cmd.call()
                        buildString {
                                for (res in results) {
                                    for (u in res.remoteUpdates) {
                                        appendLine("${u.remoteName}: ${u.status}")
                                        u.message?.let { m -> appendLine("  $m") }
                                    }
                                }
                            }
                            .ifEmpty { "push ok" }
                    }
                }
                .getOrElse { "error: ${it.message}" }
        }

    suspend fun pull(workspacePath: String, remote: String = "origin", branch: String? = null): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        val (user, pass) = credentialsProvider()
                        val monitor = CoroutineCancelMonitor(currentCoroutineContext())
                        val cmd = it.pull().setRemote(remote).setProgressMonitor(monitor)
                        if (user.isNotBlank() || pass.isNotBlank()) {
                            cmd.setCredentialsProvider(UsernamePasswordCredentialsProvider(user, pass))
                        }
                        if (branch != null) cmd.setRemoteBranchName(branch)
                        val res = cmd.call()
                        if (res.isSuccessful) {
                            "pull ok${res.mergeResult?.let { m -> "; ${m.mergeStatus}" } ?: ""}"
                        } else {
                            "pull failed: ${res.mergeResult?.mergeStatus}"
                        }
                    }
                }
                .getOrElse { "error: ${it.message}" }
        }

    private fun openGit(workspacePath: String): Git? {
        val dir = runCatching { File(workspacePath).canonicalFile }.getOrNull() ?: return null
        if (!dir.exists() || !dir.isDirectory) return null
        // Require `.git` directly inside the workspace (directory or worktree gitfile) so parent folders cannot leak.
        if (!File(dir, ".git").exists()) return null
        val builder = FileRepositoryBuilder().setWorkTree(dir).findGitDir(dir)
        if (builder.gitDir == null) return null
        val repo = builder.build()
        return if (repo.directory != null) Git(repo)
        else {
            repo.close()
            null
        }
    }

    private fun formatDiffInternal(git: Git, entries: List<GitChangeEntry>): String {
        val sb = StringBuilder()
        if (entries.isNotEmpty()) {
            sb.appendLine("Changed files:")
            entries.forEach { sb.appendLine("  [${it.type}] ${it.file}") }
            sb.appendLine()
        }
        val repo = git.repository
        val hasHead = runCatching { repo.resolve("HEAD") != null }.getOrDefault(false)
        if (hasHead) {
            val baos = ByteArrayOutputStream()
            // Unstaged working-tree changes (index -> worktree)
            runCatching { git.diff().setNewTree(FileTreeIterator(repo)).setOutputStream(baos).call() }
            // Staged changes (HEAD -> index)
            runCatching {
                repo.resolve("HEAD^{tree}")?.let { treeId ->
                    repo.newObjectReader().use { reader ->
                        val headTree = CanonicalTreeParser().apply { reset(reader, treeId) }
                        git.diff().setOldTree(headTree).setCached(true).setOutputStream(baos).call()
                    }
                }
            }
            val diffText = baos.toString(Charsets.UTF_8.name())
            if (diffText.isNotBlank()) sb.append(diffText.take(MAX_DIFF_CHARS))
        } else {
            val workTree = repo.workTree
            entries
                .filter { it.type == "untracked" || it.type == "staged_added" }
                .take(8)
                .forEach { entry ->
                    val f = File(workTree, entry.file)
                    if (f.isFile && f.length() < 64_000) {
                        sb.appendLine("+++ b/${entry.file} (new file)")
                        f.readLines().take(40).forEach { line -> sb.appendLine("+$line") }
                        sb.appendLine()
                    }
                }
        }
        return sb.toString().trimEnd()
    }

    /**
     * Lists active Git worktrees (via Git CLI when present, plus JGit `.git/worktrees/` metadata read fallback per JGit
     * 7.0+ read support — eclipse-jgit/jgit#264 still lacks create/manage).
     */
    suspend fun listWorktrees(workspacePath: String): List<GitWorktreeInfo> =
        withContext(Dispatchers.IO) {
            val root = File(workspacePath).canonicalFile
            val cli = runGitCli(root, listOf("worktree", "list", "--porcelain"))
            if (cli.exitCode == 0 && cli.stdout.isNotBlank()) {
                return@withContext parseWorktreePorcelain(cli.stdout, root)
            }
            val gitDir = openGit(root.absolutePath)?.use { it.repository.directory } ?: return@withContext emptyList()
            val worktreesDir = File(gitDir, "worktrees")
            if (!worktreesDir.isDirectory) return@withContext emptyList()
            worktreesDir.listFiles()?.mapNotNull { entry ->
                if (!entry.isDirectory) return@mapNotNull null
                val gitdirFile = File(entry, "gitdir")
                val targetPath =
                    runCatching { File(gitdirFile.readText().trim()).parentFile?.canonicalPath }.getOrNull()
                        ?: return@mapNotNull null
                val headRef = runCatching { File(entry, "HEAD").readText().trim() }.getOrDefault("")
                val branchName = headRef.removePrefix("ref: refs/heads/")
                val targetDir = File(targetPath)
                val summary = if (targetDir.exists()) inspectSummary(targetPath, includeDiff = false) else null
                GitWorktreeInfo(
                    path = targetPath,
                    branch = branchName.ifBlank { entry.name },
                    isMain = false,
                    isLocked = File(entry, "locked").exists(),
                    changes = summary?.changes.orEmpty(),
                )
            } ?: emptyList()
        }

    /**
     * Creates an isolated workspace branch for parallel subagent execution (`CAID arXiv:2603.21489`): prefers `git
     * worktree add -b <branch> <worktreeDir> HEAD`, falling back seamlessly to an isolated directory copy when `git`
     * CLI is missing or the workspace isn't yet a Git repository. Copies `.worktreeinclude` files across.
     */
    suspend fun createIsolatedWorktree(
        workspacePath: String,
        branchName: String,
        worktreeDir: File,
        baseRef: String = "HEAD",
    ): GitWorktreeInfo =
        withContext(Dispatchers.IO) {
            val mainRoot = File(workspacePath).canonicalFile
            worktreeDir.parentFile?.mkdirs()
            val safeBranch = branchName.replace(Regex("[^a-zA-Z0-9._/-]"), "-")
            val isGit = openGit(workspacePath)?.use { true } == true

            if (isGit) {
                val hasHead =
                    openGit(workspacePath)?.use {
                        runCatching { it.repository.resolve("HEAD") != null }.getOrDefault(false)
                    } == true
                if (hasHead) {
                    val cli =
                        runGitCli(
                            mainRoot,
                            listOf("worktree", "add", "-b", safeBranch, worktreeDir.absolutePath, baseRef),
                        )
                    if (cli.exitCode == 0 && worktreeDir.exists()) {
                        copyWorktreeIncludes(mainRoot, worktreeDir)
                        return@withContext GitWorktreeInfo(
                            path = worktreeDir.canonicalPath,
                            branch = safeBranch,
                            isMain = false,
                            isShadowCopy = false,
                        )
                    }
                }
            }

            // Deterministic non-git / no-HEAD / host-without-git-cli fallback: isolated sandbox copy
            copyWorkspaceShadow(mainRoot, worktreeDir)
            copyWorktreeIncludes(mainRoot, worktreeDir)
            val stampFile = File(worktreeDir, ".ag_shadow_base.manifest")
            val baseStamps = WorkspaceDiscovery.snapshotWorkspace(mainRoot)
            runCatching {
                stampFile.writeText(
                    baseStamps.entries.joinToString("\n") { "${it.key}|${it.value.size}|${it.value.modifiedMs}" }
                )
            }
            GitWorktreeInfo(path = worktreeDir.canonicalPath, branch = safeBranch, isMain = false, isShadowCopy = true)
        }

    /** Computes diff/changed entries inside either a real git worktree or a shadow-copied sandbox directory. */
    suspend fun inspectIsolatedDiff(mainWorkspacePath: String, worktreeDir: File): GitSummary =
        withContext(Dispatchers.IO) {
            val shadowManifest = File(worktreeDir, ".ag_shadow_base.manifest")
            if (!shadowManifest.exists()) {
                return@withContext inspectSummary(worktreeDir.absolutePath)
            }
            val mainRoot = File(mainWorkspacePath).canonicalFile
            val before = parseShadowManifest(shadowManifest)
            val after = WorkspaceDiscovery.snapshotWorkspace(worktreeDir)
            val changes =
                WorkspaceDiscovery.diffSnapshots(before, after, includeDeletes = true)
                    .filterNot { it.relativePath == ".ag_shadow_base.manifest" }
                    .map { ch ->
                        val kind =
                            when {
                                ch.deleted -> "deleted"
                                ch.created -> "untracked"
                                else -> "modified"
                            }
                        GitChangeEntry(ch.relativePath, kind)
                    }
            val diffText = buildString {
                changes.take(12).forEach { entry ->
                    val dest = File(worktreeDir, entry.file)
                    val orig = File(mainRoot, entry.file)
                    appendLine("--- a/${entry.file}")
                    appendLine("+++ b/${entry.file}")
                    if (orig.isFile && dest.isFile) {
                        val oLines = orig.readLines().take(60)
                        val nLines = dest.readLines().take(60)
                        appendLine("@@ -1,${oLines.size} +1,${nLines.size} @@")
                        nLines.filter { it !in oLines }.take(20).forEach { appendLine("+$it") }
                    } else if (dest.isFile) {
                        dest.readLines().take(30).forEach { appendLine("+$it") }
                    }
                    appendLine()
                }
            }
            GitSummary(
                isGitRepo = false,
                branch = "shadow",
                changes = changes,
                diffText = diffText.trim(),
                recentCommits = emptyList(),
            )
        }

    /**
     * Previews conflicts via `git merge-tree --write-tree` (Git >= 2.38, zero index mutation) and applies/merges
     * isolated worktree changes into [mainWorkspacePath] cleanly.
     */
    suspend fun mergeIsolatedWorktree(
        mainWorkspacePath: String,
        worktreeDir: File,
        branchName: String,
    ): MergePreviewResult =
        withContext(Dispatchers.IO) {
            val mainRoot = File(mainWorkspacePath).canonicalFile
            val shadowManifest = File(worktreeDir, ".ag_shadow_base.manifest")
            if (shadowManifest.exists() || openGit(worktreeDir.absolutePath)?.use { true } != true) {
                val baseStamps = parseShadowManifest(shadowManifest)
                val mainNow = WorkspaceDiscovery.snapshotWorkspace(mainRoot)
                val subNow = WorkspaceDiscovery.snapshotWorkspace(worktreeDir)
                val subChanges =
                    WorkspaceDiscovery.diffSnapshots(baseStamps, subNow, includeDeletes = true).filterNot {
                        it.relativePath == ".ag_shadow_base.manifest"
                    }
                val conflicts =
                    subChanges
                        .filter { ch ->
                            val mainStamp = mainNow[ch.relativePath]
                            val baseStamp = baseStamps[ch.relativePath]
                            if (ch.deleted) {
                                mainStamp != null && baseStamp != null && mainStamp != baseStamp
                            } else {
                                mainStamp != null && mainStamp != baseStamp
                            }
                        }
                        .map { it.relativePath }
                if (conflicts.isNotEmpty()) {
                    return@withContext MergePreviewResult(
                        clean = false,
                        merged = false,
                        conflictFiles = conflicts,
                        summary = "Conflict detected in ${conflicts.size} file(s): ${conflicts.joinToString(", ")}",
                    )
                }
                val applied = mutableListOf<String>()
                for (ch in subChanges) {
                    val src = File(worktreeDir, ch.relativePath)
                    val dst = PathSafety.resolveSafePath(mainRoot, ch.relativePath) ?: continue
                    if (ch.deleted) {
                        if (dst.isFile && dst.delete()) applied.add(ch.relativePath)
                    } else if (src.isFile) {
                        dst.parentFile?.mkdirs()
                        src.copyTo(dst, overwrite = true)
                        applied.add(ch.relativePath)
                    }
                }
                return@withContext MergePreviewResult(
                    clean = true,
                    merged = true,
                    appliedFiles = applied,
                    summary = "Synced ${applied.size} file(s) from isolated sandbox into ${mainRoot.name}.",
                )
            }

            // Stage & commit any uncommitted subagent edits inside the worktree branch before merge-tree check
            val wtSummary = inspectSummary(worktreeDir.absolutePath, includeDiff = false)
            if (wtSummary.changes.isNotEmpty()) {
                commit(worktreeDir.absolutePath, "chore(worktree): auto-commit $branchName changes", all = true)
            }

            val mergeTree = runGitCli(mainRoot, listOf("merge-tree", "--write-tree", "--name-only", "HEAD", branchName))
            if (mergeTree.exitCode == 1) {
                val conflictFiles =
                    mergeTree.stdout.lines().drop(1).filter { it.isNotBlank() && !it.startsWith("CONFLICT") }
                return@withContext MergePreviewResult(
                    clean = false,
                    merged = false,
                    conflictFiles = conflictFiles,
                    summary = "Merge conflicts found by `git merge-tree`: ${mergeTree.stdout.take(400)}",
                )
            }

            val mergeRes =
                runGitCli(mainRoot, listOf("merge", "--no-ff", branchName, "-m", "Merge worktree $branchName"))
            if (mergeRes.exitCode != 0) {
                runGitCli(mainRoot, listOf("merge", "--abort"))
                return@withContext MergePreviewResult(
                    clean = false,
                    merged = false,
                    summary = "Merge failed: ${(mergeRes.stderr.ifBlank { mergeRes.stdout }).take(400)}",
                )
            }
            val changed =
                runGitCli(mainRoot, listOf("diff", "--name-only", "HEAD~1..HEAD")).stdout.lines().filter {
                    it.isNotBlank()
                }
            MergePreviewResult(
                clean = true,
                merged = true,
                appliedFiles = changed,
                summary = "Merged `$branchName` cleanly (${changed.size} file(s) changed).",
            )
        }

    /**
     * Removes a clean worktree (or forces removal when explicitly discarded). Preserves dirty worktrees if `!force`.
     */
    suspend fun removeWorktree(mainWorkspacePath: String, worktreeDir: File, force: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val summary =
                if (worktreeDir.exists()) inspectSummary(worktreeDir.absolutePath, includeDiff = false) else null
            if (!force && summary != null && summary.changes.isNotEmpty()) {
                return@withContext "Kept dirty worktree at ${worktreeDir.name} (${summary.changes.size} uncommitted change(s))."
            }
            val mainRoot = File(mainWorkspacePath).canonicalFile
            val args = buildList {
                add("worktree")
                add("remove")
                if (force) add("--force")
                add(worktreeDir.absolutePath)
            }
            val cli = runGitCli(mainRoot, args)
            if (cli.exitCode != 0 && (force || File(worktreeDir, ".ag_shadow_base.manifest").exists())) {
                worktreeDir.deleteRecursively()
                return@withContext "Removed isolated workspace ${worktreeDir.name}."
            }
            if (cli.exitCode == 0) "Removed worktree ${worktreeDir.name}."
            else "error: ${cli.stderr.ifBlank { cli.stdout }}"
        }

    private suspend fun runGitCli(workDir: File, args: List<String>, timeoutSeconds: Long = 30L): GitCliOutput =
        currentCliRunner().run(workDir, args, timeoutSeconds)

    private suspend fun parseWorktreePorcelain(porcelain: String, mainRoot: File): List<GitWorktreeInfo> {
        val blocks = porcelain.trim().split(Regex("""\r?\n\r?\n+"""))
        return blocks.mapNotNull { block ->
            val lines = block.lines()
            val path =
                lines.firstOrNull { it.startsWith("worktree ") }?.removePrefix("worktree ")?.trim()
                    ?: return@mapNotNull null
            val sha = lines.firstOrNull { it.startsWith("HEAD ") }?.removePrefix("HEAD ")?.trim().orEmpty()
            val branch =
                lines.firstOrNull { it.startsWith("branch ") }?.removePrefix("branch refs/heads/")?.trim()
                    ?: if (lines.any { it.trim() == "detached" }) "(detached)" else "(unknown)"
            val locked = lines.any { it.trim().startsWith("locked") }
            val dir = File(path)
            val summary = if (dir.exists()) inspectSummary(path, includeDiff = false) else null
            GitWorktreeInfo(
                path = path,
                branch = branch,
                headSha = sha.take(7),
                isMain = runCatching { dir.canonicalPath == mainRoot.canonicalPath }.getOrDefault(false),
                isLocked = locked,
                changes = summary?.changes.orEmpty(),
            )
        }
    }

    private fun copyWorktreeIncludes(mainRoot: File, worktreeDir: File) {
        val includeFile = File(mainRoot, ".worktreeinclude")
        if (!includeFile.isFile) return
        runCatching { includeFile.readLines() }
            .getOrDefault(emptyList())
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { rel ->
                val src = PathSafety.resolveSafePath(mainRoot, rel) ?: return@forEach
                val dst = PathSafety.resolveSafePath(worktreeDir, rel) ?: return@forEach
                if (src.exists()) {
                    if (src.isDirectory) src.copyRecursively(dst, overwrite = false)
                    else {
                        dst.parentFile?.mkdirs()
                        if (!dst.exists()) src.copyTo(dst, overwrite = false)
                    }
                }
            }
    }

    private fun copyWorkspaceShadow(mainRoot: File, destDir: File) {
        destDir.mkdirs()
        val files = WorkspaceDiscovery.globFiles(mainRoot, "**/*", respectIgnoreFiles = true, maxResults = 1500)
        for (src in files) {
            val rel = src.relativeTo(mainRoot).invariantSeparatorsPath
            if (rel.startsWith(".git/")) continue
            val dst = File(destDir, rel)
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
        }
    }

    private fun parseShadowManifest(manifestFile: File): Map<String, WorkspaceDiscovery.FileStamp> {
        if (!manifestFile.isFile) return emptyMap()
        val out = LinkedHashMap<String, WorkspaceDiscovery.FileStamp>()
        runCatching { manifestFile.readLines() }
            .getOrDefault(emptyList())
            .forEach { line ->
                val parts = line.split('|')
                if (parts.size == 3) {
                    val size = parts[1].toLongOrNull() ?: return@forEach
                    val mtime = parts[2].toLongOrNull() ?: return@forEach
                    out[parts[0]] = WorkspaceDiscovery.FileStamp(size, mtime)
                }
            }
        return out
    }

    private class CoroutineCancelMonitor(private val context: CoroutineContext) : ProgressMonitor {
        override fun start(totalTasks: Int) = Unit

        override fun beginTask(title: String?, totalWork: Int) = Unit

        override fun update(completed: Int) = Unit

        override fun endTask() = Unit

        override fun isCancelled(): Boolean = !context.isActive
    }

    companion object {
        private const val MAX_DIFF_CHARS = 120_000
    }
}
