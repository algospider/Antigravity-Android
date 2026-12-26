@file:OptIn(ExperimentalUuidApi::class)

package dev.antigravity.mobile.llm.providers.providers.openai

import dev.antigravity.mobile.llm.models.MessageChunk
import dev.antigravity.mobile.llm.models.UIMessage
import dev.antigravity.mobile.llm.providers.ProviderSetting
import dev.antigravity.mobile.llm.providers.TextGenerationParams
import kotlin.uuid.ExperimentalUuidApi
import kotlinx.coroutines.flow.Flow

interface OpenAIImpl {
    suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk

    suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk>
}
