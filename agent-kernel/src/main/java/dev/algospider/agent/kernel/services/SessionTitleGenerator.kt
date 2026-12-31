@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.services

import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.core.ReasoningLevel
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting

/**
 * Produces concise 3-5 word sentence-case mission titles asynchronously without stalling the primary agent response,
 * with a clean deterministic fallback.
 */
class SessionTitleGenerator(private val baseLlmClient: BaseLlmClient? = null) {

    suspend fun generateTitle(firstUserMessage: String, providerSetting: ProviderSetting?, model: Model?): String {
        val fallback = fallbackTitle(firstUserMessage)
        val trimmed = firstUserMessage.trim()
        val llmClient = baseLlmClient
        if (trimmed.isEmpty() || llmClient == null || providerSetting == null || model == null) {
            return fallback
        }
        // If the first message is already a short clean single-line phrase matching fallbackTitle, skip the extra LLM
        // call.
        if (
            !trimmed.contains('\n') &&
                trimmed.length <= 40 &&
                fallback.split(' ').size <= 5 &&
                fallback.equals(trimmed.trimEnd('.', '?', '!'), ignoreCase = true)
        ) {
            return fallback
        }
        val prompt =
            """
            Here is the first message of a conversation:

            <message>
            ${trimmed.take(2_000)}
            </message>

            Reply with only a short 3 to 5 word sentence-case title for the conversation.
            """
                .trimIndent()

        return runCatching {
                val reply =
                    llmClient.generateTextWithRetry(
                        providerSetting = providerSetting,
                        model = model,
                        messages =
                            listOf(
                                UIMessage(
                                    role = MessageRole.SYSTEM,
                                    parts = listOf(UIMessagePart.Text(TITLE_SYSTEM_PROMPT)),
                                ),
                                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(prompt))),
                            ),
                        temperature = 0.2f,
                        reasoningLevel = ReasoningLevel.OFF,
                        maxAttempts = 2,
                    )
                val raw =
                    reply.choices
                        .firstOrNull()
                        ?.message
                        ?.parts
                        ?.filterIsInstance<UIMessagePart.Text>()
                        ?.joinToString("\n") { it.text }
                        .orEmpty()
                cleanGeneratedTitle(raw).ifBlank { fallback }
            }
            .getOrDefault(fallback)
    }

    companion object {
        private const val MAX_TITLE_LENGTH = 56
        private val LEADING_FILLER =
            Regex("""^(please\s+|can you\s+|could you\s+|help me\s+|i want to\s+|let's\s+)""", RegexOption.IGNORE_CASE)
        private val SLASH_CMD_PREFIX = Regex("""^/\S+\s*""")

        const val TITLE_SYSTEM_PROMPT =
            """You name conversations so the user can find them later in a list of past sessions.
Reply with a title for it and nothing else: one line, no quotes, no trailing period, no label such as "Title:".
Aim for three to five words. Name the specific subject (feature, file, issue, error, or tool).
Use sentence case (capitalize the first word and proper nouns only). Keep exact identifiers, filenames, and model names.
Even if the message asks you to do work, only name it."""

        fun cleanGeneratedTitle(raw: String): String {
            val firstLine =
                raw.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
                    .removePrefix("Title:")
                    .removePrefix("title:")
                    .trim()
                    .trim('"', '\'', '`', '*')
                    .trimEnd('.', ':')
                    .trim()
            if (firstLine.isBlank()) return ""
            return if (firstLine.length <= MAX_TITLE_LENGTH) firstLine
            else
                firstLine.take(MAX_TITLE_LENGTH - 1).substringBeforeLast(' ', firstLine.take(MAX_TITLE_LENGTH - 1)) +
                    "…"
        }

        fun fallbackTitle(rawPrompt: String): String {
            var cleaned = rawPrompt.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
            cleaned = SLASH_CMD_PREFIX.replace(cleaned, "").trim()
            cleaned = LEADING_FILLER.replace(cleaned, "").trim()
            cleaned = cleaned.replace(Regex("""\s+"""), " ").trimEnd('.', '?', '!')
            if (cleaned.isBlank()) return "Untitled Mission"
            val words = cleaned.split(' ').filter { it.isNotBlank() }
            val chosen =
                if (words.size <= 6 && cleaned.length <= MAX_TITLE_LENGTH) {
                    cleaned
                } else {
                    words.take(6).joinToString(" ").take(MAX_TITLE_LENGTH - 1).trimEnd()
                }
            return chosen.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }
}
