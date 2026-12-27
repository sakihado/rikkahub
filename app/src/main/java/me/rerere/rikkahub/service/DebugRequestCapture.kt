package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.agent.StepRequest
import me.rerere.rikkahub.data.model.publicPart
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.HttpUrl
import okhttp3.Request
import okio.Buffer
import java.security.MessageDigest
import kotlin.uuid.Uuid

private const val RAW_BASE64_FOLD_MIN_CHARS = 512
private const val MEDIA_FIELD_BASE64_FOLD_MIN_CHARS = 128
private const val DATA_URI_BASE64_FOLD_MIN_CHARS = 64
private const val MAX_RAW_TEXT_BODY_CHARS = 256 * 1024

private val SESSION_ID_HEADERS = listOf("X-Session-ID", "session-id", "x-grok-conv-id")

private val SAFE_HEADER_NAMES = setOf(
    "x-session-id",
    "x-opencode-session",
    "session-id",
    "x-grok-conv-id",
    "accept",
    "accept-encoding",
    "accept-language",
    "content-type",
    "content-length",
    "user-agent",
    "anthropic-version",
    "anthropic-beta",
    "anthropic-dangerous-direct-browser-access",
    "openai-beta",
    "x-title",
    "http-referer",
    "cache-control",
    "connection",
)

private val SENSITIVE_NAME_TOKENS = listOf(
    "authorization",
    "proxy-authorization",
    "api-key",
    "apikey",
    "x-api-key",
    "x-goog-api-key",
    "token",
    "secret",
    "password",
    "passwd",
    "passphrase",
    "cookie",
    "credential",
    "auth",
    "private_key",
    "private-key",
    "sig",
    "signature",
)

private val SENSITIVE_JSON_KEYS = setOf(
    "signature", "thoughtsignature", "thought_signature", "encrypted_content", "encryptedcontent",
    "reasoning_details", "reasoningdetails", "interactions_signature", "claude_redacted_data", "continuationkey", "executionscope",
    "authorization",
    "proxy-authorization",
    "api_key",
    "apikey",
    "api-key",
    "x-api-key",
    "x-goog-api-key",
    "access_token",
    "refresh_token",
    "id_token",
    "bearer_token",
    "token",
    "client_secret",
    "secret",
    "secret_key",
    "private_key",
    "password",
    "encrypted_password",
    "passphrase",
    "cookie",
)

private val MEDIA_BASE64_KEYS = setOf(
    "data",
    "b64_json",
    "bytes",
    "image_bytes",
    "file_data",
    "inline_data",
)

private val DATA_URI_BASE64_REGEX = Regex(
    pattern = """^data:([^;,]*);base64,([A-Za-z0-9+/=\r\n_-]+)$""",
    option = RegexOption.IGNORE_CASE,
)

private val BASE64_ALPHABET_REGEX = Regex("""^[A-Za-z0-9+/=_-]+$""")

private val INLINE_QUERY_SECRET_REGEX = Regex(
    pattern = """([?&](?:key|api_key|apikey|x-api-key|access_token|refresh_token|token|secret|password|auth|sig|signature)=)([^&"'\s]+)""",
    option = RegexOption.IGNORE_CASE,
)

private val INLINE_AUTH_SCHEME_REGEX = Regex(
    pattern = """(?i)\b(Bearer|Basic|Token|ApiKey)\s+[A-Za-z0-9._~+/=-]{6,}""",
)

private val SECRET_PREFIX_REGEX = Regex(
    pattern = """^(?:sk-[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{12,}|ant-[A-Za-z0-9_-]{8,}|xai-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{12,}|github_pat_[A-Za-z0-9_]{12,}|glpat-[A-Za-z0-9_-]{12,}|eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,})$""",
)

internal data class CapturedDebugRequest(
    val seq: Long,
    val turn: String?,
    val capturedAt: Long,
    val projectedStep: JsonObject? = null,
    val outboundHttp: JsonObject? = null,
)

