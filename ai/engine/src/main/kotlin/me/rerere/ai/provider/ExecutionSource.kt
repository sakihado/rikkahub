package me.rerere.ai.provider

import java.security.MessageDigest
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.util.json

/** Capture the resolved connection and request model, never the owner of a model override.
 * This identifies a continuation domain, not authorization or proof a remote file is reusable.
 * Keep only one opaque digest: no URLs, tenant ids, headers or credentials in the transcript.
 * A configured key pool is one channel; ordinary retries/rotation within it are not handovers. */
fun ProviderSetting.executionSource(model: Model, headers: List<CustomHeader> = model.customHeaders): ExecutionSource {
    val endpoint = when (this) {
        is ProviderSetting.OpenAI -> listOf("openai", baseUrl, requestPath, apiKey)
        is ProviderSetting.Claude -> listOf("claude", baseUrl, apiKey)
        is ProviderSetting.Google -> when {
            !vertexAI -> listOf("google", baseUrl, apiKey)
            useServiceAccount -> listOf("vertex-service", projectId, location, serviceAccountEmail)
            else -> listOf("vertex-key", apiKey)
        }
        is ProviderSetting.Account -> listOf(if (this is ProviderSetting.ChatGPT) "chatgpt" else "grok",
            credential?.let { it.accountId ?: it.email ?: it.accessToken })
    }
    val effective = effectiveHeaders(headers).filter { it.name.isNotBlank() }
    val material = listOf("continuation-v1", id.toString(), json.encodeToString(effective)) + endpoint
    val key = MessageDigest.getInstance("SHA-256").digest(json.encodeToString(material).toByteArray()).toHexString()
    return ExecutionSource(model.id, ModelSnapshot(model.modelId, model.displayName), id, name, requestProtocol().wireId, key)
}
