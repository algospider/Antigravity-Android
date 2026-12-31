package dev.algospider.agent.workspace

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class StorageVolumeRoot(val label: String, val path: String, val isRemovable: Boolean = false)

enum class StorageTier {
    /** App-private internal storage (`/data/user/0/...`): full POSIX exec, symlink, chmod, flock. */
    APP_PRIVATE_POSIX,
    /** Shared internal storage (`/sdcard`, `/storage/emulated/0`): FUSE MS_NOEXEC, no symlink/chmod/flock. */
    FUSE_SHARED_STORAGE,
    /** Scoped-storage restricted paths (`/Android/data`, `/Android/obb`) blocked by MediaProvider. */
    RESTRICTED_ANDROID_DATA,
    /** Removable SD card / USB OTG storage under `/storage/<volume-id>`. */
    REMOVABLE_VOLUME,
}

data class SafImportResult(
    val targetPath: String,
    val filesCopied: Int,
    val directoriesCreated: Int,
    val totalBytes: Long,
    val skippedEntries: List<String> = emptyList(),
)

object LocalStoragePaths {

    private const val MAX_IMPORT_FILES = 10_000
    private const val MAX_IMPORT_BYTES = 512L * 1024L * 1024L

    fun hasFullStorageAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val read =
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
            val write =
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
            read && write
        }
    }

    fun describeStorageTier(path: String, privateRootPath: String? = null): String =
        when (classifyStorageTier(path, privateRootPath)) {
            StorageTier.APP_PRIVATE_POSIX ->
                "POSIX app-private ext4 (symlinks and chmod supported; run binaries/builds inside Ubuntu PRoot shell)"
            StorageTier.FUSE_SHARED_STORAGE ->
                "Android shared FUSE /sdcard (no symlinks/chmod/flock; use npm --no-bin-links)"
            StorageTier.RESTRICTED_ANDROID_DATA -> "Restricted Android scoped directory"
            StorageTier.REMOVABLE_VOLUME -> "Removable storage volume (FUSE)"
        }

    /** Classifies a filesystem path into Android's actual POSIX / FUSE / Scoped Storage capability tier. */
    fun classifyStorageTier(path: String, privateRootPath: String? = null): StorageTier {
        val normalized = normalizePathForClassification(path)
        val normalizedPrivate = privateRootPath?.takeIf { it.isNotBlank() }?.let(::normalizePathForClassification)
        if (
            normalizedPrivate != null &&
                (normalized == normalizedPrivate || normalized.startsWith("$normalizedPrivate/"))
        ) {
            return StorageTier.APP_PRIVATE_POSIX
        }
        if (
            normalized.startsWith("/data/user/") ||
                normalized.startsWith("/data/user_de/") ||
                normalized.startsWith("/data/data/")
        ) {
            return StorageTier.APP_PRIVATE_POSIX
        }
        val lower = normalized.lowercase()
        if (
            lower.endsWith("/android/data") ||
                lower.contains("/android/data/") ||
                lower.endsWith("/android/obb") ||
                lower.contains("/android/obb/") ||
                lower.endsWith("/android/sandbox") ||
                lower.contains("/android/sandbox/")
        ) {
            return StorageTier.RESTRICTED_ANDROID_DATA
        }
        if (
            lower == "/sdcard" ||
                lower.startsWith("/sdcard/") ||
                lower == "/mnt/sdcard" ||
                lower.startsWith("/mnt/sdcard/") ||
                lower == "/storage/self/primary" ||
                lower.startsWith("/storage/self/primary/") ||
                Regex("^/storage/emulated/\\d+(/.*)?$").matches(lower)
        ) {
            return StorageTier.FUSE_SHARED_STORAGE
        }
        if (lower.startsWith("/storage/") || lower.startsWith("/mnt/media_rw/")) {
            return StorageTier.REMOVABLE_VOLUME
        }
        return StorageTier.APP_PRIVATE_POSIX
    }

    fun isSharedNoexecPath(path: String, privateRootPath: String? = null): Boolean {
        return when (classifyStorageTier(path, privateRootPath)) {
            StorageTier.FUSE_SHARED_STORAGE,
            StorageTier.RESTRICTED_ANDROID_DATA,
            StorageTier.REMOVABLE_VOLUME -> true
            StorageTier.APP_PRIVATE_POSIX -> false
        }
    }

    fun hasStorageAccessForPath(context: Context, path: String, privateRootPath: String? = null): Boolean {
        return when (classifyStorageTier(path, privateRootPath ?: context.filesDir?.parentFile?.absolutePath)) {
            StorageTier.APP_PRIVATE_POSIX -> true
            StorageTier.RESTRICTED_ANDROID_DATA -> File(path).let { it.exists() && it.canRead() }
            StorageTier.FUSE_SHARED_STORAGE,
            StorageTier.REMOVABLE_VOLUME -> {
                if (hasFullStorageAccess(context)) {
                    true
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { Environment.isExternalStorageManager(File(path)) }.getOrDefault(false)
                } else {
                    false
                }
            }
        }
    }

    fun createManageStorageIntents(context: Context): List<Intent> {
        val pkgUri = "package:${context.packageName}".toUri()
        val candidates = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            candidates.add(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri))
            candidates.add(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
        candidates.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        return candidates
    }

    fun createManageStorageIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val candidates = createManageStorageIntents(context)
        return candidates.firstOrNull { it.resolveActivity(context.packageManager) != null } ?: candidates.firstOrNull()
    }

    /**
     * Safely launches Android's All-Files Access or App Details screen across OEM ROMs without throwing
     * [ActivityNotFoundException].
     */
    fun safeLaunchManageStorageSettings(context: Context): Boolean {
        val candidates = createManageStorageIntents(context)
        for (intent in candidates) {
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
            if (!resolved) continue
            val started =
                try {
                    context.startActivity(intent)
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            if (started) return true
        }
        return false
    }

    fun listStorageVolumes(context: Context): List<StorageVolumeRoot> {
        val out = mutableListOf<StorageVolumeRoot>()
        val primary = Environment.getExternalStorageDirectory()
        out.add(StorageVolumeRoot("Internal Storage", primary.absolutePath, isRemovable = false))

        listOf(
                "Download" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Documents" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                "Projects" to File(primary, "Projects"),
            )
            .forEach { (label, dir) ->
                if (dir.exists() && dir.isDirectory && dir.canRead()) {
                    out.add(StorageVolumeRoot(label, dir.absolutePath, isRemovable = false))
                }
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val mgr = context.getSystemService(StorageManager::class.java)
                mgr?.storageVolumes?.forEach { vol ->
                    val root = vol.directory ?: return@forEach
                    if (root.absolutePath == primary.absolutePath) return@forEach
                    val readable =
                        (root.canRead() && root.isDirectory) ||
                            runCatching { Environment.isExternalStorageManager(root) }.getOrDefault(false)
                    if (readable) {
                        out.add(
                            StorageVolumeRoot(
                                label = vol.getDescription(context).ifBlank { root.name },
                                path = root.absolutePath,
                                isRemovable = vol.isRemovable,
                            )
                        )
                    }
                }
            }
        }
        return out.distinctBy { it.path }
    }

    fun listSubdirectories(directory: File): List<File> {
        if (!directory.exists() || !directory.isDirectory || !directory.canRead()) return emptyList()
        return directory
            .listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".android_secure") }
            ?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    /** Converts Android SAF tree/document URIs into POSIX filesystem paths. */
    fun resolveTreeUri(context: Context, uri: Uri): String? {
        val primary = Environment.getExternalStorageDirectory().absolutePath
        if (DocumentsContract.isTreeUri(uri)) {
            val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
            return resolveDocumentId(docId, primary)
        }
        if (DocumentsContract.isDocumentUri(context, uri)) {
            val docId = DocumentsContract.getDocumentId(uri) ?: return null
            if (uri.authority == "com.android.externalstorage.documents") {
                return resolveDocumentId(docId, primary)
            }
        }
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path
        }
        return null
    }

    /** Extracts a human-readable directory name from a SAF URI or falls back cleanly. */
    fun suggestSafDisplayName(context: Context, uri: Uri): String {
        val docName = runCatching { DocumentFile.fromTreeUri(context, uri)?.name }.getOrNull()
        val resolvedName = resolveTreeUri(context, uri)?.let { File(it).name }
        val raw = docName?.takeIf { it.isNotBlank() } ?: resolvedName?.takeIf { it.isNotBlank() } ?: "imported-project"
        return sanitizeWorkspaceFolderName(raw)
    }

    fun sanitizeWorkspaceFolderName(rawName: String): String {
        val cleaned = rawName.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
        return cleaned.ifBlank { "imported-project" }
    }

    /**
     * Recursively copies an Android SAF [DocumentFile] directory tree into an app-private POSIX workspace directory so
     * build tools (`./gradlew`, `npm`, `python -m venv`, `git`) execute without `MS_NOEXEC` or Scoped Storage
     * restrictions.
     */
    suspend fun importDocumentTreeToDirectory(
        context: Context,
        treeUri: Uri,
        targetDir: File,
        maxFiles: Int = MAX_IMPORT_FILES,
        maxBytes: Long = MAX_IMPORT_BYTES,
        onProgress: ((filesCopied: Int, currentName: String) -> Unit)? = null,
    ): SafImportResult =
        withContext(Dispatchers.IO) {
            val rootDoc =
                DocumentFile.fromTreeUri(context, treeUri)
                    ?: throw IOException("Selected folder URI could not be opened via Storage Access Framework.")
            if (!rootDoc.isDirectory) {
                throw IOException("Selected SAF item is not a directory.")
            }
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw IOException("Unable to create destination directory ${targetDir.absolutePath}")
            }
            val canonicalRoot = targetDir.canonicalFile
            var filesCopied = 0
            var dirsCreated = 0
            var totalBytes = 0L
            val skipped = mutableListOf<String>()

            suspend fun copyNode(doc: DocumentFile, destDir: File, relativePrefix: String) {
                currentCoroutineContext().ensureActive()
                for (child in doc.listFiles()) {
                    currentCoroutineContext().ensureActive()
                    val rawName = child.name?.trim().orEmpty()
                    if (!isSafeChildName(rawName)) {
                        skipped.add("${relativePrefix}${rawName.ifBlank { "<unnamed>" }} (unsafe name)")
                        continue
                    }
                    val destChild = File(destDir, rawName)
                    val canonicalDest = destChild.canonicalFile
                    if (
                        canonicalDest != canonicalRoot &&
                            !canonicalDest.path.startsWith(canonicalRoot.path + File.separator)
                    ) {
                        skipped.add("${relativePrefix}$rawName (path outside workspace)")
                        continue
                    }
                    if (child.isDirectory) {
                        if (!destChild.exists()) {
                            destChild.mkdirs()
                            dirsCreated++
                        }
                        copyNode(child, destChild, "$relativePrefix$rawName/")
                    } else if (child.isFile) {
                        if (filesCopied >= maxFiles) {
                            throw IOException(
                                "Folder exceeds $maxFiles-file SAF import limit. Copy smaller subfolder or grant All Files Access."
                            )
                        }
                        val lengthHint = child.length().coerceAtLeast(0L)
                        if (totalBytes + lengthHint > maxBytes) {
                            throw IOException("Folder exceeds ${maxBytes / (1024 * 1024)} MB SAF import limit.")
                        }
                        val opened = context.contentResolver.openInputStream(child.uri)
                        if (opened == null) {
                            skipped.add("$relativePrefix$rawName (unreadable stream)")
                            continue
                        }
                        val copiedBytes =
                            opened.use { input ->
                                destChild.outputStream().use { output ->
                                    val buffer = ByteArray(16 * 1024)
                                    var fileBytes = 0L
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        fileBytes += read
                                        if (totalBytes + fileBytes > maxBytes) {
                                            throw IOException(
                                                "Folder exceeds ${maxBytes / (1024 * 1024)} MB SAF import limit."
                                            )
                                        }
                                        output.write(buffer, 0, read)
                                    }
                                    fileBytes
                                }
                            }
                        totalBytes += copiedBytes
                        filesCopied++
                        if (rawName in EXECUTABLE_SCRIPT_NAMES || rawName.endsWith(".sh")) {
                            destChild.setExecutable(true, true)
                        }
                        onProgress?.invoke(filesCopied, "$relativePrefix$rawName")
                    }
                }
            }

            copyNode(rootDoc, targetDir, "")
            SafImportResult(
                targetPath = targetDir.absolutePath,
                filesCopied = filesCopied,
                directoriesCreated = dirsCreated,
                totalBytes = totalBytes,
                skippedEntries = skipped,
            )
        }

    /**
     * Copies an already readable directory (such as a shared `/sdcard/Projects/...` repo) into fast App-Private POSIX
     * storage while safely skipping symlinks and special files.
     */
    suspend fun copyDirectoryToPrivateWorkspace(
        sourceDir: File,
        targetDir: File,
        maxFiles: Int = MAX_IMPORT_FILES,
        maxBytes: Long = MAX_IMPORT_BYTES,
        onProgress: ((filesCopied: Int, currentName: String) -> Unit)? = null,
    ): SafImportResult =
        withContext(Dispatchers.IO) {
            if (!sourceDir.exists() || !sourceDir.isDirectory || !sourceDir.canRead()) {
                throw IOException("Source directory is not readable: ${sourceDir.absolutePath}")
            }
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw IOException("Unable to create destination directory ${targetDir.absolutePath}")
            }
            val canonicalTarget = targetDir.canonicalFile
            var filesCopied = 0
            var dirsCreated = 0
            var totalBytes = 0L
            val skipped = mutableListOf<String>()

            suspend fun copyRecursive(src: File, dst: File, rel: String) {
                currentCoroutineContext().ensureActive()
                val children = src.listFiles() ?: return
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    val name = child.name
                    if (!isSafeChildName(name)) {
                        skipped.add("$rel$name (unsafe name)")
                        continue
                    }
                    if (Files.isSymbolicLink(child.toPath())) {
                        skipped.add("$rel$name (symlink skipped)")
                        continue
                    }
                    val destChild = File(dst, name)
                    val canonicalDest = destChild.canonicalFile
                    if (
                        canonicalDest != canonicalTarget &&
                            !canonicalDest.path.startsWith(canonicalTarget.path + File.separator)
                    ) {
                        skipped.add("$rel$name (outside workspace)")
                        continue
                    }
                    if (child.isDirectory) {
                        if (!destChild.exists()) {
                            destChild.mkdirs()
                            dirsCreated++
                        }
                        copyRecursive(child, destChild, "$rel$name/")
                    } else if (child.isFile) {
                        if (filesCopied >= maxFiles) {
                            throw IOException("Workspace exceeds $maxFiles-file copy limit.")
                        }
                        val len = child.length().coerceAtLeast(0L)
                        if (totalBytes + len > maxBytes) {
                            throw IOException("Workspace exceeds ${maxBytes / (1024 * 1024)} MB copy limit.")
                        }
                        child.inputStream().use { input ->
                            destChild.outputStream().use { output -> input.copyTo(output, bufferSize = 16 * 1024) }
                        }
                        totalBytes += len
                        filesCopied++
                        if (name in EXECUTABLE_SCRIPT_NAMES || name.endsWith(".sh")) {
                            destChild.setExecutable(true, true)
                        }
                        onProgress?.invoke(filesCopied, "$rel$name")
                    } else {
                        skipped.add("$rel$name (non-regular file)")
                    }
                }
            }

            copyRecursive(sourceDir, targetDir, "")
            SafImportResult(
                targetPath = targetDir.absolutePath,
                filesCopied = filesCopied,
                directoriesCreated = dirsCreated,
                totalBytes = totalBytes,
                skippedEntries = skipped,
            )
        }

    internal fun resolveDocumentId(docId: String, primaryRoot: String): String {
        return when {
            docId.equals("primary", ignoreCase = true) -> primaryRoot
            docId.startsWith("primary:", ignoreCase = true) -> {
                val rel = docId.substringAfter(":").trimStart('/')
                if (rel.isEmpty()) primaryRoot else "$primaryRoot/$rel"
            }
            docId.contains(":") -> {
                val volume = docId.substringBefore(":")
                val rel = docId.substringAfter(":").trimStart('/')
                if (rel.isEmpty()) "/storage/$volume" else "/storage/$volume/$rel"
            }
            else -> "$primaryRoot/$docId"
        }
    }

    private fun normalizePathForClassification(path: String): String {
        val collapsed = path.trim().replace('\\', '/').replace(Regex("/+"), "/")
        return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
    }

    private fun isSafeChildName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) return false
        return true
    }

    private val EXECUTABLE_SCRIPT_NAMES = setOf("gradlew", "mvnw", "configure")
}
