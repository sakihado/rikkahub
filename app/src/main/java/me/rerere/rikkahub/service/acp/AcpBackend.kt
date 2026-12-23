package me.rerere.rikkahub.service.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.TurnBackend
import me.rerere.rikkahub.service.TurnEvent
import me.rerere.rikkahub.service.TurnEventSink

/** Never advertise local file/terminal capabilities. Load is an acknowledgement, not a tree import. */
internal class AcpConnection(private val wire: AcpSessionTransport) {
    private var supportsLoad = false

    suspend fun initialize() {
        val hello = setup("initialize", buildJsonObject {
            put("protocolVersion", 1)
            putJsonObject("clientCapabilities") {}
        })
        if (hello["protocolVersion"] != JsonPrimitive(1)) throw AcpException(AcpFailure.VERSION)
        val capabilities = hello["agentCapabilities"] as? JsonObject ?: invalid()
        supportsLoad = capabilities["loadSession"] == JsonPrimitive(true)
    }

    suspend fun session(cwd: String, previous: String?): AcpBackend {
        if (previous != null && !supportsLoad) throw AcpException(AcpFailure.RESET)
        val result = setup(if (previous == null) "session/new" else "session/load", buildJsonObject {
            if (previous != null) put("sessionId", previous)
            put("cwd", cwd)
            putJsonArray("mcpServers") {}
        })
        if (previous != null && "sessionId" in result && result.string("sessionId") != previous) {
            throw AcpException(AcpFailure.RESET)
        }
        return AcpBackend(wire, previous ?: result.required("sessionId"))
    }

    private suspend fun setup(method: String, params: JsonObject): JsonObject = withTimeoutOrNull(30000L) {
        val expected = wire.request(method, params)
        var result: JsonObject? = null
        while (result == null) {
            val frame = wire.frames.receive()
            if (frame["method"] != null) {
                wire.decline(frame)
            } else if (frame["id"] == expected) {
                result = frame.result()
            }
        }
        result
    } ?: disconnected()
}

private fun JsonObject.result(): JsonObject {
    val error = get("error")
    if (error != null) {
        if ((error as? JsonObject)?.get("code") == JsonPrimitive(-32000)) throw AcpException(AcpFailure.AUTH)
        throw AcpException(AcpFailure.RESET)
    }
    return get("result") as? JsonObject ?: invalid()
}

private fun response(id: JsonPrimitive, selection: AcpPermission.Option?) = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    putJsonObject("result") {
        putJsonObject("outcome") {
            put("outcome", if (selection == null) "cancelled" else "selected")
            if (selection != null) put("optionId", selection.id)
        }
    }
}

private suspend fun AcpSessionTransport.decline(frame: JsonObject) {
    val id = frame["id"] as? JsonPrimitive ?: return // notification, including all history replay
    if (frame.string("method") == "session/request_permission") {
        send(response(id, null))
    } else {
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") { put("code", -32601); put("message", "Method not found") }
        })
    }
}

