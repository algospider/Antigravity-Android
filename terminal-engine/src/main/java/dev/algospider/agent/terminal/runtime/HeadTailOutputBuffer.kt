package dev.algospider.agent.terminal.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Bounded 50/50 head+tail UTF-8 byte buffer. Keeps fixed memory bounds even when a rogue command floods
 * stdout/stderr.
 */
class HeadTailOutputBuffer(private val maxBytes: Int = DEFAULT_MAX_BYTES) {

    init {
        require(maxBytes >= 64) { "maxBytes must be >= 64" }
    }

    private val headBudget = maxBytes / 2
    private val tailBudget = (maxBytes - headBudget).coerceAtLeast(1)
    private val head = ByteArray(headBudget)
    private val tail = ByteArray(tailBudget)
    private var headLen = 0
    private var tailStart = 0
    private var tailLen = 0
    private var totalWritten = 0L

    val totalBytes: Long
        @Synchronized get() = totalWritten

    val omittedBytes: Long
        @Synchronized get() = (totalWritten - headLen - tailLen).coerceAtLeast(0L)

    @Synchronized
    fun appendLine(line: String) {
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        append(bytes, 0, bytes.size)
    }

    @Synchronized
    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (length <= 0) return
        var pos = offset
        var remaining = length
        totalWritten += remaining

        if (headLen < headBudget) {
            val takeHead = minOf(remaining, headBudget - headLen)
            System.arraycopy(bytes, pos, head, headLen, takeHead)
            headLen += takeHead
            pos += takeHead
            remaining -= takeHead
        }
        if (remaining <= 0) return

        if (remaining >= tailBudget) {
            System.arraycopy(bytes, pos + (remaining - tailBudget), tail, 0, tailBudget)
            tailStart = 0
            tailLen = tailBudget
            return
        }

