package dev.algospider.agent.kernel.fs

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Version snapshot of an observed file on disk, ported from `deepseek-harness` `fs-observation-policy`. */
data class FileVersion(val lengthBytes: Long, val lastModifiedMs: Long, val sha256: String)

sealed interface FileObservation {
    data class Present(val version: FileVersion) : FileObservation

    data object Absent : FileObservation
}

/**
 * Per-session filesystem observation tracker ensuring:
 * 1. Existing files are read before `replace` / `apply_patch` / overwriting `write_file`.
 * 2. External edits on disk after the agent's last read/write are detected before clobbering.
 */
class FileObservationTracker {
    private val observed = ConcurrentHashMap<String, FileObservation>()

    fun recordObserved(file: File): FileObservation {
        val key = canonicalKey(file)
        val obs =
            if (file.exists() && file.isFile) {
                FileObservation.Present(computeVersion(file))
            } else {
                FileObservation.Absent
            }
        observed[key] = obs
        return obs
    }

    fun getObserved(file: File): FileObservation? = observed[canonicalKey(file)]

    fun verifyCanEdit(file: File, allowUnseenIfEmpty: Boolean = false): String? {
        if (!file.exists() || !file.isFile) {
            return "File not found: ${file.name}"
        }
        val key = canonicalKey(file)
        val prior = observed[key]
        if (prior == null) {
            if (allowUnseenIfEmpty && file.length() == 0L) return null
            return "Refused edit on '${file.name}': read the file with `read_file` first before modifying it."
        }
        if (prior is FileObservation.Absent) {
            return "Refused edit on '${file.name}': file did not exist when last checked; re-read before editing."
        }
        val expected = (prior as FileObservation.Present).version
        val current = computeVersion(file)
        if (expected.sha256 != current.sha256) {
            return "Stale file conflict on '${file.name}': file changed on disk since last read/write. Re-read with `read_file` first."
        }
        return null
    }

    fun verifyCanWrite(file: File, skipUnseenCheck: Boolean = false): String? {
        if (!file.exists()) return null
        if (!file.isFile) return "Cannot write over directory: ${file.name}"
        val key = canonicalKey(file)
        val prior = observed[key]
        if (prior == null) {
            if (skipUnseenCheck || file.length() == 0L) return null
            return "Refused overwriting existing file '${file.name}': read it first with `read_file` (or use `replace` / `apply_patch`)."
        }
        if (prior is FileObservation.Absent && file.length() > 0L) {
            return "Conflict on '${file.name}': file was created externally after earlier check; read it first."
        }
        if (prior is FileObservation.Present) {
            val current = computeVersion(file)
            if (prior.version.sha256 != current.sha256) {
                return "Stale file conflict on '${file.name}': file changed on disk since last read/write. Re-read before overwriting."
            }
        }
        return null
    }

    fun refreshObservedFiles() {
        for (key in observed.keys.toList()) {
            val file = File(key)
            observed[key] =
                if (file.exists() && file.isFile) {
                    FileObservation.Present(computeVersion(file))
                } else {
                    FileObservation.Absent
                }
        }
    }

    fun forkSnapshot(): FileObservationTracker {
        val copy = FileObservationTracker()
        copy.observed.putAll(observed)
        return copy
    }

    fun clear() {
        observed.clear()
    }

    private fun canonicalKey(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun computeVersion(file: File): FileVersion {
        val bytes = runCatching { file.readBytes() }.getOrDefault(ByteArray(0))
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return FileVersion(lengthBytes = file.length(), lastModifiedMs = file.lastModified(), sha256 = digest)
    }
}
