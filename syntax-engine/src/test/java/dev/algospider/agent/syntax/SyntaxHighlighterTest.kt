package dev.algospider.agent.syntax

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SyntaxHighlighterTest {

    @Test
    fun languageRegistry_resolvesAllCommonExtensionsFilenamesAndCodeFences() {
        assertThat(SyntaxLanguageRegistry.detectLanguage("MainActivity.kt").id).isEqualTo("kotlin")
        assertThat(SyntaxLanguageRegistry.detectLanguage("src/web_ops.rs").id).isEqualTo("rust")
        assertThat(SyntaxLanguageRegistry.detectLanguage("app/Cargo.toml").id).isEqualTo("toml")
        assertThat(SyntaxLanguageRegistry.detectLanguage("gradle/libs.versions.toml").id).isEqualTo("toml")
        assertThat(SyntaxLanguageRegistry.detectLanguage(".agent/rules/default.rules").id).isEqualTo("starlark")
        assertThat(SyntaxLanguageRegistry.detectLanguage(".agent/hooks.json").id).isEqualTo("json")
        assertThat(SyntaxLanguageRegistry.detectLanguage("Dockerfile").id).isEqualTo("dockerfile")
        assertThat(SyntaxLanguageRegistry.detectLanguage(languageHint = "tsx").id).isEqualTo("typescript")
        assertThat(SyntaxLanguageRegistry.detectLanguage(languageHint = "bash").id).isEqualTo("shell")
        assertThat(SyntaxLanguageRegistry.detectLanguage(languageHint = "py").id).isEqualTo("python")
        assertThat(SyntaxLanguageRegistry.detectLanguage(languageHint = "cpp").id).isEqualTo("cpp")
        assertThat(SyntaxLanguageRegistry.detectLanguage("portfolio/src/components/Hero.astro").id).isEqualTo("astro")
        assertThat(SyntaxLanguageRegistry.detectLanguage("src/App.vue").id).isEqualTo("vue")
        assertThat(SyntaxLanguageRegistry.detectLanguage("src/Counter.svelte").id).isEqualTo("svelte")
        assertThat(SyntaxLanguageRegistry.detectLanguage("README.unknown").id).isEqualTo("plaintext")
        assertThat(SyntaxLanguageRegistry.allLanguages().size).isAtLeast(75)

        val astroDoc =
            SyntaxHighlighter.highlight(
                "<section id=\"hero\" class=\"nb\"><script>const x = 1;</script></section>",
                fileNameOrPath = "Hero.astro",
            )
        assertThat(astroDoc.lines.flatMap { it.spans }).isNotEmpty()
    }

    @Test
    fun highlighter_tokenizesKotlinRustPythonHtmlJsonTomlStarlarkAndDiff() {
        val samples =
            listOf(
                Triple("Main.kt", null, "/* multi */\nfun hello(): Int = 42 // hi"),
                Triple("lib.rs", null, "pub fn answer(x: &str) -> usize { \"ok\".len() + 1 }"),
                Triple("app.py", null, "# comment\ndef greet(name: str):\n    return f\"hi {name}\""),
                Triple("index.html", null, "<div class=\"hero\"><script>const x = 1;</script></div>"),
                Triple("pkg.json", null, "{\"name\": \"agent\", \"version\": 2, \"ok\": true}"),
                Triple("Cargo.toml", null, "[package]\nname = \"ws\" # comment\nedition = \"2024\""),
                Triple("default.rules", null, "prefix_rule(pattern=[\"git\", \"status\"], decision=\"allow\")"),
                Triple("patch.diff", null, "diff --git a/A b/A\n@@ -1 +1 @@\n-old\n+new"),
            )

        for ((path, hint, code) in samples) {
            val doc = SyntaxHighlighter.highlight(code, fileNameOrPath = path, languageHint = hint)
            assertThat(doc.lines).isNotEmpty()
            val roles = doc.lines.flatMap { it.spans }.map { it.role }.toSet()
            assertThat(roles).isNotEmpty()
        }

        val ktDoc = SyntaxHighlighter.highlight("fun demo() { val s = \"hi\"; val n = 99 }", "Demo.kt")
        val ktRoles = ktDoc.lines.first().spans.map { it.role }
        assertThat(ktRoles).containsAtLeast(SyntaxTokenRole.KEYWORD, SyntaxTokenRole.STRING, SyntaxTokenRole.NUMBER)

        val jsonDoc = SyntaxHighlighter.highlight("""{"key": "value", "count": 3, "enabled": true}""", "data.json")
        val jsonRoles = jsonDoc.lines.first().spans.map { it.role }
        assertThat(jsonRoles)
            .containsAtLeast(
                SyntaxTokenRole.ATTRIBUTE,
                SyntaxTokenRole.STRING,
                SyntaxTokenRole.NUMBER,
                SyntaxTokenRole.KEYWORD,
            )

        val diffDoc = SyntaxHighlighter.highlight("@@ -1 +1 @@\n-oldLine\n+newLine", languageHint = "diff")
        assertThat(diffDoc.lines[0].spans.map { it.role }).contains(SyntaxTokenRole.DIFF_HEADER)
        assertThat(diffDoc.lines[1].spans.map { it.role }).contains(SyntaxTokenRole.DIFF_REMOVED)
        assertThat(diffDoc.lines[2].spans.map { it.role }).contains(SyntaxTokenRole.DIFF_ADDED)
    }

    @Test
    fun composeAnnotatedAndVisualTransformation_preserveExactLengthAndIdentityMapping() {
        val code = "const sum = (a: number, b: number) => a + b; // add"
        val spec = SyntaxLanguageRegistry.detectLanguage("math.ts")
        val annotated = highlightCodeToAnnotatedString(code, spec, isDarkTheme = true)
        assertThat(annotated.text).isEqualTo(code)
        assertThat(annotated.spanStyles).isNotEmpty()

        val transformed =
            SyntaxCodeVisualTransformation(spec, isDarkTheme = false)
                .filter(androidx.compose.ui.text.AnnotatedString(code))
        assertThat(transformed.text.text).isEqualTo(code)
        assertThat(transformed.offsetMapping.originalToTransformed(code.length)).isEqualTo(code.length)
        assertThat(transformed.offsetMapping.transformedToOriginal(5)).isEqualTo(5)
    }
}
