package me.rerere.rikkahub.service.acp

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.RemoteObservation
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.remoteTranscript
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.ai.changeCandidate
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import kotlin.time.Clock

/** A capability for this exact request, never serialized, never looked up by tool name or call id. */
class AcpPermission internal constructor(
    internal val rpcId: JsonPrimitive,
    val toolCallId: String,
    val title: String,
    val detail: String,
    val options: List<Option>,
) {
    data class Option(val id: String, val kind: String, val name: String)

    internal val decision = CompletableDeferred<Option>()
    internal fun select(option: Option): Boolean = options.any { it === option } && decision.complete(option)
}

internal class AcpMirror {
    var message = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), stopReason = AssistantStopReason.RUNNING)
        private set

    private val positions = mutableMapOf<String, Int>()
    private val details = mutableMapOf<String, String>()

    fun update(update: JsonObject): Boolean {
        when (val type = update.required("sessionUpdate")) {
            "agent_message_chunk", "agent_thought_chunk" -> {
                val block = update["content"] as? JsonObject ?: invalid()
                if (block.string("type") != "text") return false
                val text = block.string("text") ?: invalid()
                if (text.isEmpty()) return false
                append(text, thought = type == "agent_thought_chunk")
            }
            "tool_call", "tool_call_update" -> tool(update)
            else -> return false
        }
        return true
    }

    private fun append(text: String, thought: Boolean) {
        val last = message.parts.lastOrNull()
        val parts = when {
            thought && last is UIMessagePart.Reasoning -> message.parts.dropLast(1) + last.copy(reasoning = last.reasoning + text)
            thought -> message.parts + UIMessagePart.Reasoning(text, finishedAt = null)
            last is UIMessagePart.Text -> message.parts.dropLast(1) + last.copy(text = last.text + text)
            else -> message.finishReasoning().parts + UIMessagePart.Text(text)
        }
        message = message.copy(parts = parts)
    }

    private fun tool(fields: JsonObject): UIMessagePart.Tool {
        val id = fields.required("toolCallId")
        val index = positions.getOrPut(id) { message.parts.size }
        val before = message.parts.getOrNull(index) as? UIMessagePart.Tool
        val prior = before?.metadata
        val title = fields.string("title") ?: prior?.string("title") ?: id
        val status = fields.string("status") ?: prior?.string("status") ?: "pending"
        val terminal = status == "completed" || status == "failed" || status == "cancelled"
        val metadata = buildJsonObject {
            put("title", title)
            put("kind", fields.string("kind") ?: prior?.string("kind") ?: "other")
            put("status", status)
        }
        // Raw inputs belong only in the local review UI, not Web DTOs or logs.
        fields["rawInput"]?.let { details[id] = it.toString() }
        val mirror = UIMessagePart.Tool(
            toolCallId = id,
            toolName = "ACP · $title",
            input = metadata.toString(),
            output = if (terminal) listOf(UIMessagePart.Text(metadata.toString())) else emptyList(),
            metadata = metadata,
            outcomeUnknown = !terminal && before?.outcomeUnknown == true,
            owner = ToolExecutionOwner.ACP_REMOTE_AGENT,
        )
        val parts = message.finishReasoning().parts.toMutableList()
        if (before == null) parts.add(mirror) else parts[index] = mirror
        message = message.copy(parts = parts)
        return mirror
    }

    fun permission(id: JsonPrimitive, params: JsonObject): AcpPermission {
        val call = tool(params["toolCall"] as? JsonObject ?: invalid())
        val options = (params["options"] as? JsonArray ?: invalid()).map {
            val option = it as? JsonObject ?: invalid()
            AcpPermission.Option(option.required("optionId"), option.required("kind"), option.required("name"))
        }
        if (options.isEmpty() || options.distinctBy { it.id }.size != options.size) invalid()
        return AcpPermission(id, call.toolCallId, call.toolName, details[call.toolCallId].orEmpty(), options)
    }

    fun barrier(id: String): UIMessage {
        val index = positions.getValue(id)
        val parts = message.parts.toMutableList()
        parts[index] = (parts[index] as UIMessagePart.Tool).copy(outcomeUnknown = true)
        message = message.copy(parts = parts, committedPartCount = parts.size)
        return message
    }

    fun finish(reason: AssistantStopReason): UIMessage = message.finishReasoning().copy(
        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
        committedPartCount = message.parts.size,
        stopReason = reason,
    )
}

/** The remote mirror may refine a previously observed tool. Keep the old permission fence intact. */
internal fun Conversation.observeRemote(nodeId: Uuid, mirror: UIMessage): Conversation {
    check(config?.acp != null)
    val previous = messageNodes.singleOrNull { it.id == nodeId }?.selectedCandidate
    check(previous == null || previous.id == mirror.id)
    val old = previous?.remoteTranscript()?.parts.orEmpty()
    require(mirror.parts.size >= old.size)
    val changes = mirror.parts.indices.filter { old.getOrNull(it) != mirror.parts[it] }.associateWith { mirror.parts[it] }
    val delta = RemoteObservation(changes, mirror.createdAt, mirror.finishedAt, mirror.stopReason)
    return if (previous == null) {
        addCandidate(nodeId, HistoryCandidate.answer(messageNodes.last().selectedId, mirror.id).append(delta))
    } else changeCandidate(nodeId) { it.append(delta) }
}
