package dev.algospider.agent.syntax

import io.github.dingyi222666.monarch.language.Language
import io.github.dingyi222666.monarch.language.LanguageRegistry
import io.github.dingyi222666.monarch.languages.AbapLanguage
import io.github.dingyi222666.monarch.languages.ApexLanguage
import io.github.dingyi222666.monarch.languages.AzcliLanguage
import io.github.dingyi222666.monarch.languages.BatLanguage
import io.github.dingyi222666.monarch.languages.BicepLanguage
import io.github.dingyi222666.monarch.languages.CameligoLanguage
import io.github.dingyi222666.monarch.languages.ClojureLanguage
import io.github.dingyi222666.monarch.languages.CoffeescriptLanguage
import io.github.dingyi222666.monarch.languages.CppLanguage
import io.github.dingyi222666.monarch.languages.CsharpLanguage
import io.github.dingyi222666.monarch.languages.CspLanguage
import io.github.dingyi222666.monarch.languages.CssLanguage
import io.github.dingyi222666.monarch.languages.CypherLanguage
import io.github.dingyi222666.monarch.languages.DartLanguage
import io.github.dingyi222666.monarch.languages.DockerfileLanguage
import io.github.dingyi222666.monarch.languages.EclLanguage
import io.github.dingyi222666.monarch.languages.ElixirLanguage
import io.github.dingyi222666.monarch.languages.Flow9Language
import io.github.dingyi222666.monarch.languages.FsharpLanguage
import io.github.dingyi222666.monarch.languages.GoLanguage
import io.github.dingyi222666.monarch.languages.GraphqlLanguage
import io.github.dingyi222666.monarch.languages.HandlebarsLanguage
import io.github.dingyi222666.monarch.languages.HclLanguage
import io.github.dingyi222666.monarch.languages.HtmlLanguage
import io.github.dingyi222666.monarch.languages.JavaLanguage
import io.github.dingyi222666.monarch.languages.JavascriptLanguage
import io.github.dingyi222666.monarch.languages.JuliaLanguage
import io.github.dingyi222666.monarch.languages.KotlinLanguage
import io.github.dingyi222666.monarch.languages.LessLanguage
import io.github.dingyi222666.monarch.languages.LexonLanguage
import io.github.dingyi222666.monarch.languages.LiquidLanguage
import io.github.dingyi222666.monarch.languages.LuaLanguage
import io.github.dingyi222666.monarch.languages.M3Language
import io.github.dingyi222666.monarch.languages.MarkdownLanguage
import io.github.dingyi222666.monarch.languages.MdxLanguage
import io.github.dingyi222666.monarch.languages.MipsLanguage
import io.github.dingyi222666.monarch.languages.MsdaxLanguage
import io.github.dingyi222666.monarch.languages.MysqlLanguage
import io.github.dingyi222666.monarch.languages.`Objective-cLanguage`
import io.github.dingyi222666.monarch.languages.PascalLanguage
import io.github.dingyi222666.monarch.languages.PascaligoLanguage
import io.github.dingyi222666.monarch.languages.PerlLanguage
import io.github.dingyi222666.monarch.languages.PhpLanguage
import io.github.dingyi222666.monarch.languages.PlaLanguage
import io.github.dingyi222666.monarch.languages.PostiatsLanguage
import io.github.dingyi222666.monarch.languages.PowerqueryLanguage
import io.github.dingyi222666.monarch.languages.PowershellLanguage
import io.github.dingyi222666.monarch.languages.ProtobufLanguage
import io.github.dingyi222666.monarch.languages.PugLanguage
import io.github.dingyi222666.monarch.languages.PythonLanguage
import io.github.dingyi222666.monarch.languages.QsharpLanguage
import io.github.dingyi222666.monarch.languages.RLanguage
import io.github.dingyi222666.monarch.languages.RazorLanguage
import io.github.dingyi222666.monarch.languages.RedisLanguage
import io.github.dingyi222666.monarch.languages.RestructuredtextLanguage
import io.github.dingyi222666.monarch.languages.RubyLanguage
import io.github.dingyi222666.monarch.languages.RustLanguage
import io.github.dingyi222666.monarch.languages.SbLanguage
import io.github.dingyi222666.monarch.languages.ScalaLanguage
import io.github.dingyi222666.monarch.languages.SchemeLanguage
import io.github.dingyi222666.monarch.languages.ScssLanguage
import io.github.dingyi222666.monarch.languages.ShellLanguage
import io.github.dingyi222666.monarch.languages.SparqlLanguage
import io.github.dingyi222666.monarch.languages.SqlLanguage
import io.github.dingyi222666.monarch.languages.StLanguage
import io.github.dingyi222666.monarch.languages.SwiftLanguage
import io.github.dingyi222666.monarch.languages.SystemverilogLanguage
import io.github.dingyi222666.monarch.languages.TclLanguage
import io.github.dingyi222666.monarch.languages.TwigLanguage
import io.github.dingyi222666.monarch.languages.TypescriptLanguage
import io.github.dingyi222666.monarch.languages.VbLanguage
import io.github.dingyi222666.monarch.languages.WgslLanguage
import io.github.dingyi222666.monarch.languages.XmlLanguage
import io.github.dingyi222666.monarch.languages.YamlLanguage
import io.github.dingyi222666.monarch.types.IMonarchLanguage
import io.github.dingyi222666.monarch.types.ITokenizationSupport
import io.github.dingyi222666.regex.oniguruma.applyOnigRegexLibToGlobal
import java.util.Locale

