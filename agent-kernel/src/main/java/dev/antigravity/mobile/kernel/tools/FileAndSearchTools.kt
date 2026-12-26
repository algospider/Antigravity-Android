package dev.antigravity.mobile.kernel.tools

import dev.antigravity.mobile.kernel.confirmation.ConfirmationUiDetails
import dev.antigravity.mobile.kernel.context.HistoryPart
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.policy.PolicyEvaluationRequest
import dev.antigravity.mobile.kernel.policy.ToolKind
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.boolVal
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.intVal
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.str
import dev.antigravity.mobile.llm.models.InputSchema
import dev.antigravity.mobile.workspace.PathSafety
import dev.antigravity.mobile.workspace.WorkspaceDiscovery
import dev.antigravity.mobile.workspace.WorkspaceFiles
import java.io.File
import java.util.Base64
import kotlin.math.min
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_LINE_LEN = 2000
private const val DEFAULT_MAX_LINES = 2000

private fun formatWithLineNumbers(lines: List<String>, startLineOneBased: Int): String =
    lines
        .mapIndexed { idx, line ->
            val trimmed = if (line.length > MAX_LINE_LEN) line.take(MAX_LINE_LEN) + "... [line truncated]" else line
            "${startLineOneBased + idx} | $trimmed"
        }
        .joinToString("\n")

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
            intProp("start_line", "Optional 1-based start line.")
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
                            "Error: File not found or outside allowed root: $rawPath",
                            isError = true,
                        )

                if (!file.exists() || !file.isFile) {
                    context.fileObservationTracker.recordObserved(file)
                    return ToolExecutionResult("Error: File not found: $rawPath", isError = true)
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

                val allLines =
                    runCatching { file.readLines() }
                        .getOrElse {
                            return ToolExecutionResult("Error reading file $rawPath: ${it.message}", isError = true)
                        }
                val start = (startLine ?: 1).coerceIn(1, maxOf(1, allLines.size))
                val defaultEnd = min(allLines.size, start + DEFAULT_MAX_LINES - 1)
                val end = (endLine ?: defaultEnd).coerceIn(start, maxOf(start, allLines.size))
                val slice =
                    if (allLines.isEmpty()) emptyList() else allLines.subList(start - 1, min(end, allLines.size))
                val header = "File: ${file.name} (lines $start-$end of ${allLines.size})"
                val formatted = "$header\n${formatWithLineNumbers(slice, start)}"
                val finalOut = appendJitIfFound(formatted.truncateWithNotice(45_000), context, file)
                return ToolExecutionResult(finalOut)
            }
        }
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

            override fun getDisplayTitle() = "Write $rawPath"

            private fun resolveTarget(): File {
                val root = context.workspaceRootProvider()
                val f = File(rawPath)
                if (f.isAbsolute && f.canonicalPath.startsWith(context.plansDir.canonicalPath)) {
                    return f
                }
                return PathSafety.resolveSafePath(root, rawPath, listOf(context.plansDir))
                    ?: throw SecurityException("Target path outside workspace: $rawPath")
            }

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
                val isPlansFile =
                    runCatching { target.canonicalPath.startsWith(context.plansDir.canonicalPath) }.getOrDefault(false)
                if (!isPlansFile) {
                    context.fileObservationTracker.verifyCanWrite(target)?.let { err ->
                        return ToolExecutionResult(err, isError = true)
                    }
                }
                val oldText = if (target.exists() && target.isFile) target.readText() else ""
                target.parentFile?.mkdirs()
                target.writeText(finalContent)
                context.fileObservationTracker.recordObserved(target)
                if (isBuildFileName(target.name)) {
                    context.modifiedBuildFiles.add(target.absolutePath)
                }
                val (diff, added, removed) = WorkspaceFiles.computeUnifiedDiff(rawPath, oldText, finalContent)
                val out =
                    appendJitIfFound(
                        "Wrote ${target.absolutePath} (+$added/-$removed lines).\n\n```diff\n$diff\n```",
                        context,
                        target,
                    )
                return ToolExecutionResult(
                    llmContent = out,
                    displayMarkdown = diff,
                    modifiedFiles = listOf(target.absolutePath),
                )
            }
        }
    }
}

