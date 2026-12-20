package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.ChatDiagnostics
import me.rerere.rikkahub.service.DEBUG_CONVERSATION_TOOL_NAME
import me.rerere.rikkahub.service.DEBUG_SEND_REQUEST_TOOL_NAME
import me.rerere.rikkahub.service.DEBUG_SESSIONS_TOOL_NAME
import me.rerere.rikkahub.service.DEBUG_TRACE_TOOL_NAME
import kotlin.uuid.Uuid

internal fun buildDebugSessionsTool(
    diagnostics: ChatDiagnostics,
    observerId: Uuid,
): Tool = Tool(
    name = DEBUG_SESSIONS_TOOL_NAME,
    description = "List only conversations explicitly authorized for cross-conversation diagnostics. Do not infer or enumerate other chats.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    isReadOnly = true,
    execute = { listOf(UIMessagePart.Text(diagnostics.sessionsJson(observerId))) },
)

internal fun buildDebugConversationTool(
    diagnostics: ChatDiagnostics,
    observerId: Uuid,
): Tool = Tool(
    name = DEBUG_CONVERSATION_TOOL_NAME,
    description = "Read the authorized snapshot. With requestId, check execution separately from dispatch. Optionally wait for completion, failure or tool approval.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("target", buildJsonObject {
                    put("type", "string")
                    put("description", "Authorized short target id, for example d1")
                })
                put("waitSeconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "With requestId wait up to 30 seconds; default 0. Timeout only stops waiting.")
                })
                put("requestId", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional local debug request id to read its receipt")
                })
            },
            required = listOf("target"),
        )
    },
    isReadOnly = true,
    execute = { input ->
        val args = input.jsonObject
        val target = args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val requestId = args["requestId"]?.jsonPrimitive?.contentOrNull
        val wait = args["waitSeconds"]?.jsonPrimitive?.intOrNull ?: 0
        listOf(UIMessagePart.Text(diagnostics.awaitConversation(observerId, target, requestId, wait)))
    },
)

internal fun buildDebugTraceTool(
    diagnostics: ChatDiagnostics,
    observerId: Uuid,
): Tool = Tool(
    name = DEBUG_TRACE_TOOL_NAME,
    description = "Read an ordered, redacted runtime timeline for one authorized target. Missing fields remain unknown.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("target", buildJsonObject {
                    put("type", "string")
                    put("description", "Authorized short target id")
                })
                put("afterSeq", buildJsonObject {
                    put("type", "integer")
                    put("description", "Return events after this sequence number")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum events to return, at most 256")
                })
            },
            required = listOf("target"),
        )
    },
    isReadOnly = true,
    execute = { input ->
        val args = input.jsonObject
        val target = args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val afterSeq = args["afterSeq"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 64
        listOf(UIMessagePart.Text(diagnostics.traceJson(observerId, target, afterSeq, limit)))
    },
)

internal fun buildDebugSendRequestTool(): Tool = Tool(
    name = DEBUG_SEND_REQUEST_TOOL_NAME,
    description = "Request one new plain-text debugging input to one authorized idle target conversation. Requires a local one-time approval or a user-enabled, time-limited grant for this specific target. Do not retry automatically; never use this to call arbitrary APIs, shell commands, tools, or hidden attachments.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("target", buildJsonObject {
                    put("type", "string")
                    put("description", "Authorized short target id from debug_sessions")
                })
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The complete plain-text input to add as one new user message")
                })
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "Short purpose shown on the local approval card")
                })
                put("share_reply", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Request this input’s visible reply only when needed to verify content. Omit or set false for status or timing. Requires local consent covering reply access.")
                })
            },
            required = listOf("target", "text"),
        )
    },
    needsApproval = { true },
    isReadOnly = false,
    execute = { error("debug_send_request is executed only by the dedicated local approval route") },
)
