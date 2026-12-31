package dev.algospider.agent.mcp

import java.nio.charset.StandardCharsets
import kotlinx.coroutines.withTimeout

data class McpPage<T>(val items: List<T>, val nextCursor: String?)

/**
 * Cycle-guarded cursor pagination. Prevents infinite cursor loops, oversized opaque cursors, memory blow-up, and
 * unbounded hangs across tools/resources/prompts discovery.
 */
object McpPagination {
    const val DEFAULT_MAX_PAGES = 100
    const val DEFAULT_MAX_ITEMS = 2_048
    const val DEFAULT_MAX_CURSOR_BYTES = 64 * 1024
    const val DEFAULT_TIMEOUT_MS = 30_000L

    suspend fun <T> collectPaginated(
        method: String,
        maxPages: Int = DEFAULT_MAX_PAGES,
        maxItems: Int = DEFAULT_MAX_ITEMS,
        maxCursorBytes: Int = DEFAULT_MAX_CURSOR_BYTES,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        fetch: suspend (cursor: String?) -> McpPage<T>,
    ): List<T> =
        withTimeout(timeoutMs) {
            val out = mutableListOf<T>()
            val seenCursors = HashSet<String>()
            var cursor: String? = null
            var pages = 0

            while (pages < maxPages && out.size < maxItems) {
                val page = fetch(cursor)
                pages++
                val remaining = maxItems - out.size
                if (page.items.size <= remaining) {
                    out.addAll(page.items)
                } else {
                    out.addAll(page.items.take(remaining))
                    break
                }

                val next = page.nextCursor?.takeIf { it.isNotEmpty() } ?: break
                if (next.toByteArray(StandardCharsets.UTF_8).size > maxCursorBytes) {
                    error("MCP pagination $method exceeded max cursor size ($maxCursorBytes bytes)")
                }
                if (!seenCursors.add(next)) {
                    error("MCP pagination $method detected duplicate cursor loop")
                }
                cursor = next
            }
            out
        }
}