/**
 * Port of gemini-cli `EditTool` (`replace`): supports Exact -> Flexible indent-preserving -> Regex token-spaced ->
 * Levenshtein Fuzzy matching recovery, plus omission placeholder rejection.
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

            override fun getDisplayTitle() = "Edit $rawPath"

            private fun resolveTarget(): File {
                val root = context.workspaceRootProvider()
                val f = File(rawPath)
                if (f.isAbsolute && f.canonicalPath.startsWith(context.plansDir.canonicalPath)) return f
                return PathSafety.resolveSafePath(root, rawPath, listOf(context.plansDir))
                    ?: throw SecurityException("Target path outside workspace: $rawPath")
            }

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
                if (!target.exists() || !target.isFile) {
                    context.fileObservationTracker.recordObserved(target)
                    return ToolExecutionResult("Error: File not found: $rawPath", isError = true)
                }
                val isPlansFile =
                    runCatching { target.canonicalPath.startsWith(context.plansDir.canonicalPath) }.getOrDefault(false)
                if (!isPlansFile) {
                    context.fileObservationTracker.verifyCanEdit(target)?.let { err ->
                        return ToolExecutionResult(err, isError = true)
                    }
                }
                val current = target.readText()
                val replacement =
                    calculateReplacement(current, oldString, effectiveNew, allowMultiple)
                        ?: run {
                            val hint = buildMissHint(rawPath, current, oldString, effectiveNew)
                            return ToolExecutionResult(
                                llmContent =
                                    buildString {
                                        append("Error: `old_string` did not match cleanly in $rawPath.")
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
                target.writeText(updatedText)
                context.fileObservationTracker.recordObserved(target)
                if (isBuildFileName(target.name)) {
                    context.modifiedBuildFiles.add(target.absolutePath)
                }
                val (diff, added, removed) = WorkspaceFiles.computeUnifiedDiff(rawPath, current, updatedText)
                val out =
                    appendJitIfFound(
                        "Edited ${target.absolutePath} using $strategy strategy (+$added/-$removed lines).\n\n```diff\n$diff\n```",
                        context,
                        target,
                    )
                return ToolExecutionResult(
                    llmContent = out,
                    displayMarkdown = diff,
                    modifiedFiles = listOf(target.absolutePath),
                )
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

        // 2. Unicode quote/dash/space normalized match (opencode edit.ts)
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

    private fun restoreLineEndings(original: String, modified: String): String =
        if (original.contains("\r\n")) modified.replace("\n", "\r\n") else modified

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

    /** Port of opencode `missHint`: reports already-applied replacement or closest numbered lines in file. */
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
        val best = votes.maxByOrNull { it.value } ?: return ""
        if (best.value == 0 || best.value * 2 < wanted.coerceAtLeast(1)) return ""
        val matched =
            search.indices.mapNotNull { offset ->
                val idx = best.key + offset
                val k = key(search[offset])
                if (k.isNotEmpty() && idx in lines.indices && key(lines[idx]) == k) idx else null
            }
        if (matched.isEmpty()) return ""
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
                val msg =
                    runCatching { WorkspaceFiles.deletePath(context.workspaceRootProvider(), rawPath) }
                        .getOrElse {
                            return ToolExecutionResult("Delete failed: ${it.message}", isError = true)
                        }
                return ToolExecutionResult(msg)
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
                val effectiveQuery = if (fixedStrings) Regex.escape(patternRaw) else patternRaw
                val regex =
                    runCatching {
                            val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                            Regex(effectiveQuery, opts)
                        }
                        .getOrNull() ?: return ToolExecutionResult("Invalid regex pattern: $patternRaw", isError = true)

                val hits = mutableListOf<String>()
                val matchedFiles = LinkedHashSet<String>()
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
                        WorkspaceDiscovery.globFiles(searchRoot, "**/*", respectIgnoreFiles = true, maxResults = 2000)
                    }

                for (file in candidateFiles) {
                    if (hits.size >= maxTotal) break
                    if (file.length() > 1_000_000) continue
                    val lines = runCatching { file.readLines() }.getOrNull() ?: continue
                    val rel = runCatching { file.relativeTo(root).invariantSeparatorsPath }.getOrDefault(file.name)
                    for ((lineIdx, text) in lines.withIndex()) {
                        if (regex.containsMatchIn(text)) {
                            matchedFiles.add(rel)
                            hits.add("$rel:${lineIdx + 1}: ${text.trim().take(240)}")
                            if (hits.size >= maxTotal) break
                        }
                    }
                }
                if (hits.isEmpty()) return ToolExecutionResult("No matches found for '$patternRaw'.")
                val body = if (namesOnly) matchedFiles.joinToString("\n") else hits.joinToString("\n")
                return ToolExecutionResult(body.truncateWithNotice(36_000))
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
