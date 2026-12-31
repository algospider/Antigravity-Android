package dev.algospider.agent.llm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class ParsedProviderModel(
    val id: String,
    val displayName: String,
    val isFree: Boolean = false,
    val supportsTools: Boolean? = null,
    val supportsReasoning: Boolean? = null,
    val supportsVision: Boolean? = null,
    val supportsTextOutput: Boolean = true,
)

/**
 * Shared provider base-URL normalizer and defensive `/models` payload parser so pasted full endpoint URLs (e.g. NVIDIA
 * NIM `.../v1/chat/completions`, trailing slashes, or Ollama hosts) fetch models cleanly without 404s or NPEs on
 * optional fields.
 */
object ProviderUrlNormalizer {
    private val endpointSuffixes =
        listOf("/chat/completions", "/responses", "/completions", "/messages", "/embeddings", "/models")
    private val keylessHosts =
        setOf("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1", "10.0.2.2", "api.kilo.ai", "ai-gateway.kilo.ai")

    fun isKeylessEndpoint(rawUrl: String): Boolean {
        val clean = normalizeOpenAiBaseUrl(rawUrl)
        val host = clean.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host in keylessHosts || host.endsWith(".local")
    }

    fun isFreeModelId(modelId: String): Boolean {
        val lower = modelId.trim().lowercase()
        return lower == "kilo-auto/free" ||
            lower == "openrouter/free" ||
            lower.endsWith(":free") ||
            lower.endsWith("-free") ||
            lower == "glm-4.7-flash" ||
            lower == "glm-4.6v-flash" ||
            lower == "glm-4.5-flash" ||
            lower == "big-pickle"
    }

    fun isKiloEndpoint(rawUrl: String): Boolean {
        val host = normalizeOpenAiBaseUrl(rawUrl).toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host == "api.kilo.ai" || host == "ai-gateway.kilo.ai"
    }

    private val nonChatMarkers =
        listOf(
            "embed",
            "retriever",
            "rerank",
            "nvclip",
            "safety-guard",
            "nemoguard",
            "detector",
            "synthetic",
            "calibration",
            "gliner",
            "whisper",
            "tts",
            "asr",
            "lyria",
            "imagen",
            "veo",
            "music",
            "wan-",
            "kling",
        )

    fun isNonChatModelId(modelId: String): Boolean {
        val low = modelId.lowercase()
        return nonChatMarkers.any { it in low }
    }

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

    fun parseOpenAiOrOllamaModels(root: JsonElement): List<Pair<String, String>> =
        parseOpenAiOrOllamaModelDetails(root).map { it.id to it.displayName }

    fun parseOpenAiOrOllamaModelDetails(root: JsonElement): List<ParsedProviderModel> {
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
        val out = LinkedHashMap<String, ParsedProviderModel>()
        for (el in entries) {
            val obj = el as? JsonObject ?: continue
            val id =
                obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: continue
            val display =
                obj["display_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["displayName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: id
            val pricingObj = obj["pricing"] as? JsonObject
            val promptCost =
                pricingObj?.get("prompt")?.jsonPrimitive?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
            val completionCost =
                pricingObj?.get("completion")?.jsonPrimitive?.let {
                    it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull()
                }
            val explicitFree = obj["isFree"]?.jsonPrimitive?.booleanOrNull == true
            val zeroPricing = promptCost != null && completionCost != null && promptCost == 0.0 && completionCost == 0.0
            val isFree = explicitFree || zeroPricing || isFreeModelId(id)

            val supportedParams =
                (obj["supported_parameters"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
            val supportsTools = supportedParams?.let { params -> "tools" in params || "tool_choice" in params }
            val supportsReasoning =
                supportedParams?.let { params -> "reasoning" in params || "include_reasoning" in params }
            val inputMods =
                ((obj["architecture"] as? JsonObject)?.get("input_modalities") as? JsonArray)?.mapNotNull {
                    it.jsonPrimitive.contentOrNull?.lowercase()
                }
            val supportsVision = inputMods?.let { "image" in it }
            val outputMods =
                ((obj["architecture"] as? JsonObject)?.get("output_modalities") as? JsonArray)?.mapNotNull {
                    it.jsonPrimitive.contentOrNull?.lowercase()
                }
            val supportsTextOutput = outputMods?.let { "text" in it } ?: true

            out.putIfAbsent(
                id,
                ParsedProviderModel(
                    id = id,
                    displayName = display,
                    isFree = isFree,
                    supportsTools = supportsTools,
                    supportsReasoning = supportsReasoning,
                    supportsVision = supportsVision,
                    supportsTextOutput = supportsTextOutput,
                ),
            )
        }
        return out.values.toList()
    }
}
