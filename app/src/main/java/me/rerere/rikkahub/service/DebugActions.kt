package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.HistoryActionScopes
import me.rerere.rikkahub.data.ai.prefixKey
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonArray
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.ai.ui.ExecutionSource
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.restoreAttachment
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Wire adapter only. Never deserialize arbitrary UIMessageParts, paths, tool approvals or settings. */
internal enum class DebugOperation(val arguments: String) {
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

internal fun JsonObject.stringArg(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content) { "Expected string: $key" }

internal fun JsonObject.intArg(key: String): Int =
    requireNotNull((get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull) { "Expected integer: $key" }

internal fun JsonObject.boolArg(key: String): Boolean =
    requireNotNull((get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull) { "Expected boolean: $key" }

private fun JsonObject.flag(key: String): Boolean = boolArg(key)

internal fun Conversation.messageById(id: Uuid) = requireNotNull(
    getMessageNodeByMessageId(id)?.messages?.firstOrNull { it.id == id }
) { "Unknown message" }

/** Diagnostics may inspect alternatives but cannot expose an excluded original via its parent. */
internal fun Conversation.hiddenFromDebug(id: Uuid): Boolean {
    val excluded = contextState.excludedMessages
    if (id in excluded) return true
    val candidate = getMessageNodeByMessageId(id)?.candidates?.singleOrNull { it.id == id } ?: return false
    return candidate.originalRows().any { it.id in excluded || it.originalSite?.supplement == true && candidate.questionId in excluded }
}

internal fun UIMessagePart.isDebugAttachment() = this is UIMessagePart.Image || this is UIMessagePart.Audio ||
    this is UIMessagePart.Document || this is UIMessagePart.Video

internal fun JsonObject.maintenanceOptions(): MaintenanceOptions {
    // Strict decoding: a misspelled range or protection field must not widen the request.
    val options = getValue("options").jsonObject
    require(options.toString().length <= 24 * 1024)
    return Json.decodeFromJsonElement(options)
}

internal data class DebugCommand(val action: ConversationAction, val preview: String)

/** Show the actual effect of replacing an already queued input; editing never grants a new send. */
internal fun DebugCommand.forQueue(inbox: InboxState): DebugCommand {
    val edit = action as? ConversationAction.EditQueued ?: return this
    val queued = inbox.messages.single { it.id == edit.itemId && !it.isEditing }
    val effect = if (queued.answer) "replace queued outbound message (will send to the displayed model)"
        else "replace queued input (history only)"
    return copy(preview = "$effect\n$preview")
}

internal fun parseDebugCommand(args: JsonObject, chat: Conversation, lookup: (Uuid) -> String?): DebugCommand {
    require(args.toString().length <= 32 * 1024)
    val used = mutableSetOf("target", "reason", "action")
    fun string(key: String) = args.stringArg(key.also { used += it })
    fun id(key: String) = Uuid.parse(string(key))
    fun int(key: String) = args.intArg(key.also { used += it }).also { require(it >= 0) }
    fun bool(key: String) = args.flag(key.also { used += it })
    fun message() = chat.messageById(id("messageId"))
    fun version(messageId: Uuid): String? {
        if (chat.getMessageNodeByMessageId(messageId)?.candidates == null) return null
        val supplied = string("version")
        require(ContextHistory(chat).statusFor(messageId)?.version == supplied) { "Stale selection" }
        return supplied
    }
    val operation = DebugOperation.valueOf(string("action").uppercase())
    val details = mutableListOf<String>()
    fun parts(): List<UIMessagePart> = buildList {
        if ("text" in args) {
            val text = string("text")
            if (text.isNotBlank()) add(UIMessagePart.Text(text))
        }
        if ("attachments" in args) {
            used += "attachments"
            val refs = args["attachments"] as JsonArray
            require(refs.size <= 16)
            for (item in refs) {
                val ref = item.jsonObject
                require(ref.keys == setOf("messageId", "index"))
                val source = chat.messageById(Uuid.parse(ref.stringArg("messageId")))
                require(!chat.hiddenFromDebug(source.id))
                val part = source.parts[ref.intArg("index")]
                require(part.isDebugAttachment())
                details += when (part) {
                    is UIMessagePart.Document -> part.fileName
                    is UIMessagePart.Audio -> "audio"
                    is UIMessagePart.Image -> "image"
                    else -> "video"
                }
                add(part.restoreAttachment())
            }
        }
    }.also { require(!it.isEmptyInputMessage()) }

    val action = when (operation) {
        DebugOperation.SEND -> ConversationAction.Send(parts(), "answer" !in args || bool("answer"))
        DebugOperation.STOP -> ConversationAction.Stop
        DebugOperation.RESUME_QUEUE -> ConversationAction.ResumeQueue
        DebugOperation.REMOVE_QUEUED -> ConversationAction.RemoveQueued(id("itemId"))
        DebugOperation.EDIT_QUEUED -> ConversationAction.EditQueued(id("itemId"), parts())
        DebugOperation.REGENERATE -> message().let { msg ->
            ConversationAction.Regenerate(
                msg.id,
                expectedScope = requireNotNull(chat.regenerateScope(msg.id)) { "Message cannot be regenerated" },
            )
        }
        DebugOperation.CONTINUE -> ConversationAction.Continue(message().id)
        DebugOperation.EDIT -> message().let { ConversationAction.Edit(it.id, parts(), version = version(it.id)) }
        DebugOperation.DELETE -> ConversationAction.Delete(message().id, HistoryActionScopes(chat).truncation)
        DebugOperation.SELECT -> {
            val nodeId = id("nodeId")
            val node = chat.messageNodes.single { it.id == nodeId }
            val index = int("index")
            require(index in node.messages.indices)
            ConversationAction.Select(nodeId, index, version(node.selectedId))
        }
        DebugOperation.FORK -> message().let { msg ->
            ConversationAction.Fork(
                msg.id,
                expectedPrefix = requireNotNull(chat.prefixKey(msg.id)) { "Stale selection" },
            )
        }
        DebugOperation.SET_TITLE -> ConversationAction.SetTitle(string("text").also { require(it.isNotBlank()) })
        DebugOperation.SET_PROMPT -> ConversationAction.SetPrompt(string("text"))
        DebugOperation.CLEAR_PROMPT -> ConversationAction.SetPrompt(null)
        DebugOperation.CONFIGURE -> {
            require(chat.config != null && ("modelId" in args || "reasoning" in args))
            val modelId = if ("modelId" in args) id("modelId") else null
            if (modelId != null) {
                details += requireNotNull(lookup(modelId)) { "请选择可用的聊天模型" }
            }
            ConversationAction.Configure(modelId, if ("reasoning" in args) ReasoningLevel.valueOf(string("reasoning").uppercase()) else null)
        }
        DebugOperation.SEARCH -> {
            require(chat.config != null && ("web" in args || "builtIn" in args))
            ConversationAction.Search(if ("web" in args) bool("web") else null, if ("builtIn" in args) bool("builtIn") else null)
        }
        DebugOperation.CONTEXT -> ConversationAction.Context(ContextCommand(
            messageId = message().id,
            version = string("version"),
            action = ContextAction.valueOf(string("command").uppercase()).also { require(it != ContextAction.READ) },
            index = if ("index" in args) int("index") else -1,
            text = if ("text" in args) string("text") else "",
            trimTools = "trimTools" in args && bool("trimTools"),
        ))
        DebugOperation.POLICY -> {
            val fields = args.keys - used
            require(fields.all { it in setOf("enabled", "triggerTokens", "keepRecentAgentSteps", "targetPercent", "expansionPercent") })
            used += fields
            ConversationAction.Policy(Json.decodeFromJsonElement(JsonObject(args.filterKeys { it in fields })), fields)
        }
        DebugOperation.REVISE, DebugOperation.REMOVE_CHECKPOINT -> ConversationAction.Revise(
            id("checkpointId"), if (operation == DebugOperation.REVISE) string("text") else null, string("version"),
        )
        DebugOperation.MAINTAIN -> {
            used += "options"
            val options = args.maintenanceOptions()
            val confirm = "confirmModel" in args && bool("confirmModel")
            require(!confirm || !options.onlyTools && options.intent in setOf(MaintenanceIntent.SMART, MaintenanceIntent.FINISHED, MaintenanceIntent.TARGET))
            ConversationAction.Maintain(options, string("version").also { require(it.isNotBlank()) }, confirm)
        }
        DebugOperation.TRIM -> ConversationAction.Trim(int("keep"))
        DebugOperation.COMPRESS -> ConversationAction.Compress(if ("text" in args) string("text") else "", int("keep"))
        DebugOperation.COMPACT_ATTACHMENTS -> ConversationAction.CompactAttachments(int("keep"))
        DebugOperation.RESTORE_ATTACHMENT -> message().let {
            val index = int("index")
            require(!chat.hiddenFromDebug(it.id) && it.parts[index].isDebugAttachment())
            ConversationAction.RestoreAttachment(it.id, index, version(it.id))
        }
        DebugOperation.IGNORE_SIGNATURES -> ConversationAction.IgnoreSignatures(message().id, bool("enabled"))
        DebugOperation.DUMP_REQUEST -> ConversationAction.DumpRequest
    }
    require(used.containsAll(args.keys)) { "Unexpected arguments" }
    val preview = buildString {
        append(operation.name.lowercase())
        args.filterKeys { it !in setOf("target", "reason", "action") }.forEach { (key, value) -> append("\n$key: $value") }
        details.forEach { append("\n$it") }
    }
    return DebugCommand(action, preview)
}

/** Bind each approval to the state it operates on, not to streaming text in unrelated messages. */
internal fun ConversationAction.approvalVersion(
    chat: Conversation,
    inbox: InboxState,
    jobToken: Uuid?,
    target: LocalExecutionTarget?,
    scope: String,
    preview: String,
): String {
    fun queued(item: InboxItem): String = when (item) {
        is QueuedMessage -> "${item.id}:${item.isEditing}:${JsonInstant.encodeToString(item.parts)}"
        is QueuedNotice -> "${item.id}:${item.notice.text}"
    }
    return when (this) {
        ConversationAction.Stop -> "stop:$jobToken"
        ConversationAction.ResumeQueue -> "resume:${inbox.paused}:${inbox.items.map(::queued)}"
        is ConversationAction.RemoveQueued -> queued(inbox.items.single { it.id == itemId && (it !is QueuedMessage || !it.isEditing) })
        is ConversationAction.EditQueued -> inbox.messages.single { it.id == itemId && !it.isEditing }.let { item ->
            "${queued(item)}:$scope:${item.answer}:${item.debugRequestId}:${item.editedBy}"
        }
        is ConversationAction.Send -> if (jobToken != null) "queue:$jobToken" else
            chat.debugApprovalKey(target?.model, preview, scope)
        is ConversationAction.SetTitle -> chat.title
        ConversationAction.DumpRequest -> "dump:$scope"
        else -> chat.debugApprovalKey(target?.model, preview, scope)
    }
}

internal fun ConversationAction.blocked(chat: Conversation, running: Boolean, destination: ExecutionSource?) = when (this) {
    is ConversationAction.Send, ConversationAction.Stop, ConversationAction.ResumeQueue,
    is ConversationAction.EditQueued, is ConversationAction.RemoveQueued,
    ConversationAction.DumpRequest -> false
    is ConversationAction.Continue -> messageId != chat.continuableId(destination, running)
    is ConversationAction.Regenerate -> running || chat.isAwaitingToolApproval
    else -> running
}

internal val ConversationAction.requiresModel get() = when (this) {
    is ConversationAction.Send -> answer
    is ConversationAction.Regenerate, is ConversationAction.Continue, is ConversationAction.Compress -> true
    is ConversationAction.Context -> command.action == ContextAction.PREVIEW
    is ConversationAction.Maintain -> options.intent == MaintenanceIntent.HANDOFF || confirmModel
    else -> false
}

internal fun ActionResult.debugResult(): JsonObject? = when {
    context != null && context.text.isNotEmpty() -> buildJsonObject {
        put("text", context.text.take(16_384))
        put("truncated", context.text.length > 16_384)
        put("tokens", context.tokens)
    }
    maintenance != null -> buildJsonObject {
        put("applied", maintenance.canApply && !maintenance.requiresModel)
        put("started", maintenance.requiresModel)
        put("reason", maintenance.reason)
        put("estimatedNetTokens", maintenance.estimatedNetTokens)
    }
    fork != null -> buildJsonObject {
        put("created", true)
        put("title", fork.title)
        put("authorized", false)
    }
    dump != null -> dump
    else -> null
}

/** Preserve the existing in-chat audit label without changing the input text or adding a synthetic part. */
internal fun List<UIMessagePart>.markDebugSource(): List<UIMessagePart> {
    return mapIndexed { index, part ->
        if (index != 0) return@mapIndexed part
        val metadata = JsonObject(part.metadata.orEmpty() + ("source" to JsonPrimitive("debug_send")))
        when (part) {
            is UIMessagePart.Text -> part.copy(metadata = metadata)
            is UIMessagePart.Image -> part.copy(metadata = metadata)
            is UIMessagePart.Audio -> part.copy(metadata = metadata)
            is UIMessagePart.Video -> part.copy(metadata = metadata)
            is UIMessagePart.Document -> part.copy(metadata = metadata)
            else -> part
        }
    }
}
