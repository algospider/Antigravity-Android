package dev.antigravity.mobile.llm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Shared provider base-URL normalizer and defensive `/models` payload parser so pasted full endpoint URLs (e.g. NVIDIA
 * NIM `.../v1/chat/completions`, trailing slashes, or Ollama hosts) fetch models cleanly without 404s or NPEs on
 * optional fields.
 */
object ProviderUrlNormalizer {
    private val endpointSuffixes =
        listOf("/chat/completions", "/responses", "/completions", "/messages", "/embeddings", "/models")

    fun normalizeOpenAiBaseUrl(rawUrl: String): String {
        var clean = rawUrl.trim().trimEnd('/')
        var changed = true
        while (changed) {
            changed = false
            for (suffix in endpointSuffixes) {
                if (clean.endsWith(suffix, ignoreCase = true)) {
                    clean = clean.dropLast(suffix.length).trimEnd('/')
                    changed = true
                }
            }
        }
        return clean
    }

    fun normalizeClaudeBaseUrl(rawUrl: String): String {
        var clean = rawUrl.trim().trimEnd('/')
        for (suffix in listOf("/messages", "/models")) {
            if (clean.endsWith(suffix, ignoreCase = true)) {
                clean = clean.dropLast(suffix.length).trimEnd('/')
            }
        }
        return clean
    }

    fun normalizeGoogleBaseUrl(rawUrl: String): String {
        var clean = rawUrl.trim().trimEnd('/')
        for (action in listOf(":generateContent", ":streamGenerateContent", ":embedContent")) {
            val idx = clean.indexOf(action, ignoreCase = true)
            if (idx > 0) {
                clean = clean.substring(0, idx).trimEnd('/')
            }
        }
        val modelsMarkerIdx = clean.indexOf("/models/", ignoreCase = true)
        if (modelsMarkerIdx > 0) {
            clean = clean.substring(0, modelsMarkerIdx).trimEnd('/')
        }
        if (clean.endsWith("/models", ignoreCase = true)) {
            clean = clean.dropLast("/models".length).trimEnd('/')
        }
        if (clean.equals("https://generativelanguage.googleapis.com", ignoreCase = true)) {
            clean = "$clean/v1beta"
        }
        return clean
    }

    fun buildOpenAiModelListCandidateUrls(rawBaseUrl: String): List<String> {
        val norm = normalizeOpenAiBaseUrl(rawBaseUrl)
        if (norm.isBlank()) return emptyList()
        return buildList {
                add("$norm/models")
                val hasVersion = Regex(""".*/v\d+(beta|alpha|\.\d+)?$""", RegexOption.IGNORE_CASE).matches(norm)
                if (!hasVersion) {
                    add("$norm/v1/models")
                }
                // Local Ollama servers expose /api/tags when /v1/models is unavailable or empty.
                val origin = norm.replace(Regex("""/v\d+.*$"""), "")
                if (origin != norm) add("$origin/api/tags") else add("$norm/api/tags")
            }
            .distinct()
    }

    fun buildClaudeModelListCandidateUrls(rawBaseUrl: String): List<String> {
        val norm = normalizeClaudeBaseUrl(rawBaseUrl)
        if (norm.isBlank()) return emptyList()
        return buildList {
                add("$norm/models")
                if (!norm.endsWith("/v1", ignoreCase = true)) {
                    add("$norm/v1/models")
                }
            }
            .distinct()
    }

    fun parseOpenAiOrOllamaModels(root: JsonElement): List<Pair<String, String>> {
        val entries: List<JsonElement> =
            when (root) {
                is JsonArray -> root.toList()
                is JsonObject -> {
                    root["data"]?.let { it as? JsonArray }?.toList()
                        ?: root["models"]?.let { it as? JsonArray }?.toList()
                        ?: emptyList()
                }
                else -> emptyList()
            }
        val out = LinkedHashMap<String, String>()
        for (el in entries) {
            val obj = el as? JsonObject ?: continue
            val id =
                obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: continue
            val display =
                obj["display_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["displayName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: id
            out.putIfAbsent(id, display)
        }
        return out.entries.map { it.key to it.value }
    }
}
