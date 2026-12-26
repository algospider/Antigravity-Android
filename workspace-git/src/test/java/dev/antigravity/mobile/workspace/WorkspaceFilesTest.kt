package dev.antigravity.mobile.workspace

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceFilesTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun pathSafety_blocksTraversalOutsideWorkspace() {
        val root = tempFolder.newFolder("ws")
        val nested = WorkspaceFiles.prepareWrite(root, "src/Main.kt", "fun main() {}")
        assertThat(nested).isNotNull()
        assertThat(nested!!.relativePath).isEqualTo("src/Main.kt")

        assertThat(PathSafety.resolveSafePath(root, "../secret.txt")).isNull()
        assertThat(PathSafety.resolveSafePath(root, "/etc/passwd")).isNull()
    }

    @Test
    fun prepareReplace_handlesExactDuplicateRejectionAndWhitespaceFallback() {
        val root = tempFolder.newFolder("ws2")
        val file = File(root, "App.kt")
        file.writeText(
            """
            fun alpha() {
                val x = 1
                println(x)
            }

            fun dup() = 1
            fun dup2() = 1
            """
                .trimIndent()
        )

        // Ambiguous duplicate fails when replaceAll=false
        val dupFail = WorkspaceFiles.prepareReplace(root, "App.kt", "= 1", "= 2", replaceAll = false)
        assertThat(dupFail.isFailure).isTrue()

        // Indentation-flexible fallback succeeds and produces diff
        val flexible =
            WorkspaceFiles.prepareReplace(
                root,
                "App.kt",
                targetSnippet = "val x = 1\nprintln(x)",
                replacement = "    val x = 42\n    println(x)",
            )
        assertThat(flexible.isSuccess).isTrue()
        val edit = flexible.getOrThrow()
        assertThat(edit.addedLines).isAtLeast(1)
        assertThat(edit.diffPreview).contains("-    val x = 1")
        assertThat(edit.diffPreview).contains("+    val x = 42")

        WorkspaceFiles.applyEdit(edit)
        assertThat(file.readText()).contains("val x = 42")
    }

    @Test
    fun inspectWorkspace_discoversInstructionsSkillsAndGrepHits() {
        val root = tempFolder.newFolder("ws3")
        File(root, "AGENTS.md").writeText("# Rules\nAlways test cleanly.\n")
        File(root, "index.html").writeText("<html><body>Antigravity</body></html>")
        val skillDir = File(root, ".agent/skills/smoke-check").apply { mkdirs() }
        File(skillDir, "SKILL.md")
            .writeText(
                """
                ---
                name: smoke-check
                description: Verify rendered HTML output
                ---
                Run checks.
                """
                    .trimIndent()
            )

        val inspection = WorkspaceFiles.inspectWorkspace(root)
        assertThat(inspection.instructionsText).contains("Always test cleanly")
        assertThat(inspection.techStack).contains("HTML/JS")
        assertThat(inspection.skills.map { it.name }).containsExactly("smoke-check")

        val grepHits = WorkspaceFiles.grepSearch(root, "Antigravity")
        assertThat(grepHits).hasSize(1)
        assertThat(grepHits.first().file).isEqualTo("index.html")
    }

    @Test
    fun gitEngine_initCommitBranchAndSummaryRoundTrip() = runBlocking {
        val root = tempFolder.newFolder("gitws")
        File(root, "hello.txt").writeText("v1\n")

        val git = GitEngine()
        assertThat(git.initRepository(root.absolutePath)).contains("Initialized git repository")

        val beforeCommit = git.inspectSummary(root.absolutePath)
        assertThat(beforeCommit.isGitRepo).isTrue()
        assertThat(beforeCommit.changes.map { it.file }).contains("hello.txt")

        val commitMsg = git.commit(root.absolutePath, "initial commit", all = true)
        assertThat(commitMsg).contains("committed")

        assertThat(git.checkout(root.absolutePath, "feature/ui", createIfMissing = true)).contains("checked out")

        File(root, "hello.txt").writeText("v1\nv2\n")
        val dirtySummary = git.inspectSummary(root.absolutePath)
        assertThat(dirtySummary.branch).isEqualTo("feature/ui")
        assertThat(dirtySummary.changes.map { it.file }).contains("hello.txt")
        assertThat(dirtySummary.diffText).contains("+v2")
    }

    @Test
    fun localStoragePaths_listsSortedReadableSubdirectoriesOnly() {
        val root = tempFolder.newFolder("storageRoot")
        File(root, "zeta").mkdirs()
        File(root, "alpha").mkdirs()
        File(root, ".android_secure").mkdirs()
        File(root, "notes.txt").writeText("ignored")

        val dirs = LocalStoragePaths.listSubdirectories(root).map { it.name }
        assertThat(dirs).containsExactly("alpha", "zeta").inOrder()
    }
}
