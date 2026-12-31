package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.context.Bm25Search
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.RepoMapService
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.services.ChatRecordingService
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.boolVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.intVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class RepoMapTool : DeclarativeTool {
    override val name = "repo_map"
    override val displayName = "Repository Map"
    override val kind = ToolKind.READ
    override val isParallelizable = true
    override val description =
        "Generates a Personalized PageRank structural map of classes, interfaces, and functions across the workspace inside a compact character budget."

    override fun schema(): InputSchema = schemaObj {
        strProp("dir_path", "Optional subdirectory to map instead of the entire repository.")
        strArrayProp("focus_files", "Optional file paths to prioritize higher in the PageRank weighting.")
        intProp("max_chars", "Optional output budget in characters (default 2400, max 12000).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val dirPath = args.str("dir_path") ?: args.str("path")
        val focusFiles = (args["focus_files"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        val maxChars = (args.intVal("max_chars") ?: 2400).coerceIn(400, 12_000)
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@RepoMapTool.displayName
            override val kind = this@RepoMapTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = !waitPrev
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() =
                if (dirPath.isNullOrBlank()) "Map workspace symbols" else "Map $dirPath symbols"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val svc = context.repoMapService ?: RepoMapService(context.workspaceRootProvider)
                val mapText = svc.generateRepoMap(dirPath = dirPath, focusFiles = focusFiles, maxChars = maxChars)
                return ToolExecutionResult(mapText)
            }
        }
    }
}

class FileOutlineTool : DeclarativeTool {
    override val name = "file_outline"
    override val displayName = "File Outline"
    override val kind = ToolKind.READ
    override val isParallelizable = true
    override val description =
        "Extracts structural declarations (classes, interfaces, functions, imports, and line numbers) from a file cleanly without reading every line."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("file_path")) {
            strProp("file_path", "Path to source file relative to workspace root.")
            boolProp("include_imports", "Include import/use header summary (default false).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawPath = args.str("file_path") ?: args.str("path").orEmpty()
        val includeImports = args.boolVal("include_imports") ?: false
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@FileOutlineTool.displayName
            override val kind = this@FileOutlineTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = !waitPrev
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Outline $rawPath"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(name, kind, filePaths = listOf(rawPath))

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val file =
                    PathSafety.resolveSafePath(root, rawPath)
                        ?: return ToolExecutionResult("Path outside workspace: $rawPath", isError = true)
                if (!file.isFile) return ToolExecutionResult("File not found: $rawPath", isError = true)
                val svc = context.repoMapService ?: RepoMapService(context.workspaceRootProvider)
                val outline = svc.extractFileOutline(file, root)
                val body = buildString {
                    append(outline.relativePath).append(" (").append(outline.totalLines).append(" lines)\n")
                    if (includeImports && outline.imports.isNotEmpty()) {
                        append("\nImports (").append(outline.imports.size).append("):\n")
                        outline.imports.take(30).forEach { append("  ").append(it).append('\n') }
                    }
                    append("\nDeclarations (").append(outline.symbols.size).append("):\n")
                    if (outline.symbols.isEmpty()) {
                        append("  (no top-level declarations detected; use read_file)")
                    } else {
                        outline.symbols.forEach { sym ->
                            append("  L")
                                .append(sym.line)
                                .append(" [")
                                .append(sym.kind)
                                .append("] ")
                                .append(sym.signature)
                                .append('\n')
                        }
                    }
                }
                return ToolExecutionResult(body.trimEnd().truncateWithNotice(24_000))
            }
        }
    }
}

