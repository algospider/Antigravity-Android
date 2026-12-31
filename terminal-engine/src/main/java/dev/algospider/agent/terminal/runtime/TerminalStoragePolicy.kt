package dev.algospider.agent.terminal.runtime

import android.annotation.SuppressLint
import java.io.File

data class ProotBindMapping(val hostPath: String, val guestPath: String)

enum class TerminalDiagnosticKind {
    PHANTOM_PROCESS_KILLED,
    STORAGE_PERMISSION_DENIED,
    RESTRICTED_ANDROID_DATA,
    FUSE_NOEXEC,
    FUSE_POSIX_UNSUPPORTED,
    CACHE_EVICTION_OR_SIGBUS,
}

data class TerminalFailureDiagnosis(
    val kind: TerminalDiagnosticKind,
    val title: String,
    val detail: String,
    val actionHint: String,
    val exitCode: Int? = null,
    val workDirPath: String? = null,
)

/**
 * Pure POSIX/PRoot storage mount resolution, FUSE capability detection, DNS sanitation, and actionable terminal failure
 * diagnostics for Android 10-17.
 */
@SuppressLint("SdCardPath")
object TerminalStoragePolicy {

    private val IPV4_REGEX = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
    private val IPV6_REGEX = Regex("^[0-9a-fA-F:]+(%[A-Za-z0-9_.-]+)?$")

    fun isRestrictedAndroidDataPath(path: String): Boolean {
        val norm = normalizePath(path).lowercase()
        return norm.endsWith("/android/data") ||
            norm.contains("/android/data/") ||
            norm.endsWith("/android/obb") ||
            norm.contains("/android/obb/") ||
            norm.endsWith("/android/sandbox") ||
            norm.contains("/android/sandbox/")
    }

    fun isSharedFusePath(path: String, privateRootPath: String? = null): Boolean {
        val norm = normalizePath(path)
        val normPrivate = privateRootPath?.takeIf { it.isNotBlank() }?.let(::normalizePath)
        if (normPrivate != null && (norm == normPrivate || norm.startsWith("$normPrivate/"))) {
            return false
        }
        if (norm.startsWith("/data/user/") || norm.startsWith("/data/user_de/") || norm.startsWith("/data/data/")) {
            return false
        }
        val lower = norm.lowercase()
        return lower == "/sdcard" ||
            lower.startsWith("/sdcard/") ||
            lower == "/mnt/sdcard" ||
            lower.startsWith("/mnt/sdcard/") ||
            lower == "/storage/self/primary" ||
            lower.startsWith("/storage/self/primary/") ||
            Regex("^/storage/emulated/\\d+(/.*)?$").matches(lower) ||
            lower.startsWith("/storage/") ||
            lower.startsWith("/mnt/media_rw/")
    }

