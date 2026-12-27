package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.Flow
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.mergeCustomHeaders
import okhttp3.Request

interface OpenAIImpl {
    suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult

    suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk>
}

/** Only API-key generation requests. Discovery, quota and fixed account URLs do not use this. */
internal fun Request.Builder.openAIHeaders(
    setting: ProviderSetting.OpenAI,
    params: TextGenerationParams,
    keys: KeyRoulette,
): Request.Builder = headers(setting.mergeCustomHeaders(params.customHeaders))
    .header("Authorization", "Bearer ${keys.next(setting.apiKey, setting.id.toString())}")
    .configureReferHeaders(setting.baseUrl, setting.effectiveClientCompat)
    .configureSessionHeaders(setting.baseUrl, params.sessionId, setting, params.customHeaders)