class FindReferencesTool : DeclarativeTool {
    override val name = "find_references"
    override val displayName = "Find References"
    override val kind = ToolKind.SEARCH
    override val isParallelizable = true
    override val description =
        "Finds word-boundary symbol definitions and call sites across workspace source files before refactoring."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("symbol")) {
            strProp("symbol", "Exact identifier name to locate definitions and references for.")
            strProp("dir_path", "Optional subdirectory scope.")
            strProp("include_pattern", "Optional glob filter (e.g. '**/*.kt').")
            intProp("max_results", "Maximum matches to return (default 80).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val symbol = args.str("symbol") ?: args.str("query").orEmpty()
        val dirPath = args.str("dir_path") ?: args.str("path")
        val include = args.str("include_pattern")
        val maxResults = (args.intVal("max_results") ?: 80).coerceIn(1, 200)
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@FindReferencesTool.displayName
            override val kind = this@FindReferencesTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = !waitPrev
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Find refs '$symbol'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (symbol.isBlank()) {
                    return ToolExecutionResult("Symbol name must not be blank.", isError = true)
                }
                val svc = context.repoMapService ?: RepoMapService(context.workspaceRootProvider)
                val hits = svc.findReferences(symbol, dirPath, include, maxResults)
                if (hits.isEmpty()) {
                    return ToolExecutionResult("No references found for symbol '$symbol'.")
                }
                val defs = hits.filter { it.isDefinition }
                val refs = hits.filterNot { it.isDefinition }
                val text = buildString {
                    if (defs.isNotEmpty()) {
                        append("Definitions (").append(defs.size).append("):\n")
                        defs.forEach {
                            append("  ")
                                .append(it.file)
                                .append(':')
                                .append(it.line)
                                .append(": ")
                                .append(it.preview)
                                .append('\n')
                        }
                    }
                    if (refs.isNotEmpty()) {
                        if (defs.isNotEmpty()) append('\n')
                        append("References (").append(refs.size).append("):\n")
                        refs.forEach {
                            append("  ")
                                .append(it.file)
                                .append(':')
                                .append(it.line)
                                .append(": ")
                                .append(it.preview)
                                .append('\n')
                        }
                    }
                }
                return ToolExecutionResult(text.trimEnd().truncateWithNotice(32_000))
            }
        }
    }
}

class SemanticCodeSearchTool : DeclarativeTool {
    override val name = "semantic_code_search"
    override val displayName = "Semantic Code Search"
    override val kind = ToolKind.SEARCH
    override val isParallelizable = true
    override val description =
        "BM25 identifier-aware conceptual search across workspace files (splits camelCase/snake_case and ranks best-matching files and lines)."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("query")) {
            strProp(
                "query",
                "Natural-language concept or multi-term query (e.g. 'provider URL normalize retry backoff').",
            )
            strProp("dir_path", "Optional subdirectory scope.")
            intProp("limit", "Maximum ranked files to return (default 8).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val query = args.str("query").orEmpty()
        val dirPath = args.str("dir_path") ?: args.str("path")
        val limit = (args.intVal("limit") ?: 8).coerceIn(1, 20)
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@SemanticCodeSearchTool.displayName
            override val kind = this@SemanticCodeSearchTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = !waitPrev
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Code search '$query'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (query.isBlank()) return ToolExecutionResult("Search query must not be blank.", isError = true)
                val svc = context.repoMapService ?: RepoMapService(context.workspaceRootProvider)
                val ranked = svc.semanticSearch(query, dirPath, limit)
                if (ranked.isEmpty()) {
                    return ToolExecutionResult("No ranked matches found for '$query'.")
                }
                val text =
                    ranked.joinToString("\n\n") { res ->
                        val terms = res.matchedTerms.joinToString(", ")
                        "${res.item}\n  [score=${"%.2f".format(res.score)} matched: $terms]"
                    }
                return ToolExecutionResult(text.truncateWithNotice(32_000))
            }
        }
    }
}

