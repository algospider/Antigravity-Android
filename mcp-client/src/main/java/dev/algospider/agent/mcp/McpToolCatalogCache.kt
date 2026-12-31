package dev.algospider.agent.mcp

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class CachedMcpServerCatalog(
    val configHash: String,
    val savedAtMs: Long,
    val serverInstructions: String? = null,
    val tools: List<McpDiscoveredTool> = emptyList(),
    val resources: List<McpDiscoveredResource> = emptyList(),
    val prompts: List<McpDiscoveredPrompt> = emptyList(),
)

/**
 * Persistent canonical SHA-256 disk cache for discovered MCP server tools/resources/prompts (30-day TTL), accelerating
 * warm UI startup and surviving offline/transient disconnects.
 */
internal class McpToolCatalogCache(
    private val cacheDir: File?,
    private val json: Json,
    private val ttlMs: Long = TimeUnit.DAYS.toMillis(30),
) {

    fun computeConfigHash(profile: McpServerProfile): String {
        val canonical = buildString {
            append(profile.id).append('|')
            append(profile.url).append('|')
            append(profile.transport.name).append('|')
            append(profile.requireApproval).append('|')
            profile.headers.sortedBy { it.name }.forEach { append(it.name).append('=').append(it.value).append(';') }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun readIfFresh(profile: McpServerProfile, nowMs: Long = System.currentTimeMillis()): CachedMcpServerCatalog? {
        val dir = cacheDir ?: return null
        val file = cacheFile(dir, profile.id)
        if (!file.isFile) return null
        val entry =
            runCatching { json.decodeFromString<CachedMcpServerCatalog>(file.readText()) }.getOrNull() ?: return null
        if (nowMs - entry.savedAtMs > ttlMs) {
            runCatching { file.delete() }
            return null
        }
        if (entry.configHash != computeConfigHash(profile)) return null
        return entry
    }

    fun write(profile: McpServerProfile, catalog: CachedMcpServerCatalog) {
        val dir = cacheDir ?: return
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val file = cacheFile(dir, profile.id)
            val tmp = File(dir, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(catalog))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun invalidate(serverId: String) {
        val dir = cacheDir ?: return
        runCatching { cacheFile(dir, serverId).delete() }
    }

    private fun cacheFile(dir: File, serverId: String): File {
        val safe = serverId.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(48).ifEmpty { "mcp" }
        return File(dir, "mcp_catalog_$safe.json")
    }
}
