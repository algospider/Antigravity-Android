package dev.algospider.agent.llm.core

import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.registry.ModelsDevCatalog
import kotlin.math.ceil

/**
 * Context and output token limits for all supported OpenAI, Claude, DeepSeek, Qwen, and Gemma model families in Botix.
 */
object TokenLimits {
    const val DEFAULT_TOKEN_LIMIT = 1_048_576
    const val DEFAULT_OUTPUT_TOKEN_LIMIT = 65_536
    const val GEMMA_4_TOKEN_LIMIT = 256_000
    const val CLAUDE_DEFAULT_TOKEN_LIMIT = 200_000
    const val DEEPSEEK_DEFAULT_TOKEN_LIMIT = 128_000
    const val OPENAI_DEFAULT_TOKEN_LIMIT = 128_000
    const val GPT5_TOKEN_LIMIT = 400_000

    fun tokenLimit(modelId: String): Int {
        ModelsDevCatalog.lookupContextLimit(modelId)?.let {
            return it
        }
        val m = modelId.trim().lowercase()
        return when {
            m.isEmpty() -> DEFAULT_TOKEN_LIMIT
            m.contains("gemma-4") || m.contains("gemma4") -> GEMMA_4_TOKEN_LIMIT
            m.contains("gemma") -> 128_000
            m.contains("gemini") -> DEFAULT_TOKEN_LIMIT
            m.contains("claude") -> if (m.contains("1m")) 1_000_000 else CLAUDE_DEFAULT_TOKEN_LIMIT
            m.contains("deepseek") -> DEEPSEEK_DEFAULT_TOKEN_LIMIT
            m.contains("gpt-5") || m.contains("gpt-6") || m.contains("o3") || m.contains("o4") -> GPT5_TOKEN_LIMIT
            m.contains("gpt-4.1") -> 1_047_576
            m.contains("gpt-4") || m.contains("o1") -> OPENAI_DEFAULT_TOKEN_LIMIT
            m.contains("nemotron-3") || m.contains("kimi-k2") -> 256_000
            m.contains("kilo-auto") || m.contains("kilo/") -> 200_000
            m.contains("nemotron") || m.contains("llama-3") || m.contains("llama-4") || m.contains("grok") -> 128_000
            m.contains("qwen3") || m.contains("qwen-3") || m.contains("qwen-plus") || m.contains("qwen-max") -> 128_000
            else -> DEFAULT_TOKEN_LIMIT
        }
    }

    fun outputTokenLimit(modelId: String): Int {
        val m = modelId.trim().lowercase()
        return when {
            m.contains("gemini-2.5") ||
                m.contains("gemini-3") ||
                m.contains("gemini-pro-latest") ||
                m.contains("gemini-flash-latest") -> DEFAULT_OUTPUT_TOKEN_LIMIT
            m.contains("gemini") -> 8_192
            m.contains("claude-3-7") ||
                m.contains("claude-sonnet-4") ||
                m.contains("claude-opus-4") ||
                m.contains("claude-haiku-4") ||
                m.contains("claude-4") -> 64_000
            m.contains("claude") -> 8_192
            m.contains("deepseek-reasoner") || m.contains("deepseek-r1") || m.contains("deepseek-v4") -> 32_768
            m.contains("deepseek") -> 16_384
            m.contains("gpt-5") || m.contains("gpt-6") || m.contains("o3") || m.contains("o4") -> 100_000
            m.contains("kimi-k2") || m.contains("glm-5") || m.contains("qwen3") -> 32_768
            else -> 16_384
        }
    }
}

/**
 * Fast, synchronous token estimator: counts ASCII vs CJK/Unicode text weight and estimates fixed budgets for multimodal
 * parts.
 */
object TokenEstimator {
    private const val IMAGE_TOKEN_ESTIMATE = 258
    private const val AUDIO_TOKEN_ESTIMATE = 512
    private const val DOCUMENT_TOKEN_ESTIMATE = 1_024

    fun estimateTextTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var total = 0f
        for (ch in text) {
            total +=
                when {
                    ch.code <= 0x7f -> 0.25f
                    else -> 1.1f
                }
        }
        return ceil(total).toInt().coerceAtLeast(1)
    }

    @Suppress("DEPRECATION")
    fun estimatePartTokens(part: UIMessagePart): Int =
        when (part) {
            is UIMessagePart.Text -> estimateTextTokens(part.text)
            is UIMessagePart.Reasoning -> estimateTextTokens(part.reasoning)
            is UIMessagePart.Image -> IMAGE_TOKEN_ESTIMATE
            is UIMessagePart.Audio -> AUDIO_TOKEN_ESTIMATE
            is UIMessagePart.Video -> DOCUMENT_TOKEN_ESTIMATE
            is UIMessagePart.Document -> DOCUMENT_TOKEN_ESTIMATE + estimateTextTokens(part.fileName)
            is UIMessagePart.Tool -> {
                val base = estimateTextTokens(part.toolName) + estimateTextTokens(part.input) + 32
                val out = part.output.sumOf { estimatePartTokens(it) }
                base + out
            }
            is UIMessagePart.StepStart,
            is UIMessagePart.StepFinish,
            is UIMessagePart.Search -> 0
            is UIMessagePart.ToolCall,
            is UIMessagePart.ToolResult -> estimateTextTokens(part.toString()) + 16
        }

    fun estimateMessageTokens(message: UIMessage): Int = 4 + message.parts.sumOf { estimatePartTokens(it) }

    fun estimateMessagesTokens(
        messages: List<UIMessage>,
        systemPrompt: String = "",
        toolsOverheadTokens: Int = 0,
    ): Int = estimateTextTokens(systemPrompt) + toolsOverheadTokens + messages.sumOf { estimateMessageTokens(it) }
}