class RecallMemoryTool : DeclarativeTool {
    override val name = "recall_memory"
    override val displayName = "Recall Memory & History"
    override val kind = ToolKind.READ
    override val isParallelizable = true
    override val description =
        "Searches persistent memory facts (global/project/private GEMINI.md/MEMORY.md) and archived conversation turns using BM25 relevance ranking."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("query")) {
            strProp("query", "Topic, decision, error, or rule to search across saved memory and earlier turns.")
            intProp("limit", "Maximum ranked items to return (default 6).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val query = args.str("query").orEmpty()
        val limit = (args.intVal("limit") ?: 6).coerceIn(1, 20)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@RecallMemoryTool.displayName
            override val kind = this@RecallMemoryTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Recall '$query'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (query.isBlank()) return ToolExecutionResult("Recall query must not be blank.", isError = true)
                val docs = mutableListOf<Bm25Search.Document<String>>()

                context.memoryManager.getLoadedEntries().forEach { entry ->
                    val label = "[Memory · ${entry.scope}] ${entry.filePath}\n${entry.content.trim().take(2400)}"
                    docs.add(Bm25Search.Document(item = label, text = entry.content, titleBoostText = entry.filePath))
                }
                context.memoryManager.listExperienceCards().forEach { card ->
                    val label =
                        "[ExperienceCard #${card.id} · ${card.title}] tags=${card.tags.joinToString(",")}\nProblem: ${card.problem}\nRoot cause: ${card.rootCause}\nVerified solution: ${card.verifiedSolution}"
                    docs.add(
                        Bm25Search.Document(
                            item = label,
                            text =
                                "${card.title}\n${card.problem}\n${card.rootCause}\n${card.verifiedSolution}\n${card.tags.joinToString(" ")}",
                            titleBoostText = card.title,
                        )
                    )
                }
                context.contextArchive.readAll().forEach { archived ->
                    val header = "[Archive #${archived.index} · ${archived.role.name}]"
                    val topicPart = archived.topicTitle?.let { " ($it)" }.orEmpty()
                    val snippet = "$header$topicPart\n${archived.fullText.take(2400)}"
                    docs.add(
                        Bm25Search.Document(
                            item = snippet,
                            text = archived.fullText,
                            titleBoostText = archived.topicTitle.orEmpty(),
                        )
                    )
                }

                val ranked = Bm25Search.rankDocuments(query, docs, limit = limit)
                if (ranked.isEmpty()) {
                    return ToolExecutionResult("No memory facts or archived turns matched '$query'.")
                }
                val body =
                    ranked.joinToString("\n\n---\n\n") { res ->
                        "${res.item}\n[score=${"%.2f".format(res.score)} matched: ${res.matchedTerms.joinToString(", ")}]"
                    }
                return ToolExecutionResult(body.truncateWithNotice(32_000))
            }
        }
    }
}

class SearchPastMissionsTool : DeclarativeTool {
    override val name = "search_past_missions"
    override val displayName = "Search Past Missions"
    override val kind = ToolKind.READ
    override val isParallelizable = true
    override val description =
        "Searches transcripts and archived turns across previous missions using BM25 relevance ranking to recover prior bug fixes, commands, and decisions."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("query")) {
            strProp("query", "Topic, error message, file path, or symbol to search across saved missions.")
            intProp("limit", "Maximum ranked hits to return (default 6, max 20).")
            boolProp("include_current", "Also include the active mission archive/session (default false).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val query = args.str("query").orEmpty()
        val limit = (args.intVal("limit") ?: 6).coerceIn(1, 20)
        val includeCurrent = args.boolVal("include_current") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@SearchPastMissionsTool.displayName
            override val kind = this@SearchPastMissionsTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Search missions '$query'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (query.isBlank()) {
                    return ToolExecutionResult("Search query must not be blank.", isError = true)
                }
                val stateRoot =
                    context.plansDir.parentFile?.parentFile
                        ?: return ToolExecutionResult("Mission state directory unavailable.", isError = true)

                val docs = mutableListOf<Bm25Search.Document<String>>()

                val archiveFiles =
                    File(stateRoot, "archives")
                        .listFiles()
                        ?.filter { it.isFile && it.extension.equals("jsonl", ignoreCase = true) }
                        ?.sortedByDescending { it.lastModified() }
                        ?.take(40)
                        .orEmpty()
                for (file in archiveFiles) {
                    val mId = file.nameWithoutExtension
                    if (!includeCurrent && mId == context.missionId) continue
                    ContextArchive(file).readAll().forEach { entry ->
                        val topic = entry.topicTitle?.let { " ($it)" }.orEmpty()
                        val item =
                            "[Mission $mId · Archive #${entry.index} · ${entry.role.name}$topic]\n${entry.fullText.take(2000)}"
                        docs.add(
                            Bm25Search.Document(
                                item = item,
                                text = entry.fullText,
                                titleBoostText = "${entry.topicTitle.orEmpty()} $mId",
                            )
                        )
                    }
                }

                val sessionFiles =
                    File(stateRoot, "sessions")
                        .listFiles()
                        ?.filter { it.isFile && it.extension.equals("jsonl", ignoreCase = true) }
                        ?.sortedByDescending { it.lastModified() }
                        ?.take(40)
                        .orEmpty()
                for (file in sessionFiles) {
                    val mId = file.nameWithoutExtension
                    if (!includeCurrent && mId == context.missionId) continue
                    val (turns, meta) = ChatRecordingService(file).loadRecoveredSession()
                    val topicHint = meta?.topicTitle.orEmpty()
                    turns.forEachIndexed { idx, turn ->
                        val text =
                            turn.parts
                                .mapNotNull { part ->
                                    when (part) {
                                        is HistoryPart.Text -> part.text
                                        is HistoryPart.FunctionCall -> "[Tool ${part.name}(${part.argsJson.take(240)})]"
                                        is HistoryPart.FunctionResponse ->
                                            "[Result ${part.name}: ${part.responseText.take(500)}]"
                                        else -> null
                                    }
                                }
                                .joinToString("\n")
                                .trim()
                        if (text.isNotBlank()) {
                            val title = turn.topicTitle ?: topicHint
                            val topicSuffix = if (title.isNotBlank()) " ($title)" else ""
                            val item =
                                "[Mission $mId · Turn #${idx + 1} · ${turn.role.name}$topicSuffix]\n${text.take(2000)}"
                            docs.add(Bm25Search.Document(item = item, text = text, titleBoostText = "$title $mId"))
                        }
                    }
                }

                if (docs.isEmpty()) {
                    return ToolExecutionResult("No past mission logs found in state directory.")
                }
                val ranked = Bm25Search.rankDocuments(query, docs, limit = limit)
                if (ranked.isEmpty()) {
                    return ToolExecutionResult("No past mission turns matched '$query'.")
                }
                val output =
                    ranked.joinToString("\n\n---\n\n") { res ->
                        "${res.item}\n[score=${"%.2f".format(res.score)} matched: ${res.matchedTerms.joinToString(", ")}]"
                    }
                return ToolExecutionResult(output.truncateWithNotice(32_000))
            }
        }
    }
}

