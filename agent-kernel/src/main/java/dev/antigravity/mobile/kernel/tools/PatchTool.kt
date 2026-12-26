package dev.antigravity.mobile.kernel.tools

import dev.antigravity.mobile.kernel.confirmation.ConfirmationUiDetails
import dev.antigravity.mobile.kernel.policy.ApprovalMode
import dev.antigravity.mobile.kernel.policy.PolicyEvaluationRequest
import dev.antigravity.mobile.kernel.policy.ToolKind
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.boolVal
import dev.antigravity.mobile.kernel.tools.ToolRegistry.Companion.str
import dev.antigravity.mobile.llm.models.InputSchema
import dev.antigravity.mobile.workspace.PathSafety
import dev.antigravity.mobile.workspace.WorkspaceFiles
import java.io.File
import kotlinx.serialization.json.JsonObject

/**
 * Port of `opencode` `apply_patch` (`packages/core/src/tool/plugin/patch.ts`): applies structured multi-file `*** Begin
 * Patch` ... `*** End Patch` hunks atomically with safety, observation-freshness, and omission checks.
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

    data class PatchHunk(val contextHeader: String?, val lines: List<HunkLine>)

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
                val stagedWrites =
                    mutableListOf<Triple<File, File?, String?>>() // (source/target, moveDest, newTextOrNullDelete)
                val diffs = mutableListOf<String>()
                var totalAdded = 0
                var totalRemoved = 0
                val summaryLines = mutableListOf<String>()

                for (op in ops) {
                    val file =
                        resolveSafe(root, context.plansDir, op.path)
                            ?: return ToolExecutionResult("Path outside allowed workspace: ${op.path}", isError = true)
                    val isPlansFile =
                        runCatching { file.canonicalPath.startsWith(context.plansDir.canonicalPath) }
                            .getOrDefault(false)

                    when (op) {
                        is PatchOp.Add -> {
                            val placeholders = OmissionPlaceholderDetector.detect(op.content)
                            if (placeholders.isNotEmpty()) {
                                return ToolExecutionResult(
                                    "Refused apply_patch Add '${op.path}': detected omission placeholder (${placeholders.first()}).",
                                    isError = true,
                                )
                            }
                            if (!isPlansFile) {
                                context.fileObservationTracker.verifyCanWrite(file)?.let { err ->
                                    return ToolExecutionResult(err, isError = true)
                                }
                            }
                            val before = if (file.exists() && file.isFile) file.readText() else ""
                            val (diff, add, rem) = WorkspaceFiles.computeUnifiedDiff(op.path, before, op.content)
                            totalAdded += add
                            totalRemoved += rem
                            diffs.add(diff)
                            stagedWrites.add(Triple(file, null, op.content))
                            summaryLines.add("A ${op.path} (+$add/-$rem)")
                        }

                        is PatchOp.Delete -> {
                            if (!file.exists() || !file.isFile) {
                                return ToolExecutionResult(
                                    "Cannot delete '${op.path}': file does not exist.",
                                    isError = true,
                                )
                            }
                            if (!isPlansFile) {
                                context.fileObservationTracker.verifyCanEdit(file)?.let { err ->
                                    return ToolExecutionResult(err, isError = true)
                                }
                            }
                            val before = file.readText()
                            val (diff, add, rem) = WorkspaceFiles.computeUnifiedDiff(op.path, before, "")
                            totalAdded += add
                            totalRemoved += rem
                            diffs.add(diff)
                            stagedWrites.add(Triple(file, null, null))
                            summaryLines.add("D ${op.path} (-$rem)")
                        }

                        is PatchOp.Update -> {
                            if (!file.exists() || !file.isFile) {
                                return ToolExecutionResult(
                                    "Cannot update '${op.path}': file does not exist.",
                                    isError = true,
                                )
                            }
                            if (!isPlansFile) {
                                context.fileObservationTracker.verifyCanEdit(file)?.let { err ->
                                    return ToolExecutionResult(err, isError = true)
                                }
                            }
                            val moveDest =
                                op.moveTo?.let { destRel ->
                                    resolveSafe(root, context.plansDir, destRel)
                                        ?: return ToolExecutionResult(
                                            "Move target outside workspace: $destRel",
                                            isError = true,
                                        )
                                }
                            val before = file.readText()
                            val after =
                                runCatching { applyHunks(before, op.hunks) }
                                    .getOrElse {
                                        return ToolExecutionResult(
                                            "Failed updating '${op.path}': ${it.message}",
                                            isError = true,
                                        )
                                    }
                            val placeholders = OmissionPlaceholderDetector.detect(after)
                            if (placeholders.isNotEmpty()) {
                                return ToolExecutionResult(
                                    "Refused apply_patch Update '${op.path}': detected omission placeholder (${placeholders.first()}).",
                                    isError = true,
                                )
                            }
                            val (diff, add, rem) =
                                WorkspaceFiles.computeUnifiedDiff(op.moveTo ?: op.path, before, after)
                            totalAdded += add
                            totalRemoved += rem
                            diffs.add(diff)
                            stagedWrites.add(Triple(file, moveDest, after))
                            summaryLines.add(
                                if (op.moveTo != null) "R ${op.path} -> ${op.moveTo} (+$add/-$rem)"
                                else "M ${op.path} (+$add/-$rem)"
                            )
                        }
                    }
                }

                // All hunks validated cleanly; commit writes atomically and update observation records.
                val touchedFiles = mutableListOf<String>()
                for ((src, moveDest, contentOrDelete) in stagedWrites) {
                    if (contentOrDelete == null) {
                        src.delete()
                        context.fileObservationTracker.recordObserved(src)
                        touchedFiles.add(src.absolutePath)
                    } else {
                        val dest = moveDest ?: src
                        dest.parentFile?.mkdirs()
                        dest.writeText(contentOrDelete)
                        if (moveDest != null && moveDest.canonicalPath != src.canonicalPath) {
                            src.delete()
                            context.fileObservationTracker.recordObserved(src)
                        }
                        context.fileObservationTracker.recordObserved(dest)
                        touchedFiles.add(dest.absolutePath)
                    }
                }

                val combinedDiff = diffs.filter { it.isNotBlank() }.joinToString("\n\n")
                val report = buildString {
                    append("Applied patch (+$totalAdded/-$totalRemoved lines across ${ops.size} file(s)):\n")
                    summaryLines.forEach { append("- ").append(it).append('\n') }
                    if (combinedDiff.isNotBlank()) {
                        append("\n```diff\n").append(combinedDiff.take(8_000)).append("\n```")
                    }
                }
                return ToolExecutionResult(
                    llmContent = report.trim(),
                    displayMarkdown = combinedDiff,
                    modifiedFiles = touchedFiles,
                )
            }
        }
    }

    private fun resolveSafe(root: File, plansDir: File, rawPath: String): File? {
        val f = File(rawPath)
        if (f.isAbsolute && f.canonicalPath.startsWith(plansDir.canonicalPath)) return f
        return PathSafety.resolveSafePath(root, rawPath, listOf(plansDir))
    }

    companion object {
        fun parsePatch(raw: String): List<PatchOp> {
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

        fun applyHunks(original: String, hunks: List<PatchHunk>): String {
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
                    findChunkIndex(srcLines, oldChunk, searchCursor)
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

        private fun findChunkIndex(src: List<String>, needle: List<String>, startFrom: Int): Int? {
            if (needle.isEmpty()) return startFrom.coerceIn(0, src.size)
            val maxStart = src.size - needle.size
            if (maxStart < 0) return null
            // 1. Exact forward scan, then fallback from 0, then trimmed whitespace match
            for (pass in 0..2) {
                val from = if (pass == 0) startFrom.coerceIn(0, maxStart) else 0
                for (i in from..maxStart) {
                    val ok =
                        needle.indices.all { j ->
                            if (pass <= 1) src[i + j] == needle[j] else src[i + j].trimEnd() == needle[j].trimEnd()
                        }
                    if (ok) return i
                }
            }
            return null
        }
    }
}
