package dev.antigravity.mobile.workspace

import java.io.File

object PathSafety {

    fun resolveSafePath(workspaceRoot: File, rawPath: String, additionalAllowedRoots: List<File> = emptyList()): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return canonicalOrSelf(workspaceRoot)

        val canonicalWorkspace = canonicalOrSelf(workspaceRoot)
        val allowedRoots = buildList {
            add(canonicalWorkspace)
            additionalAllowedRoots.forEach { add(canonicalOrSelf(it)) }
        }

        val candidate =
            if (File(trimmed).isAbsolute) {
                File(trimmed)
            } else {
                File(canonicalWorkspace, trimmed)
            }

        val canonicalTarget = canonicalOrSelf(candidate)
        return if (allowedRoots.any { root -> isWithinRoot(canonicalTarget, root) }) {
            canonicalTarget
        } else {
            null
        }
    }

    fun isWithinRoot(target: File, root: File): Boolean {
        val targetPath = canonicalOrSelf(target).path
        val rootPath = canonicalOrSelf(root).path
        if (targetPath == rootPath) return true
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        return targetPath.startsWith(prefix)
    }

    fun relativePath(workspaceRoot: File, target: File): String {
        val rootPath = canonicalOrSelf(workspaceRoot).path
        val targetPath = canonicalOrSelf(target).path
        if (targetPath == rootPath) return "."
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        return if (targetPath.startsWith(prefix)) targetPath.removePrefix(prefix) else targetPath
    }

    private fun canonicalOrSelf(file: File): File =
        try {
            file.canonicalFile
        } catch (_: Exception) {
            file.absoluteFile
        }
}
