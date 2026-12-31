package dev.algospider.agent.workspace

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeWorkspaceBridgeTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun nativeLibrary_executesTreeSitterPatchSearchAndStarlarkEngines() {
        assumeTrue(
            "Host native library not present: ${NativeWorkspaceBridge.loadError}",
            NativeWorkspaceBridge.isAvailable,
        )
        assertThat(NativeWorkspaceBridge.version()).isEqualTo("antigravity-workspace-rs/0.1.0")

        val nestedDanger =
            NativeWorkspaceBridge.analyzeShell(
                "for target in /tmp/a /tmp/b; do env X=1 rm --force \"\$target\"; done"
            )!!
        assertThat(nestedDanger.parsedOk).isTrue()
        assertThat(nestedDanger.dangerousMatch).isEqualTo("ForcedRm")

        val quotedRedir = NativeWorkspaceBridge.analyzeShell("echo 'not > redirect' # > comment")!!
        assertThat(quotedRedir.hasRedirection).isFalse()

        val ws = tempFolder.newFolder("ws")
        File(ws, ".gitignore").writeText("ignored/\n")
        File(ws, "ignored/Skip.kt").apply {
            parentFile!!.mkdirs()
            writeText("val skipped = true\n")
        }
        File(ws, "agent/policy/PolicyEngine.kt").apply {
            parentFile!!.mkdirs()
            writeText("class PolicyEngine {\n    fun checkStarlark() = true\n}\n")
        }

        val fuzzy = WorkspaceDiscovery.fuzzySearchFiles(ws, "pe.kt", respectIgnoreFiles = true, maxResults = 10)
        assertThat(fuzzy.map { it.name }).containsExactly("PolicyEngine.kt")

        val grepHits = WorkspaceFiles.grepSearch(ws, "checkStarlark")
        assertThat(grepHits).hasSize(1)
        assertThat(grepHits.first().line).isEqualTo(2)

        val diff = WorkspaceFiles.computeUnifiedDiff("App.kt", "fun a() = 1\n", "fun a() = 2\n")
        assertThat(diff.second).isEqualTo(1)
        assertThat(diff.third).isEqualTo(1)
        assertThat(diff.first).contains("-fun a() = 1")
        assertThat(diff.first).contains("+fun a() = 2")
    }
}
