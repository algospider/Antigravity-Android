package dev.algospider.agent.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.syntax.SyntaxHighlighter
import dev.algospider.agent.syntax.SyntaxLanguageRegistry
import dev.algospider.agent.syntax.SyntaxTokenRole
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeWorkspaceDeviceTest {
    @Test
    fun androidArm64NativeLibrary_loadsAndRunsAllFourSubsystems() {
        assertThat(NativeWorkspaceBridge.isAvailable).isTrue()
        assertThat(NativeWorkspaceBridge.version()).isEqualTo("antigravity-workspace-rs/0.1.0")

        val shell = NativeWorkspaceBridge.analyzeShell("bash -c 'if true; then rm -rf /tmp/x; fi'")!!
        assertThat(shell.parsedOk).isTrue()
        assertThat(shell.dangerousMatch).isEqualTo("ForcedRm")

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "native_ws_device_test_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            File(root, ".gitignore").writeText("ignored/\n")
            File(root, "ignored/Skip.txt").apply {
                parentFile!!.mkdirs()
                writeText("skip")
            }
            File(root, "src/MainKernel.kt").apply {
                parentFile!!.mkdirs()
                writeText("fun verifyNativeOnS25() = true\n")
            }

            val fuzzy = WorkspaceDiscovery.fuzzySearchFiles(root, "mk.kt", respectIgnoreFiles = true, maxResults = 5)
            assertThat(fuzzy.map { it.name }).containsExactly("MainKernel.kt")

            val hits = WorkspaceFiles.grepSearch(root, "verifyNativeOnS25")
            assertThat(hits).hasSize(1)
            assertThat(hits.first().line).isEqualTo(1)

            val rules =
                listOf(
                    NativeWorkspaceBridge.StarlarkRuleFileInput(
                        "device.rules",
                        """prefix_rule(pattern=["git", ["status", "diff"]], decision="allow")""",
                    )
                )
            val eval = NativeWorkspaceBridge.evaluateStarlarkRules(rules, "git status && git diff")!!
            assertThat(eval.ok).isTrue()
            assertThat(eval.matched).isTrue()
            assertThat(eval.decision).isEqualTo("allow")

            // Semantic command actions + wrapper canonicalization
            val readShell = NativeWorkspaceBridge.analyzeShell("cat src/MainKernel.kt")!!
            assertThat(readShell.parsedActions).hasSize(1)
            assertThat(readShell.parsedActions.first())
                .isInstanceOf(NativeWorkspaceBridge.ParsedShellActionDto.Read::class.java)
            val wrapped = NativeWorkspaceBridge.analyzeShell("bash -lc 'git status --short'")!!
            val direct = NativeWorkspaceBridge.analyzeShell("git status --short")!!
            assertThat(wrapped.canonicalApprovalKey).isEqualTo(direct.canonicalApprovalKey)

            // Rules validation + advisory-locked amendment on device
            val validationOk =
                NativeWorkspaceBridge.validateRulesContent(
                    "default.rules",
                    """prefix_rule(pattern=["./gradlew", "testDebugUnitTest"], decision="allow")""",
                )!!
            assertThat(validationOk.ok).isTrue()
            assertThat(validationOk.ruleCount).isEqualTo(1)

            val rulesFile = File(root, ".agent/rules/default.rules")
            val amend =
                NativeWorkspaceBridge.appendAllowRuleToFile(rulesFile.absolutePath, listOf("./gradlew", "lintDebug"))!!
            assertThat(amend.ok).isTrue()
            assertThat(amend.added).isTrue()
            assertThat(rulesFile.readText()).contains("./gradlew")

            // Net turn diff aggregation with revert elision on arm64
            val netDiff =
                NativeWorkspaceBridge.computeNetTurnDiff(
                    listOf(
                        NativeWorkspaceBridge.TurnFileChangeInput(
                            relativePath = "src/MainKernel.kt",
                            beforeContent = "a\n",
                            afterContent = "a\nb\n",
                        ),
                        NativeWorkspaceBridge.TurnFileChangeInput(
                            relativePath = "src/Unchanged.kt",
                            beforeContent = "same\n",
                            afterContent = "same\n",
                        ),
                    )
                )!!
            assertThat(netDiff.ok).isTrue()
            assertThat(netDiff.files).hasSize(1)
            assertThat(netDiff.totalAdded).isEqualTo(1)
            assertThat(netDiff.unifiedDiff).contains("+b")

            // Web Readability + HTML-to-Markdown + SERP + RRF Fusion on Android arm64
            val readable =
                NativeWorkspaceBridge.extractReadableMarkdown(
                    "https://example.org/docs",
                    "<html><body><nav>Menu</nav><article><h1>Title</h1><p>Readable body paragraph long enough for Readability on arm64 Android WebView devices with code samples.</p><pre><code>fun x() = 1</code></pre></article></body></html>",
                    4096,
                )!!
            assertThat(readable.ok).isTrue()
            assertThat(readable.markdown).contains("Title")
            assertThat(readable.markdown).doesNotContain("Menu")

            val ddg =
                NativeWorkspaceBridge.parseSerpHtml(
                    "duckduckgo",
                    "https://html.duckduckgo.com/html/",
                    """<div class="result"><a class="result__a" href="https://docs.rs/htmd?utm_source=x">htmd</a><a class="result__snippet">Converter</a></div>""",
                    5,
                )!!
            assertThat(ddg.ok).isTrue()
            assertThat(ddg.hits).hasSize(1)
            val fused =
                NativeWorkspaceBridge.fuseSearchResults(
                    listOf(NativeWorkspaceBridge.FusedSearchBatchInput("duckduckgo", ddg.hits)),
                    5,
                )!!
            assertThat(fused.ok).isTrue()
            assertThat(fused.results.first().canonicalUrl).isEqualTo("https://docs.rs/htmd")

            // Modular Monarch-KT multi-language syntax highlighter on Android ART
            val kotlinDoc = SyntaxHighlighter.highlight("fun hi(): Int = 7 // ok", fileNameOrPath = "App.kt")
            assertThat(kotlinDoc.language.id).isEqualTo("kotlin")
            assertThat(kotlinDoc.lines.first().spans.map { it.role })
                .containsAtLeast(SyntaxTokenRole.KEYWORD, SyntaxTokenRole.NUMBER, SyntaxTokenRole.COMMENT)
            assertThat(SyntaxLanguageRegistry.detectLanguage("Cargo.toml").id).isEqualTo("toml")
            assertThat(SyntaxLanguageRegistry.detectLanguage("src/web_ops.rs").id).isEqualTo("rust")
        } finally {
            root.deleteRecursively()
        }
    }
}
