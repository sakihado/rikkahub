package me.rerere.ai.provider.stream

import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ToolTermination
import me.rerere.ai.provider.toolTermination
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import me.rerere.ai.util.logRequestBody
import me.rerere.ai.util.logResponseContent
import me.rerere.ai.util.parseErrorDetail
import me.rerere.common.http.await
import me.rerere.common.http.sse.newEventSource
import me.rerere.common.http.sse.sseFailureBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener

internal fun Request.Builder.postJson(tag: String, body: JsonObject): Request {
    val text = json.encodeToString(body)
    logRequestBody(tag, "post") { text }
    return post(text.toRequestBody("application/json".toMediaType())).build()
}

/** Keep draining usage snapshots, but never let a trailing success undo a failed candidate. */
internal fun ProviderProtocol.mergeFinish(previous: String?, next: String): String =
    if (previous == null || toolTermination(previous) == ToolTermination.COMPLETE) next else previous

/** Gateways can send a plain JSON refusal instead of the protocol's typed SSE event.
 * Inspect the envelope only: errors inside a tool result are not generation failures. */
internal fun JsonElement.generationError(event: String? = null): HttpException? {
    if (this is JsonArray) return firstNotNullOfOrNull { it.generationError(event) }
    val body = this as? JsonObject ?: return if (event == "error") parseErrorDetail() else null
    fun field(name: String) = (body[name] as? JsonPrimitive)?.content
    val failed = body["error"]?.let { it !is JsonNull } == true || field("status") == "failed" ||
        event == "error" || field("type") == "error" || field("event_type") == "error"
    return if (failed) parseErrorDetail() else null
}

/** Provider preparation can suspend (e.g. account credentials) after the initial check. */
private suspend fun Request.checkedForDispatch(): Request {
    currentCoroutineContext()[GenerationBinding]?.beforeSend?.invoke()
    return this
}

/** Only text generation. Preserve both the original diagnostic and the HTTP status. */
internal suspend fun OkHttpClient.generateJson(
    request: Request,
    errorMessage: (String) -> String = { it },
    validate: (JsonObject) -> Unit = {},
): JsonObject = newCall(request.checkedForDispatch()).await().use { response ->
    val text = response.body.string()
    if (!response.isSuccessful) throw HttpException(
        errorMessage("Failed to get response: ${response.code} $text"),
        code = runCatching { json.parseToJsonElement(text).parseErrorDetail().code }.getOrNull(),
        rawHttpStatus = response.code,
    )
    val payload = json.parseToJsonElement(text)
    try {
        payload.generationError()?.let { throw it }
        payload.jsonObject.also(validate)
    } catch (detail: HttpException) {
        throw HttpException(errorMessage(detail.message.orEmpty()), detail.code, response.code)
    }
}

/** Each collection (including a retry) creates a fresh request, credential and decoder. */
internal fun OkHttpClient.streamChunks(
    tag: String,
    decoder: () -> StreamChunkDecoder,
    parseFailure: (String) -> HttpException = { json.parseToJsonElement(it).parseErrorDetail() },
    request: suspend () -> Request,
): Flow<StreamChunk> = callbackFlow {
    val state = decoder()
    val source = newEventSource(request().checkedForDispatch(), object : EventSourceListener() {
        private var status: Int? = null
        // The SSE reader may drain buffered frames before awaitClose cancels the source.
        private var terminal = false

        override fun onOpen(eventSource: EventSource, response: Response) {
            status = response.code
        }

        override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
            if (terminal) return
            logResponseContent(tag) { "onEvent: $id/$type $data" }
            try {
                val result = state.accept(SseEvent(id, type, data))
                result.chunks.forEach { trySend(it) }
                if (result.completed) {
                    terminal = true
                    close()
                }
            } catch (e: Exception) {
                terminal = true
                close(if (e is HttpException) HttpException(e.message.orEmpty(), e.code, status ?: e.rawHttpStatus) else e)
            }
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            if (terminal) return
            terminal = true
            val detail = response?.sseFailureBody?.let { body ->
                runCatching { body.string().takeIf { it.isNotBlank() }?.let(parseFailure) }.getOrNull()
            }
            // Retain a 200 JSON rejection without turning a transport disconnect into a rejection.
            if (response != null && (!response.isSuccessful || detail != null)) {
                close(HttpException(
                    message = detail?.message ?: "Stream failed: HTTP ${response.code}",
                    code = detail?.code,
                    rawHttpStatus = response.code,
                ))
            } else {
                close(detail ?: t ?: Exception("Stream failed"))
            }
        }

        override fun onClosed(eventSource: EventSource) {
            if (terminal) return
            terminal = true
            try {
                state.onClosed().forEach { trySend(it) }
                close()
            } catch (e: Exception) {
                close(e)
            }
        }
    })
    awaitClose { source.cancel() }
}.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