/** Each invocation owns its reducer and typed inbound IDs. Only this loop may answer an RPC. */
internal class AcpBackend(private val wire: AcpSessionTransport, val sessionId: String) : TurnBackend {
    override suspend fun run(messages: List<UIMessage>, sink: TurnEventSink) {
        val user = messages.lastOrNull() ?: invalid()
        if (user.role != MessageRole.USER || user.parts.isEmpty() || user.parts.any { it !is UIMessagePart.Text }) {
            throw AcpException(AcpFailure.TEXT)
        }
        val prompt = buildJsonObject {
            put("sessionId", sessionId)
            putJsonArray("prompt") {
                user.parts.forEach { part ->
                    addJsonObject { put("type", "text"); put("text", (part as UIMessagePart.Text).text) }
                }
            }
        }
        val pending = linkedMapOf<JsonPrimitive, AcpPermission>()
        val seen = mutableSetOf<JsonPrimitive>()
        val mirror = AcpMirror()
        var done = false
        var id: JsonPrimitive? = null
        try {
            id = wire.request("session/prompt", prompt)
            while (true) {
                val first = pending.values.firstOrNull()
                val frame = select<JsonObject?> {
                    wire.frames.onReceive { it }
                    first?.decision?.onAwait { option ->
                        if (option.kind == "allow_once" || option.kind == "allow_always") {
                            val barrier = mirror.barrier(first.toolCallId)
                            sink.onEvent(TurnEvent.PreviewUpdated(barrier))
                            sink.onEvent(TurnEvent.StepCheckpointed(barrier))
                        } else if (option.kind !in setOf("reject_once", "reject_always")) invalid()
                        currentCoroutineContext().ensureActive()
                        // No suspension between claiming the ID and enqueueing its one response.
                        pending.remove(first.rpcId)
                        wire.send(response(first.rpcId, option))
                        sink.onEvent(TurnEvent.RemotePermission(pending.values.firstOrNull()))
                        null
                    }
                } ?: continue
                currentCoroutineContext().ensureActive()
                val method = frame.string("method")
                val params = frame["params"] as? JsonObject
                when {
                    method == null -> {
                        if (frame["id"] != id) continue
                        done = true
                        val stop = frame.result().required("stopReason")
                        val reason = when (stop) {
                            "end_turn", "refusal" -> AgentFinishReason.Completed
                            "max_tokens" -> AgentFinishReason.Truncated
                            "max_turn_requests" -> AgentFinishReason.StepLimitReached
                            "cancelled" -> throw CancellationException("ACP cancelled")
                            else -> invalid()
                        }
                        val terminal = when (stop) {
                            "max_tokens" -> AssistantStopReason.TRUNCATED
                            "max_turn_requests" -> AssistantStopReason.STEP_LIMIT
                            else -> AssistantStopReason.COMPLETED
                        }
                        sink.onEvent(TurnEvent.Finished(mirror.finish(terminal), reason))
                        return
                    }
                    method == "$/cancel_request" && "id" !in frame -> {
                        val cancelled = pending.remove(params?.get("id") as? JsonPrimitive ?: invalid()) ?: continue
                        cancelled.decision.cancel()
                        sink.onEvent(TurnEvent.RemotePermission(pending.values.firstOrNull()))
                        wire.send(response(cancelled.rpcId, null))
                    }
                    params == null || params.string("sessionId") != sessionId -> wire.decline(frame)
                    method == "session/update" && "id" !in frame -> {
                        val update = params["update"] as? JsonObject ?: invalid()
                        if (mirror.update(update)) sink.onEvent(TurnEvent.PreviewUpdated(mirror.message))
                    }
                    method == "session/request_permission" -> {
                        val rpcId = frame["id"] as? JsonPrimitive ?: invalid()
                        if (rpcId == JsonNull || (!rpcId.isString && rpcId.content.toLongOrNull() == null)) invalid()
                        if (!seen.add(rpcId)) continue
                        if (pending.size >= 16) invalid()
                        val request = mirror.permission(rpcId, params)
                        pending[rpcId] = request
                        sink.onEvent(TurnEvent.PreviewUpdated(mirror.message))
                        if (first == null) sink.onEvent(TurnEvent.RemotePermission(request))
                    }
                    else -> wire.decline(frame)
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (pending.isNotEmpty()) {
                    pending.values.forEach { it.decision.cancel() }
                    sink.onEvent(TurnEvent.RemotePermission(null))
                }
                // Bound shutdown even on a wedged or broken pipe. Discard late updates until the
                // matching prompt reply; the host then disposes this entire connection generation.
                withTimeoutOrNull(1200L) {
                    try {
                        if (!done) wire.send(rpc("session/cancel", buildJsonObject { put("sessionId", sessionId) }))
                        pending.keys.forEach { wire.send(response(it, null)) }
                        while (!done) {
                            val late = wire.frames.receive()
                            if (late["method"] == null && late["id"] == id) break
                            if (late["method"] != null && late["id"] !in seen) wire.decline(late)
                        }
                    } catch (_: AcpException) {
                        // The peer may already have gone away. Preserve the original failure.
                    }
                }
            }
        }
    }
}