class CheckpointSaveTool : DeclarativeTool {
    override val name = "checkpoint_save"
    override val displayName = "Save Checkpoint"
    override val kind = ToolKind.THINK
    override val description =
        "Saves a named rollback checkpoint of specified files or active workspace sources before multi-file changes."

    override fun schema(): InputSchema = schemaObj {
        strProp("label", "Human-readable description of this checkpoint.")
        strArrayProp("paths", "Optional specific relative file paths to snapshot (omitted snapshots workspace files).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val label = args.str("label") ?: "Manual checkpoint"
        val paths = (args["paths"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@CheckpointSaveTool.displayName
            override val kind = this@CheckpointSaveTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Save checkpoint '$label'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val svc =
                    context.checkpointService
                        ?: return ToolExecutionResult("Checkpoint service unavailable in this session.", isError = true)
                val cp = svc.createCheckpoint(label = label, paths = paths, isAuto = false)
                return ToolExecutionResult("Saved checkpoint `${cp.id}` (${cp.files.size} file(s)): ${cp.label}")
            }
        }
    }
}

class CheckpointListTool : DeclarativeTool {
    override val name = "checkpoint_list"
    override val displayName = "List Checkpoints"
    override val kind = ToolKind.READ
    override val isParallelizable = true
    override val description =
        "Lists recorded automatic and manual rollback checkpoints with timestamps and file counts."

    override fun schema(): InputSchema = schemaObj {}

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation =
        object : ToolInvocation {
            override val toolName = name
            override val displayName = this@CheckpointListTool.displayName
            override val kind = this@CheckpointListTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "List checkpoints"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val svc =
                    context.checkpointService
                        ?: return ToolExecutionResult("Checkpoint service unavailable.", isError = true)
                return ToolExecutionResult(svc.formatCheckpointList())
            }
        }
}

class CheckpointRestoreTool : DeclarativeTool {
    override val name = "checkpoint_restore"
    override val displayName = "Restore Checkpoint"
    override val kind = ToolKind.EDIT
    override val description =
        "Rolls back files modified or created since a recorded checkpoint id back to their exact saved contents."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("checkpoint_id")) {
            strProp("checkpoint_id", "Exact checkpoint id from `checkpoint_list` or `checkpoint_save`.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val checkpointId = args.str("checkpoint_id").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@CheckpointRestoreTool.displayName
            override val kind = this@CheckpointRestoreTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Restore checkpoint $checkpointId"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.Info(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Restore Checkpoint `$checkpointId`",
                    subtitle = "Reverts workspace files to snapshot state",
                    promptMarkdown = "Restore files recorded in checkpoint `$checkpointId`?",
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val svc =
                    context.checkpointService
                        ?: return ToolExecutionResult("Checkpoint service unavailable.", isError = true)
                return runCatching {
                        val res = svc.restoreCheckpoint(checkpointId)
                        context.repoMapService?.invalidate()
                        val msg = buildString {
                            append("Restored checkpoint `${res.checkpointId}` (${res.label}).\n")
                            if (res.restoredFiles.isNotEmpty()) {
                                append("Restored files: ").append(res.restoredFiles.joinToString(", ")).append('\n')
                            }
                            if (res.deletedNewFiles.isNotEmpty()) {
                                append("Removed files created after checkpoint: ")
                                    .append(res.deletedNewFiles.joinToString(", "))
                                    .append('\n')
                            }
                        }
                        ToolExecutionResult(
                            llmContent = msg.trimEnd(),
                            modifiedFiles = res.restoredFiles + res.deletedNewFiles,
                        )
                    }
                    .getOrElse { ToolExecutionResult("Restore failed: ${it.message}", isError = true) }
            }
        }
    }
}