internal fun extractRequestConversationId(request: Request): Uuid? {
    for (header in SESSION_ID_HEADERS) {
        val raw = request.header(header)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        val parsed = runCatching { Uuid.parse(raw) }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}

internal fun sanitizeHttpUrl(url: HttpUrl): String {
    val builder = url.newBuilder()
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
        builder.username("")
        builder.password("")
    }
    for (paramName in url.queryParameterNames) {
        val lower = paramName.lowercase()
        val values = url.queryParameterValues(paramName)
        val hasSecretName = SENSITIVE_NAME_TOKENS.any { token ->
            lower == "key" || lower == token || lower.contains(token)
        }
        val hasSecretValue = values.any { v -> v != null && looksLikeSecretValue(v) }
        if (hasSecretName || hasSecretValue) {
            builder.removeAllQueryParameters(paramName)
        }
    }
    val cleanBase = builder.build().toString()
    val redactedParams = url.queryParameterNames.filter { paramName ->
        val lower = paramName.lowercase()
        lower == "key" ||
            SENSITIVE_NAME_TOKENS.any { lower == it || lower.contains(it) } ||
            url.queryParameterValues(paramName).any { v -> v != null && looksLikeSecretValue(v) }
    }
    if (redactedParams.isEmpty()) return cleanBase
    val separator = if ('?' in cleanBase) "&" else "?"
    return cleanBase + separator + redactedParams.joinToString("&") { "$it=[REDACTED]" }
}

internal fun isSensitiveHeaderName(name: String): Boolean {
    val lower = name.trim().lowercase()
    if (lower in SAFE_HEADER_NAMES) return false
    if (lower == "key") return true
    return SENSITIVE_NAME_TOKENS.any { token -> lower == token || lower.contains(token) }
}

internal fun looksLikeSecretValue(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return false
    if (INLINE_AUTH_SCHEME_REGEX.containsMatchIn(trimmed)) return true
    if (SECRET_PREFIX_REGEX.matches(trimmed)) return true
    return false
}

internal fun sanitizeHeaderValue(name: String, value: String): String {
    if (isSensitiveHeaderName(name) || looksLikeSecretValue(value)) return "[REDACTED]"
    return redactInlineSecrets(value)
}

internal fun redactInlineSecrets(text: String): String {
    var current = INLINE_QUERY_SECRET_REGEX.replace(text) { "${it.groupValues[1]}[REDACTED]" }
    current = INLINE_AUTH_SCHEME_REGEX.replace(current) { "${it.groupValues[1]} [REDACTED]" }
    return current
}

private fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).toHexString()

private fun foldBase64IfNeeded(raw: String, parentKey: String?): String? {
    val dataUriMatch = DATA_URI_BASE64_REGEX.matchEntire(raw)
    if (dataUriMatch != null) {
        val mime = dataUriMatch.groupValues[1]
        val payload = dataUriMatch.groupValues[2].filterNot { it == '\r' || it == '\n' }
        if (payload.length >= DATA_URI_BASE64_FOLD_MIN_CHARS) {
            return "data:$mime;base64,[BASE64 len=${payload.length} sha256=${sha256Hex(payload)}]"
        }
    }
    val threshold = if (parentKey?.lowercase() in MEDIA_BASE64_KEYS) {
        MEDIA_FIELD_BASE64_FOLD_MIN_CHARS
    } else {
        RAW_BASE64_FOLD_MIN_CHARS
    }
    if (raw.length < threshold) return null
    val compact = if ('\n' in raw || '\r' in raw) raw.filterNot { it == '\r' || it == '\n' } else raw
    if (compact.length < threshold || !BASE64_ALPHABET_REGEX.matches(compact)) return null
    return "[BASE64 len=${compact.length} sha256=${sha256Hex(compact)}]"
}

internal fun sanitizeDebugJsonElement(element: JsonElement, parentKey: String? = null): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.entries.associate { (key, value) ->
            val lower = key.lowercase()
            val sanitized = if (lower in SENSITIVE_JSON_KEYS ||
                (lower == "data" && element["type"] == JsonPrimitive("redacted_thinking"))) {
                JsonPrimitive("[REDACTED]")
            } else {
                sanitizeDebugJsonElement(value, parentKey = key)
            }
            key to sanitized
        }
    )

    is JsonArray -> JsonArray(element.map { sanitizeDebugJsonElement(it, parentKey = parentKey) })

    is JsonPrimitive -> if (!element.isString) {
        element
    } else {
        val str = element.content
        val folded = foldBase64IfNeeded(str, parentKey)
        if (folded != null) {
            JsonPrimitive(folded)
        } else if (looksLikeSecretValue(str)) {
            JsonPrimitive("[REDACTED]")
        } else {
            JsonPrimitive(redactInlineSecrets(str))
        }
    }
}