    /** Parses `/proc/mounts` lines and reports whether the filesystem mount backing [path] includes `noexec`. */
    fun isMountNoexec(path: String, procMountsText: String): Boolean {
        val normPath = normalizePath(path)
        var bestMountPoint = ""
        var bestOptions = ""
        procMountsText.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size < 4) return@forEach
            val mountPoint = normalizePath(parts[1])
            val matches =
                mountPoint == "/" || normPath == mountPoint || normPath.startsWith(mountPoint.trimEnd('/') + "/")
            if (matches && mountPoint.length >= bestMountPoint.length) {
                bestMountPoint = mountPoint
                bestOptions = parts[3]
            }
        }
        if (bestOptions.isEmpty()) return false
        return bestOptions.split(',').any { it.trim() == "noexec" }
    }

    /**
     * Builds PRoot storage bind mappings following the `proot-distro` pattern: resolves primary storage
     * (`/storage/emulated/0`) and maps it explicitly onto `/sdcard`, `/mnt/sdcard`, `/storage/emulated/0`,
     * `/storage/self/primary`, `/android`, and `/home/Android` so broken `/sdcard` symlinks inside PRoot never dangle,
     * plus readable removable volumes.
     */
    fun resolveStorageBindMappings(
        primaryExternalPath: String?,
        extraVolumePaths: List<String> = emptyList(),
        storageAllowed: Boolean,
        canReadHostPath: (String) -> Boolean = { candidate -> File(candidate).let { it.exists() && it.canRead() } },
    ): List<ProotBindMapping> {
        if (!storageAllowed || primaryExternalPath.isNullOrBlank()) return emptyList()
        val primaryReal = normalizePath(primaryExternalPath)
        val out = mutableListOf<ProotBindMapping>()
        val seenGuests = HashSet<String>()

        fun addUnique(host: String, guest: String) {
            if (seenGuests.add(guest)) {
                out.add(ProotBindMapping(hostPath = host, guestPath = guest))
            }
        }

        if (canReadHostPath(primaryReal)) {
            addUnique(primaryReal, "/sdcard")
            addUnique(primaryReal, "/mnt/sdcard")
            addUnique(primaryReal, primaryReal)
            if (primaryReal != "/storage/self/primary") {
                addUnique(primaryReal, "/storage/self/primary")
            }
            addUnique(primaryReal, "/android")
            addUnique(primaryReal, "/home/Android")
        }

        extraVolumePaths.forEach { raw ->
            val extra = normalizePath(raw)
            if (
                extra.isNotEmpty() &&
                    extra != primaryReal &&
                    extra != "/storage/emulated" &&
                    extra != "/storage/self" &&
                    !extra.startsWith("$primaryReal/") &&
                    canReadHostPath(extra)
            ) {
                addUnique(extra, extra)
            }
        }

        return out
    }

    fun sanitizeGuestDnsServers(rawServers: List<String>): List<String> {
        val valid =
            rawServers
                .map { it.trim() }
                .filter { addr ->
                    addr.isNotEmpty() &&
                        !addr.startsWith("127.") &&
                        addr != "::1" &&
                        (IPV4_REGEX.matches(addr) || (addr.contains(':') && IPV6_REGEX.matches(addr)))
                }
                .distinct()
                .take(4)
        return valid.ifEmpty { listOf("8.8.8.8", "1.1.1.1") }
    }

    fun formatResolvConf(dnsServers: List<String>): String {
        val cleaned = sanitizeGuestDnsServers(dnsServers)
        return cleaned.joinToString("\n", postfix = "\n") { "nameserver $it" }
    }

    /** Classifies common Android terminal & storage failures into structured user-actionable diagnostics. */
    fun diagnoseFailure(
        outputText: String,
        errorText: String,
        workDirPath: String?,
        hasFullStorage: Boolean,
        exitCode: Int,
        timedOut: Boolean = false,
        privateRootPath: String? = null,
    ): TerminalFailureDiagnosis? {
        val combined = "$outputText\n$errorText"
        val lower = combined.lowercase()

        if (
            !timedOut &&
                (exitCode == 137 ||
                    exitCode == -9 ||
                    lower.contains("signal 9") ||
                    lower.contains("process completed (signal 9)"))
        ) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.PHANTOM_PROCESS_KILLED,
                title = "Process killed by Android (Signal 9 / exit $exitCode)",
                detail =
                    "Android's Phantom Process Killer terminates apps exceeding 32 child processes across the device, or the system reclaimed high memory.",
                actionHint =
                    "Open Android Developer Options -> Disable child process restrictions, or keep workspace builds single-step.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        if (
            lower.contains("sigbus") ||
                lower.contains("bus error") ||
                (lower.contains("proot") && lower.contains("no such file") && lower.contains("cache"))
        ) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.CACHE_EVICTION_OR_SIGBUS,
                title = "Runtime temp storage interrupted",
                detail = "A child process hit SIGBUS or lost temporary PRoot state.",
                actionHint =
                    "Restart the shell session; Botix now keeps PRoot temp/shm files in persistent app storage.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        val workIsRestricted = !workDirPath.isNullOrBlank() && isRestrictedAndroidDataPath(workDirPath)
        if (workIsRestricted) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.RESTRICTED_ANDROID_DATA,
                title = "Android/data and Android/obb are blocked",
                detail =
                    "Android Scoped Storage blocks direct filesystem access inside $workDirPath even when All Files Access is granted.",
                actionHint = "Move or import the project via the native picker into App-Private POSIX storage.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        val workIsShared = !workDirPath.isNullOrBlank() && isSharedFusePath(workDirPath, privateRootPath)
        val hasPermDenied =
            lower.contains("permission denied") ||
                lower.contains("eacces") ||
                lower.contains("operation not permitted") ||
                lower.contains("eperm")

        if (
            !hasFullStorage &&
                (workIsShared || (hasPermDenied && (lower.contains("/sdcard") || lower.contains("/storage/"))))
        ) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.STORAGE_PERMISSION_DENIED,
                title = "All Files Access required for shared storage",
                detail =
                    "Android blocks terminal read/write under ${workDirPath ?: "/sdcard"} until All Files Access (MANAGE_EXTERNAL_STORAGE) is granted.",
                actionHint = "Grant All Files Access or copy the workspace into fast App-Private POSIX storage.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        if (
            hasPermDenied &&
                (workIsShared || lower.contains("/sdcard") || lower.contains("/storage/emulated")) &&
                (lower.contains("symlink") ||
                    lower.contains("symbolic link") ||
                    lower.contains("hard link") ||
                    lower.contains("link(") ||
                    lower.contains("chmod") ||
                    lower.contains("chown") ||
                    lower.contains("flock") ||
                    lower.contains("function not implemented") ||
                    lower.contains("enosys"))
        ) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.FUSE_POSIX_UNSUPPORTED,
                title = "Shared /sdcard FUSE blocks symlinks and file modes",
                detail =
                    "Android's FUSE layer rejects symlinks, hardlinks, chmod, and locks required by npm, python venv, cargo, and git.",
                actionHint =
                    "Use 'Copy to Fast Native POSIX' in Mission Control to run full Linux toolchains reliably.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        if (
            workIsShared &&
                (hasPermDenied ||
                    lower.contains("noexec") ||
                    lower.contains("bad interpreter") ||
                    lower.contains("cannot execute"))
        ) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.FUSE_NOEXEC,
                title = "Shared storage is mounted noexec",
                detail =
                    "Android mounts /sdcard with MS_NOEXEC, preventing direct execution of binaries, ./gradlew, or ELF tools inside $workDirPath.",
                actionHint = "Copy the workspace to App-Private POSIX storage or launch scripts via 'sh ./script.sh'.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        if (
            lower.contains("function not implemented") &&
                (workIsShared || lower.contains("symlink") || lower.contains("symbolic link"))
        ) {
            return TerminalFailureDiagnosis(
                kind = TerminalDiagnosticKind.FUSE_POSIX_UNSUPPORTED,
                title = "Shared storage rejected POSIX symlink/lock operation",
                detail = "FUSE storage on /sdcard does not support symlinks or hardlinks.",
                actionHint = "Copy the project to App-Private POSIX storage to unlock full Linux builds.",
                exitCode = exitCode,
                workDirPath = workDirPath,
            )
        }

        return null
    }

    private fun normalizePath(path: String): String {
        val collapsed = path.trim().replace('\\', '/').replace(Regex("/+"), "/")
        return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
    }
}
