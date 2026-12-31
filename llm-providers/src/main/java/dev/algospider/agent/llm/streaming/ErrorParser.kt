package dev.algospider.agent.llm.streaming

import dev.algospider.agent.llm.core.RateLimitHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response

class HttpException(message: String) : RuntimeException(message)

/** Extracts structured JSON or plain-text HTTP errors plus Retry-After hints without crashing on non-JSON bodies. */
fun parseSseFailure(response: Response?, t: Throwable?): Throwable {
    val bodyRaw = runCatching { response?.body.stringSafe() }.getOrNull().orEmpty().trim()
    val statusCode = response?.code
    val retryAfterMs = response?.headers?.let { RateLimitHeaders.parseRetryAfterMs(it) }
    val retryAfter = response?.header("Retry-After")?.trim()?.takeIf { it.isNotEmpty() }
    val retryHint =
        when {
            retryAfterMs != null && retryAfterMs > 0L -> " (retry-after-ms: $retryAfterMs)"
            retryAfter != null -> " (retry-after: $retryAfter)"
            else -> ""
        }

    if (bodyRaw.isNotEmpty()) {
        val parsedMsg =
            runCatching { Json.parseToJsonElement(bodyRaw).parseErrorDetail().message }
                .getOrNull()
                ?.takeIf { it.isNotBlank() } ?: bodyRaw.take(320)
        val prefix = if (statusCode != null) "HTTP $statusCode: " else ""
        return HttpException("$prefix$parsedMsg$retryHint")
    }
    if (statusCode != null && statusCode >= 400) {
        return HttpException("HTTP $statusCode${t?.message?.let { ": $it" }.orEmpty()}$retryHint")
    }
    return t ?: HttpException("Stream request failed$retryHint")
}

fun JsonElement.parseErrorDetail(): HttpException {
    return when (this) {
        is JsonObject -> {
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null }

            if (foundField != null) {
                // 递归解析找到的字段值
                this[foundField]!!.parseErrorDetail()
            } else {
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(Json.encodeToString(JsonElement.serializer(), this))
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException("Unknown error: Empty JSON array")
            } else {
                // 递归解析数组的第一个元素
                this.first().parseErrorDetail()
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容
            HttpException(this.jsonPrimitive.content)
        }
    }
}
