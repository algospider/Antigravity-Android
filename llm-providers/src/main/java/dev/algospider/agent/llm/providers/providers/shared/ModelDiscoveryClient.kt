package dev.algospider.agent.llm.providers.providers.shared

import dev.algospider.agent.llm.streaming.await
import dev.algospider.agent.llm.streaming.runSuspendCatching
import okhttp3.OkHttpClient
import okhttp3.Request

/** Shared candidate-URL probing helper for `OpenAIProvider` and `ClaudeProvider` model listing endpoints. */
internal object ModelDiscoveryClient {
    suspend fun <T> fetchFirstNonEmpty(
        client: OkHttpClient,
        candidates: List<String>,
        buildRequest: (candidateUrl: String) -> Request,
        parseBody: (body: String) -> List<T>,
    ): List<T> {
        if (candidates.isEmpty()) error("Base URL is empty")
        var firstError: String? = null
        var hadSuccessfulResponse = false

        for (candidateUrl in candidates) {
            val response =
                runSuspendCatching { client.newCall(buildRequest(candidateUrl)).await() }
                    .getOrElse { err ->
                        if (firstError == null) {
                            firstError = err.message ?: err.javaClass.simpleName
                        }
                        continue
                    }

            val bodyStr =
                response.use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (firstError == null) {
                            firstError = "HTTP ${resp.code} ${text.take(240)}".trim()
                        }
                        null
                    } else {
                        text
                    }
                } ?: continue

            hadSuccessfulResponse = true
            val parsed = runCatching { parseBody(bodyStr) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                return parsed
            }
        }

        if (hadSuccessfulResponse && firstError == null) {
            return emptyList()
        }
        error("Failed to get models: ${firstError ?: "no model entries returned"}")
    }
}
