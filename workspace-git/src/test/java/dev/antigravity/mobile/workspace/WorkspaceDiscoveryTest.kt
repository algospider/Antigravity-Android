package dev.antigravity.mobile.workspace

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceDiscoveryTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `globFiles returns matches sorted newest first and respects gitignore`() {
        val root = tempFolder.newFolder("proj")
        File(root, ".gitignore").writeText("ignored_dir/\n*.log\n")
        val a =
            File(root, "src/A.kt").apply {
                parentFile!!.mkdirs()
                writeText("class A")
            }
        val b =
            File(root, "src/B.kt").apply {
                parentFile!!.mkdirs()
                writeText("class B")
            }
        File(root, "ignored_dir/C.kt").apply {
            parentFile!!.mkdirs()
            writeText("class C")
        }
        File(root, "debug.log").writeText("log")

        a.setLastModified(1_000L)
        b.setLastModified(5_000L)

        val ktFiles = WorkspaceDiscovery.globFiles(root, "**/*.kt")
        assertThat(ktFiles.map { it.name }).containsExactly("B.kt", "A.kt").inOrder()

        val allIncludingIgnored = WorkspaceDiscovery.globFiles(root, "**/*.kt", respectIgnoreFiles = false)
        assertThat(allIncludingIgnored.map { it.name }).contains("C.kt")
    }

    @Test
    fun `discoverProjectMemory and JIT subdirectory memory expand imports without cycles`() {
        val root = tempFolder.newFolder("repo")
        val globalDir = tempFolder.newFolder("global")
        File(globalDir, "GEMINI.md").writeText("Global pref: concise responses")
        File(root, "AGENTS.md").writeText("Repo rules\n@docs/style.md")
        File(root, "docs/style.md").apply {
            parentFile!!.mkdirs()
            writeText("Style rule\n@../AGENTS.md")
        }
        val subFile =
            File(root, "feature/auth/Auth.kt").apply {
                parentFile!!.mkdirs()
                writeText("object Auth")
            }
        File(root, "feature/GEMINI.md").writeText("Feature scope instructions")

        val baseMemory = WorkspaceDiscovery.discoverProjectMemory(root, globalConfigDir = globalDir)
        assertThat(baseMemory.map { it.scope })
            .containsExactly(WorkspaceDiscovery.MemoryScope.GLOBAL, WorkspaceDiscovery.MemoryScope.PROJECT)
        assertThat(baseMemory[1].content).contains("Style rule")

        val loaded = baseMemory.map { it.filePath }.toMutableSet()
        val jitFirst = WorkspaceDiscovery.discoverJitSubdirectoryMemory(root, subFile, loaded)
        assertThat(jitFirst).hasSize(1)
        assertThat(jitFirst[0].content).contains("Feature scope instructions")

        val jitSecond = WorkspaceDiscovery.discoverJitSubdirectoryMemory(root, subFile, loaded)
        assertThat(jitSecond).isEmpty()
    }

    @Test
    fun `discoverSkills and discoverSubagents parse markdown frontmatter`() {
        val root = tempFolder.newFolder("ws")
        File(root, ".agent/skills/compose-polish/SKILL.md").apply {
            parentFile!!.mkdirs()
            writeText(
                """
                ---
                name: compose-polish
                description: Polish Jetpack Compose screens
                ---
                Always use AntigravityTheme tokens.
                """
                    .trimIndent()
            )
        }
        File(root, ".gemini/agents/security-auditor.md").apply {
            parentFile!!.mkdirs()
            writeText(
                """
                ---
                name: security-auditor
                display_name: Security Auditor
                description: Audits auth and storage boundaries
                tools:
                  - read_file
                  - grep_search
                max_turns: 8
                ---
                Check all trust boundaries carefully.
                """
                    .trimIndent()
            )
        }

        val skills = WorkspaceDiscovery.discoverSkills(root)
        assertThat(skills).hasSize(1)
        assertThat(skills[0].name).isEqualTo("compose-polish")
        assertThat(skills[0].body).contains("AntigravityTheme")

        val agents = WorkspaceDiscovery.discoverSubagents(root)
        assertThat(agents).hasSize(1)
        assertThat(agents[0].name).isEqualTo("security-auditor")
        assertThat(agents[0].tools).containsExactly("read_file", "grep_search")
        assertThat(agents[0].maxTurns).isEqualTo(8)
    }

    @Test
    fun `snapshot diff detects created and modified workspace deliverables`() {
        val root = tempFolder.newFolder("snap")
        val existing =
            File(root, "keep.txt").apply {
                writeText("v1")
                setLastModified(1_000L)
            }
        val before = WorkspaceDiscovery.snapshotWorkspace(root)

        existing.writeText("v2_updated")
        existing.setLastModified(3_000L)
        File(root, "report.html").writeText("<html>hi</html>")

        val after = WorkspaceDiscovery.snapshotWorkspace(root)
        val changes = WorkspaceDiscovery.diffSnapshots(before, after)
        assertThat(changes.map { it.relativePath to it.created })
            .containsExactly("report.html" to true, "keep.txt" to false)
    }
}