        val firstWrite = minOf(remaining, tailBudget - ((tailStart + tailLen) % tailBudget))
        val writeIdx = (tailStart + tailLen) % tailBudget
        System.arraycopy(bytes, pos, tail, writeIdx, firstWrite)
        val wrapped = remaining - firstWrite
        if (wrapped > 0) {
            System.arraycopy(bytes, pos + firstWrite, tail, 0, wrapped)
        }
        val overflow = (tailLen + remaining) - tailBudget
        if (overflow > 0) {
            tailStart = (tailStart + overflow) % tailBudget
            tailLen = tailBudget
        } else {
            tailLen += remaining
        }
    }

    @Synchronized
    fun toFormattedText(maxLines: Int = DEFAULT_MAX_LINES, savedCapturePath: String? = null): String {
        val headText = decodeHeadSafe()
        val tailText = decodeTailSafe()
        val omitted = omittedBytes
        val combined =
            if (omitted > 0L) {
                val snappedHead = snapEndToNewline(headText)
                val snappedTail = snapStartToNewline(tailText)
                val marker =
                    if (savedCapturePath != null) {
                        "\n[... $omitted bytes omitted; full output saved to $savedCapturePath ...]\n"
                    } else {
                        "\n[... $omitted bytes omitted ...]\n"
                    }
                snappedHead + marker + snappedTail
            } else {
                headText + tailText
            }
        val clean = TerminalTelemetry.stripAnsi(combined).trimEnd()
        return enforceLineLimit(clean, maxLines, savedCapturePath)
    }

    private fun decodeHeadSafe(): String {
        if (headLen == 0) return ""
        val validEnd = trimIncompleteUtf8Suffix(head, headLen)
        return String(head, 0, validEnd, StandardCharsets.UTF_8)
    }

    private fun decodeTailSafe(): String {
        if (tailLen == 0) return ""
        val ordered = ByteArray(tailLen)
        val firstPart = minOf(tailLen, tailBudget - tailStart)
        System.arraycopy(tail, tailStart, ordered, 0, firstPart)
        if (firstPart < tailLen) {
            System.arraycopy(tail, 0, ordered, firstPart, tailLen - firstPart)
        }
        val validStart = skipLeadingUtf8Continuations(ordered, ordered.size)
        return String(ordered, validStart, ordered.size - validStart, StandardCharsets.UTF_8)
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 512 * 1024
        const val DEFAULT_MAX_LINES = 2_000
        const val DEFAULT_DISK_CAPTURE_LIMIT_BYTES = 8L * 1024 * 1024
        private const val CAPTURE_RETENTION_MS = 7L * 24 * 3600 * 1000

        /**
         * Streams [stream] into a bounded [HeadTailOutputBuffer] while optionally spilling raw bytes to [captureFile].
         */
        fun drainStreamBounded(
            stream: InputStream,
            captureFile: File? = null,
            maxMemoryBytes: Int = DEFAULT_MAX_BYTES,
            maxDiskBytes: Long = DEFAULT_DISK_CAPTURE_LIMIT_BYTES,
            onCleanLineBatch: ((String) -> Unit)? = null,
        ): HeadTailOutputBuffer {
            val buffer = HeadTailOutputBuffer(maxMemoryBytes)
            val diskOut =
                captureFile?.let { f ->
                    runCatching {
                            f.parentFile?.mkdirs()
                            FileOutputStream(f)
                        }
                        .getOrNull()
                }
            var diskWritten = 0L
            val chunk = ByteArray(8192)
            val pendingLine = ByteArrayOutputStream()
            try {
                while (true) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    buffer.append(chunk, 0, read)
                    if (diskOut != null && diskWritten < maxDiskBytes) {
                        val toDisk = minOf(read.toLong(), maxDiskBytes - diskWritten).toInt()
                        if (toDisk > 0) {
                            runCatching { diskOut.write(chunk, 0, toDisk) }
                            diskWritten += toDisk
                        }
                    }
                    if (onCleanLineBatch != null) {
                        for (i in 0 until read) {
                            val b = chunk[i].toInt() and 0xFF
                            if (b == '\n'.code) {
                                val line =
                                    TerminalTelemetry.stripAnsi(
                                        String(pendingLine.toByteArray(), StandardCharsets.UTF_8)
                                    )
                                pendingLine.reset()
                                if (line.isNotEmpty()) onCleanLineBatch(line)
                            } else if (pendingLine.size() < 16 * 1024) {
                                pendingLine.write(b)
                            }
                        }
                    }
                }
                if (onCleanLineBatch != null && pendingLine.size() > 0) {
                    val tailLine =
                        TerminalTelemetry.stripAnsi(String(pendingLine.toByteArray(), StandardCharsets.UTF_8))
                    if (tailLine.isNotEmpty()) onCleanLineBatch(tailLine)
                }
            } finally {
                runCatching { diskOut?.close() }
            }
            return buffer
        }

        /** Reads [file] bounded in O(maxBytes) memory using head+tail seeks via [RandomAccessFile]. */
        fun readFileBounded(file: File, maxBytes: Int = DEFAULT_MAX_BYTES, maxLines: Int = DEFAULT_MAX_LINES): String {
            if (!file.isFile) return ""
            val length = file.length()
            if (length <= 0L) return ""
            if (length <= maxBytes.toLong()) {
                val raw = runCatching { file.readBytes() }.getOrDefault(ByteArray(0))
                return TerminalTelemetry.stripAnsi(String(raw, StandardCharsets.UTF_8)).trimEnd()
            }
            val headSize = maxBytes / 2
            val tailSize = maxBytes - headSize
            val headBytes = ByteArray(headSize)
            val tailBytes = ByteArray(tailSize)
            RandomAccessFile(file, "r").use { raf ->
                val hRead = raf.read(headBytes)
                val seekPos = (length - tailSize).coerceAtLeast(headSize.toLong())
                raf.seek(seekPos)
                val tRead = raf.read(tailBytes)
                val headStr =
                    if (hRead > 0)
                        String(headBytes, 0, trimIncompleteUtf8Suffix(headBytes, hRead), StandardCharsets.UTF_8)
                    else ""
                val tailStartOffset = if (tRead > 0) skipLeadingUtf8Continuations(tailBytes, tRead) else 0
                val tailStr =
                    if (tRead > tailStartOffset) {
                        String(tailBytes, tailStartOffset, tRead - tailStartOffset, StandardCharsets.UTF_8)
                    } else {
                        ""
                    }
                val omitted = (length - hRead.coerceAtLeast(0) - tRead.coerceAtLeast(0)).coerceAtLeast(0L)
                val body =
                    if (omitted > 0L) {
                        "${snapEndToNewline(headStr)}\n[... $omitted bytes omitted ...]\n${snapStartToNewline(tailStr)}"
                    } else {
                        headStr + tailStr
                    }
                return enforceLineLimit(TerminalTelemetry.stripAnsi(body).trimEnd(), maxLines, file.absolutePath)
            }
        }

        fun cleanupOldCaptures(captureDir: File, maxAgeMs: Long = CAPTURE_RETENTION_MS) {
            if (!captureDir.isDirectory) return
            val cutoff = System.currentTimeMillis() - maxAgeMs
            captureDir.listFiles()?.forEach { child ->
                if (child.isFile && child.lastModified() < cutoff) {
                    runCatching { child.delete() }
                }
            }
        }

        private fun snapEndToNewline(text: String): String {
            if (text.isEmpty()) return ""
            val idx = text.lastIndexOf('\n')
            return if (idx > text.length / 2) text.substring(0, idx) else text
        }

        private fun snapStartToNewline(text: String): String {
            if (text.isEmpty()) return ""
            val idx = text.indexOf('\n')
            return if (idx in 0 until (text.length / 2)) text.substring(idx + 1) else text
        }

        private fun enforceLineLimit(text: String, maxLines: Int, savedCapturePath: String?): String {
            if (maxLines <= 1 || text.isEmpty()) return text
            val lines = text.lines()
            if (lines.size <= maxLines) return text
            val headCount = maxLines / 2
            val tailCount = maxLines - headCount
            val omittedLines = lines.size - headCount - tailCount
            val suffix = if (savedCapturePath != null) "; full output saved to $savedCapturePath" else ""
            return buildString {
                lines.take(headCount).forEach { appendLine(it) }
                appendLine("[... $omittedLines lines omitted$suffix ...]")
                append(lines.takeLast(tailCount).joinToString("\n"))
            }
        }

        private fun trimIncompleteUtf8Suffix(bytes: ByteArray, len: Int): Int {
            if (len <= 0) return 0
            var idx = len - 1
            var contCount = 0
            while (idx >= 0 && contCount < 3 && (bytes[idx].toInt() and 0xC0) == 0x80) {
                idx--
                contCount++
            }
            if (idx < 0) return len
            val lead = bytes[idx].toInt() and 0xFF
            val expectedLen =
                when {
                    lead < 0x80 -> 1
                    (lead and 0xE0) == 0xC0 -> 2
                    (lead and 0xF0) == 0xE0 -> 3
                    (lead and 0xF8) == 0xF0 -> 4
                    else -> 1
                }
            val actualLen = len - idx
            return if (actualLen < expectedLen) idx else len
        }

        private fun skipLeadingUtf8Continuations(bytes: ByteArray, len: Int): Int {
            var i = 0
            while (i < len && i < 3 && (bytes[i].toInt() and 0xC0) == 0x80) {
                i++
            }
            return i
        }
    }
}