internal fun sanitizeOutboundHttpRequest(request: Request): JsonObject {
    val sanitizedHeaders = buildJsonObject {
        for (name in request.headers.names().sorted()) {
            val values = request.headers.values(name)
            if (values.size == 1) {
                put(name, sanitizeHeaderValue(name, values.single()))
            } else {
                put(name, JsonArray(values.map { JsonPrimitive(sanitizeHeaderValue(name, it)) }))
            }
        }
    }
    val bodyElement: JsonElement = run {
        val body = request.body ?: return@run JsonNull
        if (body.isOneShot() || body.isDuplex()) {
            return@run JsonPrimitive("[STREAMING_BODY omitted]")
        }
        val mediaType = body.contentType()
        val isTextOrJson = mediaType == null ||
            mediaType.type.equals("text", ignoreCase = true) ||
            mediaType.subtype.contains("json", ignoreCase = true)
        if (!isTextOrJson) {
            return@run JsonPrimitive("[BINARY_BODY contentType=$mediaType contentLength=${body.contentLength()}]")
        }
        val buffer = Buffer()
        body.writeTo(buffer)
        val utf8 = buffer.readUtf8()
        val parsed = runCatching { JsonInstant.parseToJsonElement(utf8) }.getOrNull()
        if (parsed != null) {
            sanitizeDebugJsonElement(parsed)
        } else {
            JsonPrimitive(redactInlineSecrets(utf8.take(MAX_RAW_TEXT_BODY_CHARS)))
        }
    }
    return buildJsonObject {
        put("capturedAt", System.currentTimeMillis())
        put("method", request.method)
        put("url", sanitizeHttpUrl(request.url))
        put("headers", sanitizedHeaders)
        put("body", bodyElement)
    }
}

internal fun StepRequest.toSanitizedProjectedJson(turn: String): JsonObject {
    // Continuation fingerprints and channel snapshots are local history, not diagnostic payload.
    val messagesJson = sanitizeDebugJsonElement(JsonInstant.encodeToJsonElement(messages.map {
        it.copy(executionSegments = emptyList(), resumePoints = emptyList(), emptyRequestSource = null,
            parts = it.parts.map { part -> part.publicPart() })
    }))
    val customHeadersJson = buildJsonArray {
        for (header in params.customHeaders) {
            add(
                buildJsonObject {
                    put("name", header.name)
                    put("value", sanitizeHeaderValue(header.name, header.value))
                }
            )
        }
    }
    val customBodyJson = sanitizeDebugJsonElement(
        JsonObject(params.customBody.associate { it.key to it.value })
    )
    return buildJsonObject {
        put("turn", turn)
        put(
            "model",
            buildJsonObject {
                put("id", params.model.id.toString())
                put("modelId", params.model.modelId)
                put("displayName", params.model.displayName)
            }
        )
        if (params.temperature == null) put("temperature", JsonNull) else put("temperature", params.temperature)
        if (params.topP == null) put("topP", JsonNull) else put("topP", params.topP)
        if (params.maxTokens == null) put("maxTokens", JsonNull) else put("maxTokens", params.maxTokens)
        put("reasoningLevel", params.reasoningLevel.name)
        if (params.sessionId == null) put("sessionId", JsonNull) else put("sessionId", params.sessionId)
        put("customHeaders", customHeadersJson)
        put("customBody", customBodyJson)
        put(
            "tools",
            buildJsonArray {
                for (tool in params.tools) {
                    add(
                        buildJsonObject {
                            put("name", tool.name)
                            put("isReadOnly", tool.isReadOnly)
                        }
                    )
                }
            }
        )
        put("messages", messagesJson)
    }
}
