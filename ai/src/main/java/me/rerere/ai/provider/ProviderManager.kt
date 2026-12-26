package me.rerere.ai.provider

import android.content.Context
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.grok.GrokProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.util.ImageEncodeCache
import okhttp3.OkHttpClient

/** One instance per connection family. Protocol variants belong to that family's adapter. */
class ProviderManager(
    client: OkHttpClient,
    context: Context?,
    accountCredentials: AccountCredentialProvider,
) {
    init {
        context?.let { ImageEncodeCache.init(it.cacheDir) }
    }

    private val openAI = OpenAIProvider(client, context)
    private val google = GoogleProvider(client, context)
    private val claude = ClaudeProvider(client, context)
    private val chatGPT = ChatGPTProvider(client, accountCredentials)
    private val grok = GrokProvider(client, accountCredentials)

    @Suppress("UNCHECKED_CAST")
    fun <T : ProviderSetting> getProviderByType(setting: T): Provider<T> = when (setting) {
        is ProviderSetting.OpenAI -> openAI
        is ProviderSetting.Google -> google
        is ProviderSetting.Claude -> claude
        is ProviderSetting.ChatGPT -> chatGPT
        is ProviderSetting.Grok -> grok
    } as Provider<T>
}
