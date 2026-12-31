package dev.algospider.agent.workspace

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.runBlocking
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
    fun `discoverProjectMemory walks project ancestors with priority per directory and size cap`() {
        val repoRoot = tempFolder.newFolder("mono")
        File(repoRoot, ".git").mkdirs()
        File(repoRoot, "AGENTS.md").writeText("Root AGENTS rules")
        File(repoRoot, "GEMINI.md").writeText("Root GEMINI ignored by priority")
        val app = File(repoRoot, "apps/demo").apply { mkdirs() }
        File(app, "AGENTS.md").writeText("App AGENTS rules")
        File(app, "CLAUDE.md").writeText("App CLAUDE ignored by priority")
        File(app, "GEMINI.md").writeText("App GEMINI ignored by priority")
        val oversized = File(repoRoot, "packages/huge").apply { mkdirs() }
        File(oversized, ".git").mkdirs()
        File(oversized, "AGENTS.md").writeText("x".repeat(512 * 1024 + 10))

        val entries = WorkspaceDiscovery.discoverProjectMemory(app)
        val contents = entries.map { it.content }
        assertThat(contents).containsAtLeast("App AGENTS rules", "Root AGENTS rules")
        assertThat(contents).doesNotContain("Root GEMINI ignored by priority")
        assertThat(contents).doesNotContain("App CLAUDE ignored by priority")
        assertThat(contents).doesNotContain("App GEMINI ignored by priority")
        val appIdx = entries.indexOfFirst { it.content.contains("App AGENTS rules") }
        val rootIdx = entries.indexOfFirst { it.content.contains("Root AGENTS rules") }
        assertThat(appIdx).isLessThan(rootIdx)

        val hugeWs = File(repoRoot, "packages/huge")
        val hugeEntries = WorkspaceDiscovery.discoverProjectMemory(hugeWs)
        assertThat(hugeEntries.any { it.content.length > 512 * 1024 }).isFalse()
    }

    @Test
    fun `discoverJitSubdirectoryMemory picks only highest priority instruction file per directory`() {
        val root = tempFolder.newFolder("jit_priority")
        val sub = File(root, "module/src").apply { mkdirs() }
        File(root, "module/AGENTS.md").writeText("Module AGENTS wins")
        File(root, "module/GEMINI.md").writeText("Module GEMINI loses")
        val file = File(sub, "Main.kt").apply { writeText("fun main() {}") }
        val loaded = mutableSetOf<String>()

        val discovered = WorkspaceDiscovery.discoverJitSubdirectoryMemory(root, file, loaded)
        assertThat(discovered).hasSize(1)
        assertThat(discovered[0].content).contains("Module AGENTS wins")
        assertThat(discovered[0].content).doesNotContain("Module GEMINI loses")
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

    @Test
    fun `discoverCustomCommands discoverHooks and EnvironmentPreflight work across formats`() {
        val root = tempFolder.newFolder("desktop_ws")
        File(root, ".agent/workflows/release-check.md").apply {
            parentFile!!.mkdirs()
            writeText(
                """
                ---
                title: Release Check
                description: Verify release build and changelog
                ---
                Run tests and validate artifacts.
                """
                    .trimIndent()
            )
        }
        File(root, ".gemini/commands/git/commit.toml").apply {
            parentFile!!.mkdirs()
            writeText(
                """
                description = "Draft conventional commit"
                prompt = '''
                Inspect diff and commit {{args}}
                '''
                """
                    .trimIndent()
            )
        }
        File(root, ".agent/hooks.json")
            .writeText(
                """
                {
                  "hooks": {
                    "PreToolUse": [
                      {
                        "matcher": "run_shell_command",
                        "hooks": [
                          { "type": "command", "command": "echo guard", "timeout": 4000, "name": "shell-guard" }
                        ]
                      }
                    ]
                  }
                }
                """
                    .trimIndent()
            )
        File(root, "build.gradle.kts").writeText("plugins {}")

        val cmds = WorkspaceDiscovery.discoverCustomCommands(root)
        assertThat(cmds.map { it.command }).containsExactly("/release-check", "/git:commit")
        assertThat(cmds.first { it.command == "/git:commit" }.promptTemplate).contains("{{args}}")

        val hooks = WorkspaceDiscovery.discoverHooks(root)
        assertThat(hooks).hasSize(1)
        assertThat(hooks[0].event).isEqualTo("BeforeTool")
        assertThat(hooks[0].matcher).isEqualTo("run_shell_command")
        assertThat(hooks[0].command).isEqualTo("echo guard")

        val preflight = EnvironmentPreflight.probe(root)
        assertThat(preflight.detectedStacks).contains("Gradle/JVM")
    }

    @Test
    fun `gitEngine isolated worktree creates inspects and cleanly merges shadow and git changes`() = runBlocking {
        val mainDir = tempFolder.newFolder("main_repo")
        File(mainDir, "src").mkdirs()
        File(mainDir, "src/App.kt").writeText("fun greet() = \"hi\"\n")
        val wtDir = tempFolder.newFolder("wt_parent").resolve("worker_1")

        val engine = GitEngine()
        val info = engine.createIsolatedWorktree(mainDir.absolutePath, "ag-sub-1", wtDir)
        assertThat(File(info.path, "src/App.kt").exists()).isTrue()

        File(info.path, "src/Worker.kt").writeText("fun helper() = 42\n")
        val wtSummary = engine.inspectIsolatedDiff(mainDir.absolutePath, File(info.path))
        assertThat(wtSummary.changes.map { it.file }).contains("src/Worker.kt")

        val merged = engine.mergeIsolatedWorktree(mainDir.absolutePath, File(info.path), info.branch)
        assertThat(merged.clean).isTrue()
        assertThat(merged.merged).isTrue()
        assertThat(File(mainDir, "src/Worker.kt").readText()).contains("42")
    }

    @Test
    fun `gitIgnoreMatcher handles negation nested gitignore and symlink boundary escape`() {
        val root = tempFolder.newFolder("ign_ws")
        val outside = tempFolder.newFolder("outside_secret").apply { File(this, "secret.txt").writeText("top-secret") }
        File(root, ".gitignore").writeText("*.log\n!keep.log\nbuild/\n")
        File(root, "drop.log").writeText("no")
        File(root, "keep.log").writeText("yes")
        File(root, "src").mkdirs()
        File(root, "src/App.kt").writeText("ok")
        java.nio.file.Files.createSymbolicLink(File(root, "escape_link").toPath(), outside.toPath())

        val files = WorkspaceDiscovery.globFiles(root, "**/*", respectIgnoreFiles = true).map { it.name }
        assertThat(files).contains("keep.log")
        assertThat(files).contains("App.kt")
        assertThat(files).doesNotContain("drop.log")
        assertThat(files).doesNotContain("secret.txt")
        assertThat(PathSafety.resolveSafePath(root, "escape_link/secret.txt")).isNull()
    }

    @Test
    fun `gitSnapshotStore captures diffs restores and blocks tooBroad paths`() = runBlocking {
        val snapRoot = tempFolder.newFolder("snaps")
        val parent = tempFolder.newFolder("ws_parent")
        val ws = File(parent, "app_ws").apply { mkdirs() }
        File(ws, "Main.kt").writeText("val v = 1\n")
        File(ws, "Temp.kt").writeText("val temp = true\n")

        val store = GitSnapshotStore(snapRoot)
        assertThat(store.isTooBroad(File("/"))).isTrue()
        assertThat(store.isTooBroad(snapRoot.parentFile!!)).isTrue()

        val handle = store.capture(ws)
        assertThat(handle).isNotNull()

        File(ws, "Main.kt").writeText("val v = 2\n")
        File(ws, "Created.kt").writeText("val created = 1\n")
        File(ws, "Temp.kt").delete()

        val diff = store.diffSince(ws, handle!!)
        assertThat(diff.changes.map { it.relativePath to it.status })
            .containsExactly("Created.kt" to "added", "Main.kt" to "modified", "Temp.kt" to "deleted")

        val restored = store.restore(ws, handle).getOrThrow()
        assertThat(restored).isAtLeast(1)
        assertThat(File(ws, "Main.kt").readText()).isEqualTo("val v = 1\n")
        assertThat(File(ws, "Temp.kt").readText()).isEqualTo("val temp = true\n")
        assertThat(File(ws, "Created.kt").exists()).isFalse()
    }

    @Test
    fun `gitEngine refuses parent git escape and propagates shadow worktree deletions`() = runBlocking {
        val outerRepo = tempFolder.newFolder("outer_git")
        GitEngine().initRepository(outerRepo.absolutePath)
        val isolatedChild =
            File(outerRepo, "plain_child").apply {
                mkdirs()
                File(this, "keep.txt").writeText("keep\n")
                File(this, "drop.txt").writeText("drop\n")
            }

        val engine = GitEngine()
        assertThat(engine.inspectSummary(isolatedChild.absolutePath, includeDiff = false).isGitRepo).isFalse()

        val wtDir = tempFolder.newFolder("wt_del").resolve("worker")
        val wt = engine.createIsolatedWorktree(isolatedChild.absolutePath, "del-branch", wtDir)
        File(wt.path, "drop.txt").delete()
        val merge = engine.mergeIsolatedWorktree(isolatedChild.absolutePath, File(wt.path), wt.branch)
        assertThat(merge.clean).isTrue()
        assertThat(File(isolatedChild, "drop.txt").exists()).isFalse()
        assertThat(File(isolatedChild, "keep.txt").exists()).isTrue()
    }

    @Test
    fun `environmentPreflight dynamically discovers installed tools, ignores broken links, and checks active stack tools`() {
        val ws = tempFolder.newFolder("preflight_ws")
        File(ws, "Gemfile").writeText("source 'https://rubygems.org'\n")
        File(ws, "package.json").writeText("{}")
        val rootfs = tempFolder.newFolder("rootfs")
        val usrLocalBin = File(rootfs, "usr/local/bin").apply { mkdirs() }
        val usrBin = File(rootfs, "usr/bin").apply { mkdirs() }

        // Stub scripts and core plumbing (ls) should not pollute available developer tools
        File(usrLocalBin, "python").apply {
            writeText("#!/bin/sh\necho \"not installed yet\" >&2\nexit 127\n")
            setExecutable(true, false)
        }
        File(usrBin, "ls").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true, false)
        }
        java.nio.file.Files.createSymbolicLink(File(usrBin, "node").toPath(), File("/nonexistent/node").toPath())
        listOf("ruby", "bun", "apt-get").forEach { name ->
            File(usrBin, name).apply {
                writeText("#!/bin/sh\n")
                setExecutable(true, false)
            }
        }
        java.nio.file.Files.createSymbolicLink(
            File(usrBin, "python3").toPath(),
            java.nio.file.Paths.get("/usr/bin/apt-get"),
        )

        val probe = EnvironmentPreflight.probe(ws, extraBinDirs = listOf(usrLocalBin, usrBin), includeHostPath = false)
        assertThat(probe.detectedStacks).containsAtLeast("Ruby", "Node/JS")
        assertThat(probe.availableBinaries).containsAtLeast("ruby", "bun", "apt-get", "python3")
        assertThat(probe.availableBinaries).doesNotContain("python")
        assertThat(probe.availableBinaries).doesNotContain("node")
        assertThat(probe.availableBinaries).doesNotContain("ls")
        assertThat(probe.missingCommonBinaries).containsAtLeast("node", "npm")
        assertThat(probe.missingCommonBinaries).doesNotContain("ruby")

        val summary = probe.formatConciseSummary()
        assertThat(summary).contains("PATH tools:")
        assertThat(summary).contains("bun")
        assertThat(summary).contains("Missing for active stacks: node, npm")
    }

    @Test
    fun `discoverProjectMemory prefers AGENTS override before AGENTS md`() {
        val repo = tempFolder.newFolder("override_repo")
        File(repo, ".git").mkdirs()
        File(repo, "AGENTS.md").writeText("Base AGENTS rule")
        File(repo, "AGENTS.override.md").writeText("Override AGENTS rule")

        val entries = WorkspaceDiscovery.discoverProjectMemory(repo)
        assertThat(entries.map { it.content }).containsExactly("Override AGENTS rule")
    }
}
