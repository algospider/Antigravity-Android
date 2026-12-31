package dev.algospider.agent.llm.streaming

import android.util.Base64
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.internal.http.RealResponseBody

fun Request.Builder.configureReferHeaders(url: String): Request.Builder {
    val httpUrl = url.toHttpUrlOrNull() ?: return this
    return when (httpUrl.host.lowercase()) {
        "openrouter.ai",
        "api.kilo.ai",
        "ai-gateway.kilo.ai" -> addHeader("X-Title", "Botix")
        else -> this
    }
}

fun Request.Builder.configureReferHeaders(proxies: Map<String, String>): Request.Builder {
    proxies.forEach { (key, value) ->
        if (key.startsWith("header:")) {
            header(key.removePrefix("header:"), value)
        }
    }
    return this
}

fun String.encodeBase64(): String {
    return Base64.encodeToString(this.toByteArray(), Base64.NO_WRAP)
}

fun ResponseBody?.stringSafe(): String? {
    return when (this) {
        is RealResponseBody -> string()
        else -> null
    }
}

suspend inline fun <T> runSuspendCatching(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

suspend fun Call.await(): okhttp3.Response {
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { cancel() } }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    continuation.resume(response) { _, _, _ -> response.close() }
                }
            }
        )
    }
}
