package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.fs.FileMutationSupport
import dev.algospider.agent.kernel.fs.InlinePostEditVerifier
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.boolVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.workspace.NativeWorkspaceBridge
import dev.algospider.agent.workspace.PathSafety
import dev.algospider.agent.workspace.WorkspaceFiles
import java.io.File
import kotlinx.serialization.json.JsonObject

/**
 * Applies structured multi-file `*** Begin Patch` ... `*** End Patch` hunks atomically with safety,
 * observation-freshness, and omission checks.
 */
class ApplyPatchTool : DeclarativeTool {
    override val name = "apply_patch"
    override val displayName = "Apply Patch"
    override val kind = ToolKind.EDIT
    override val description =
        "Applies multi-file edits atomically using `*** Begin Patch` ... `*** End Patch` format (`*** Add File:`, `*** Delete File:`, `*** Update File:`, optional `*** Move to:`, and `@@` context hunks)."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("patch_text")) {
            strProp("patch_text", "Full `*** Begin Patch` ... `*** End Patch` block.")
        }

    sealed interface PatchOp {
        val path: String

        data class Add(override val path: String, val content: String) : PatchOp

        data class Delete(override val path: String) : PatchOp

        data class Update(override val path: String, val moveTo: String? = null, val hunks: List<PatchHunk>) : PatchOp
    }

    data class PatchHunk(
        val contextHeader: String?,
        val lines: List<HunkLine>,
        val isEndOfFile: Boolean = false,
        val nativeChunk: NativeWorkspaceBridge.PatchChunkInput? = null,
    )

    data class HunkLine(val op: Char, val text: String)

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawPatch = args.str("patch_text") ?: args.str("patchText").orEmpty()
        val waitPrev = args.boolVal("wait_for_previous") ?: false

        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ApplyPatchTool.displayName
            override val kind = this@ApplyPatchTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = waitPrev

            private val parsedOps by lazy { runCatching { parsePatch(rawPatch) } }

            override fun getDisplayTitle(): String {
                val ops = parsedOps.getOrNull().orEmpty()
                return if (ops.isEmpty()) "Apply Patch"
                else "Patch ${ops.size} file(s): ${ops.take(2).joinToString { it.path }}"
            }

            override fun getPolicyRequest(tainted: Boolean): PolicyEvaluationRequest {
                val files =
                    parsedOps.getOrNull().orEmpty().flatMap { op ->
                        when (op) {
                            is PatchOp.Update -> listOfNotNull(op.path, op.moveTo)
                            else -> listOf(op.path)
                        }
                    }
                return PolicyEvaluationRequest(name, kind, filePaths = files, untrustedContextTainted = tainted)
            }

            override fun buildConfirmationDetails(correlationId: String): ConfirmationUiDetails? {
                val ops = parsedOps.getOrNull() ?: return null
                val root = context.workspaceRootProvider()
                val diffPreview =
                    buildString {
                            for (op in ops) {
                                val file = resolveSafe(root, context.plansDir, op.path) ?: continue
                                when (op) {
                                    is PatchOp.Add -> {
                                        val (diff, _, _) = WorkspaceFiles.computeUnifiedDiff(op.path, "", op.content)
                                        append(diff).append('\n')
                                    }
                                    is PatchOp.Delete -> {
                                        val before = if (file.exists() && file.isFile) file.readText() else ""
                                        val (diff, _, _) = WorkspaceFiles.computeUnifiedDiff(op.path, before, "")
                                        append(diff).append('\n')
                                    }
                                    is PatchOp.Update -> {
                                        if (!file.exists() || !file.isFile) continue
                                        val before = file.readText()
                                        val after = runCatching { applyHunks(before, op.hunks) }.getOrNull() ?: continue
                                        val (diff, _, _) = WorkspaceFiles.computeUnifiedDiff(op.path, before, after)
                                        append(diff).append('\n')
                                    }
                                }
                            }
                        }
                        .trim()
                return ConfirmationUiDetails.Edit(
                    correlationId = correlationId,
                    toolName = name,
                    title = getDisplayTitle(),
                    subtitle = "${ops.size} file operation(s)",
                    filePath = ops.firstOrNull()?.path.orEmpty(),
                    diffPreview = diffPreview.ifBlank { rawPatch.take(1600) },
                    isNewFile = ops.all { it is PatchOp.Add },
                    proposedContent = rawPatch,
                )
            }

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val effectivePatch = modifiedPayload ?: rawPatch
                val ops =
                    runCatching { parsePatch(effectivePatch) }
                        .getOrElse {
                            return ToolExecutionResult("Invalid patch format: ${it.message}", isError = true)
                        }
                if (ops.isEmpty()) {
                    return ToolExecutionResult(
                        "Patch rejected: empty patch (no file operations found).",
                        isError = true,
                    )
                }

                val root = context.workspaceRootProvider()
                val resolvedOps =
                    ops.map { op ->
                        val src =
                            resolveSafe(root, context.plansDir, op.path)
                                ?: return ToolExecutionResult(
                                    "Path outside allowed workspace: ${op.path}",
                                    isError = true,
                                )
                        val dest =
                            if (op is PatchOp.Update && op.moveTo != null) {
                                resolveSafe(root, context.plansDir, op.moveTo)
                                    ?: return ToolExecutionResult(
                                        "Move target outside workspace: ${op.moveTo}",
                                        isError = true,
                                    )
                            } else {
                                null
                            }
                        Triple(op, src, dest)
                    }
                val lockFiles = resolvedOps.flatMap { (_, src, dest) -> listOfNotNull(src, dest) }

                return FileMutationSupport.withFileLocks(lockFiles) {
                    val stagedWrites = mutableListOf<PatchStagedWrite>()
                    val diffs = mutableListOf<String>()
                    var totalAdded = 0
                    var totalRemoved = 0
                    val summaryLines = mutableListOf<String>()

                    for ((op, file, moveDest) in resolvedOps) {
                        val isPlansFile =
                            runCatching { file.canonicalPath.startsWith(context.plansDir.canonicalPath) }
                                .getOrDefault(false)

                        when (op) {
                            is PatchOp.Add -> {
                                val placeholders = OmissionPlaceholderDetector.detect(op.content)
                                if (placeholders.isNotEmpty()) {
                                    return@withFileLocks ToolExecutionResult(
                                        "Refused apply_patch Add '${op.path}': detected omission placeholder (${placeholders.first()}).",
                                        isError = true,
                                    )
                                }
                                if (!isPlansFile) {
                                    context.fileObservationTracker.verifyCanWrite(file)?.let { err ->
                                        return@withFileLocks ToolExecutionResult(err, isError = true)
                                    }
                                }
                                var existingBom: Boolean? = null
                                val before =
                                    if (file.exists() && file.isFile) {
                                        val editable =
                                            FileMutationSupport.readEditableText(file).getOrElse { err ->
                                                return@withFileLocks ToolExecutionResult(
                                                    err.message ?: "Cannot overwrite '${op.path}'",
                                                    isError = true,
                                                )
                                            }
                                        existingBom = editable.hasBom
                                        editable.text
                                    } else {
                                        ""
                                    }
                                val (diff, add, rem) = WorkspaceFiles.computeUnifiedDiff(op.path, before, op.content)
                                totalAdded += add
                                totalRemoved += rem
                                diffs.add(diff)
                                stagedWrites.add(PatchStagedWrite(file, null, op.content, existingBom, before))
                                summaryLines.add("A ${op.path} (+$add/-$rem)")
                            }

                            is PatchOp.Delete -> {
                                if (!file.exists() || !file.isFile) {
                                    return@withFileLocks ToolExecutionResult(
                                        "Cannot delete '${op.path}': file does not exist.",
                                        isError = true,
                                    )
                                }
                                if (!isPlansFile) {
                                    context.fileObservationTracker.verifyCanEdit(file)?.let { err ->
                                        return@withFileLocks ToolExecutionResult(err, isError = true)
                                    }
                                }
                                val before = FileMutationSupport.readEditableText(file).map { it.text }.getOrElse { "" }
                                val (diff, add, rem) = WorkspaceFiles.computeUnifiedDiff(op.path, before, "")
                                totalAdded += add
                                totalRemoved += rem
                                diffs.add(diff)
                                stagedWrites.add(PatchStagedWrite(file, null, null, null, before))
                                summaryLines.add("D ${op.path} (-$rem)")
                            }

                            is PatchOp.Update -> {
                                if (!file.exists() || !file.isFile) {
                                    return@withFileLocks ToolExecutionResult(
                                        "Cannot update '${op.path}': file does not exist.",
                                        isError = true,
                                    )
                                }
                                if (!isPlansFile) {
                                    context.fileObservationTracker.verifyCanEdit(file)?.let { err ->
                                        return@withFileLocks ToolExecutionResult(err, isError = true)
                                    }
                                }
                                val editable =
                                    FileMutationSupport.readEditableText(file).getOrElse { err ->
                                        return@withFileLocks ToolExecutionResult(
                                            err.message ?: "Failed reading '${op.path}'",
                                            isError = true,
                                        )
                                    }
                                val before = editable.text
                                val after =
                                    runCatching { applyHunks(before, op.hunks) }
                                        .getOrElse {
                                            return@withFileLocks ToolExecutionResult(
                                                "Failed updating '${op.path}': ${it.message}",
                                                isError = true,
                                            )
                                        }
                                val placeholders = OmissionPlaceholderDetector.detect(after)
                                if (placeholders.isNotEmpty()) {
                                    return@withFileLocks ToolExecutionResult(
                                        "Refused apply_patch Update '${op.path}': detected omission placeholder (${placeholders.first()}).",
                                        isError = true,
                                    )
                                }
                                val (diff, add, rem) =
                                    WorkspaceFiles.computeUnifiedDiff(op.moveTo ?: op.path, before, after)
                                totalAdded += add
                                totalRemoved += rem
                                diffs.add(diff)
                                stagedWrites.add(PatchStagedWrite(file, moveDest, after, editable.hasBom, before))
                                summaryLines.add(
                                    if (op.moveTo != null) "R ${op.path} -> ${op.moveTo} (+$add/-$rem)"
                                    else "M ${op.path} (+$add/-$rem)"
                                )
                            }
                        }
                    }

                    // All hunks validated cleanly; commit writes atomically and update observation records.
                    val touchedFiles = mutableListOf<String>()
                    val syntaxDiagnostics = mutableListOf<String>()
                    for (staged in stagedWrites) {
                        val contentOrDelete = staged.newTextOrNullDelete
                        if (contentOrDelete == null) {
                            staged.source.delete()
                            context.fileObservationTracker.recordObserved(staged.source)
                            context.turnDiffTracker?.recordDelete(staged.source, staged.beforeText)
                            touchedFiles.add(staged.source.absolutePath)
                        } else {
                            val dest = staged.moveDest ?: staged.source
                            val beforeExisted = dest.exists() && dest.isFile
                            FileMutationSupport.writeAtomicTextPreservingBom(dest, contentOrDelete, staged.existingBom)
                            if (
                                staged.moveDest != null && staged.moveDest.canonicalPath != staged.source.canonicalPath
                            ) {
                                staged.source.delete()
                                context.fileObservationTracker.recordObserved(staged.source)
                                context.turnDiffTracker?.recordMove(
                                    staged.source,
                                    dest,
                                    staged.beforeText,
                                    contentOrDelete,
                                )
                            } else {
                                context.turnDiffTracker?.recordEdit(
                                    dest,
                                    beforeExisted = beforeExisted || staged.beforeText.isNotEmpty(),
                                    beforeContent = staged.beforeText,
                                    afterContent = contentOrDelete,
                                )
                            }
                            context.fileObservationTracker.recordObserved(dest)
                            touchedFiles.add(dest.absolutePath)
                            val verify =
                                InlinePostEditVerifier.verifyEdit(dest.name, staged.beforeText, contentOrDelete)
                            if (!verify.passed) {
                                syntaxDiagnostics.addAll(verify.diagnostics)
                            }
                        }
                    }

                    val combinedDiff = diffs.filter { it.isNotBlank() }.joinToString("\n\n")
                    val report = buildString {
                        append("Applied patch (+$totalAdded/-$totalRemoved lines across ${ops.size} file(s)):\n")
                        summaryLines.forEach { append("- ").append(it).append('\n') }
                        if (combinedDiff.isNotBlank()) {
                            append("\n```diff\n").append(combinedDiff.take(8_000)).append("\n```")
                        }
                        if (syntaxDiagnostics.isNotEmpty()) {
                            append("\n\nInline syntax diagnostics detected after patch (please fix):\n")
                            syntaxDiagnostics.take(8).forEach { append("- ").append(it).append('\n') }
                        }
                    }
                    ToolExecutionResult(
                        llmContent = report.trim(),
                        displayMarkdown = combinedDiff,
                        modifiedFiles = touchedFiles,
                    )
                }
            }
        }
    }

    private data class PatchStagedWrite(
        val source: File,
        val moveDest: File?,
        val newTextOrNullDelete: String?,
        val existingBom: Boolean?,
        val beforeText: String = "",
    )

    private fun resolveSafe(root: File, plansDir: File, rawPath: String): File? {
        val f = File(rawPath)
        if (f.isAbsolute && f.canonicalPath.startsWith(plansDir.canonicalPath)) return f
        return PathSafety.resolveSafePath(root, rawPath, listOf(plansDir))
    }

    companion object {
        fun parsePatch(raw: String): List<PatchOp> {
            val native = NativeWorkspaceBridge.parsePatch(raw)
            if (native != null) {
                if (!native.ok) {
                    throw IllegalArgumentException(native.error ?: "Invalid patch format.")
                }
                return native.operations.map { op ->
                    when (op) {
                        is NativeWorkspaceBridge.PatchOperationDto.Add ->
                            PatchOp.Add(op.path, op.contents.trimEnd('\n'))
                        is NativeWorkspaceBridge.PatchOperationDto.Delete -> PatchOp.Delete(op.path)
                        is NativeWorkspaceBridge.PatchOperationDto.Update ->
                            PatchOp.Update(
                                path = op.path,
                                moveTo = op.moveTo,
                                hunks =
                                    op.chunks.map { chunk ->
                                        PatchHunk(
                                            contextHeader = chunk.changeContext,
                                            lines = chunkToHunkLines(chunk),
                                            isEndOfFile = chunk.isEndOfFile,
                                            nativeChunk = chunk,
                                        )
                                    },
                            )
                    }
                }
            }
            val lines = raw.replace("\r\n", "\n").lines()
            val beginIdx = lines.indexOfFirst { it.trim() == "*** Begin Patch" }
            val endIdx = lines.indexOfLast { it.trim() == "*** End Patch" }
            if (beginIdx < 0 || endIdx <= beginIdx) {
                throw IllegalArgumentException("Expected `*** Begin Patch` ... `*** End Patch` wrapper.")
            }
            val body = lines.subList(beginIdx + 1, endIdx)
            val ops = mutableListOf<PatchOp>()
            var i = 0
            while (i < body.size) {
                val line = body[i]
                when {
                    line.startsWith("*** Add File: ") -> {
                        val path = line.removePrefix("*** Add File: ").trim()
                        i++
                        val added = mutableListOf<String>()
                        while (i < body.size && !body[i].startsWith("*** ")) {
                            val l = body[i]
                            added.add(if (l.startsWith("+")) l.substring(1) else l)
                            i++
                        }
                        ops.add(PatchOp.Add(path, added.joinToString("\n")))
                    }
                    line.startsWith("*** Delete File: ") -> {
                        val path = line.removePrefix("*** Delete File: ").trim()
                        ops.add(PatchOp.Delete(path))
                        i++
                    }
                    line.startsWith("*** Update File: ") -> {
                        val path = line.removePrefix("*** Update File: ").trim()
                        i++
                        var moveTo: String? = null
                        if (i < body.size && body[i].startsWith("*** Move to: ")) {
                            moveTo = body[i].removePrefix("*** Move to: ").trim()
                            i++
                        }
                        val hunks = mutableListOf<PatchHunk>()
                        var currentHeader: String? = null
                        var currentLines = mutableListOf<HunkLine>()
                        while (i < body.size && !body[i].startsWith("*** ")) {
                            val l = body[i]
                            if (l.startsWith("@@")) {
                                if (currentLines.isNotEmpty() || currentHeader != null) {
                                    hunks.add(PatchHunk(currentHeader, currentLines))
                                    currentLines = mutableListOf()
                                }
                                currentHeader = l.removePrefix("@@").trim().ifBlank { null }
                            } else if (l.isNotEmpty()) {
                                val prefix = l[0]
                                if (prefix == ' ' || prefix == '-' || prefix == '+') {
                                    currentLines.add(HunkLine(prefix, l.substring(1)))
                                } else {
                                    currentLines.add(HunkLine(' ', l))
                                }
                            } else {
                                currentLines.add(HunkLine(' ', ""))
                            }
                            i++
                        }
                        if (currentLines.isNotEmpty() || currentHeader != null) {
                            hunks.add(PatchHunk(currentHeader, currentLines))
                        }
                        ops.add(PatchOp.Update(path, moveTo, hunks))
                    }
                    line.isBlank() -> i++
                    else -> throw IllegalArgumentException("Unexpected patch line: '$line'")
                }
            }
            return ops
        }

        private fun chunkToHunkLines(chunk: NativeWorkspaceBridge.PatchChunkInput): List<HunkLine> {
            val out = mutableListOf<HunkLine>()
            var oldIdx = 0
            var newIdx = 0
            for (pair in chunk.contextLineIndices) {
                val ctxOld = pair.getOrNull(0) ?: continue
                val ctxNew = pair.getOrNull(1) ?: continue
                while (oldIdx < ctxOld) {
                    out.add(HunkLine('-', chunk.oldLines[oldIdx++]))
                }
                while (newIdx < ctxNew) {
                    out.add(HunkLine('+', chunk.newLines[newIdx++]))
                }
                if (oldIdx < chunk.oldLines.size) {
                    out.add(HunkLine(' ', chunk.oldLines[oldIdx]))
                    oldIdx++
                    newIdx++
                }
            }
            while (oldIdx < chunk.oldLines.size) {
                out.add(HunkLine('-', chunk.oldLines[oldIdx++]))
            }
            while (newIdx < chunk.newLines.size) {
                out.add(HunkLine('+', chunk.newLines[newIdx++]))
            }
            return out
        }

        private fun toNativeChunk(hunk: PatchHunk): NativeWorkspaceBridge.PatchChunkInput {
            val oldLines = mutableListOf<String>()
            val newLines = mutableListOf<String>()
            val ctxIndices = mutableListOf<List<Int>>()
            for (line in hunk.lines) {
                when (line.op) {
                    ' ' -> {
                        ctxIndices.add(listOf(oldLines.size, newLines.size))
                        oldLines.add(line.text)
                        newLines.add(line.text)
                    }
                    '-' -> oldLines.add(line.text)
                    '+' -> newLines.add(line.text)
                }
            }
            return NativeWorkspaceBridge.PatchChunkInput(
                changeContext = hunk.contextHeader,
                oldLines = oldLines,
                newLines = newLines,
                contextLineIndices = ctxIndices,
                isEndOfFile = hunk.isEndOfFile,
            )
        }

        fun applyHunks(original: String, hunks: List<PatchHunk>): String {
            if (NativeWorkspaceBridge.isAvailable) {
                val nativeChunks = hunks.map { it.nativeChunk ?: toNativeChunk(it) }
                val res = NativeWorkspaceBridge.applyPatchChunks(original, "patch", nativeChunks, contextRadius = 3)
                if (res != null) {
                    if (!res.ok) {
                        throw IllegalArgumentException(res.error ?: "Failed to locate patch hunk.")
                    }
                    return res.content
                }
            }
            val hadCrlf = original.contains("\r\n")
            val srcLines = original.replace("\r\n", "\n").split("\n").toMutableList()
            var searchCursor = 0

            for (hunk in hunks) {
                val oldChunk = hunk.lines.filter { it.op == ' ' || it.op == '-' }.map { it.text }
                val newChunk = hunk.lines.filter { it.op == ' ' || it.op == '+' }.map { it.text }
                if (oldChunk.isEmpty()) {
                    val insertAt =
                        if (!hunk.contextHeader.isNullOrBlank()) {
                            val anchorIdx =
                                (searchCursor until srcLines.size).firstOrNull {
                                    srcLines[it].contains(hunk.contextHeader)
                                } ?: srcLines.size
                            (anchorIdx + 1).coerceAtMost(srcLines.size)
                        } else {
                            srcLines.size
                        }
                    srcLines.addAll(insertAt, newChunk)
                    searchCursor = insertAt + newChunk.size
                    continue
                }

                val matchIdx =
                    findChunkIndex(srcLines, oldChunk, searchCursor, hunk.isEndOfFile)
                        ?: throw IllegalArgumentException(
                            "Failed to locate patch hunk near line ${searchCursor + 1}: '${oldChunk.firstOrNull().orEmpty()}'"
                        )
                repeat(oldChunk.size) { srcLines.removeAt(matchIdx) }
                srcLines.addAll(matchIdx, newChunk)
                searchCursor = matchIdx + newChunk.size
            }

            val joined = srcLines.joinToString("\n")
            return if (hadCrlf) joined.replace("\n", "\r\n") else joined
        }

        private fun normalizeTypography(line: String): String =
            line
                .trim()
                .replace(Regex("[‘’‚‛]"), "'")
                .replace(Regex("[“”„‟]"), "\"")
                .replace(Regex("[‐‑‒–—―−]"), "-")
                .replace(Regex("[\\u00A0\\u2002-\\u200A\\u202F\\u205F\\u3000]"), " ")

        /**
         * Fuzzy hunk locator: tries EOF anchor when requested, then decreasing strictness (exact, trimEnd, trim,
         * Unicode punctuation normalization) forward from cursor before falling back to line 0.
         */
        private fun findChunkIndex(
            src: List<String>,
            needle: List<String>,
            startFrom: Int,
            eof: Boolean = false,
        ): Int? {
            if (needle.isEmpty()) return startFrom.coerceIn(0, src.size)
            val maxStart = src.size - needle.size
            if (maxStart < 0) return null
            val eofStart =
                if (eof) maxStart.coerceAtLeast(startFrom).coerceIn(0, maxStart) else startFrom.coerceIn(0, maxStart)
            val candidateStarts = listOf(eofStart, 0).distinct()
            for (from in candidateStarts) {
                for (i in from..maxStart) {
                    if (needle.indices.all { j -> src[i + j] == needle[j] }) return i
                }
                for (i in from..maxStart) {
                    if (needle.indices.all { j -> src[i + j].trimEnd() == needle[j].trimEnd() }) return i
                }
                for (i in from..maxStart) {
                    if (needle.indices.all { j -> src[i + j].trim() == needle[j].trim() }) return i
                }
                for (i in from..maxStart) {
                    if (needle.indices.all { j -> normalizeTypography(src[i + j]) == normalizeTypography(needle[j]) }) {
                        return i
                    }
                }
            }
            return null
        }
    }
}
