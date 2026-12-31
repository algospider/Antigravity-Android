package dev.algospider.agent.llm.streaming

import android.content.Context
import dev.algospider.agent.llm.core.KeyCooldownTracker
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

interface KeyRoulette {
    fun next(keys: String, providerId: String = ""): String

    companion object {
        fun default(): KeyRoulette = DefaultKeyRoulette()

        /**
         * Persistent LRU + cooldown-aware rotation across multiple API keys without blocking caller threads on disk IO.
         */
        fun lru(context: Context): KeyRoulette = LruKeyRoulette(context.applicationContext)
    }
}

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex()

private fun splitKey(key: String): List<String> =
    key.split(SPLIT_KEY_REGEX).map { it.trim() }.filter { it.isNotBlank() }.distinct()

private class DefaultKeyRoulette : KeyRoulette {
    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys
        val healthy = keyList.filterNot { KeyCooldownTracker.isCoolingDown(providerId, it) }
        val pool = healthy.ifEmpty { keyList }
        return pool.random()
    }
}

private const val LRU_CACHE_FILE = "lru_key_roulette.json"
private const val EXPIRE_DURATION_MS = 24 * 60 * 60 * 1000L

private typealias LruCache = Map<String, Map<String, Long>>

private class LruKeyRoulette(private val context: Context) : KeyRoulette {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memoryLock = Any()
    private val memoryCache = ConcurrentHashMap<String, MutableMap<String, Long>>()

    @Volatile private var loaded = false
    private val flushScheduled = AtomicBoolean(false)

    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys

        synchronized(memoryLock) {
            ensureLoadedLocked()
            val now = System.currentTimeMillis()
            val providerCache =
                (memoryCache[providerId] ?: mutableMapOf())
                    .filter { (k, lastUsed) -> k in keyList && now - lastUsed < EXPIRE_DURATION_MS }
                    .toMutableMap()

            val healthy = keyList.filterNot { KeyCooldownTracker.isCoolingDown(providerId, it, now) }
            val candidates = healthy.ifEmpty { keyList }
            val selected =
                candidates.firstOrNull { it !in providerCache }
                    ?: candidates.minByOrNull { providerCache[it] ?: 0L }
                    ?: return ""

            providerCache[selected] = now
            memoryCache[providerId] = providerCache

            memoryCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
            }
            schedulePersistLocked()
            return selected
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        runCatching {
            val file = File(context.cacheDir, LRU_CACHE_FILE)
            if (file.exists()) {
                val decoded = Json.decodeFromString<LruCache>(file.readText())
                decoded.forEach { (id, map) -> memoryCache[id] = map.toMutableMap() }
            }
        }
    }

    private fun schedulePersistLocked() {
        if (!flushScheduled.compareAndSet(false, true)) return
        ioScope.launch {
            delay(250L)
            flushScheduled.set(false)
            val snapshot: LruCache = synchronized(memoryLock) { memoryCache.mapValues { (_, v) -> v.toMap() } }
            runCatching {
                val target = File(context.cacheDir, LRU_CACHE_FILE)
                val tmp = File(context.cacheDir, "$LRU_CACHE_FILE.tmp")
                tmp.writeText(Json.encodeToString(snapshot))
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }
    }
}
