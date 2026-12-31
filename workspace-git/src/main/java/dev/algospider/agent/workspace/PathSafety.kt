package dev.algospider.agent.workspace

import java.io.File
import java.nio.file.Files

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

        val canonicalTarget = canonicalOrResolveThroughParent(candidate)
        if (!allowedRoots.any { root -> isWithinRoot(canonicalTarget, root) }) {
            return null
        }

        // Also block symlink hops inside allowedRoots that point outside allowedRoots even when dangling.
        var cursor: File? = candidate.absoluteFile
        while (cursor != null) {
            val path = cursor.toPath()
            if (Files.isSymbolicLink(path)) {
                val linkTarget = canonicalOrSelf(cursor)
                if (!allowedRoots.any { root -> isWithinRoot(linkTarget, root) }) {
                    return null
                }
            }
            if (allowedRoots.any { root -> canonicalOrSelf(cursor) == root }) break
            cursor = cursor.parentFile
        }
        return canonicalTarget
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

    private fun canonicalOrResolveThroughParent(file: File): File {
        canonicalOrNull(file)?.let { if (file.exists()) return it }
        // Resolve deepest existing ancestor canonically so relative `..` cannot bypass non-existent intermediate
        // segments.
        val segments = ArrayDeque<String>()
        var current: File? = file.absoluteFile
        while (current != null && !current.exists()) {
            segments.addFirst(current.name)
            current = current.parentFile
        }
        var resolved = if (current != null) canonicalOrSelf(current) else file.absoluteFile
        for (seg in segments) {
            resolved =
                when (seg) {
                    "",
                    "." -> resolved
                    ".." -> resolved.parentFile ?: resolved
                    else -> File(resolved, seg)
                }
        }
        return canonicalOrSelf(resolved)
    }

    private fun canonicalOrNull(file: File): File? = runCatching { file.canonicalFile }.getOrNull()

    private fun canonicalOrSelf(file: File): File = canonicalOrNull(file) ?: file.absoluteFile
}
