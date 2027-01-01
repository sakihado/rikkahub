package me.rerere.ai.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ClientCompatRegistry
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.activeClientCompat
import me.rerere.ai.provider.usesResponsesApi
import me.rerere.ai.provider.effectiveHeaders
import me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
import me.rerere.ai.provider.providers.claude.messagesReservedFields
import me.rerere.ai.provider.providers.google.googleReservedFields
import me.rerere.ai.provider.providers.grok.GROK_CAPABILITIES
import me.rerere.ai.provider.providers.openai.responseCapabilities
import me.rerere.common.http.await
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

fun List<CustomHeader>.toHeaders(): Headers {
    return Headers.Builder().apply {
        this@toHeaders
            .filter { it.name.isNotBlank() }
            .forEach {
                add(it.name, it.value)
            }
    }.build()
}

fun ProviderSetting.mergeCustomHeaders(headers: List<CustomHeader> = emptyList()): Headers =
    effectiveHeaders(headers).toHeaders()

fun Request.Builder.configureReferHeaders(
    url: String,
    clientCompat: ClientCompatProfile = ClientCompatProfile.NONE,
): Request.Builder {
    if (clientCompat != ClientCompatProfile.NONE) return this
    val httpUrl = url.toHttpUrl()
    return when (httpUrl.host) {
        "aihubmix.com" -> {
            addHeader("APP-Code", "DKHA9468")
        }

        "openrouter.ai" -> {
            this
                .addHeader("X-Title", "RikkaHub")
                .addHeader("HTTP-Referer", "https://rikka-ai.com")
        }

        else -> this
    }
}

fun Request.Builder.configureSessionHeaders(
    url: String,
    sessionId: String?,
    setting: ProviderSetting? = null,
    explicitHeaders: List<CustomHeader> = emptyList(),
): Request.Builder = apply {
    val compat = setting?.activeClientCompat ?: ClientCompatProfile.NONE
    if (compat != ClientCompatProfile.NONE && setting != null) {
        val userDefined = setting.customHeaders + explicitHeaders
        ClientCompatRegistry.sessionHeadersFor(setting, sessionId).forEach { sessionHeader ->
            if (userDefined.none { it.name.equals(sessionHeader.name, ignoreCase = true) }) {
                header(sessionHeader.name, sessionHeader.value)
            }
        }
        return@apply
    }
    if (sessionId != null) {
        header("X-Session-ID", sessionId)
        if (url.toHttpUrl().host == "opencode.ai") {
            header("x-opencode-session", sessionId)
        }
    }
}

/** 执行请求并读出响应体；不是 2xx 时报错，带上路径、状态码和响应体（不带 query，里面可能有 key） */
internal suspend fun OkHttpClient.fetchBody(request: Request): String = withContext(Dispatchers.IO) {
    newCall(request).await().use { response ->
        val body = response.body.string()
        if (!response.isSuccessful) {
            error("Request to ${request.url.encodedPath} failed: ${response.code} $body")
        }
        body
    }
}

// The model, tool grants and submitted history are selected before encoding, never by
// assistant/model JSON overrides. Other parameters keep the normal recursive merge.
private val generationEnvelope = setOf(
    "model", "stream", "messages", "input", "contents", "tools", "functions", "web_search_options",
    "previous_response_id", "previous_interaction_id",
)

/** Project only the overrides, using the encoder's own constraints and ordered recursive
 * merge. No history, tools or attachments need to be encoded to measure this fragment. */
internal fun ProviderSetting?.generationOverrides(params: TextGenerationParams): JsonObject =
    JsonObject(emptyMap()).withGenerationOptions(params, generationReserved())

internal fun ProviderSetting?.generationReserved(): Set<String> = when (this) {
    is ProviderSetting.OpenAI -> if (usesResponsesApi()) responseCapabilities().reserved else emptySet()
    is ProviderSetting.ChatGPT -> CODEX_CAPABILITIES.reserved
    is ProviderSetting.Grok -> GROK_CAPABILITIES.reserved
    is ProviderSetting.Claude -> messagesReservedFields
    is ProviderSetting.Google -> compatibility.googleReservedFields
    null -> emptySet()
}

internal fun JsonObject.withGenerationOptions(params: TextGenerationParams, reserved: Set<String> = emptySet()): JsonObject =
    mergeCustomBody(params.customBody.filterNot { it.key.lowercase() in generationEnvelope || it.key.lowercase() in reserved })

fun JsonObject.mergeCustomBody(bodies: List<CustomBody>): JsonObject {
    if (bodies.isEmpty()) return this

    val content = toMutableMap()
    bodies.forEach { body ->
        if (body.key.isNotBlank()) {
            // 如果已存在相同键且两者都是JsonObject，则需要递归合并
            val existingValue = content[body.key]
            val newValue = body.value

            if (existingValue is JsonObject && newValue is JsonObject) {
                // 递归合并两个JsonObject
                content[body.key] = mergeJsonObjects(existingValue, newValue)
            } else {
                // 直接替换或添加
                content[body.key] = newValue
            }
        }
    }
    return JsonObject(content)
}

/**
 * 递归合并两个JsonObject
 */
private fun mergeJsonObjects(base: JsonObject, overlay: JsonObject): JsonObject {
    val result = base.toMutableMap()

    for ((key, value) in overlay) {
        val baseValue = result[key]

        result[key] = if (baseValue is JsonObject && value is JsonObject) {
            // 如果两者都是JsonObject，递归合并
            mergeJsonObjects(baseValue, value)
        } else {
            // 否则使用新值替换旧值
            value
        }
    }

    return JsonObject(result)
}

/**
 * 从 JsonElement 中移除或保留指定的键
 * @param keys 要操作的键列表
 * @param keepOnly 如果为 true，则只保留指定的键；如果为 false，则移除指定的键
 * @return 处理后的 JsonElement
 */
fun JsonElement.removeElements(keys: List<String>, keepOnly: Boolean = false): JsonElement {
    return when (this) {
        is JsonObject -> {
            val newContent = if (keepOnly) {
                // 只保留指定的键（且键存在）
                keys.mapNotNull { key ->
                    get(key)?.let { key to it }
                }.toMap()
            } else {
                // 移除指定的键
                toMap().filterKeys { key -> key !in keys }
            }

            // 递归处理嵌套的 JsonElement
            JsonObject(newContent.mapValues { (_, value) ->
                value.removeElements(keys, keepOnly)
            })
        }

        is JsonArray -> {
            JsonArray(map { it.removeElements(keys, keepOnly) })
        }

        else -> this // 基本类型直接返回
    }
}
