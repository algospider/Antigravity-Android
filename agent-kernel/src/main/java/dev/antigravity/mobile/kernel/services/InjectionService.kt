package dev.antigravity.mobile.kernel.services

import java.util.concurrent.ConcurrentLinkedQueue

enum class InjectionSource {
    USER_STEERING,
    BACKGROUND_COMPLETION,
    SYSTEM_NOTICE,
}

data class PendingInjection(
    val source: InjectionSource,
    val text: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Port of gemini-cli `InjectionService`: allows live user steering mid-run and background shell/subagent completion
 * notifications without cancelling or corrupting the active session.
 */
class InjectionService {
    private val queue = ConcurrentLinkedQueue<PendingInjection>()

    fun addInjection(text: String, source: InjectionSource = InjectionSource.USER_STEERING) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        queue.add(PendingInjection(source = source, text = trimmed))
    }

    fun hasPending(): Boolean = queue.isNotEmpty()

    fun drainAll(): List<PendingInjection> {
        val out = mutableListOf<PendingInjection>()
        while (true) {
            val item = queue.poll() ?: break
            out.add(item)
        }
        return out
    }

    fun drainAndFormatForModel(): String? {
        val items = drainAll()
        if (items.isEmpty()) return null
        return items.joinToString("\n\n") { item ->
            val tag =
                when (item.source) {
                    InjectionSource.USER_STEERING -> "user_steering_update"
                    InjectionSource.BACKGROUND_COMPLETION -> "background_completion"
                    InjectionSource.SYSTEM_NOTICE -> "system_notice"
                }
            "<$tag>\n${item.text}\n</$tag>"
        }
    }
}
