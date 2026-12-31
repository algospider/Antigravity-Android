package dev.algospider.agent.kernel.tools

import dev.algospider.agent.workspace.PathSafety
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Shared workspace/plan path resolver and singleton HTTP pool for kernel tools, eliminating duplicate path resolution
 * boilerplate and per-tool OkHttpClient connection pool allocations.
 */
internal object ToolPathResolver {

    val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun sanitizeDisplayPath(rawPath: String): String = rawPath.trim().lineSequence().firstOrNull().orEmpty().take(60)

    internal fun validatePathSyntax(rawPath: String): String {
        val trimmed = rawPath.trim()
        require(trimmed.isNotEmpty()) { "file_path must not be blank." }
        if (trimmed.any { it == '\n' || it == '\r' || it == '\u0000' || it == '"' || it == '<' || it == '>' }) {
            throw IllegalArgumentException(
                "Invalid file_path '${sanitizeDisplayPath(trimmed)}': path cannot contain newlines or markup (<, >, \"). Put only the path in 'file_path' and file code in 'content'."
            )
        }
        return trimmed
    }

    fun resolveWritablePath(rawPath: String, context: ToolExecutionContext): File {
        val trimmed = validatePathSyntax(rawPath)
        val root = context.workspaceRootProvider()
        val f = File(trimmed)
        if (
            f.isAbsolute &&
                runCatching { f.canonicalPath.startsWith(context.plansDir.canonicalPath) }.getOrDefault(false)
        ) {
            return f
        }
        return PathSafety.resolveSafePath(root, trimmed, listOf(context.plansDir))
            ?: throw SecurityException(
                "Target path outside workspace: $trimmed (use paths inside working_directory: ${root.absolutePath})"
            )
    }

    fun isInsidePlansDir(file: File, plansDir: File): Boolean =
        runCatching { file.canonicalPath.startsWith(plansDir.canonicalPath) }.getOrDefault(false)
}