data class SyntaxLanguageSpec(
    val id: String,
    val displayName: String,
    val extensions: Set<String> = emptySet(),
    val fileNames: Set<String> = emptySet(),
    val aliases: Set<String> = emptySet(),
    val embeddedIds: List<String> = emptyList(),
    internal val grammarProvider: () -> IMonarchLanguage,
)

/**
 * Lazy registry spanning all 74 Monarch pack languages plus custom grammars for JSON, TOML, Starlark `.rules`, INI, and
 * Diff/Patch files, compiling grammars only on demand with Oniguruma/Joni compatibility.
 */
object SyntaxLanguageRegistry {
    private val lock = Any()
    private val monarchRegistry = LanguageRegistry()
    @Volatile private var regexInitialized = false

    val PlainText =
        SyntaxLanguageSpec(
            id = "plaintext",
            displayName = "Plain Text",
            extensions = setOf("txt", "log", "out"),
            aliases = setOf("text", "plain", "plaintext"),
            grammarProvider = { CustomSyntaxLanguages.PlainTextLanguage },
        )

    private val specs: List<SyntaxLanguageSpec> =
        listOf(
            SyntaxLanguageSpec(
                id = "kotlin",
                displayName = "Kotlin",
                extensions = setOf("kt", "kts"),
                aliases = setOf("kt", "kts", "kotlin"),
                grammarProvider = { KotlinLanguage },
            ),
            SyntaxLanguageSpec(
                id = "java",
                displayName = "Java",
                extensions = setOf("java", "gradle"),
                aliases = setOf("java"),
                grammarProvider = { JavaLanguage },
            ),
            SyntaxLanguageSpec(
                id = "rust",
                displayName = "Rust",
                extensions = setOf("rs"),
                aliases = setOf("rs", "rust"),
                grammarProvider = { RustLanguage },
            ),
            SyntaxLanguageSpec(
                id = "python",
                displayName = "Python",
                extensions = setOf("py", "pyi", "pyw"),
                aliases = setOf("py", "python", "python3"),
                grammarProvider = { PythonLanguage },
            ),
            SyntaxLanguageSpec(
                id = "typescript",
                displayName = "TypeScript",
                extensions = setOf("ts", "tsx", "mts", "cts"),
                aliases = setOf("ts", "tsx", "typescript"),
                grammarProvider = { TypescriptLanguage },
            ),
            SyntaxLanguageSpec(
                id = "js",
                displayName = "JavaScript",
                extensions = setOf("js", "jsx", "mjs", "cjs"),
                aliases = setOf("js", "jsx", "javascript", "node", "mjs", "cjs"),
                grammarProvider = { JavascriptLanguage },
            ),
            SyntaxLanguageSpec(
                id = "json",
                displayName = "JSON",
                extensions = setOf("json", "jsonl", "jsonc", "json5"),
                fileNames = setOf("package.json", "tsconfig.json", "hooks.json", "policies.json"),
                aliases = setOf("json", "jsonc", "json5", "jsonl"),
                grammarProvider = { CustomSyntaxLanguages.JsonLanguage },
            ),
            SyntaxLanguageSpec(
                id = "toml",
                displayName = "TOML",
                extensions = setOf("toml"),
                fileNames = setOf("Cargo.toml", "Cargo.lock", "libs.versions.toml", "pyproject.toml"),
                aliases = setOf("toml"),
                grammarProvider = { CustomSyntaxLanguages.TomlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "starlark",
                displayName = "Starlark / Rules",
                extensions = setOf("rules", "bzl", "bazel", "star"),
                fileNames = setOf("BUILD", "BUILD.bazel", "WORKSPACE", "default.rules"),
                aliases = setOf("starlark", "rules", "bzl", "bazel"),
                grammarProvider = { CustomSyntaxLanguages.StarlarkLanguage },
            ),
            SyntaxLanguageSpec(
                id = "shell",
                displayName = "Shell / Bash",
                extensions = setOf("sh", "bash", "zsh", "ksh", "fish"),
                fileNames = setOf(".bashrc", ".zshrc", ".profile", "gradlew"),
                aliases = setOf("sh", "bash", "zsh", "shell", "console", "terminal"),
                grammarProvider = { ShellLanguage },
            ),
            SyntaxLanguageSpec(
                id = "xml",
                displayName = "XML",
                extensions = setOf("xml", "xsd", "xsl", "svg", "plist", "iml"),
                fileNames = setOf("AndroidManifest.xml", "pom.xml"),
                aliases = setOf("xml", "svg"),
                grammarProvider = { XmlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "html",
                displayName = "HTML",
                extensions = setOf("html", "htm", "xhtml"),
                aliases = setOf("html", "htm"),
                embeddedIds = listOf("js", "css"),
                grammarProvider = { HtmlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "astro",
                displayName = "Astro",
                extensions = setOf("astro"),
                aliases = setOf("astro"),
                embeddedIds = listOf("ts", "js", "css", "html"),
                grammarProvider = { HtmlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "vue",
                displayName = "Vue",
                extensions = setOf("vue"),
                aliases = setOf("vue"),
                embeddedIds = listOf("ts", "js", "css", "html"),
                grammarProvider = { HtmlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "svelte",
                displayName = "Svelte",
                extensions = setOf("svelte"),
                aliases = setOf("svelte"),
                embeddedIds = listOf("ts", "js", "css", "html"),
                grammarProvider = { HtmlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "css",
                displayName = "CSS",
                extensions = setOf("css"),
                aliases = setOf("css"),
                grammarProvider = { CssLanguage },
            ),
            SyntaxLanguageSpec(
                id = "scss",
                displayName = "SCSS",
                extensions = setOf("scss"),
                aliases = setOf("scss", "sass"),
                grammarProvider = { ScssLanguage },
            ),
            SyntaxLanguageSpec(
                id = "less",
                displayName = "Less",
                extensions = setOf("less"),
                aliases = setOf("less"),
                grammarProvider = { LessLanguage },
            ),
            SyntaxLanguageSpec(
                id = "yaml",
                displayName = "YAML",
                extensions = setOf("yml", "yaml"),
                aliases = setOf("yaml", "yml"),
                grammarProvider = { YamlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "markdown",
                displayName = "Markdown",
                extensions = setOf("md", "markdown"),
                aliases = setOf("md", "markdown"),
                embeddedIds = listOf("html"),
                grammarProvider = { MarkdownLanguage },
            ),
            SyntaxLanguageSpec(
                id = "mdx",
                displayName = "MDX",
                extensions = setOf("mdx"),
                aliases = setOf("mdx"),
                embeddedIds = listOf("js", "html"),
                grammarProvider = { MdxLanguage },
            ),
            SyntaxLanguageSpec(
                id = "diff",
                displayName = "Diff / Patch",
                extensions = setOf("diff", "patch"),
                aliases = setOf("diff", "patch", "udiff"),
                grammarProvider = { CustomSyntaxLanguages.DiffLanguage },
            ),
            SyntaxLanguageSpec(
                id = "go",
                displayName = "Go",
                extensions = setOf("go", "mod"),
                aliases = setOf("go", "golang"),
                grammarProvider = { GoLanguage },
            ),
            SyntaxLanguageSpec(
                id = "cpp",
                displayName = "C / C++",
                extensions = setOf("c", "h", "cpp", "cc", "cxx", "hpp", "hh", "hxx"),
                aliases = setOf("c", "cpp", "c++", "cxx", "cc", "h", "hpp"),
                grammarProvider = { CppLanguage },
            ),
            SyntaxLanguageSpec(
                id = "csharp",
                displayName = "C#",
                extensions = setOf("cs", "csx"),
                aliases = setOf("cs", "csharp", "c#"),
                grammarProvider = { CsharpLanguage },
            ),
            SyntaxLanguageSpec(
                id = "swift",
                displayName = "Swift",
                extensions = setOf("swift"),
                aliases = setOf("swift"),
                grammarProvider = { SwiftLanguage },
            ),
            SyntaxLanguageSpec(
                id = "dart",
                displayName = "Dart",
                extensions = setOf("dart"),
                aliases = setOf("dart"),
                grammarProvider = { DartLanguage },
            ),
            SyntaxLanguageSpec(
                id = "objective-c",
                displayName = "Objective-C",
                extensions = setOf("m", "mm"),
                aliases = setOf("objc", "objective-c", "objectivec"),
                grammarProvider = { `Objective-cLanguage` },
            ),
            SyntaxLanguageSpec(
                id = "php",
                displayName = "PHP",
                extensions = setOf("php", "phtml"),
                aliases = setOf("php"),
                embeddedIds = listOf("html", "js", "css"),
                grammarProvider = { PhpLanguage },
            ),
            SyntaxLanguageSpec(
                id = "ruby",
                displayName = "Ruby",
                extensions = setOf("rb", "rake", "gemspec"),
                fileNames = setOf("Gemfile", "Rakefile"),
                aliases = setOf("rb", "ruby"),
                grammarProvider = { RubyLanguage },
            ),
            SyntaxLanguageSpec(
                id = "sql",
                displayName = "SQL",
                extensions = setOf("sql", "sqlite"),
                aliases = setOf("sql", "postgres", "sqlite"),
                grammarProvider = { SqlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "mysql",
                displayName = "MySQL",
                aliases = setOf("mysql"),
                grammarProvider = { MysqlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "dockerfile",
                displayName = "Dockerfile",
                extensions = setOf("dockerfile"),
                fileNames = setOf("Dockerfile", "Containerfile"),
                aliases = setOf("dockerfile", "docker"),
                grammarProvider = { DockerfileLanguage },
            ),
            SyntaxLanguageSpec(
                id = "protobuf",
                displayName = "Protobuf",
                extensions = setOf("proto"),
                aliases = setOf("proto", "protobuf"),
                grammarProvider = { ProtobufLanguage },
            ),
            SyntaxLanguageSpec(
                id = "graphql",
                displayName = "GraphQL",
                extensions = setOf("graphql", "gql"),
                aliases = setOf("graphql", "gql"),
                grammarProvider = { GraphqlLanguage },
            ),
            SyntaxLanguageSpec(
                id = "ini",
                displayName = "INI / Properties",
                extensions = setOf("ini", "cfg", "conf", "properties", "env", "pro", "gitignore", "editorconfig"),
                fileNames =
                    setOf(
                        ".gitignore",
                        ".geminiignore",
                        ".env",
                        "gradle.properties",
                        "local.properties",
                        "consumer-rules.pro",
                        "proguard-rules.pro",
                    ),
                aliases = setOf("ini", "properties", "dotenv", "env", "conf", "proguard"),
                grammarProvider = { CustomSyntaxLanguages.IniConfigLanguage },
            ),
            SyntaxLanguageSpec("elixir", "Elixir", setOf("ex", "exs"), grammarProvider = { ElixirLanguage }),
            SyntaxLanguageSpec(
                "clojure",
                "Clojure",
                setOf("clj", "cljs", "cljc", "edn"),
                aliases = setOf("clj", "clojure"),
                grammarProvider = { ClojureLanguage },
            ),
            SyntaxLanguageSpec(
                "scala",
                "Scala",
                setOf("scala", "sc"),
                aliases = setOf("scala"),
                grammarProvider = { ScalaLanguage },
            ),
            SyntaxLanguageSpec(
                "fsharp",
                "F#",
                setOf("fs", "fsx", "fsi"),
                aliases = setOf("fs", "fsharp"),
                grammarProvider = { FsharpLanguage },
            ),
            SyntaxLanguageSpec("lua", "Lua", setOf("lua"), aliases = setOf("lua"), grammarProvider = { LuaLanguage }),
            SyntaxLanguageSpec(
                "perl",
                "Perl",
                setOf("pl", "pm"),
                aliases = setOf("pl", "perl"),
                grammarProvider = { PerlLanguage },
            ),
            SyntaxLanguageSpec("r", "R", setOf("r", "rmd"), aliases = setOf("r"), grammarProvider = { RLanguage }),
            SyntaxLanguageSpec(
                "julia",
                "Julia",
                setOf("jl"),
                aliases = setOf("jl", "julia"),
                grammarProvider = { JuliaLanguage },
            ),
            SyntaxLanguageSpec(
                "powershell",
                "PowerShell",
                setOf("ps1", "psm1"),
                aliases = setOf("ps1", "powershell", "pwsh"),
                grammarProvider = { PowershellLanguage },
            ),
            SyntaxLanguageSpec(
                "bat",
                "Batch",
                setOf("bat", "cmd"),
                aliases = setOf("bat", "batch", "cmd"),
                grammarProvider = { BatLanguage },
            ),
            SyntaxLanguageSpec(
                "hcl",
                "HCL / Terraform",
                setOf("tf", "tfvars", "hcl"),
                aliases = setOf("tf", "terraform", "hcl"),
                grammarProvider = { HclLanguage },
            ),
            SyntaxLanguageSpec("bicep", "Bicep", setOf("bicep"), grammarProvider = { BicepLanguage }),
            SyntaxLanguageSpec("wgsl", "WGSL", setOf("wgsl"), grammarProvider = { WgslLanguage }),
            SyntaxLanguageSpec(
                "systemverilog",
                "SystemVerilog",
                setOf("sv", "svh", "v"),
                aliases = setOf("verilog", "sv"),
                grammarProvider = { SystemverilogLanguage },
            ),
            SyntaxLanguageSpec(
                "coffeescript",
                "CoffeeScript",
                setOf("coffee"),
                grammarProvider = { CoffeescriptLanguage },
            ),
            SyntaxLanguageSpec(
                "handlebars",
                "Handlebars",
                setOf("hbs", "handlebars"),
                embeddedIds = listOf("html"),
                grammarProvider = { HandlebarsLanguage },
            ),
            SyntaxLanguageSpec(
                "liquid",
                "Liquid",
                setOf("liquid"),
                embeddedIds = listOf("html"),
                grammarProvider = { LiquidLanguage },
            ),
            SyntaxLanguageSpec(
                "pug",
                "Pug",
                setOf("pug", "jade"),
                embeddedIds = listOf("js", "css"),
                grammarProvider = { PugLanguage },
            ),
            SyntaxLanguageSpec(
                "razor",
                "Razor",
                setOf("cshtml", "razor"),
                embeddedIds = listOf("html", "js", "css"),
                grammarProvider = { RazorLanguage },
            ),
            SyntaxLanguageSpec(
                "twig",
                "Twig",
                setOf("twig"),
                embeddedIds = listOf("html"),
                grammarProvider = { TwigLanguage },
            ),
            SyntaxLanguageSpec(
                "restructuredtext",
                "reST",
                setOf("rst"),
                grammarProvider = { RestructuredtextLanguage },
            ),
            SyntaxLanguageSpec(
                "scheme",
                "Scheme / Lisp",
                setOf("scm", "ss", "lisp"),
                aliases = setOf("lisp", "scheme"),
                grammarProvider = { SchemeLanguage },
            ),
            SyntaxLanguageSpec("tcl", "Tcl", setOf("tcl"), grammarProvider = { TclLanguage }),
            SyntaxLanguageSpec("pascal", "Pascal", setOf("pas", "dpr"), grammarProvider = { PascalLanguage }),
            SyntaxLanguageSpec("vb", "Visual Basic", setOf("vb", "vbs"), grammarProvider = { VbLanguage }),
            SyntaxLanguageSpec("cypher", "Cypher", setOf("cypher", "cyp"), grammarProvider = { CypherLanguage }),
            SyntaxLanguageSpec("sparql", "SPARQL", setOf("rq", "sparql"), grammarProvider = { SparqlLanguage }),
            SyntaxLanguageSpec("redis", "Redis", setOf("redis"), grammarProvider = { RedisLanguage }),
            SyntaxLanguageSpec("apex", "Apex", setOf("cls", "trigger"), grammarProvider = { ApexLanguage }),
            SyntaxLanguageSpec("abap", "ABAP", setOf("abap"), grammarProvider = { AbapLanguage }),
            SyntaxLanguageSpec("azcli", "Azure CLI", setOf("azcli"), grammarProvider = { AzcliLanguage }),
            SyntaxLanguageSpec("cameligo", "CameLIGO", setOf("mligo"), grammarProvider = { CameligoLanguage }),
            SyntaxLanguageSpec("csp", "CSP", grammarProvider = { CspLanguage }),
            SyntaxLanguageSpec("ecl", "ECL", setOf("ecl"), grammarProvider = { EclLanguage }),
            SyntaxLanguageSpec("flow9", "Flow9", setOf("flow"), grammarProvider = { Flow9Language }),
            SyntaxLanguageSpec("lexon", "Lexon", setOf("lex"), grammarProvider = { LexonLanguage }),
            SyntaxLanguageSpec("m3", "Modula-3", setOf("m3", "i3"), grammarProvider = { M3Language }),
            SyntaxLanguageSpec(
                "mips",
                "MIPS Assembly",
                setOf("asm", "s"),
                aliases = setOf("asm", "mips"),
                grammarProvider = { MipsLanguage },
            ),
            SyntaxLanguageSpec("msdax", "MSDAX", setOf("dax"), grammarProvider = { MsdaxLanguage }),
            SyntaxLanguageSpec("pascaligo", "PascaLIGO", setOf("ligo"), grammarProvider = { PascaligoLanguage }),
            SyntaxLanguageSpec("pla", "PLA", setOf("pla"), grammarProvider = { PlaLanguage }),
            SyntaxLanguageSpec("postiats", "ATS", setOf("dats", "sats"), grammarProvider = { PostiatsLanguage }),
            SyntaxLanguageSpec("powerquery", "PowerQuery", setOf("pq"), grammarProvider = { PowerqueryLanguage }),
            SyntaxLanguageSpec("qsharp", "Q#", setOf("qs"), grammarProvider = { QsharpLanguage }),
            SyntaxLanguageSpec("sb", "Small Basic", setOf("sb"), grammarProvider = { SbLanguage }),
            SyntaxLanguageSpec("st", "Structured Text", setOf("st"), grammarProvider = { StLanguage }),
            PlainText,
        )

    private val byId = specs.associateBy { it.id.lowercase(Locale.US) }
    private val byFileName = buildMap {
        specs.forEach { spec -> spec.fileNames.forEach { name -> put(name.lowercase(Locale.US), spec) } }
    }
    private val byExt = buildMap {
        specs.forEach { spec -> spec.extensions.forEach { ext -> putIfAbsent(ext.lowercase(Locale.US), spec) } }
    }
    private val byAlias = buildMap {
        specs.forEach { spec ->
            put(spec.id.lowercase(Locale.US), spec)
            spec.aliases.forEach { alias -> putIfAbsent(alias.lowercase(Locale.US), spec) }
        }
    }

    fun allLanguages(): List<SyntaxLanguageSpec> = specs.sortedBy { it.displayName }

    fun findById(languageId: String?): SyntaxLanguageSpec? =
        languageId?.trim()?.lowercase(Locale.US)?.let { byAlias[it] ?: byId[it] }

    fun detectLanguage(fileNameOrPath: String? = null, languageHint: String? = null): SyntaxLanguageSpec {
        findById(languageHint)?.let {
            return it
        }
        val nameOnly = fileNameOrPath?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
        if (nameOnly.isEmpty()) return PlainText
        val lowName = nameOnly.lowercase(Locale.US)
        byFileName[lowName]?.let {
            return it
        }
        if (lowName.startsWith("dockerfile")) return byId["dockerfile"] ?: PlainText
        if (lowName.endsWith(".rules")) return byId["starlark"] ?: PlainText
        val ext = nameOnly.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            byExt[ext]?.let {
                return it
            }
        }
        return PlainText
    }

    internal fun getOrCreateTokenizer(spec: SyntaxLanguageSpec): ITokenizationSupport? =
        synchronized(lock) {
            if (!regexInitialized) {
                runCatching { applyOnigRegexLibToGlobal() }
                regexInitialized = true
            }
            ensureRegisteredLocked(spec.id)
            monarchRegistry.getTokenizer(spec.id)
        }

    private fun ensureRegisteredLocked(id: String, visiting: MutableSet<String> = mutableSetOf()) {
        if (monarchRegistry.isRegisteredLanguage(id) || !visiting.add(id)) return
        val spec = byId[id] ?: return
        spec.embeddedIds.forEach { dep -> ensureRegisteredLocked(dep, visiting) }
        if (id == "js" && !monarchRegistry.isRegisteredLanguage("javascript")) {
            ensureRegisteredLocked("javascript", visiting)
        }
        val embedded =
            mapOf(
                "text/javascript" to "js",
                "javascript" to "js",
                "text/typescript" to "ts",
                "typescript" to "ts",
                "text/css" to "css",
                "css" to "css",
                "text/html" to "html",
                "html" to "html",
            )
        runCatching {
            val lang =
                Language(
                    languageName = spec.displayName,
                    languageId = spec.id,
                    fileExtensions = spec.extensions.toList(),
                    embeddedLanguages = embedded,
                    monarchLanguage = spec.grammarProvider(),
                )
            monarchRegistry.registerLanguage(lang, compileToTokenizer = true, maxTokenizationLineLength = 4_000)
        }
        if (spec.id == "js" && !monarchRegistry.isRegisteredLanguage("javascript")) {
            runCatching {
                monarchRegistry.registerLanguage(
                    Language(
                        languageName = "JavaScript",
                        languageId = "javascript",
                        fileExtensions = listOf("js"),
                        monarchLanguage = spec.grammarProvider(),
                    ),
                    compileToTokenizer = true,
                    maxTokenizationLineLength = 4_000,
                )
            }
        }
    }
}
