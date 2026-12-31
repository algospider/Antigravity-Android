package dev.algospider.agent.mcp

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

enum class McpApprovalMode {
    /** Safe only if readOnlyHint == true AND neither destructive nor openWorld hint is true (fail-closed on null). */
    AUTO,
    /** Auto-approves explicitly read-only tools; prompts on write/unknown. */
    WRITES,
    /** Always require approval. */
    ALWAYS,
}

sealed interface McpContentPart {
    data class Text(val text: String) : McpContentPart

    data class Media(val mimeType: String, val base64Data: String, val uri: String? = null) : McpContentPart

    data class ResourceLink(val uri: String, val name: String, val mimeType: String? = null) : McpContentPart
}

data class NormalizedMcpResult(val isError: Boolean, val parts: List<McpContentPart>, val summaryText: String)

/**
 * Security, naming, prompt-cache canonicalization, and multimodal normalization utilities for MCP servers (fail-closed
 * approval classification, canonical SHA-1 tool naming, strict MIME gate, and untrusted output wrapping).
 */
object McpRiskClassifier {

    val SUPPORTED_INLINE_MEDIA_MIMES: Set<String> =
        setOf("image/png", "image/jpeg", "image/webp", "image/gif", "audio/mpeg", "audio/wav", "audio/ogg")

    private val NON_ALNUM_REGEX = Regex("[^a-z0-9_]+")
    private val SLUG_REGEX = Regex("[^a-z0-9]+")

    /**
     * Fail-closed MCP tool approval classification. If [serverRequireApproval] is true globally, returns true. In
     * [McpApprovalMode.AUTO], only tools explicitly annotated `readOnlyHint == true` (with destructive/openWorld not
     * explicitly true) skip approval; absent hints fail closed (`true`).
     */
    fun requiresApproval(
        serverRequireApproval: Boolean,
        hints: McpToolHints,
        mode: McpApprovalMode = McpApprovalMode.AUTO,
    ): Boolean {
        if (mode == McpApprovalMode.ALWAYS) return true
        if (!serverRequireApproval && mode == McpApprovalMode.WRITES && hints.readOnlyHint == true) return false
        if (serverRequireApproval) return true
        if (hints.readOnlyHint == true && hints.destructiveHint != true && hints.openWorldHint != true) {
            return false
        }
        val destructive = hints.destructiveHint ?: true
        val openWorld = hints.openWorldHint ?: true
        return destructive || openWorld
    }

    /** Sanitizes a server/tool name into a collision-resistant identifier within [maxLen] (Gemini 63 / OpenAI 128). */
    fun normalizeToolName(serverName: String, remoteToolName: String, maxLen: Int = 60): String {
        val srv = serverName.lowercase().replace(SLUG_REGEX, "_").trim('_').ifEmpty { "mcp" }
        val tool = remoteToolName.lowercase().replace(NON_ALNUM_REGEX, "_").trim('_').ifEmpty { "tool" }
        val raw = "mcp_${srv}_${tool}"
        if (raw.length <= maxLen) return raw
        val hashSuffix = "_" + sha1Hex("${serverName}\u0000${remoteToolName}").take(10)
        val prefixLen = (maxLen - hashSuffix.length).coerceAtLeast(8)
        return raw.take(prefixLen).trimEnd('_') + hashSuffix
    }

    /** Canonicalizes JSON objects recursively by key order for stable LLM prompt-cache prefixes. */
    fun canonicalizeJson(element: JsonElement): JsonElement =
        when (element) {
            is JsonObject ->
                buildJsonObject { element.keys.sorted().forEach { key -> put(key, canonicalizeJson(element[key]!!)) } }
            is JsonArray -> JsonArray(element.map(::canonicalizeJson))
            else -> element
        }

    /** Wraps untrusted external MCP content to mitigate prompt-injection payloads. */
    fun wrapUntrustedText(serverName: String, text: String, maxChars: Int = 48_000): String {
        val bounded =
            if (text.length <= maxChars) text
            else {
                val half = maxChars / 2 - 32
                "${text.take(half)}\n[... ${text.length - maxChars} chars truncated ...]\n${text.takeLast(half)}"
            }
        val safeServer = serverName.replace("\"", "'")
        return "<mcp_output server=\"$safeServer\">\n$bounded\n</mcp_output>"
    }

    fun isSupportedInlineMedia(mimeType: String?): Boolean {
        val norm = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return norm in SUPPORTED_INLINE_MEDIA_MIMES ||
            (norm.startsWith("image/") && norm != "image/svg+xml") ||
            norm.startsWith("audio/")
    }

    /** Checks whether a tool metadata annotation can be safely treated as read-only for retry idempotency. */
    fun isRetrySafe(hints: McpToolHints): Boolean = hints.readOnlyHint == true || hints.idempotentHint == true

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** Ensures `Tool` compatibility even when callers inspect primitive text. */
fun NormalizedMcpResult.asFallbackText(): String {
    if (parts.isEmpty()) return summaryText
    val rendered =
        parts.joinToString("\n\n") { part ->
            when (part) {
                is McpContentPart.Text -> part.text
                is McpContentPart.Media ->
                    "[MCP media ${part.mimeType} (${part.base64Data.length} base64 chars)${part.uri?.let { " at $it" }.orEmpty()}]"
                is McpContentPart.ResourceLink -> "[MCP resource link: ${part.name} -> ${part.uri}]"
            }
        }
    return if (isError && !rendered.startsWith("ERROR", ignoreCase = true)) {
        "MCP TOOL ERROR:\n$rendered"
    } else {
        rendered
    }
}

internal fun JsonElement?.asPrimitiveStringOrNull(): String? = (this as? JsonPrimitive)?.content
