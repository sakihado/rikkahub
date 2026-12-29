package me.rerere.ai.provider.stream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonObject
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

/** Only text generation. Preserve both the original diagnostic and the HTTP status. */
internal suspend fun OkHttpClient.generateJson(
    request: Request,
    errorMessage: (String) -> String = { it },
): JsonObject = newCall(request).await().use { response ->
    val text = response.body.string()
    if (!response.isSuccessful) throw HttpException(
        errorMessage("Failed to get response: ${response.code} $text"),
        code = runCatching { json.parseToJsonElement(text).parseErrorDetail().code }.getOrNull(),
        rawHttpStatus = response.code,
    )
    val payload = json.parseToJsonElement(text).jsonObject
    val failure = payload["error"]
    if (failure != null && failure !is kotlinx.serialization.json.JsonNull) {
        val detail = payload.parseErrorDetail()
        throw HttpException(errorMessage(detail.message.orEmpty()), detail.code, response.code)
    }
    payload
}

/** Each collection (including a retry) creates a fresh request, credential and decoder. */
internal fun OkHttpClient.streamChunks(
    tag: String,
    decoder: () -> StreamChunkDecoder,
    parseFailure: (String) -> HttpException = { json.parseToJsonElement(it).parseErrorDetail() },
    request: suspend () -> Request,
): Flow<StreamChunk> = callbackFlow {
    val state = decoder()
    val source = newEventSource(request(), object : EventSourceListener() {
        private var status: Int? = null

        override fun onOpen(eventSource: EventSource, response: Response) {
            status = response.code
        }

        override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
            logResponseContent(tag) { "onEvent: $id/$type $data" }
            try {
                val result = state.accept(SseEvent(id, type, data))
                result.chunks.forEach { trySend(it) }
                if (result.completed) close()
            } catch (e: HttpException) {
                close(HttpException(e.message.orEmpty(), e.code, e.rawHttpStatus ?: status))
            } catch (e: Exception) {
                close(e)
            }
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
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
