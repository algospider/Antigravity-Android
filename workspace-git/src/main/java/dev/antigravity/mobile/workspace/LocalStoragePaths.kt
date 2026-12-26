package dev.antigravity.mobile.workspace

import android.Manifest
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
import java.io.File

data class StorageVolumeRoot(val label: String, val path: String, val isRemovable: Boolean = false)

object LocalStoragePaths {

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

    fun createManageStorageIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val appSpecific =
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
        return if (appSpecific.resolveActivity(context.packageManager) != null) {
            appSpecific
        } else {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        }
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
                    if (root.canRead() && root.isDirectory) {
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

    /** Converts Android SAF tree/document URIs into POSIX filesystem paths (matching Botix PathUtils). */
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

    private fun resolveDocumentId(docId: String, primaryRoot: String): String {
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
}
