@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.llm.providers.providers.shared

import android.util.Log
import dev.algospider.agent.llm.core.KeyCooldownTracker
import dev.algospider.agent.llm.core.RateLimitHeaders
import dev.algospider.agent.llm.models.MessageChunk
import dev.algospider.agent.llm.streaming.parseSseFailure
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

internal class CompatRetrySignal(val error: Throwable) : RuntimeException(error.message, error)

/**
 * Unified, cancellation-safe OkHttp EventSource SSE runner with structured compat-strip retries (eliminating races from
 * launching nested attempts directly inside OkHttp's `onFailure` callback thread).
 */
internal object SseStreamRunner {
    private const val TAG = "SseStreamRunner"

    fun runWithCompatRetries(
        client: OkHttpClient,
        maxCompatLevel: Int,
        providerIdForCooldown: String = "",
        apiKeyUsed: String = "",
        buildRequest: suspend (compatLevel: Int) -> Request,
        onSseEvent:
            (
                compatLevel: Int,
                emittedAnyChunk: Boolean,
                id: String?,
                type: String?,
                data: String,
                emitChunk: (MessageChunk) -> Unit,
                complete: () -> Unit,
                retryCompat: (Throwable) -> Unit,
                fail: (Throwable) -> Unit,
            ) -> Unit,
        shouldRetryHttpFailure:
            (compatLevel: Int, emittedAnyChunk: Boolean, statusCode: Int?, error: Throwable) -> Boolean,
    ): Flow<MessageChunk> = flow {
        var compatLevel = 0
        while (true) {
            val request = buildRequest(compatLevel)
            try {
                streamSingleAttempt(
                        client = client,
                        compatLevel = compatLevel,
                        maxCompatLevel = maxCompatLevel,
                        providerIdForCooldown = providerIdForCooldown,
                        apiKeyUsed = apiKeyUsed,
                        request = request,
                        onSseEvent = onSseEvent,
                        shouldRetryHttpFailure = shouldRetryHttpFailure,
                    )
                    .collect { chunk -> emit(chunk) }
                return@flow
            } catch (retry: CompatRetrySignal) {
                if (compatLevel >= maxCompatLevel) {
                    throw retry.error
                }
                compatLevel++
            }
        }
    }

    private fun streamSingleAttempt(
        client: OkHttpClient,
        compatLevel: Int,
        maxCompatLevel: Int,
        providerIdForCooldown: String,
        apiKeyUsed: String,
        request: Request,
        onSseEvent:
            (
                compatLevel: Int,
                emittedAnyChunk: Boolean,
                id: String?,
                type: String?,
                data: String,
                emitChunk: (MessageChunk) -> Unit,
                complete: () -> Unit,
                retryCompat: (Throwable) -> Unit,
                fail: (Throwable) -> Unit,
            ) -> Unit,
        shouldRetryHttpFailure:
            (compatLevel: Int, emittedAnyChunk: Boolean, statusCode: Int?, error: Throwable) -> Boolean,
    ): Flow<MessageChunk> = callbackFlow {
        val activeSource = AtomicReference<EventSource?>(null)
        val terminated = AtomicBoolean(false)
        val emittedAnyChunk = AtomicBoolean(false)
        val startedAtMs = System.currentTimeMillis()
        val firstEventAtMs = AtomicLong(0L)
        val firstChunkAtMs = AtomicLong(0L)
        val eventCount = AtomicInteger(0)
        val responseStatus = AtomicInteger(0)

        fun logTelemetry(outcome: String, err: Throwable? = null) {
            val totalMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
            val ttftEventMs = firstEventAtMs.get().let { if (it > 0L) it - startedAtMs else -1L }
            val ttftChunkMs = firstChunkAtMs.get().let { if (it > 0L) it - startedAtMs else -1L }
            val errTag = err?.let { " err=${it::class.simpleName}" }.orEmpty()
            runCatching {
                Log.i(
                    TAG,
                    "sse outcome=$outcome host=${request.url.host} path=${request.url.encodedPath} " +
                        "compat=$compatLevel status=${responseStatus.get()} totalMs=$totalMs " +
                        "ttftEventMs=$ttftEventMs ttftChunkMs=$ttftChunkMs events=${eventCount.get()}$errTag",
                )
            }
        }

        fun finishOk() {
            if (terminated.compareAndSet(false, true)) {
                logTelemetry("ok")
                activeSource.getAndSet(null)?.let { runCatching { it.cancel() } }
                close()
            }
        }

        fun finishError(err: Throwable) {
            if (terminated.compareAndSet(false, true)) {
                logTelemetry("error", err)
                activeSource.getAndSet(null)?.let { runCatching { it.cancel() } }
                close(err)
            }
        }

        val listener =
            object : EventSourceListener() {
                override fun onOpen(eventSource: EventSource, response: Response) {
                    responseStatus.set(response.code)
                }

                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    if (terminated.get()) return
                    firstEventAtMs.compareAndSet(0L, System.currentTimeMillis())
                    eventCount.incrementAndGet()
                    onSseEvent(
                        compatLevel,
                        emittedAnyChunk.get(),
                        id,
                        type,
                        data,
                        { chunk ->
                            firstChunkAtMs.compareAndSet(0L, System.currentTimeMillis())
                            emittedAnyChunk.set(true)
                            trySend(chunk)
                        },
                        { finishOk() },
                        { err ->
                            if (compatLevel < maxCompatLevel && !emittedAnyChunk.get()) {
                                finishError(CompatRetrySignal(err))
                            } else {
                                finishError(err)
                            }
                        },
                        { err -> finishError(err) },
                    )
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    if (terminated.get()) return
                    response?.code?.let { responseStatus.set(it) }
                    if (response?.code == 429 && providerIdForCooldown.isNotBlank() && apiKeyUsed.isNotBlank()) {
                        val rl = RateLimitHeaders.parse(response.headers)
                        KeyCooldownTracker.markCooldown(
                            providerId = providerIdForCooldown,
                            apiKey = apiKeyUsed,
                            durationMs = rl.retryAfterMs ?: 30_000L,
                        )
                    }
                    val failure = parseSseFailure(response, t)
                    if (
                        compatLevel < maxCompatLevel &&
                            shouldRetryHttpFailure(compatLevel, emittedAnyChunk.get(), response?.code, failure)
                    ) {
                        finishError(CompatRetrySignal(failure))
                        return
                    }
                    finishError(failure)
                }

                override fun onClosed(eventSource: EventSource) {
                    finishOk()
                }
            }

        val created = EventSources.createFactory(client).newEventSource(request, listener)
        activeSource.set(created)
        if (terminated.get()) {
            runCatching { created.cancel() }
        }

        awaitClose {
            terminated.set(true)
            activeSource.getAndSet(null)?.let { runCatching { it.cancel() } }
        }
    }
}
