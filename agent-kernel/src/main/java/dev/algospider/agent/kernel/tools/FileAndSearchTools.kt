package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.fs.FileMutationSupport
import dev.algospider.agent.kernel.fs.InlinePostEditVerifier
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.boolVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.intVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.workspace.NativeWorkspaceBridge
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceDiscovery
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File
import java.io.FileInputStream
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_LINE_LEN = 2000
private const val DEFAULT_MAX_LINES = 2000
private const val READ_MAX_BYTES = 50 * 1024
private const val GREP_MAX_BYTES = 50 * 1024
private const val BINARY_SNIFF_BYTES = 8 * 1024

private fun formatLineNumbered(lineNumberOneBased: Int, line: String): String {
    val trimmed = if (line.length > MAX_LINE_LEN) line.take(MAX_LINE_LEN) + "... [line truncated]" else line
    return "$lineNumberOneBased | $trimmed"
}

private fun containsNullByteHeader(file: File): Boolean {
    val buf = ByteArray(BINARY_SNIFF_BYTES)
    val n = FileInputStream(file).use { it.read(buf) }
    for (i in 0 until n.coerceAtLeast(0)) {
        if (buf[i] == 0.toByte()) return true
    }
    return false
}

private fun appendJitIfFound(content: String, context: ToolExecutionContext, targetFile: File): String {
    val jit = context.memoryManager.discoverJitContext(targetFile)
    return if (jit.isNotBlank()) {
        "$content\n\n--- Newly Discovered Project Context ---\n$jit\n--- End Project Context ---"
    } else {
        content
    }
}

