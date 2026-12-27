package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.executionState
import me.rerere.rikkahub.data.ai.tools.sessionReceipt

/** Display-only whitelist. Keep one slot per original part for context controls. Never send
 * provider replay blobs, local execution scopes, delegation stamps or raw server tool blocks. */
internal fun UIMessagePart.publicPart(): UIMessagePart {
    if (metadata == null) when (this) {
        is UIMessagePart.Text, is UIMessagePart.Document, is UIMessagePart.Image, is UIMessagePart.Video,
        is UIMessagePart.Audio, is UIMessagePart.Notice, is UIMessagePart.Reasoning -> return this
        else -> Unit
    }
    val file = (metadata?.get("fileId") as? JsonPrimitive)?.let { JsonObject(mapOf("fileId" to it)) }
    return when (val part = sessionReceipt()) {
        is UIMessagePart.Text -> part.copy(metadata = if (metadata?.get("source") == JsonPrimitive("debug_send")) {
            buildJsonObject { put("source", "debug_send") }
        } else null)
        is UIMessagePart.Document -> part.copy(metadata = file)
        is UIMessagePart.Image -> part.copy(metadata = file)
        is UIMessagePart.Video -> part.copy(metadata = file)
        is UIMessagePart.Audio -> part.copy(metadata = file)
        is UIMessagePart.Notice -> part.copy(metadata = null)
        is UIMessagePart.Reasoning -> part.copy(metadata = null)
        is UIMessagePart.Tool -> UIMessagePart.Tool(
            toolCallId = part.toolCallId, toolName = part.toolName, input = part.input,
            output = part.output.map { it.publicPart() }, approvalState = part.approvalState,
            metadata = buildJsonObject { put("state", part.executionState()) },
            owner = part.owner, retired = part.retired, interactionId = part.interactionId.takeIf { part.isPending },
        )
        is UIMessagePart.ServerTool -> UIMessagePart.ServerTool(part.toolCallId, part.toolName, status = part.status)
        else -> UIMessagePart.Text("")
    }
}
