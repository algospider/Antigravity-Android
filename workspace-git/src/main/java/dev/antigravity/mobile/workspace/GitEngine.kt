package dev.antigravity.mobile.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.FileTreeIterator

data class GitChangeEntry(val file: String, val type: String)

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
    private val gitAuthorNameProvider: () -> String = { "Antigravity" },
    private val gitAuthorEmailProvider: () -> String = { "agent@antigravity.dev" },
    private val credentialsProvider: () -> Pair<String, String> = { "" to "" },
) {

    suspend fun cloneRepository(remoteUrl: String, destDir: File): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (destDir.exists() && destDir.listFiles()?.isNotEmpty() == true) {
                    error("Target directory already exists and is not empty: ${destDir.name}")
                }
                destDir.mkdirs()
                val cmd = Git.cloneRepository().setURI(remoteUrl.trim()).setDirectory(destDir)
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

    suspend fun inspectSummary(workspacePath: String): GitSummary =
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

                        val diff = formatDiffInternal(it, entries)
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
        inspectSummary(workspacePath).let {
            if (!it.isGitRepo) "not a git repository" else it.diffText.ifBlank { "no changes" }
        }

    suspend fun commit(workspacePath: String, message: String, all: Boolean): String =
        withContext(Dispatchers.IO) {
            runCatching {
                    val git = openGit(workspacePath) ?: return@withContext "not a git repository"
                    git.use {
                        if (all) it.add().addFilepattern(".").call()
                        val commit = it.commit().setMessage(message)
                        if (all) commit.setAll(true)
                        val name = gitAuthorNameProvider().ifBlank { "Antigravity" }
                        val email = gitAuthorEmailProvider().ifBlank { "agent@antigravity.dev" }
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
                        val cmd =
                            it.push()
                                .setRemote(remote)
                                .setForce(force)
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
                        val cmd = it.pull().setRemote(remote)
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
        val dir = File(workspacePath)
        if (!dir.exists()) return null
        val builder = FileRepositoryBuilder().readEnvironment().findGitDir(dir)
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
            if (diffText.isNotBlank()) sb.append(diffText)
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
}