class ReadFileTool : DeclarativeTool {
    override val name = "read_file"
    override val displayName = "Read File"
    override val kind = ToolKind.READ
    override val description =
        "Reads file contents with line numbers. Use `start_line` and `end_line` for surgical reads. Supports text, images, audio, and PDFs."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("file_path")) {
            strProp("file_path", "Path to the file to read (relative to workspace or absolute inside allowed roots).")
            intProp("start_line", "Optional 1-based start line (or negative N to read the last N lines).")
            intProp("end_line", "Optional 1-based end line (inclusive).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawPath = args.str("file_path") ?: args.str("path").orEmpty()
        val startLine = args.intVal("start_line")
        val endLine = args.intVal("end_line")
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ReadFileTool.displayName
            override val kind = this@ReadFileTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Read $rawPath"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(toolName = name, kind = kind, filePaths = listOf(rawPath))

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val file =
                    PathSafety.resolveSafePath(root, rawPath, listOf(context.plansDir))
                        ?: run {
                            // Also allow reading global/plans/masked-output temp files safely if readable.
                            val f = File(rawPath)
                            if (f.isAbsolute && f.exists() && f.isFile) f else null
                        }
                        ?: return ToolExecutionResult(
                            recoverMissingPathMessage(root, rawPath, outsideRoot = true),
                            isError = true,
                        )

                if (!file.exists() || !file.isFile) {
                    context.fileObservationTracker.recordObserved(file)
                    return ToolExecutionResult(
                        recoverMissingPathMessage(root, rawPath, attemptedFile = file),
                        isError = true,
                    )
                }

                context.fileObservationTracker.recordObserved(file)

                val ext = file.extension.lowercase()
                val mediaMime =
                    when (ext) {
                        "png" -> "image/png"
                        "jpg",
                        "jpeg" -> "image/jpeg"
                        "webp" -> "image/webp"
                        "gif" -> "image/gif"
                        "mp3" -> "audio/mp3"
                        "wav" -> "audio/wav"
                        "pdf" -> "application/pdf"
                        else -> null
                    }
                if (mediaMime != null && file.length() <= 10 * 1024 * 1024) {
                    val b64 = Base64.getEncoder().encodeToString(file.readBytes())
                    val text =
                        appendJitIfFound(
                            "Read binary asset $rawPath ($mediaMime, ${file.length()} bytes).",
                            context,
                            file,
                        )
                    return ToolExecutionResult(
                        llmContent = text,
                        mediaParts = listOf(HistoryPart.InlineMedia(mediaMime, b64, file.name)),
                    )
                }

                val looksBinary = runCatching { containsNullByteHeader(file) }.getOrDefault(false)
                if (looksBinary) {
                    return ToolExecutionResult(
                        "Cannot read binary file $rawPath as text (${file.length()} bytes, null bytes detected).",
                        isError = true,
                    )
                }

                val streamResult =
                    runCatching { streamFilePage(file, startLine, endLine) }
                        .getOrElse {
                            return ToolExecutionResult("Error reading file $rawPath: ${it.message}", isError = true)
                        }
                val finalOut = appendJitIfFound(streamResult, context, file)
                return ToolExecutionResult(finalOut)
            }
        }
    }

    private fun streamFilePage(file: File, startLine: Int?, endLine: Int?): String {
        val tailMode = startLine != null && startLine < 0
        val tailKeep = if (startLine != null && startLine < 0) (-startLine).coerceIn(1, DEFAULT_MAX_LINES) else 40
        val desiredStart = (startLine ?: 1).coerceAtLeast(1)
        val desiredEnd =
            if (tailMode) Int.MAX_VALUE
            else (endLine ?: (desiredStart + DEFAULT_MAX_LINES - 1)).coerceAtLeast(desiredStart)

        val tailBuffer = ArrayDeque<Pair<Int, String>>(tailKeep)
        val pageLines = ArrayList<Pair<Int, String>>()
        var pageBytes = 0
        var byteCapped = false
        var totalLines = 0

        file.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val rawLine = reader.readLine() ?: break
                totalLines++
                if (tailBuffer.size >= tailKeep) {
                    tailBuffer.removeFirst()
                }
                tailBuffer.addLast(totalLines to rawLine)

                if (!tailMode && totalLines in desiredStart..desiredEnd && !byteCapped) {
                    val formatted = formatLineNumbered(totalLines, rawLine)
                    val entryBytes = formatted.toByteArray(Charsets.UTF_8).size + 1
                    if (pageLines.isNotEmpty() && pageBytes + entryBytes > READ_MAX_BYTES) {
                        byteCapped = true
                    } else {
                        pageLines.add(totalLines to formatted)
                        pageBytes += entryBytes
                        if (pageBytes >= READ_MAX_BYTES) {
                            byteCapped = true
                        }
                    }
                }
            }
        }

        if (totalLines == 0) {
            return "File: ${file.name} (empty, 0 lines)"
        }

        if (tailMode) {
            val selected = ArrayList<Pair<Int, String>>()
            var bytes = 0
            var capped = false
            val limitEnd = endLine ?: totalLines
            for ((lineNo, rawLine) in tailBuffer) {
                if (lineNo > limitEnd) continue
                val formatted = formatLineNumbered(lineNo, rawLine)
                val entryBytes = formatted.toByteArray(Charsets.UTF_8).size + 1
                if (selected.isNotEmpty() && bytes + entryBytes > READ_MAX_BYTES) {
                    capped = true
                    break
                }
                selected.add(lineNo to formatted)
                bytes += entryBytes
            }
            val startShown = selected.firstOrNull()?.first ?: totalLines
            val endShown = selected.lastOrNull()?.first ?: startShown
            return buildString {
                append("File: ").append(file.name)
                append(" (tail lines ")
                    .append(startShown)
                    .append('-')
                    .append(endShown)
                    .append(" of ")
                    .append(totalLines)
                    .append(')')
                if (capped) append(" [page byte limit reached]")
                append('\n')
                append(selected.joinToString("\n") { it.second })
                if (endShown < totalLines) {
                    append("\n[More content available: call read_file with start_line=")
                        .append(endShown + 1)
                        .append(']')
                }
            }
        }

        if (desiredStart > totalLines) {
            val fallback = tailBuffer.map { (ln, txt) -> ln to formatLineNumbered(ln, txt) }
            val startShown = fallback.firstOrNull()?.first ?: 1
            val endShown = fallback.lastOrNull()?.first ?: totalLines
            return buildString {
                append("File: ").append(file.name)
                append(" (requested start_line=").append(desiredStart).append(" exceeds ").append(totalLines)
                append(" lines; showing tail lines ")
                    .append(startShown)
                    .append('-')
                    .append(endShown)
                    .append(" of ")
                    .append(totalLines)
                    .append(")\n")
                append(fallback.joinToString("\n") { it.second })
            }
        }

        val startShown = pageLines.firstOrNull()?.first ?: desiredStart
        val endShown = pageLines.lastOrNull()?.first ?: startShown
        return buildString {
            append("File: ").append(file.name)
            append(" (lines ")
                .append(startShown)
                .append('-')
                .append(endShown)
                .append(" of ")
                .append(totalLines)
                .append(')')
            if (byteCapped) append(" [byte limit 50 KiB reached]")
            append('\n')
            append(pageLines.joinToString("\n") { it.second })
            if (endShown < totalLines) {
                append("\n[More content available: call read_file with start_line=").append(endShown + 1).append(']')
            }
        }
    }

    /**
     * Recovers from wrong-root paths (such as `/sdcard/Projects/<ws>/...` when the active workspace is POSIX), case
     * mismatches, and moved folders.
     */
    private fun recoverMissingPathMessage(
        root: File,
        rawPath: String,
        attemptedFile: File? = null,
        outsideRoot: Boolean = false,
    ): String {
        val suggestions = LinkedHashSet<String>()
        val normInput = rawPath.replace('\\', '/').trim()

        // 1. Cross-root reroot check (e.g. wrong workspace root prefix carrying same project name or subpath).
        val segments = normInput.split('/').filter { it.isNotBlank() }
        val rootName = root.name
        val wsIdx = segments.indexOfFirst { it.equals(rootName, ignoreCase = true) }
        if (wsIdx >= 0 && wsIdx < segments.lastIndex) {
            val relCandidate = segments.subList(wsIdx + 1, segments.size).joinToString("/")
            val resolved = PathSafety.resolveSafePath(root, relCandidate)
            if (resolved != null && resolved.exists() && resolved.isFile) {
                suggestions.add("$relCandidate (rerooted to active workspace)")
            }
        }

        // 2. Check sibling matches & nearest existing parent inside workspace.
        val probeFile = attemptedFile ?: File(root, normInput.trimStart('/'))
        val targetName = probeFile.name
        val parent = probeFile.parentFile
        var missingAncestorMessage: String? = null
        if (parent != null) {
            if (parent.exists() && parent.isDirectory) {
                val entries = parent.listFiles()?.toList().orEmpty()
                val canonicalTarget = targetName.lowercase().replace(Regex("[^a-z0-9]"), "")
                entries
                    .filter { it.isFile }
                    .sortedByDescending { entry ->
                        when {
                            entry.name.equals(targetName, ignoreCase = true) -> 1.0
                            entry.name.lowercase().replace(Regex("[^a-z0-9]"), "") == canonicalTarget -> 0.95
                            else -> diceSimilarity(entry.name.lowercase(), targetName.lowercase())
                        }
                    }
                    .take(3)
                    .forEach { entry ->
                        val sim =
                            if (entry.name.equals(targetName, ignoreCase = true)) 1.0
                            else diceSimilarity(entry.name.lowercase(), targetName.lowercase())
                        if (sim >= 0.45) {
                            suggestions.add(PathSafety.relativePath(root, entry))
                        }
                    }
            } else {
                var child: File = parent
                var anc: File? = parent.parentFile
                while (anc != null && !anc.exists() && anc.absolutePath.startsWith(root.absolutePath)) {
                    child = anc
                    anc = anc.parentFile
                }
                if (anc != null && anc.exists() && anc.isDirectory) {
                    val ancRel = PathSafety.relativePath(root, anc).ifBlank { "." }
                    missingAncestorMessage =
                        "The folder '${PathSafety.relativePath(root, child)}' does not exist. Nearest existing folder: '$ancRel'."
                    val childSim =
                        anc.listFiles()
                            .orEmpty()
                            .filter { diceSimilarity(it.name.lowercase(), child.name.lowercase()) >= 0.45 }
                            .take(3)
                    childSim.forEach { suggestions.add(PathSafety.relativePath(root, it)) }
                }
            }
        }

        return buildString {
                append(
                    if (outsideRoot && suggestions.isEmpty())
                        "Error: File not found or outside workspace root (${root.absolutePath}): $rawPath"
                    else "Error: File not found: $rawPath"
                )
                missingAncestorMessage?.let { append("\n").append(it) }
                if (suggestions.isNotEmpty()) {
                    append("\nDid you mean:\n")
                    suggestions.take(3).forEach { append("- ").append(it).append('\n') }
                }
            }
            .trimEnd()
    }

    private fun diceSimilarity(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val aPairs = a.windowed(2).groupingBy { it }.eachCount()
        val bPairs = b.windowed(2)
        var hits = 0
        val used = HashMap<String, Int>()
        for (p in bPairs) {
            val avail = aPairs[p] ?: 0
            val cur = used[p] ?: 0
            if (cur < avail) {
                hits++
                used[p] = cur + 1
            }
        }
        return (2.0 * hits) / ((a.length - 1) + (b.length - 1))
    }
}

