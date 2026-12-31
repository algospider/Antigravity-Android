package dev.algospider.agent.kernel.fs

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Safe file mutation utilities and line-ending alignment:
 * 1. Serializes mutations per canonical file path via sorted mutex acquisition.
 * 2. Validates strict UTF-8 on existing files so non-UTF-8 files cannot be silently corrupted into U+FFFD.
 * 3. Preserves UTF-8 BOM across full or partial writes and stages writes atomically via a temp sibling file.
 * 4. Aligns line endings inside edited regions via LCS (`preserveRegionEndings`) for mixed CRLF/LF files.
 */
object FileMutationSupport {
    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val fileLocks = ConcurrentHashMap<String, Mutex>()

    data class EditableText(val text: String, val hasBom: Boolean)

    suspend fun <T> withFileLocks(files: List<File>, block: suspend () -> T): T {
        val keys = files.map { canonicalKey(it) }.distinct().sorted()
        return acquireAndRun(keys, 0, block)
    }

    private suspend fun <T> acquireAndRun(keys: List<String>, index: Int, block: suspend () -> T): T {
        if (index >= keys.size) return block()
        val mutex = fileLocks.computeIfAbsent(keys[index]) { Mutex() }
        return mutex.withLock { acquireAndRun(keys, index + 1, block) }
    }

    fun readEditableText(file: File): Result<EditableText> {
        return runCatching {
            val bytes = file.readBytes()
            val hasBom =
                bytes.size >= 3 && bytes[0] == UTF8_BOM[0] && bytes[1] == UTF8_BOM[1] && bytes[2] == UTF8_BOM[2]
            val payload = if (hasBom) bytes.copyOfRange(3, bytes.size) else bytes
            val decoder =
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded =
                try {
                    decoder.decode(ByteBuffer.wrap(payload)).toString()
                } catch (_: CharacterCodingException) {
                    throw IllegalStateException(
                        "File '${file.name}' is not valid UTF-8. It was left unchanged because rewriting it as text would corrupt invalid bytes to U+FFFD."
                    )
                }
            EditableText(text = decoded, hasBom = hasBom)
        }
    }

    fun writeAtomicTextPreservingBom(file: File, content: String, knownExistingBom: Boolean? = null) {
        val cleanText = content.removePrefix("\uFEFF")
        val contentHasBom = content.startsWith("\uFEFF")
        val existingBom =
            knownExistingBom
                ?: if (file.exists() && file.isFile) {
                    runCatching {
                            file.inputStream().use { ins ->
                                val buf = ByteArray(3)
                                val read = ins.read(buf)
                                read == 3 && buf[0] == UTF8_BOM[0] && buf[1] == UTF8_BOM[1] && buf[2] == UTF8_BOM[2]
                            }
                        }
                        .getOrDefault(false)
                } else {
                    false
                }
        val useBom = existingBom || contentHasBom
        val outBytes =
            if (useBom) {
                UTF8_BOM + cleanText.toByteArray(Charsets.UTF_8)
            } else {
                cleanText.toByteArray(Charsets.UTF_8)
            }

        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()

        val temp = File(parent ?: File("."), ".${file.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            temp.writeBytes(outBytes)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                if (!temp.renameTo(file)) {
                    file.writeBytes(outBytes)
                    temp.delete()
                }
            }
        } finally {
            if (temp.exists() && temp.absolutePath != file.absolutePath) {
                runCatching { temp.delete() }
            }
        }
    }

    /** Preserves untouched line endings inside mixed LF/CRLF regions using LCS line alignment. */
    fun preserveRegionEndings(region: String, replacement: String, fallbackEnding: String): String {
        if (!replacement.contains('\n')) return replacement
        if (!region.contains('\n')) {
            return if (fallbackEnding == "\n") replacement else replacement.replace("\n", fallbackEnding)
        }
        val hasCrLf = region.contains("\r\n")
        if (fallbackEnding == "\n" && !hasCrLf) return replacement
        if (fallbackEnding == "\r\n" && !hasBareLf(region)) return replacement.replace("\n", "\r\n")

        val beforeLines = region.split(Regex("""\r?\n"""))
        val endings = Regex("""\r?\n""").findAll(region).map { it.value }.toList()
        val afterLines = replacement.split('\n')
        val matchedSource = alignLines(beforeLines.map { it.trimEnd() }, afterLines.map { it.trimEnd() })
        return buildString {
            afterLines.forEachIndexed { idx, line ->
                append(line)
                if (idx < afterLines.lastIndex) {
                    val srcIdx = matchedSource[idx]
                    val ending = if (srcIdx != null) endings.getOrElse(srcIdx) { fallbackEnding } else fallbackEnding
                    append(ending)
                }
            }
        }
    }

    private fun hasBareLf(text: String): Boolean {
        var idx = text.indexOf('\n')
        while (idx != -1) {
            if (idx == 0 || text[idx - 1] != '\r') return true
            idx = text.indexOf('\n', idx + 1)
        }
        return false
    }

    private fun alignLines(before: List<String>, after: List<String>): Array<Int?> {
        val n = before.size
        val m = after.size
        val table = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                table[i][j] =
                    if (before[i] == after[j]) table[i + 1][j + 1] + 1 else maxOf(table[i + 1][j], table[i][j + 1])
            }
        }

        val result = arrayOfNulls<Int>(m)
        val gapBefore = mutableListOf<Int>()
        val gapAfter = mutableListOf<Int>()

        fun flushGap() {
            gapAfter.forEachIndexed { idx, afterIndex -> if (idx < gapBefore.size) result[afterIndex] = gapBefore[idx] }
            gapBefore.clear()
            gapAfter.clear()
        }

        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                before[i] == after[j] -> {
                    flushGap()
                    result[j++] = i++
                }
                table[i + 1][j] >= table[i][j + 1] -> gapBefore.add(i++)
                else -> gapAfter.add(j++)
            }
        }
        while (i < n) gapBefore.add(i++)
        while (j < m) gapAfter.add(j++)
        flushGap()
        return result
    }

    private fun canonicalKey(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}
