package dev.antigravity.mobile.kernel.context

import java.io.File

/**
 * Port of `deepseek-harness` `packages/spill`: persists oversized tool outputs losslessly into session scratch storage
 * and returns a bounded head+tail excerpt citing the spill file path so the agent can slice or grep on demand.
 */
class ToolOutputSpillService(
    private val spillDir: File,
    private val thresholdChars: Int = 22_000,
    private val headChars: Int = 10_000,
    private val tailChars: Int = 4_000,
) {
    data class SpillOutcome(val modelText: String, val spilledFile: File? = null)

    fun maybeSpill(callId: String, toolName: String, content: String): SpillOutcome {
        if (content.length <= thresholdChars) {
            return SpillOutcome(content, null)
        }
        spillDir.mkdirs()
        val safeCall = callId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "call" }
        val safeTool = toolName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "tool" }
        val target = File(spillDir, "${safeTool}_${safeCall}_${System.currentTimeMillis()}.txt")
        runCatching { target.writeText(content) }
        val totalLines = content.count { it == '\n' } + 1
        val head = content.take(headChars)
        val tail = content.takeLast(tailChars)
        val omitted = (content.length - head.length - tail.length).coerceAtLeast(0)
        val notice = buildString {
            append(head)
            append("\n\n[... ").append(omitted).append(" chars omitted (total ")
            append(content.length).append(" chars, ").append(totalLines).append(" lines). ")
            append("Full lossless output saved to `").append(target.absolutePath).append("`. ")
            append("Use `read_file(file_path=\"").append(target.absolutePath)
            append("\", start_line=..., end_line=...)` or `grep_search` to inspect remaining sections. ...]\n\n")
            append(tail)
        }
        return SpillOutcome(notice, target)
    }
}