class ReadManyFilesTool : DeclarativeTool {
    override val name = "read_many_files"
    override val displayName = "Read Many Files"
    override val kind = ToolKind.READ
    override val description = "Reads and concatenates multiple files matching glob patterns relative to the workspace."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("include")) {
            strArrayProp("include", "Glob patterns or relative file paths to read.")
            strArrayProp("exclude", "Optional glob patterns to exclude.")
            boolProp("recursive", "Defaults to true.")
            boolProp("useDefaultExcludes", "Exclude node_modules, .git, build directories. Defaults to true.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val includes = (args["include"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        val excludes = (args["exclude"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        val respectIgnore = args.boolVal("useDefaultExcludes") ?: true
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ReadManyFilesTool.displayName
            override val kind = this@ReadManyFilesTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Read ${includes.joinToString(", ")}"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val collected = LinkedHashMap<String, File>()
                for (pattern in includes) {
                    WorkspaceDiscovery.globFiles(root, pattern, respectIgnoreFiles = respectIgnore).forEach { f ->
                        val rel = f.relativeTo(root).invariantSeparatorsPath
                        if (excludes.none { ex -> rel.contains(ex.trim('*', '/')) }) {
                            collected[rel] = f
                        }
                    }
                }
                if (collected.isEmpty()) {
                    return ToolExecutionResult("No files matched include patterns: ${includes.joinToString(", ")}")
                }
                val jitPieces = linkedSetOf<String>()
                val sb = StringBuilder()
                for ((rel, file) in collected.entries.take(40)) {
                    val text = runCatching { file.readText() }.getOrNull() ?: continue
                    context.fileObservationTracker.recordObserved(file)
                    val jit = context.memoryManager.discoverJitContext(file)
                    if (jit.isNotBlank()) jitPieces.add(jit)
                    sb.append("--- ").append(rel).append(" ---\n")
                    sb.append(text.take(8_000)).append("\n\n")
                }
                sb.append("--- End of content ---")
                if (jitPieces.isNotEmpty()) {
                    sb.append("\n\n--- Newly Discovered Project Context ---\n")
                    sb.append(jitPieces.joinToString("\n\n"))
                    sb.append("\n--- End Project Context ---")
                }
                return ToolExecutionResult(sb.toString().truncateWithNotice(48_000))
            }
        }
    }
}

class WriteFileTool : DeclarativeTool {
    override val name = "write_file"
    override val displayName = "Write File"
    override val kind = ToolKind.EDIT
    override val description =
        "Writes complete file content, creating missing parent directories. Never use omission placeholders like '// ... rest of code'."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("file_path", "content")) {
            strProp("file_path", "Target file path.")
            strProp("content", "Full exact file contents.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawPath = args.str("file_path") ?: args.str("path").orEmpty()
        val content = args.str("content").orEmpty()
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@WriteFileTool.displayName
            override val kind = this@WriteFileTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Write ${ToolPathResolver.sanitizeDisplayPath(rawPath)}"

            private fun resolveTarget(): File = ToolPathResolver.resolveWritablePath(rawPath, context)

            override fun getPolicyRequest(tainted: Boolean): PolicyEvaluationRequest {
                val resolved = runCatching { resolveTarget().absolutePath }.getOrDefault(rawPath)
                return PolicyEvaluationRequest(
                    toolName = name,
                    kind = kind,
                    filePaths = listOf(resolved),
                    untrustedContextTainted = tainted,
                )
            }

            override fun buildConfirmationDetails(correlationId: String): ConfirmationUiDetails {
                val target = runCatching { resolveTarget() }.getOrNull()
                val oldText = if (target != null && target.exists() && target.isFile) target.readText() else ""
                val (diff, _, _) = WorkspaceFiles.computeUnifiedDiff(rawPath, oldText, content)
                return ConfirmationUiDetails.Edit(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Write ${target?.name ?: rawPath}",
                    subtitle = rawPath,
                    filePath = rawPath,
                    diffPreview = diff,
                    isNewFile = oldText.isEmpty(),
                    proposedContent = content,
                )
            }

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val finalContent = modifiedPayload ?: content
                val placeholders = OmissionPlaceholderDetector.detect(finalContent)
                if (placeholders.isNotEmpty()) {
                    return ToolExecutionResult(
                        llmContent =
                            "Refused write_file: detected shorthand omission placeholder (${placeholders.first()}). Provide complete exact code.",
                        isError = true,
                    )
                }
                val target =
                    runCatching { resolveTarget() }
                        .getOrElse {
                            return ToolExecutionResult("Error resolving path $rawPath: ${it.message}", isError = true)
                        }
                return FileMutationSupport.withFileLocks(listOf(target)) {
                    val isPlansFile = ToolPathResolver.isInsidePlansDir(target, context.plansDir)
                    if (!isPlansFile) {
                        context.fileObservationTracker.verifyCanWrite(target)?.let { err ->
                            return@withFileLocks ToolExecutionResult(err, isError = true)
                        }
                    }
                    var existingBom: Boolean? = null
                    val beforeExisted = target.exists() && target.isFile
                    val oldText =
                        if (beforeExisted) {
                            val editable =
                                FileMutationSupport.readEditableText(target).getOrElse { err ->
                                    return@withFileLocks ToolExecutionResult(
                                        err.message ?: "Error reading $rawPath",
                                        isError = true,
                                    )
                                }
                            existingBom = editable.hasBom
                            editable.text
                        } else {
                            ""
                        }
                    FileMutationSupport.writeAtomicTextPreservingBom(target, finalContent, existingBom)
                    context.fileObservationTracker.recordObserved(target)
                    context.turnDiffTracker?.recordEdit(target, beforeExisted, oldText, finalContent)
                    if (isBuildFileName(target.name)) {
                        context.modifiedBuildFiles.add(target.absolutePath)
                    }
                    val (diff, added, removed) = WorkspaceFiles.computeUnifiedDiff(rawPath, oldText, finalContent)
                    val postEditDiag =
                        InlinePostEditVerifier.verifyEdit(target.name, oldText, finalContent).formatToolSuffix()
                    val out =
                        appendJitIfFound(
                            "Wrote ${target.absolutePath} (+$added/-$removed lines).\n\n```diff\n$diff\n```$postEditDiag",
                            context,
                            target,
                        )
                    ToolExecutionResult(
                        llmContent = out,
                        displayMarkdown = diff,
                        modifiedFiles = listOf(target.absolutePath),
                    )
                }
            }
        }
    }
}

