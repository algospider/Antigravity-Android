@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.services

import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.llm.core.LlmErrorClassification
import dev.algospider.agent.llm.core.LlmFailureKind
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import java.util.concurrent.CopyOnWriteArrayList

sealed interface HookDecision {
    data object Continue : HookDecision

    data class Block(val reason: String, val syntheticOutput: String? = null) : HookDecision

    data class Stop(val reason: String) : HookDecision
}

interface AgentHook {
    val name: String

    suspend fun beforeAgent(prompt: String): HookDecision = HookDecision.Continue

    suspend fun beforeTool(toolName: String, argsJson: String): HookDecision = HookDecision.Continue

    suspend fun afterTool(toolName: String, resultText: String, isError: Boolean) {}

    suspend fun onPreCompress(estimatedTokens: Int) {}

    suspend fun afterAgent(finalText: String) {}
}

/** Extensible pre/post agent & tool lifecycle hooks. */
class HookSystem {
    private val hooks = CopyOnWriteArrayList<AgentHook>()

    fun register(hook: AgentHook) {
        hooks.removeAll { it.name == hook.name }
        hooks.add(hook)
    }

    fun unregister(name: String) {
        hooks.removeAll { it.name == name }
    }

    suspend fun fireBeforeAgent(prompt: String): HookDecision {
        for (hook in hooks) {
            val res = runCatching { hook.beforeAgent(prompt) }.getOrDefault(HookDecision.Continue)
            if (res !is HookDecision.Continue) return res
        }
        return HookDecision.Continue
    }

    suspend fun fireBeforeTool(toolName: String, argsJson: String): HookDecision {
        for (hook in hooks) {
            val res = runCatching { hook.beforeTool(toolName, argsJson) }.getOrDefault(HookDecision.Continue)
            if (res !is HookDecision.Continue) return res
        }
        return HookDecision.Continue
    }

    suspend fun fireAfterTool(toolName: String, resultText: String, isError: Boolean) {
        hooks.forEach { hook -> runCatching { hook.afterTool(toolName, resultText, isError) } }
    }

    suspend fun firePreCompress(estimatedTokens: Int) {
        hooks.forEach { hook -> runCatching { hook.onPreCompress(estimatedTokens) } }
    }

    suspend fun fireAfterAgent(finalText: String) {
        hooks.forEach { hook -> runCatching { hook.afterAgent(finalText) } }
    }
}

data class RoutedTarget(
    val providerSetting: ProviderSetting,
    val model: Model,
    val source: String,
    val reasoningFallbackNoThinking: Boolean = false,
)

/**
 * Selects primary vs fallback model on quota/5xx errors, switches cleanly on Plan Mode or subagent overrides, and
 * toggles single-step non-thinking mode if a restored DeepSeek history lacks `reasoning_content`.
 */
class ModelRouterService(
    private val primaryProvider: ProviderSetting,
    private val primaryModel: Model,
    private val fallbackProvider: ProviderSetting? = null,
    private val fallbackModel: Model? = null,
    private val fastProvider: ProviderSetting? = null,
    private val fastModel: Model? = null,
) {
    @Volatile private var usingFallback = false

    @Volatile private var disableThinkingHistoryReplay = false

    fun selectActiveTarget(approvalMode: ApprovalMode): RoutedTarget {
        if (usingFallback && fallbackProvider != null && fallbackModel != null) {
            return RoutedTarget(
                providerSetting = fallbackProvider,
                model = fallbackModel,
                source = "fallback:${fallbackModel.modelId}",
                reasoningFallbackNoThinking = disableThinkingHistoryReplay,
            )
        }
        return RoutedTarget(
            providerSetting = primaryProvider,
            model = primaryModel,
            source = "primary:${approvalMode.name.lowercase()}:${primaryModel.modelId}",
            reasoningFallbackNoThinking = disableThinkingHistoryReplay,
        )
    }

    fun selectSummarizerTarget(approvalMode: ApprovalMode): RoutedTarget {
        if (fastProvider != null && fastModel != null) {
            return RoutedTarget(
                providerSetting = fastProvider,
                model = fastModel,
                source = "fast_summarizer:${fastModel.modelId}",
                reasoningFallbackNoThinking = false,
            )
        }
        return selectActiveTarget(approvalMode)
    }

    fun tryRecoverFromFailure(classification: LlmErrorClassification): Boolean {
        if (
            (classification.kind == LlmFailureKind.DEEPSEEK_REASONING_MISSING ||
                classification.kind == LlmFailureKind.THINKING_SIGNATURE_400) && !disableThinkingHistoryReplay
        ) {
            disableThinkingHistoryReplay = true
            return true
        }
        if (
            (classification.needsFallback ||
                classification.kind == LlmFailureKind.QUOTA_EXHAUSTED ||
                classification.kind == LlmFailureKind.BILLING_402) &&
                !usingFallback &&
                fallbackProvider != null &&
                fallbackModel != null
        ) {
            usingFallback = true
            return true
        }
        return false
    }

    fun isReasoningReplayDisabled(): Boolean = disableThinkingHistoryReplay

    fun forSubagentOverride(modelOverride: String?): ModelRouterService {
        val clean = modelOverride?.trim()?.takeIf { it.isNotEmpty() } ?: return this
        val matched =
            primaryProvider.models.firstOrNull {
                it.modelId.equals(clean, ignoreCase = true) || it.displayName.equals(clean, ignoreCase = true)
            }
        val resolvedModel = matched ?: primaryModel.copy(modelId = clean, displayName = clean)
        return ModelRouterService(
            primaryProvider = primaryProvider,
            primaryModel = resolvedModel,
            fallbackProvider = fallbackProvider,
            fallbackModel = fallbackModel,
        )
    }
}
