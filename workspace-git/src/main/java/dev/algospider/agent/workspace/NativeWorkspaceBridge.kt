package dev.algospider.agent.workspace

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * JNI bridge to `libantigravity_workspace_rs.so` providing native Rust implementations for:
 * - tree-sitter Bash AST parsing & nested dangerous command detection
 * - 4-pass context-matching apply_patch engine + mixed-EOL SourceFile + shell heredoc extractor + Myers diff
 * - multi-threaded `.gitignore` / `.geminiignore` traversal, `nucleo` fuzzy file search, and ripgrep content search
 * - Starlark execution policy rule evaluation (`prefix_rule` / `network_rule`)
 *
 * When running inside unconfigured host JVM unit tests where the shared library is absent, every wrapper safely returns
 * `null` so existing pure-Kotlin implementations serve as deterministic fallbacks.
 */
object NativeWorkspaceBridge {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "kind"
    }

    @Volatile
    var loadError: String? = null
        private set

    val isAvailable: Boolean = loadNativeLibrary()

    private fun loadNativeLibrary(): Boolean {
        val isAndroid =
            System.getProperty("java.vendor")?.contains("Android", ignoreCase = true) == true ||
                System.getProperty("java.vm.name")?.equals("Dalvik", ignoreCase = true) == true
        if (isAndroid) {
            return runCatching {
                    System.loadLibrary("antigravity_workspace_rs")
                    true
                }
                .getOrElse { err ->
                    loadError = err.message ?: err.javaClass.simpleName
                    false
                }
        }

        // Desktop JVM unit test path: check explicit property or host release artifact.
        val ext =
            when {
                System.getProperty("os.name").orEmpty().lowercase().contains("mac") -> "dylib"
                System.getProperty("os.name").orEmpty().lowercase().contains("win") -> "dll"
                else -> "so"
            }
        val libName = if (ext == "dll") "antigravity_workspace_rs.dll" else "libantigravity_workspace_rs.$ext"
        val explicit =
            System.getProperty("antigravity.workspace.native.lib") ?: System.getenv("ANTIGRAVITY_WORKSPACE_NATIVE_LIB")
        if (!explicit.isNullOrBlank() && File(explicit).isFile) {
            return runCatching {
                    System.load(File(explicit).absolutePath)
                    true
                }
                .getOrElse { err ->
                    loadError = err.message ?: err.javaClass.simpleName
                    false
                }
        }

        val candidates =
            listOf(
                File("workspace-git/src/main/rust/antigravity-workspace-rs/target/release/$libName"),
                File("../workspace-git/src/main/rust/antigravity-workspace-rs/target/release/$libName"),
                File("src/main/rust/antigravity-workspace-rs/target/release/$libName"),
            )
        val found = candidates.firstOrNull { it.isFile }
        if (found != null) {
            return runCatching {
                    System.load(found.absolutePath)
                    true
                }
                .getOrElse { err ->
                    loadError = err.message ?: err.javaClass.simpleName
                    false
                }
        }
        return runCatching {
                System.loadLibrary("antigravity_workspace_rs")
                true
            }
            .getOrElse { err ->
                loadError = err.message ?: err.javaClass.simpleName
                false
            }
    }

    @Serializable
    sealed interface ParsedShellActionDto {
        @Serializable
        @SerialName("read")
        data class Read(val cmd: String, val name: String, val path: String) : ParsedShellActionDto

        @Serializable
        @SerialName("listFiles")
        data class ListFiles(val cmd: String, val path: String? = null) : ParsedShellActionDto

        @Serializable
        @SerialName("search")
        data class Search(val cmd: String, val query: String? = null, val path: String? = null) : ParsedShellActionDto

        @Serializable @SerialName("unknown") data class Unknown(val cmd: String) : ParsedShellActionDto
    }

    @Serializable
    data class NativeShellAnalysis(
        val parsedOk: Boolean = false,
        val isWordOnlySafeSequence: Boolean = false,
        val segments: List<String> = emptyList(),
        val wordOnlyCommands: List<List<String>> = emptyList(),
        val literalCommands: List<List<String>> = emptyList(),
        val commandRoots: List<String> = emptyList(),
        val parsedActions: List<ParsedShellActionDto> = emptyList(),
        val canonicalApprovalKey: String = "",
        val hasRedirection: Boolean = false,
        val hasCommandSubstitution: Boolean = false,
        val hasUnclosedQuote: Boolean = false,
        val isOpaque: Boolean = false,
        val dangerousMatch: String? = null,
    )

    @Serializable
    data class PatchChunkInput(
        val changeContext: String? = null,
        val oldLines: List<String> = emptyList(),
        val newLines: List<String> = emptyList(),
        val contextLineIndices: List<List<Int>> = emptyList(),
        val isEndOfFile: Boolean = false,
    )

    @Serializable
    sealed interface PatchOperationDto {
        @Serializable @SerialName("add") data class Add(val path: String, val contents: String) : PatchOperationDto

        @Serializable @SerialName("delete") data class Delete(val path: String) : PatchOperationDto

        @Serializable
        @SerialName("update")
        data class Update(val path: String, val moveTo: String? = null, val chunks: List<PatchChunkInput>) :
            PatchOperationDto
    }

    @Serializable
    data class ParsedPatchResult(
        val ok: Boolean = false,
        val workdir: String? = null,
        val environmentId: String? = null,
        val operations: List<PatchOperationDto> = emptyList(),
        val error: String? = null,
    )

    @Serializable
    data class AppliedChunksResult(
        val ok: Boolean = false,
        val content: String = "",
        val unifiedDiff: String = "",
        val addedLines: Int = 0,
        val removedLines: Int = 0,
        val error: String? = null,
    )

    @Serializable
    data class UnifiedDiffResult(val unifiedDiff: String = "", val addedLines: Int = 0, val removedLines: Int = 0)

    @Serializable
    data class ShellPatchExtractionResult(
        val found: Boolean = false,
        val workdir: String? = null,
        val patchBody: String? = null,
        val error: String? = null,
    )

    @Serializable
    data class GlobSearchResponse(
        val ok: Boolean = false,
        val paths: List<String> = emptyList(),
        val error: String? = null,
    )

    @Serializable data class FuzzyFileMatch(val relativePath: String, val score: Long = 0L)

    @Serializable
    data class FuzzySearchResponse(
        val ok: Boolean = false,
        val matches: List<FuzzyFileMatch> = emptyList(),
        val error: String? = null,
    )

    @Serializable data class GrepHitDto(val file: String, val absolutePath: String, val line: Long, val preview: String)

    @Serializable
    data class GrepSearchResponse(
        val ok: Boolean = false,
        val hits: List<GrepHitDto> = emptyList(),
        val error: String? = null,
    )

    @Serializable data class StarlarkRuleFileInput(val identifier: String, val content: String)

    @Serializable
    data class MatchedPrefixDto(
        val prefix: List<String> = emptyList(),
        val decision: String = "",
        val justification: String? = null,
    )

    @Serializable
    data class StarlarkEvaluationResponse(
        val ok: Boolean = false,
        val matched: Boolean = false,
        val decision: String? = null,
        val matchedRules: List<MatchedPrefixDto> = emptyList(),
        val justification: String? = null,
        val error: String? = null,
    )

    @Serializable
    data class RuleValidationResponse(val ok: Boolean = false, val ruleCount: Int = 0, val error: String? = null)

    @Serializable
    data class RuleAmendResponse(
        val ok: Boolean = false,
        val ruleLine: String? = null,
        val added: Boolean = false,
        val error: String? = null,
    )

    @Serializable
    data class TurnFileChangeInput(
        val relativePath: String,
        val renamedFrom: String? = null,
        val beforeContent: String? = null,
        val afterContent: String? = null,
    )

    @Serializable
    data class TurnFileDiffSummary(
        val relativePath: String,
        val status: String,
        val renamedFrom: String? = null,
        val addedLines: Int = 0,
        val removedLines: Int = 0,
    )

    @Serializable
    data class NetTurnDiffResult(
        val ok: Boolean = false,
        val files: List<TurnFileDiffSummary> = emptyList(),
        val totalAdded: Int = 0,
        val totalRemoved: Int = 0,
        val unifiedDiff: String = "",
    )

    @Serializable data class WebLinkDto(val text: String, val url: String)

    @Serializable
    data class ReadableWebPage(
        val ok: Boolean = false,
        val title: String = "",
        val byline: String? = null,
        val siteName: String? = null,
        val excerpt: String? = null,
        val markdown: String = "",
        val textLength: Int = 0,
        val links: List<WebLinkDto> = emptyList(),
        val error: String? = null,
    )

    @Serializable
    data class SerpHitDto(val title: String, val url: String, val snippet: String? = null, val engine: String = "")

    @Serializable
    data class SerpParseResponse(
        val ok: Boolean = false,
        val blocked: Boolean = false,
        val blockedReason: String? = null,
        val hits: List<SerpHitDto> = emptyList(),
        val error: String? = null,
    )

    @Serializable data class FusedSearchBatchInput(val engine: String, val hits: List<SerpHitDto>)

    @Serializable
    data class FusedSearchHitDto(
        val title: String,
        val url: String,
        val canonicalUrl: String,
        val snippet: String? = null,
        val engines: List<String> = emptyList(),
        val score: Double = 0.0,
    )

    @Serializable
    data class FusedSearchResponse(val ok: Boolean = false, val results: List<FusedSearchHitDto> = emptyList())

    fun version(): String? = if (!isAvailable) null else runCatching { nativeVersion() }.getOrNull()

    fun analyzeShell(command: String): NativeShellAnalysis? {
        if (!isAvailable) return null
        return runCatching { json.decodeFromString<NativeShellAnalysis>(nativeAnalyzeShell(command)) }.getOrNull()
    }

    fun parsePatch(rawPatch: String): ParsedPatchResult? {
        if (!isAvailable) return null
        return runCatching { json.decodeFromString<ParsedPatchResult>(nativeParsePatch(rawPatch)) }.getOrNull()
    }

    fun extractShellApplyPatch(command: String): ShellPatchExtractionResult? {
        if (!isAvailable) return null
        return runCatching { json.decodeFromString<ShellPatchExtractionResult>(nativeExtractShellApplyPatch(command)) }
            .getOrNull()
    }

    fun applyPatchChunks(
        original: String,
        path: String,
        chunks: List<PatchChunkInput>,
        contextRadius: Int = 1,
    ): AppliedChunksResult? {
        if (!isAvailable) return null
        return runCatching {
                val payload = json.encodeToString(chunks)
                json.decodeFromString<AppliedChunksResult>(
                    nativeApplyPatchChunks(original, path, payload, contextRadius)
                )
            }
            .getOrNull()
    }

    fun computeUnifiedDiff(
        label: String,
        oldText: String,
        newText: String,
        contextRadius: Int = 3,
    ): UnifiedDiffResult? {
        if (!isAvailable) return null
        return runCatching {
                json.decodeFromString<UnifiedDiffResult>(
                    nativeComputeUnifiedDiff(label, oldText, newText, contextRadius)
                )
            }
            .getOrNull()
    }

    fun globFiles(
        rootPath: String,
        pattern: String,
        caseSensitive: Boolean = false,
        respectIgnore: Boolean = true,
        maxResults: Int = 500,
    ): GlobSearchResponse? {
        if (!isAvailable) return null
        return runCatching {
                json.decodeFromString<GlobSearchResponse>(
                    nativeGlobFiles(rootPath, pattern, caseSensitive, respectIgnore, maxResults)
                )
            }
            .getOrNull()
    }

    fun fuzzySearchFiles(
        rootPath: String,
        query: String,
        respectIgnore: Boolean = true,
        maxResults: Int = 40,
    ): FuzzySearchResponse? {
        if (!isAvailable) return null
        return runCatching {
                json.decodeFromString<FuzzySearchResponse>(
                    nativeFuzzySearchFiles(rootPath, query, respectIgnore, maxResults)
                )
            }
            .getOrNull()
    }

    fun grepSearch(
        rootPath: String,
        subPath: String = "",
        query: String,
        includeGlob: String = "",
        caseSensitive: Boolean = false,
        fixedStrings: Boolean = false,
        maxMatches: Int = 100,
    ): GrepSearchResponse? {
        if (!isAvailable) return null
        return runCatching {
                json.decodeFromString<GrepSearchResponse>(
                    nativeGrepSearch(rootPath, subPath, query, includeGlob, caseSensitive, fixedStrings, maxMatches)
                )
            }
            .getOrNull()
    }

    fun evaluateStarlarkRules(ruleFiles: List<StarlarkRuleFileInput>, command: String): StarlarkEvaluationResponse? {
        if (!isAvailable || ruleFiles.isEmpty()) return null
        return runCatching {
                val payload = json.encodeToString(ruleFiles)
                json.decodeFromString<StarlarkEvaluationResponse>(nativeEvaluateStarlarkRules(payload, command))
            }
            .getOrNull()
    }

    fun formatAllowRule(prefixTokens: List<String>): String? {
        if (!isAvailable || prefixTokens.isEmpty()) return null
        return runCatching { nativeFormatAllowRule(json.encodeToString(prefixTokens)).ifBlank { null } }.getOrNull()
    }

    fun validateRulesContent(identifier: String, content: String): RuleValidationResponse? {
        if (!isAvailable) return null
        return runCatching {
                json.decodeFromString<RuleValidationResponse>(nativeValidateRulesContent(identifier, content))
            }
            .getOrNull()
    }

    fun appendAllowRuleToFile(policyPath: String, prefixTokens: List<String>): RuleAmendResponse? {
        if (!isAvailable || prefixTokens.isEmpty()) return null
        return runCatching {
                json.decodeFromString<RuleAmendResponse>(
                    nativeAppendAllowRuleToFile(policyPath, json.encodeToString(prefixTokens))
                )
            }
            .getOrNull()
    }

    fun computeNetTurnDiff(changes: List<TurnFileChangeInput>, contextRadius: Int = 3): NetTurnDiffResult? {
        if (!isAvailable || changes.isEmpty()) return null
        return runCatching {
                json.decodeFromString<NetTurnDiffResult>(
                    nativeComputeNetTurnDiff(json.encodeToString(changes), contextRadius)
                )
            }
            .getOrNull()
    }

    fun extractReadableMarkdown(url: String, html: String, maxChars: Int = 20_000): ReadableWebPage? {
        if (!isAvailable || html.isBlank()) return null
        return runCatching {
                json.decodeFromString<ReadableWebPage>(
                    nativeExtractReadableMarkdown(url, html, maxChars.coerceAtLeast(256))
                )
            }
            .getOrNull()
    }

    fun parseSerpHtml(engine: String, baseUrl: String, html: String, maxResults: Int = 10): SerpParseResponse? {
        if (!isAvailable || html.isBlank() || maxResults <= 0) return null
        return runCatching {
                json.decodeFromString<SerpParseResponse>(nativeParseSerpHtml(engine, baseUrl, html, maxResults))
            }
            .getOrNull()
    }

    fun fuseSearchResults(batches: List<FusedSearchBatchInput>, maxResults: Int = 12): FusedSearchResponse? {
        if (!isAvailable || batches.isEmpty() || maxResults <= 0) return null
        return runCatching {
                json.decodeFromString<FusedSearchResponse>(
                    nativeFuseSearchResults(json.encodeToString(batches), maxResults)
                )
            }
            .getOrNull()
    }

    @JvmStatic private external fun nativeVersion(): String

    @JvmStatic private external fun nativeAnalyzeShell(command: String): String

    @JvmStatic private external fun nativeParsePatch(rawPatch: String): String

    @JvmStatic private external fun nativeExtractShellApplyPatch(command: String): String

    @JvmStatic
    private external fun nativeApplyPatchChunks(
        original: String,
        path: String,
        chunksJson: String,
        contextRadius: Int,
    ): String

    @JvmStatic
    private external fun nativeComputeUnifiedDiff(
        label: String,
        oldText: String,
        newText: String,
        contextRadius: Int,
    ): String

    @JvmStatic
    private external fun nativeGlobFiles(
        rootPath: String,
        pattern: String,
        caseSensitive: Boolean,
        respectIgnore: Boolean,
        maxResults: Int,
    ): String

    @JvmStatic
    private external fun nativeFuzzySearchFiles(
        rootPath: String,
        query: String,
        respectIgnore: Boolean,
        maxResults: Int,
    ): String

    @JvmStatic
    private external fun nativeGrepSearch(
        rootPath: String,
        subPath: String,
        query: String,
        includeGlob: String,
        caseSensitive: Boolean,
        fixedStrings: Boolean,
        maxMatches: Int,
    ): String

    @JvmStatic private external fun nativeEvaluateStarlarkRules(rulesJson: String, command: String): String

    @JvmStatic private external fun nativeFormatAllowRule(prefixJson: String): String

    @JvmStatic private external fun nativeValidateRulesContent(identifier: String, content: String): String

    @JvmStatic private external fun nativeAppendAllowRuleToFile(policyPath: String, prefixJson: String): String

    @JvmStatic private external fun nativeComputeNetTurnDiff(entriesJson: String, contextRadius: Int): String

    @JvmStatic private external fun nativeExtractReadableMarkdown(url: String, html: String, maxChars: Int): String

    @JvmStatic
    private external fun nativeParseSerpHtml(engine: String, baseUrl: String, html: String, maxResults: Int): String

    @JvmStatic private external fun nativeFuseSearchResults(batchesJson: String, maxResults: Int): String
}
