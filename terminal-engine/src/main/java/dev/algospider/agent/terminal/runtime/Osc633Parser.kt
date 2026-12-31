package dev.algospider.agent.terminal.runtime

sealed interface Osc633Event {
    data object PromptStart : Osc633Event

    data object CommandStart : Osc633Event

    data object CommandExecuted : Osc633Event

    data class CommandFinished(val exitCode: Int?) : Osc633Event

    data class CommandLine(val command: String, val nonce: String? = null) : Osc633Event

    data class Property(val key: String, val value: String) : Osc633Event
}

enum class PromptWaitConfidence {
    NONE,
    WEAK,
    STRONG,
}

/**
 * Stateful chunk-boundary-safe OSC 633 shell integration sequence parser + interactive prompt heuristic classifier.
 */
class Osc633StreamParser(private val maxPendingBytes: Int = 64 * 1024) {

    data class FeedResult(val cleanText: String, val events: List<Osc633Event>)

    private val pendingEscBuf = StringBuilder()
    private var inOsc633 = false
    private var pendingStEsc = false

    fun feed(chunk: String): FeedResult {
        if (chunk.isEmpty()) return FeedResult("", emptyList())
        val visible = StringBuilder(chunk.length)
        val events = mutableListOf<Osc633Event>()

        var i = 0
        while (i < chunk.length) {
            val ch = chunk[i]
            if (inOsc633) {
                if (pendingStEsc) {
                    pendingStEsc = false
                    if (ch == '\\') {
                        inOsc633 = false
                        parseOsc633Payload(pendingEscBuf.toString())?.let(events::add)
                        pendingEscBuf.setLength(0)
                        i++
                        continue
                    } else {
                        // False alarm ESC inside payload; reset and treat ESC as aborted sequence.
                        inOsc633 = false
                        pendingEscBuf.setLength(0)
                    }
                } else if (ch == '\u0007') {
                    inOsc633 = false
                    parseOsc633Payload(pendingEscBuf.toString())?.let(events::add)
                    pendingEscBuf.setLength(0)
                    i++
                    continue
                } else if (ch == '\u001B') {
                    pendingStEsc = true
                    i++
                    continue
                } else {
                    if (pendingEscBuf.length < maxPendingBytes) {
                        pendingEscBuf.append(ch)
                    } else {
                        inOsc633 = false
                        pendingEscBuf.setLength(0)
                    }
                    i++
                    continue
                }
            }

            if (pendingEscBuf.isNotEmpty() || ch == '\u001B') {
                pendingEscBuf.append(ch)
                val cur = pendingEscBuf.toString()
                if (OSC_633_PREFIX.startsWith(cur)) {
                    if (cur == OSC_633_PREFIX) {
                        inOsc633 = true
                        pendingEscBuf.setLength(0)
                    }
                } else {
                    visible.append(cur)
                    pendingEscBuf.setLength(0)
                }
            } else {
                visible.append(ch)
            }
            i++
        }

        return FeedResult(visible.toString(), events)
    }

    private fun parseOsc633Payload(payload: String): Osc633Event? {
        if (payload.isEmpty()) return null
        return when (payload[0]) {
            'A' -> Osc633Event.PromptStart
            'B' -> Osc633Event.CommandStart
            'C' -> Osc633Event.CommandExecuted
            'D' -> {
                val exit = payload.substringAfter(';', "").trim().toIntOrNull()
                Osc633Event.CommandFinished(exit)
            }
            'E' -> {
                val body = payload.removePrefix("E").removePrefix(";")
                val semi = body.indexOf(';')
                val rawCmd = if (semi >= 0) body.substring(0, semi) else body
                val nonce = if (semi >= 0) body.substring(semi + 1).ifBlank { null } else null
                Osc633Event.CommandLine(unescapeOsc(rawCmd), nonce)
            }
            'P' -> {
                val kv = payload.removePrefix("P").removePrefix(";")
                val eq = kv.indexOf('=')
                if (eq > 0) Osc633Event.Property(kv.substring(0, eq), unescapeOsc(kv.substring(eq + 1))) else null
            }
            else -> null
        }
    }

    private fun unescapeOsc(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) {
                when {
                    raw.startsWith("\\x3b", i, ignoreCase = true) -> {
                        sb.append(';')
                        i += 4
                    }
                    raw.startsWith("\\x0a", i, ignoreCase = true) -> {
                        sb.append('\n')
                        i += 4
                    }
                    raw[i + 1] == '\\' -> {
                        sb.append('\\')
                        i += 2
                    }
                    else -> {
                        sb.append(raw[i])
                        i++
                    }
                }
            } else {
                sb.append(raw[i])
                i++
            }
        }
        return sb.toString()
    }

    companion object {
        private const val OSC_633_PREFIX = "\u001B]633;"

        private val STRONG_PROMPT_REGEX =
            Regex(
                """(?:password\s*[:?]|passphrase\s*[:?]|enter .*[:?]|continue\s*\?\s*\[[yYnN/]+\]|\[[yYnN]/[nNyY]\]|\(yes/no(?:/\[fingerprint\])?\)\??|>>>|\.\.\.|\(gdb\)|[$#❯➜])\s*$""",
                RegexOption.IGNORE_CASE,
            )
        private val WEAK_PROMPT_REGEX = Regex("""[>%:?]\s?$""")

        /** Classifies whether the trailing line of a command stream is waiting on user/TTY input. */
        fun classifyPromptWait(recentOutput: String): PromptWaitConfidence {
            val clean = TerminalTelemetry.stripAnsi(recentOutput)
            val lastLine = clean.substringAfterLast('\n')
            if (lastLine.isBlank()) return PromptWaitConfidence.NONE
            return when {
                STRONG_PROMPT_REGEX.containsMatchIn(lastLine) -> PromptWaitConfidence.STRONG
                WEAK_PROMPT_REGEX.containsMatchIn(lastLine) -> PromptWaitConfidence.WEAK
                else -> PromptWaitConfidence.NONE
            }
        }
    }
}