class RunDiagnosticsTool : DeclarativeTool {
    override val name = "run_diagnostics"
    override val displayName = "Run Project Diagnostics"
    override val kind = ToolKind.EXECUTE
    override val description =
        "Auto-detects the workspace language/build system (Gradle/Kotlin, Python, Node/TypeScript, Rust, or HTML/JS) and runs fast compile/syntax verification checks."

    override fun schema(): InputSchema = schemaObj {
        strProp("dir_path", "Optional subdirectory to diagnose instead of workspace root.")
        intProp("timeout_seconds", "Timeout in seconds (default 90, max 300).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val dirPath = args.str("dir_path")
        val timeoutSec = (args.intVal("timeout_seconds") ?: 90).toLong().coerceIn(10L, 300L)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@RunDiagnosticsTool.displayName
            override val kind = this@RunDiagnosticsTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Run diagnostics"

            override fun getPolicyRequest(tainted: Boolean): PolicyEvaluationRequest {
                val root = context.workspaceRootProvider()
                val workDir = if (!dirPath.isNullOrBlank()) PathSafety.resolveSafePath(root, dirPath) ?: root else root
                val plan = detectCheckCommand(workDir)
                return PolicyEvaluationRequest(
                    toolName = name,
                    kind = kind,
                    command = plan.second,
                    argsSummary = "${plan.first}: ${plan.second}",
                    untrustedContextTainted = tainted,
                )
            }

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val workDir = if (!dirPath.isNullOrBlank()) PathSafety.resolveSafePath(root, dirPath) ?: root else root
                val (stackLabel, command) = detectCheckCommand(workDir)
                onLiveOutput("Running static structural sweep + $stackLabel diagnostics...")
                val structuralIssues = runStructuralSweep(workDir)
                val res = context.shellBridge.execute(command, workDir, timeoutSec)
                val out = buildString {
                    append("Diagnostics Stack: ").append(stackLabel).append('\n')
                    append("Command: `").append(command).append("`\n")
                    append("Exit Code: ").append(res.exitCode).append('\n')
                    if (structuralIssues.isNotEmpty()) {
                        append("\nInline Structural Syntax Check (${structuralIssues.size} issue(s)):\n")
                        structuralIssues.take(15).forEach { append("- ").append(it).append('\n') }
                    } else {
                        append("Inline Structural Syntax Check: PASS\n")
                    }
                    if (res.output.isNotBlank()) append("\nOutput:\n").append(res.output.truncateWithNotice(20_000))
                    if (res.error.isNotBlank()) append("\nError:\n").append(res.error.truncateWithNotice(8_000))
                }
                val hasErr = res.exitCode != 0 || res.timedOut || structuralIssues.isNotEmpty()
                return ToolExecutionResult(llmContent = out.trimEnd(), isError = hasErr)
            }
        }
    }

    private fun runStructuralSweep(workDir: File): List<String> {
        val codeFiles =
            WorkspaceDiscovery.globFiles(workDir, "**/*", respectIgnoreFiles = true, maxResults = 250)
                .filter { it.isFile && it.length() <= 200_000L }
                .take(80)
        val issues = mutableListOf<String>()
        for (file in codeFiles) {
            val report = dev.algospider.agent.kernel.fs.InlinePostEditVerifier.verifyFile(file)
            if (!report.passed) {
                issues.addAll(report.diagnostics)
            }
            if (issues.size >= 15) break
        }
        return issues
    }

    private fun detectCheckCommand(workDir: File): Pair<String, String> =
        ProjectDiagnosticsPlanner.detectCheckCommand(workDir)
}
