package dev.algospider.agent.kernel.context

import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Enforces bounded inline tool output (`MAX_LINES = 2_000`, symmetric 50/50 line-snapped head/tail, 7-day retention)
 * paired with lossless session spill storage so oversized tool outputs and errors remain inspectable on demand without
 * blowing context limits.
 */
class ToolOutputSpillService(
    private val spillDir: File,
    private val thresholdChars: Int = 40_000,
    private val headChars: Int = 18_000,
    private val tailChars: Int = 18_000,
    private val maxLines: Int = 2_000,
    private val retentionMs: Long = DEFAULT_RETENTION_MS,
) {
    data class SpillOutcome(val modelText: String, val spilledFile: File? = null)

    private val lastSweepMs = AtomicLong(0L)

    fun maybeSpill(callId: String, toolName: String, content: String): SpillOutcome {
        val totalLines = countLines(content)
        if (content.length <= thresholdChars && totalLines <= maxLines) {
            return SpillOutcome(content, null)
        }
        spillDir.mkdirs()
        maybeSweepExpired(System.currentTimeMillis())
        val safeCall = callId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "call" }
        val safeTool = toolName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "tool" }
        val target = File(spillDir, "${safeTool}_${safeCall}_${System.currentTimeMillis()}.txt")
        runCatching { target.writeText(content) }

        val snapLines = headChars >= 500 && tailChars >= 500
        val head = extractHead(content, headChars, maxLines / 2, snapLines)
        val tail = extractTail(content, tailChars, maxLines / 2, snapLines, maxEndOffset = content.length - head.length)
        val omittedChars = (content.length - head.length - tail.length).coerceAtLeast(0)
        val notice = buildString {
            append(head)
            append("\n\n[... ").append(omittedChars).append(" chars omitted (total ")
            append(content.length).append(" chars, ").append(totalLines).append(" lines). ")
            append("Full lossless output saved to `").append(target.absolutePath).append("`. ")
            append("Use `read_file(file_path=\"").append(target.absolutePath)
            append("\", start_line=..., end_line=...)` or `grep_search` to inspect remaining sections. ...]\n\n")
            append(tail)
        }
        return SpillOutcome(notice, target)
    }

    fun cleanupExpired(nowMs: Long = System.currentTimeMillis()): Int {
        if (!spillDir.isDirectory) return 0
        val cutoff = nowMs - retentionMs
        var removed = 0
        spillDir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() > 0L && file.lastModified() < cutoff) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    private fun maybeSweepExpired(nowMs: Long) {
        val prev = lastSweepMs.get()
        if (nowMs - prev >= SWEEP_INTERVAL_MS && lastSweepMs.compareAndSet(prev, nowMs)) {
            runCatching { cleanupExpired(nowMs) }
        }
    }

    private fun countLines(text: String): Int {
        if (text.isEmpty()) return 0
        var count = 1
        var idx = text.indexOf('\n')
        while (idx != -1 && idx < text.length - 1) {
            count++
            idx = text.indexOf('\n', idx + 1)
        }
        return count
    }

    private fun extractHead(text: String, charLimit: Int, lineLimit: Int, snapToLine: Boolean): String {
        val bounded = text.take(charLimit.coerceAtMost(text.length))
        if (!snapToLine || bounded.length >= text.length) return bounded
        var lines = 0
        var lastGood = -1
        for (i in bounded.indices) {
            if (bounded[i] == '\n') {
                lines++
                lastGood = i
                if (lines >= lineLimit) return bounded.substring(0, lastGood)
            }
        }
        return if (lastGood > charLimit / 2) bounded.substring(0, lastGood) else bounded
    }

    private fun extractTail(
        text: String,
        charLimit: Int,
        lineLimit: Int,
        snapToLine: Boolean,
        maxEndOffset: Int,
    ): String {
        val maxKeep = charLimit.coerceAtMost(maxEndOffset.coerceAtLeast(0))
        if (maxKeep == 0) return ""
        val raw = text.takeLast(maxKeep)
        if (!snapToLine || raw.length >= maxEndOffset) return raw
        var lines = 0
        var cutFrom = -1
        for (i in raw.indices.reversed()) {
            if (raw[i] == '\n') {
                lines++
                cutFrom = i + 1
                if (lines >= lineLimit && cutFrom < raw.length) return raw.substring(cutFrom)
            }
        }
        val firstNl = raw.indexOf('\n')
        return if (firstNl in 0 until (raw.length / 2)) raw.substring(firstNl + 1) else raw
    }

    private companion object {
        const val DEFAULT_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
        const val SWEEP_INTERVAL_MS = 60L * 60 * 1000
    }
}
