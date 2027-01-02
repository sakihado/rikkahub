package me.rerere.rikkahub.service

const val DEBUG_SESSIONS_TOOL_NAME = "debug_sessions"
const val DEBUG_CONVERSATION_TOOL_NAME = "debug_conversation"
const val DEBUG_TRACE_TOOL_NAME = "debug_trace"
const val DEBUG_RENDER_TOOL_NAME = "debug_render"
const val DEBUG_READ_TOOL_NAME = "debug_read"
const val DEBUG_ACTION_TOOL_NAME = "debug_action"

enum class DebugView { MESSAGES, MESSAGE, QUEUE, CONFIG, CONTEXT, MAINTENANCE, HANDOFF, REQUEST, DUMP, RESEARCH }

/** Wire adapter only. Never deserialize arbitrary UIMessageParts, paths, tool approvals or settings. */
enum class DebugOperation(val arguments: String) {
    SEND("text and/or attachments, answer=true (false adds only)"),
    STOP(""), RESUME_QUEUE(""), REMOVE_QUEUED("itemId"), EDIT_QUEUED("itemId, text and/or attachments"),
    REGENERATE("messageId"), CONTINUE("messageId of resumable tail"),
    EDIT("messageId, version for v2, replacement text and/or attachments"), DELETE("messageId"),
    SELECT("nodeId, index, selected context.version for v2"), FORK("messageId; the new chat is not authorized"),
    SET_TITLE("text"), SET_PROMPT("text"), CLEAR_PROMPT(""),
    CONFIGURE("modelId and/or reasoning"), SEARCH("web and/or builtIn"),
    CONTEXT("messageId, version, command, optional index/text/trimTools"),
    POLICY("partial: enabled, triggerTokens, keepRecentAgentSteps (0 = adaptive), targetPercent (60/70/75/80/90/95), expansionPercent (0/10/25/50/66)"),
    REVISE("checkpointId, version=branchVersion, text"), REMOVE_CHECKPOINT("checkpointId, version=branchVersion"),
    MAINTAIN("options and version from debug_read maintenance; confirmModel=true for a paid SMART, FINISHED or TARGET plan"),
    TRIM("keep"), COMPRESS("keep, optional text instructions"), COMPACT_ATTACHMENTS("keep"),
    RESTORE_ATTACHMENT("messageId, index, version for v2"), IGNORE_SIGNATURES("messageId, enabled"),
    DUMP_REQUEST("no extra fields; manual single-shot approval only, exports sanitized StepRequest + outbound HTTP JSON"),
}