/**
 * Targeted edit tool (`replace`): supports Exact -> Flexible indent-preserving -> Regex token-spaced -> Levenshtein
 * Fuzzy matching recovery, plus omission placeholder rejection.
 */
class ReplaceTool : DeclarativeTool {
    override val name = "replace"
    override val displayName = "Edit File"
    override val kind = ToolKind.EDIT
    override val description =
        "Replaces exact literal text in a file using multi-strategy matching (exact, indent-flexible, regex, fuzzy). Preferred for targeted edits."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("file_path", "old_string", "new_string")) {
            strProp("file_path", "Path to the file to edit.")
            strProp("instruction", "Clear description of the intended edit.")
            strProp("old_string", "Exact literal text to replace.")
            strProp("new_string", "Exact literal replacement text (no omission placeholders).")
            boolProp("allow_multiple", "Set true to replace all occurrences instead of requiring a single match.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawPath = args.str("file_path") ?: args.str("path").orEmpty()
        val oldString = args.str("old_string").orEmpty()
        val newString = args.str("new_string").orEmpty()
        val allowMultiple = args.boolVal("allow_multiple") ?: false
        val waitPrev = args.boolVal("wait_for_previous") ?: false

        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ReplaceTool.displayName
            override val kind = this@ReplaceTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Edit ${ToolPathResolver.sanitizeDisplayPath(rawPath)}"

            private fun resolveTarget(): File = ToolPathResolver.resolveWritablePath(rawPath, context)

            override fun getPolicyRequest(tainted: Boolean): PolicyEvaluationRequest {
                val resolved = runCatching { resolveTarget().absolutePath }.getOrDefault(rawPath)
                return PolicyEvaluationRequest(
                    toolName = name,
                    kind = kind,
                    filePaths = listOf(resolved),
                    untrustedContextTainted = tainted,
                )
            }

            override fun buildConfirmationDetails(correlationId: String): ConfirmationUiDetails? {
                val target = runCatching { resolveTarget() }.getOrNull() ?: return null
                if (!target.exists() || !target.isFile) return null
                val current = target.readText()
                val calc = calculateReplacement(current, oldString, newString, allowMultiple) ?: return null
                val (diff, _, _) = WorkspaceFiles.computeUnifiedDiff(rawPath, current, calc.first)
                return ConfirmationUiDetails.Edit(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Edit ${target.name}",
                    subtitle = "${args.str("instruction") ?: rawPath} (${calc.second} match)",
                    filePath = rawPath,
                    diffPreview = diff,
                    proposedContent = newString,
                )
            }

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val effectiveNew = modifiedPayload ?: newString
                val placeholders = OmissionPlaceholderDetector.detect(effectiveNew)
                if (placeholders.isNotEmpty()) {
                    return ToolExecutionResult(
                        llmContent =
                            "Refused replace: detected omission placeholder (${placeholders.first()}). Provide full literal replacement lines.",
                        isError = true,
                    )
                }
                val target =
                    runCatching { resolveTarget() }
                        .getOrElse {
                            return ToolExecutionResult("Error resolving path $rawPath: ${it.message}", isError = true)
                        }
                return FileMutationSupport.withFileLocks(listOf(target)) {
                    if (!target.exists() || !target.isFile) {
                        context.fileObservationTracker.recordObserved(target)
                        return@withFileLocks ToolExecutionResult("Error: File not found: $rawPath", isError = true)
                    }
                    val isPlansFile = ToolPathResolver.isInsidePlansDir(target, context.plansDir)
                    if (!isPlansFile) {
                        context.fileObservationTracker.verifyCanEdit(target)?.let { err ->
                            return@withFileLocks ToolExecutionResult(err, isError = true)
                        }
                    }
                    val editable =
                        FileMutationSupport.readEditableText(target).getOrElse { err ->
                            return@withFileLocks ToolExecutionResult(
                                err.message ?: "Error reading $rawPath",
                                isError = true,
                            )
                        }
                    val current = editable.text
                    val replacement =
                        calculateReplacement(current, oldString, effectiveNew, allowMultiple)
                            ?: run {
                                val dupHint = if (!allowMultiple) findDuplicateMatchesHint(current, oldString) else ""
                                val hint =
                                    if (dupHint.isNotBlank()) dupHint
                                    else buildMissHint(rawPath, current, oldString, effectiveNew)
                                return@withFileLocks ToolExecutionResult(
                                    llmContent =
                                        buildString {
                                            if (dupHint.isNotBlank()) {
                                                append("Error: `old_string` matched multiple locations in $rawPath.")
                                            } else {
                                                append("Error: `old_string` did not match cleanly in $rawPath.")
                                            }
                                            if (hint.isNotBlank()) {
                                                append('\n').append(hint)
                                            } else {
                                                append(
                                                    " Re-read surrounding lines with `read_file` and verify exact indentation and multiple occurrences."
                                                )
                                            }
                                        },
                                    isError = true,
                                )
                            }
                    val (updatedText, strategy) = replacement
                    FileMutationSupport.writeAtomicTextPreservingBom(target, updatedText, editable.hasBom)
                    context.fileObservationTracker.recordObserved(target)
                    context.turnDiffTracker?.recordEdit(target, beforeExisted = true, current, updatedText)
                    if (isBuildFileName(target.name)) {
                        context.modifiedBuildFiles.add(target.absolutePath)
                    }
                    val (diff, added, removed) = WorkspaceFiles.computeUnifiedDiff(rawPath, current, updatedText)
                    val postEditDiag =
                        InlinePostEditVerifier.verifyEdit(target.name, current, updatedText).formatToolSuffix()
                    val out =
                        appendJitIfFound(
                            "Edited ${target.absolutePath} using $strategy strategy (+$added/-$removed lines).\n\n```diff\n$diff\n```$postEditDiag",
                            context,
                            target,
                        )
                    ToolExecutionResult(
                        llmContent = out,
                        displayMarkdown = diff,
                        modifiedFiles = listOf(target.absolutePath),
                    )
                }
            }
        }
    }

    private fun calculateReplacement(
        current: String,
        oldString: String,
        newString: String,
        allowMultiple: Boolean,
    ): Pair<String, String>? {
        if (oldString.isEmpty()) return null
        val normCurrent = current.replace("\r\n", "\n")
        val normOld = oldString.replace("\r\n", "\n")
        val normNew = newString.replace("\r\n", "\n")

        // 1. Exact literal match
        val exactCount = countOccurrences(normCurrent, normOld)
        if (exactCount == 1 || (exactCount > 1 && allowMultiple)) {
            val out =
                if (allowMultiple) normCurrent.replace(normOld, normNew) else normCurrent.replaceFirst(normOld, normNew)
            return restoreLineEndings(current, out) to "exact"
        }
        if (exactCount > 1) return null

        // 2. Unicode quote/dash/space normalized match
        val normMatchCurrent = normalizeTypography(normCurrent)
        val normMatchOld = normalizeTypography(normOld)
        val normCount = countOccurrences(normMatchCurrent, normMatchOld)
        if (normCount == 1 || (normCount > 1 && allowMultiple)) {
            val idx = normMatchCurrent.indexOf(normMatchOld)
            if (allowMultiple) {
                val sb = StringBuilder()
                var pos = 0
                while (true) {
                    val found = normMatchCurrent.indexOf(normMatchOld, pos)
                    if (found < 0) {
                        sb.append(normCurrent.substring(pos))
                        break
                    }
                    sb.append(normCurrent, pos, found).append(normNew)
                    pos = found + normMatchOld.length
                }
                return restoreLineEndings(current, sb.toString()) to "unicode-normalized"
            } else if (idx >= 0) {
                val out = normCurrent.substring(0, idx) + normNew + normCurrent.substring(idx + normMatchOld.length)
                return restoreLineEndings(current, out) to "unicode-normalized"
            }
        }

        // 3. Flexible whitespace-trimmed line window match preserving original indentation
        val srcLines = normCurrent.split("\n").toMutableList()
        val oldLinesTrimmed = normOld.split("\n").map { it.trim() }
        val newLines = normNew.split("\n")
        val matchedIndices = mutableListOf<Int>()
        for (i in 0..(srcLines.size - oldLinesTrimmed.size)) {
            var allMatch = true
            for (j in oldLinesTrimmed.indices) {
                if (srcLines[i + j].trim() != oldLinesTrimmed[j]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) matchedIndices.add(i)
        }
        if (matchedIndices.size == 1 || (matchedIndices.size > 1 && allowMultiple)) {
            val applyAt = if (allowMultiple) matchedIndices.reversed() else listOf(matchedIndices.first())
            for (idx in applyAt) {
                val baseIndent = Regex("""^([ \t]*)""").find(srcLines[idx])?.groupValues?.get(1).orEmpty()
                val reindented =
                    newLines.mapIndexed { lineIdx, line ->
                        if (line.isBlank()) ""
                        else if (lineIdx == 0 || !line.startsWith(baseIndent)) "$baseIndent${line.trimStart()}"
                        else line
                    }
                repeat(oldLinesTrimmed.size) { srcLines.removeAt(idx) }
                srcLines.addAll(idx, reindented)
            }
            return restoreLineEndings(current, srcLines.joinToString("\n")) to "flexible"
        }

        // 4. Levenshtein fuzzy block match (single unambiguous match <= 10% normalized edit distance)
        if (!allowMultiple && oldLinesTrimmed.size >= 2 && normOld.length >= 24) {
            var bestIdx = -1
            var bestRatio = Double.MAX_VALUE
            for (i in 0..(srcLines.size - oldLinesTrimmed.size)) {
                val window = srcLines.subList(i, i + oldLinesTrimmed.size).joinToString("\n").trim()
                val target = normOld.trim()
                val dist = levenshtein(window, target)
                val ratio = dist.toDouble() / maxOf(window.length, target.length).coerceAtLeast(1)
                if (ratio < bestRatio) {
                    bestRatio = ratio
                    bestIdx = i
                }
            }
            if (bestIdx >= 0 && bestRatio <= 0.10) {
                val baseIndent = Regex("""^([ \t]*)""").find(srcLines[bestIdx])?.groupValues?.get(1).orEmpty()
                val reindented = newLines.map { if (it.isBlank()) "" else "$baseIndent${it.trimStart()}" }
                repeat(oldLinesTrimmed.size) { srcLines.removeAt(bestIdx) }
                srcLines.addAll(bestIdx, reindented)
                return restoreLineEndings(current, srcLines.joinToString("\n")) to "fuzzy"
            }
        }

        return null
    }

    private fun countOccurrences(haystack: String, needle: String): Int {
        var idx = 0
        var count = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }

    private fun restoreLineEndings(original: String, modified: String): String {
        if (!original.contains("\r\n")) return modified
        val origHasBareLf = Regex("""(?<!\r)\n""").containsMatchIn(original)
        if (!origHasBareLf) return modified.replace("\n", "\r\n")

        // Mixed CRLF/LF file: isolate the changed region by stripping unchanged prefix/suffix lines,
        // preserve per-line endings via LCS in that region, and reattach untouched lines verbatim.
        val origTokens =
            Regex("""[^\n]*(?:\r?\n|$)""").findAll(original).map { it.value }.filter { it.isNotEmpty() }.toList()
        val modLines = modified.split('\n')
        if (origTokens.isEmpty() || modLines.isEmpty()) {
            return FileMutationSupport.preserveRegionEndings(original, modified, "\n")
        }

        val origBare = original.split(Regex("""\r?\n"""))
        var prefix = 0
        val minSize = minOf(origBare.size, modLines.size)
        while (prefix < minSize && origBare[prefix] == modLines[prefix]) {
            prefix++
        }
        var suffix = 0
        while (
            suffix < (minSize - prefix) &&
                origBare[origBare.lastIndex - suffix] == modLines[modLines.lastIndex - suffix]
        ) {
            suffix++
        }

        val origMidEnd = (origBare.size - suffix).coerceAtLeast(prefix)
        val modMidEnd = (modLines.size - suffix).coerceAtLeast(prefix)
        val prefixText = origTokens.take(prefix).joinToString("")
        val midOrigText = origTokens.subList(prefix, origMidEnd.coerceAtMost(origTokens.size)).joinToString("")
        val midModText = modLines.subList(prefix, modMidEnd).joinToString("\n")
        val suffixPrefix = if (suffix > 0 && modMidEnd > prefix) "\n" else ""
        val fallbackMid =
            if (midOrigText.isNotEmpty()) {
                FileMutationSupport.preserveRegionEndings(midOrigText, midModText + suffixPrefix, "\n")
            } else {
                midModText + suffixPrefix
            }
        val suffixStart = origBare.size - suffix
        val suffixText =
            if (suffix > 0 && suffixStart < origTokens.size) {
                origTokens.subList(suffixStart, origTokens.size).joinToString("")
            } else {
                ""
            }
        return prefixText + fallbackMid + suffixText
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in a.indices) {
            cur[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                cur[j + 1] = minOf(cur[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }

    private fun normalizeTypography(value: String): String =
        value
            .replace(Regex("[‘’‚‛]"), "'")
            .replace(Regex("[“”„‟]"), "\"")
            .replace(Regex("[‐‑‒–—―−]"), "-")
            .replace(Regex("[\\u00A0\\u2002-\\u200A\\u202F\\u205F\\u3000]"), " ")

    /** Reports already-applied replacement or closest numbered lines in file when an edit target misses. */
    private fun buildMissHint(rawPath: String, source: String, oldString: String, newString: String): String {
        val view = source.replace("\r\n", "\n")
        val normalizedView = normalizeTypography(view)
        val normNew = normalizeTypography(newString.replace("\r\n", "\n")).trim()
        if (normNew.length >= 20 && normalizedView.contains(normNew)) {
            return "Note: `new_string` is already present in $rawPath, so this edit may already be applied."
        }
        val key: (String) -> String = { l -> normalizeTypography(l).replace(Regex("\\s+"), " ").trim() }
        val lines = view.split("\n")
        val search = oldString.replace("\r\n", "\n").split("\n")
        val positions = HashMap<String, MutableList<Int>>()
        lines.forEachIndexed { idx, line ->
            val k = key(line)
            if (k.any { it.isLetterOrDigit() }) {
                positions.getOrPut(k) { mutableListOf() }.add(idx)
            }
        }
        val votes = HashMap<Int, Int>()
        var wanted = 0
        search.forEachIndexed { offset, line ->
            val k = key(line)
            if (k.any { it.isLetterOrDigit() }) {
                wanted++
                positions[k]?.forEach { pos -> votes[pos - offset] = (votes[pos - offset] ?: 0) + 1 }
            }
        }
        val best = votes.maxByOrNull { it.value }
        if (best == null || best.value == 0 || best.value * 2 < wanted.coerceAtLeast(1)) {
            return buildShortBigramMissHint(lines, search, key)
        }
        val matched =
            search.indices.mapNotNull { offset ->
                val idx = best.key + offset
                val k = key(search[offset])
                if (k.isNotEmpty() && idx in lines.indices && key(lines[idx]) == k) idx else null
            }
        if (matched.isEmpty()) return buildShortBigramMissHint(lines, search, key)
        val from = matched.first()
        val toExclusive = (matched.last() + 1).coerceAtMost(from + 12).coerceAtMost(lines.size)
        return buildString {
                appendLine("Closest lines in file:")
                for (i in from until toExclusive) {
                    val rendered = if (lines[i].length > 200) lines[i].take(200) + "…" else lines[i]
                    appendLine("${i + 1}: $rendered")
                }
            }
            .trim()
    }

    /** Dice bigram fallback when 1-to-3 line edits miss line voting. */
    private fun buildShortBigramMissHint(lines: List<String>, search: List<String>, key: (String) -> String): String {
        val trimmed = search.dropWhile { key(it).isEmpty() }.dropLastWhile { key(it).isEmpty() }
        if (trimmed.isEmpty() || trimmed.size > 3) return ""
        val needle = trimmed.map(key).joinToString(" ").trim()
        if (needle.length < 6 || needle.length > 400 || needle.none { it.isLetterOrDigit() }) return ""
        val scanLimit = minOf(lines.size, 2_500) - trimmed.size + 1
        var bestIdx = -1
        var bestScore = 0.60
        for (i in 0 until scanLimit) {
            val cand =
                if (trimmed.size == 1) key(lines[i])
                else (0 until trimmed.size).joinToString(" ") { off -> key(lines[i + off]) }.trim()
            if (cand.isEmpty() || cand.length > 400) continue
            val ratio = cand.length.toDouble() / needle.length.toDouble()
            if (ratio < 0.4 || ratio > 2.5) continue
            val score = lineDiceSimilarity(needle, cand)
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        if (bestIdx < 0) return ""
        val toExclusive = (bestIdx + trimmed.size).coerceAtMost(lines.size)
        return buildString {
                appendLine("Closest lines in file:")
                for (i in bestIdx until toExclusive) {
                    val rendered = if (lines[i].length > 200) lines[i].take(200) + "…" else lines[i]
                    appendLine("${i + 1}: $rendered")
                }
            }
            .trim()
    }

    private fun lineDiceSimilarity(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val aBigrams = a.windowed(2).groupingBy { it }.eachCount()
        var hits = 0
        val used = HashMap<String, Int>()
        for (bg in b.windowed(2)) {
            val avail = aBigrams[bg] ?: 0
            val cur = used[bg] ?: 0
            if (cur < avail) {
                hits++
                used[bg] = cur + 1
            }
        }
        return (2.0 * hits) / ((a.length - 1) + (b.length - 1))
    }

    /** Lists line numbers of duplicate occurrences so next edit is unique. */
    private fun findDuplicateMatchesHint(source: String, oldString: String): String {
        if (oldString.isEmpty()) return ""
        val view = source.replace("\r\n", "\n")
        val needle = oldString.replace("\r\n", "\n")
        val lineStarts = mutableListOf(0)
        var nl = view.indexOf('\n')
        while (nl != -1) {
            lineStarts.add(nl + 1)
            nl = view.indexOf('\n', nl + 1)
        }
        val linesByCount = LinkedHashMap<Int, Int>()
        var searchPos = 0
        while (true) {
            val hit = view.indexOf(needle, searchPos)
            if (hit < 0) break
            var anchor = hit
            while (anchor < view.length && (view[anchor] == '\n' || view[anchor] == '\r')) anchor++
            val bs = lineStarts.binarySearch(anchor)
            val lineIdx = if (bs >= 0) bs else (-bs - 2).coerceAtLeast(0)
            linesByCount[lineIdx] = (linesByCount[lineIdx] ?: 0) + 1
            searchPos = hit + needle.length.coerceAtLeast(1)
        }
        val totalMatches = linesByCount.values.sum()
        if (totalMatches <= 1) return ""
        val lines = view.split('\n')
        return buildString {
                appendLine(
                    "Found $totalMatches matches; include more surrounding context or pass `allow_multiple=true`:"
                )
                linesByCount.entries.take(5).forEach { (lineIdx, cnt) ->
                    val raw = lines.getOrElse(lineIdx) { "" }.trim()
                    val snippet = if (raw.length > 100) raw.take(100) + "…" else raw
                    val suffix = if (cnt > 1) " ($cnt matches)" else ""
                    appendLine("${lineIdx + 1}: $snippet$suffix")
                }
                if (linesByCount.size > 5) {
                    appendLine("... and ${linesByCount.size - 5} more matching lines.")
                }
            }
            .trim()
    }
}

class DeleteFileTool : DeclarativeTool {
    override val name = "delete_file"
    override val displayName = "Delete File"
    override val kind = ToolKind.DELETE
    override val description = "Deletes a file or directory safely within the active workspace."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("file_path")) { strProp("file_path", "Relative or workspace path to delete.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawPath = args.str("file_path") ?: args.str("path").orEmpty()
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@DeleteFileTool.displayName
            override val kind = this@DeleteFileTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Delete $rawPath"

            override fun getPolicyRequest(tainted: Boolean) =
                PolicyEvaluationRequest(name, kind, filePaths = listOf(rawPath), untrustedContextTainted = tainted)

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.Info(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Delete $rawPath",
                    subtitle = "Permanent deletion inside workspace",
                    promptMarkdown = "Confirm deleting `$rawPath`?",
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val targetFile = PathSafety.resolveSafePath(root, rawPath)
                val beforeDelete =
                    if (targetFile != null && targetFile.isFile) {
                        runCatching { targetFile.readText() }.getOrNull()
                    } else {
                        null
                    }
                val msg =
                    runCatching { WorkspaceFiles.deletePath(root, rawPath) }
                        .getOrElse {
                            return ToolExecutionResult("Delete failed: ${it.message}", isError = true)
                        }
                val isErr = msg.startsWith("error:")
                if (!isErr && targetFile != null && beforeDelete != null) {
                    context.fileObservationTracker.recordObserved(targetFile)
                    context.turnDiffTracker?.recordDelete(targetFile, beforeDelete)
                }
                return ToolExecutionResult(msg, isError = isErr)
            }
        }
    }
}

class ListDirectoryTool : DeclarativeTool {
    override val name = "list_directory"
    override val displayName = "List Directory"
    override val kind = ToolKind.READ
    override val description = "Lists names of files and subdirectories inside a directory."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("dir_path")) {
            strProp("dir_path", "Directory path to list (use '.' for workspace root).")
            strArrayProp("ignore", "Optional glob/substring names to skip.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawDir = args.str("dir_path") ?: args.str("path") ?: "."
        val ignores = (args["ignore"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ListDirectoryTool.displayName
            override val kind = this@ListDirectoryTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "List $rawDir"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val target =
                    if (rawDir == "." || rawDir.isBlank()) root
                    else PathSafety.resolveSafePath(root, rawDir) ?: File(rawDir)
                if (!target.exists() || !target.isDirectory) {
                    return ToolExecutionResult("Directory not found: $rawDir", isError = true)
                }
                val entries =
                    target
                        .listFiles()
                        ?.filter { entry -> ignores.none { ig -> entry.name.contains(ig.trim('*')) } }
                        ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                        ?.take(250)
                        .orEmpty()
                val formatted =
                    if (entries.isEmpty()) "(empty directory)"
                    else
                        entries.joinToString("\n") {
                            if (it.isDirectory) "[DIR] ${it.name}/" else "${it.name} (${it.length()} B)"
                        }
                return ToolExecutionResult(appendJitIfFound(formatted, context, target))
            }
        }
    }
}

class GlobTool : DeclarativeTool {
    override val name = "glob"
    override val displayName = "Glob Files"
    override val kind = ToolKind.SEARCH
    override val description = "Finds files matching glob patterns sorted by most recently modified."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("pattern")) {
            strProp("pattern", "Glob pattern such as '**/*.kt' or 'app/src/**/*.xml'.")
            strProp("dir_path", "Optional root directory to search inside.")
            boolProp("case_sensitive", "Case sensitive matching (default false).")
            boolProp("respect_git_ignore", "Respect .gitignore rules (default true).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val pattern = args.str("pattern") ?: args.str("query") ?: "**/*"
        val dirPath = args.str("dir_path") ?: args.str("sub_path")
        val caseSensitive = args.boolVal("case_sensitive") ?: false
        val respectIgnore = args.boolVal("respect_git_ignore") ?: true
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GlobTool.displayName
            override val kind = this@GlobTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Glob $pattern"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val baseDir = if (!dirPath.isNullOrBlank()) PathSafety.resolveSafePath(root, dirPath) ?: root else root
                val matches = WorkspaceDiscovery.globFiles(baseDir, pattern, caseSensitive, respectIgnore)
                if (matches.isEmpty()) return ToolExecutionResult("No files matched glob '$pattern'.")
                return ToolExecutionResult(matches.joinToString("\n") { it.relativeTo(root).invariantSeparatorsPath })
            }
        }
    }
}

class GrepSearchTool : DeclarativeTool {
    override val name = "grep_search"
    override val displayName = "Grep Search"
    override val kind = ToolKind.SEARCH
    override val description =
        "Searches file contents for a regex or literal string match with optional context lines and file filters."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("pattern")) {
            strProp("pattern", "Regex or literal search pattern.")
            strProp("dir_path", "Optional directory or file to search.")
            strProp("include_pattern", "Optional glob filter such as '*.kt'.")
            boolProp("names_only", "If true, return matching file paths only.")
            boolProp("case_sensitive", "Case-sensitive search (default false).")
            boolProp("fixed_strings", "Treat pattern as literal text (default false).")
            intProp("total_max_matches", "Maximum total matches (default 100).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val patternRaw = args.str("pattern") ?: args.str("query").orEmpty()
        val dirPath = args.str("dir_path") ?: args.str("path")
        val includePattern = args.str("include_pattern") ?: args.str("includes")
        val namesOnly = args.boolVal("names_only") ?: false
        val caseSensitive = args.boolVal("case_sensitive") ?: false
        val fixedStrings = args.boolVal("fixed_strings") ?: false
        val maxTotal = (args.intVal("total_max_matches") ?: 100).coerceIn(1, 300)
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@GrepSearchTool.displayName
            override val kind = this@GrepSearchTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Search '$patternRaw'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val root = context.workspaceRootProvider()
                val searchRoot =
                    if (!dirPath.isNullOrBlank()) PathSafety.resolveSafePath(root, dirPath) ?: root else root
                val groupedHits = LinkedHashMap<String, MutableList<Pair<Int, String>>>()
                var totalMatches = 0
                val matchedFiles = LinkedHashSet<String>()

                val nativeGrep =
                    if (NativeWorkspaceBridge.isAvailable) {
                        NativeWorkspaceBridge.grepSearch(
                            rootPath = root.absolutePath,
                            subPath = searchRoot.absolutePath,
                            query = patternRaw,
                            includeGlob = includePattern.orEmpty(),
                            caseSensitive = caseSensitive,
                            fixedStrings = fixedStrings,
                            maxMatches = maxTotal,
                        )
                    } else {
                        null
                    }

                if (nativeGrep != null) {
                    if (!nativeGrep.ok) {
                        return ToolExecutionResult(
                            nativeGrep.error ?: "Search failed for '$patternRaw'",
                            isError = true,
                        )
                    }
                    for (hit in nativeGrep.hits) {
                        matchedFiles.add(hit.file)
                        groupedHits.getOrPut(hit.file) { mutableListOf() }.add(hit.line.toInt() to hit.preview)
                        totalMatches++
                    }
                } else {
                    val effectiveQuery = if (fixedStrings) Regex.escape(patternRaw) else patternRaw
                    val regex =
                        runCatching {
                                val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                                Regex(effectiveQuery, opts)
                            }
                            .getOrNull()
                            ?: return ToolExecutionResult("Invalid regex pattern: $patternRaw", isError = true)

                    val candidateFiles =
                        if (!includePattern.isNullOrBlank()) {
                            WorkspaceDiscovery.globFiles(
                                searchRoot,
                                includePattern,
                                respectIgnoreFiles = true,
                                maxResults = 2000,
                            )
                        } else if (searchRoot.isFile) {
                            listOf(searchRoot)
                        } else {
                            WorkspaceDiscovery.globFiles(
                                searchRoot,
                                "**/*",
                                respectIgnoreFiles = true,
                                maxResults = 2000,
                            )
                        }

                    for (file in candidateFiles) {
                        if (totalMatches >= maxTotal) break
                        if (file.length() > 1_000_000) continue
                        val lines = runCatching { file.readLines() }.getOrNull() ?: continue
                        val rel = runCatching { file.relativeTo(root).invariantSeparatorsPath }.getOrDefault(file.name)
                        for ((lineIdx, text) in lines.withIndex()) {
                            if (regex.containsMatchIn(text)) {
                                matchedFiles.add(rel)
                                groupedHits
                                    .getOrPut(rel) { mutableListOf() }
                                    .add((lineIdx + 1) to text.trim().take(240))
                                totalMatches++
                                if (totalMatches >= maxTotal) break
                            }
                        }
                    }
                }
                if (totalMatches == 0) return ToolExecutionResult("No matches found for '$patternRaw'.")
                if (namesOnly) {
                    return ToolExecutionResult(matchedFiles.joinToString("\n").truncateWithNotice(GREP_MAX_BYTES))
                }
                val output = buildString {
                    append("Found ").append(totalMatches).append(" match")
                    if (totalMatches != 1) append("es")
                    append(" across ").append(groupedHits.size).append(" file")
                    if (groupedHits.size != 1) append('s')
                    if (totalMatches >= maxTotal) append(" (hit limit $maxTotal; narrow search)")
                    append(":\n\n")
                    var currentBytes = length
                    var byteTruncated = false
                    for ((fileRel, entries) in groupedHits) {
                        val header = "$fileRel:\n"
                        if (currentBytes + header.length > GREP_MAX_BYTES) {
                            byteTruncated = true
                            break
                        }
                        append(header)
                        currentBytes += header.length
                        for ((lineNo, preview) in entries) {
                            val lineStr = "  Line $lineNo: $preview\n"
                            if (currentBytes + lineStr.length > GREP_MAX_BYTES) {
                                byteTruncated = true
                                break
                            }
                            append(lineStr)
                            currentBytes += lineStr.length
                        }
                        if (byteTruncated) break
                        append('\n')
                        currentBytes += 1
                    }
                    if (byteTruncated) {
                        append("[Output truncated at 50 KiB limit; narrow `dir_path` or `include` pattern]")
                    }
                }
                return ToolExecutionResult(output.trimEnd())
            }
        }
    }
}

class SearchSymbolsTool : DeclarativeTool {
    override val name = "search_symbols"
    override val displayName = "Search Symbols"
    override val kind = ToolKind.SEARCH
    override val description =
        "Searches class, interface, object, and function declarations across workspace source files."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("query")) {
            strProp("query", "Symbol substring or identifier to search.")
            intProp("limit", "Optional maximum results (default 60).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val query = args.str("query").orEmpty()
        val limit = (args.intVal("limit") ?: 60).coerceIn(1, 200)
        val waitPrev = args.boolVal("wait_for_previous") ?: false
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@SearchSymbolsTool.displayName
            override val kind = this@SearchSymbolsTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = waitPrev

            override fun getDisplayTitle() = "Symbols '$query'"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val hits = WorkspaceFiles.searchSymbols(context.workspaceRootProvider(), query, limit)
                if (hits.isEmpty()) return ToolExecutionResult("No symbols matching '$query'.")
                return ToolExecutionResult(hits.joinToString("\n") { "${it.kind} ${it.name} -> ${it.file}:${it.line}" })
            }
        }
    }
}
