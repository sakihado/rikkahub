package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextResponse
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import kotlin.uuid.Uuid

/** Domain commands. Clients supply a conversation separately; no command can redirect its target. */
internal sealed interface ConversationAction {
    // The UI relies on taking the queue/job slot before returning to the caller.
    sealed interface Immediate : ConversationAction
    data class Send(val parts: List<UIMessagePart>, val answer: Boolean = true) : Immediate
    data class Regenerate(val messageId: Uuid) : Immediate
    data class Continue(val messageId: Uuid) : Immediate
    data class RemoveQueued(val itemId: Uuid) : Immediate
    data class EditQueued(val itemId: Uuid, val parts: List<UIMessagePart>) : Immediate
    data object ResumeQueue : Immediate
    data object Stop : ConversationAction
    data class Edit(val messageId: Uuid, val parts: List<UIMessagePart>) : ConversationAction
    data class Delete(val messageId: Uuid, val failIfMissing: Boolean = true) : ConversationAction
    data class Fork(val messageId: Uuid) : ConversationAction
    data class Select(val nodeId: Uuid, val index: Int) : ConversationAction
    data class SetTitle(val title: String) : ConversationAction
    data class SetPrompt(val text: String?) : ConversationAction
    data class Configure(
        val modelId: Uuid? = null,
        val reasoning: ReasoningLevel? = null,
        val mcpServers: Set<Uuid>? = null,
    ) : ConversationAction
    data class Search(val web: Boolean?, val builtIn: Boolean?) : ConversationAction
    data class Context(val command: ContextCommand) : ConversationAction
    data class Policy(val policy: ConversationContextPolicy) : ConversationAction
    data class Revise(val checkpoint: Uuid, val text: String?, val version: String) : ConversationAction
    data class Trim(val keep: Int) : ConversationAction
    data class Compress(val instructions: String, val keep: Int) : ConversationAction
    data class CompactAttachments(val keep: Int) : ConversationAction
    data class RestoreAttachment(val messageId: Uuid, val index: Int) : ConversationAction
    data class IgnoreSignatures(val messageId: Uuid, val ignored: Boolean) : ConversationAction
    data object DumpRequest : ConversationAction
}

/** True when an action must always be approved manually one shot on device, ignoring active leases. */
internal val ConversationAction.requiresManualSingleApproval: Boolean
    get() = this is ConversationAction.DumpRequest

internal data class ActionResult(
    val context: ContextResponse? = null,
    val fork: Conversation? = null,
    val dump: JsonObject? = null,
)

/** Same scheduler for Android, Web and approved automation. requestId is a receipt, never permission. */
internal fun ChatService.submit(id: Uuid, action: ConversationAction.Immediate, requestId: String? = null) {
    when (action) {
        is ConversationAction.Send -> sendMessage(id, action.parts, action.answer, requestId)
        is ConversationAction.Regenerate -> regenerateAtMessage(id, action.messageId, requestId)
        is ConversationAction.Continue -> continueFromBreakpoint(id, action.messageId, requestId)
        is ConversationAction.RemoveQueued -> removeInboxItem(id, action.itemId)
        is ConversationAction.EditQueued -> finishEditQueuedMessage(id, action.itemId, action.parts)
        ConversationAction.ResumeQueue -> resumeInbox(id)
    }
}

internal suspend fun ChatService.perform(id: Uuid, action: ConversationAction, requestId: String? = null): ActionResult {
    when (action) {
        is ConversationAction.Immediate -> submit(id, action, requestId)
        ConversationAction.Stop -> stopGeneration(id)
        is ConversationAction.Edit -> editMessage(id, action.messageId, action.parts)
        is ConversationAction.Delete -> deleteMessage(id, action.messageId, action.failIfMissing)
        is ConversationAction.Select -> selectMessageNode(id, action.nodeId, action.index)
        is ConversationAction.Fork -> return ActionResult(fork = forkConversationAtMessage(id, action.messageId))
        is ConversationAction.SetTitle -> updateTitle(id, action.title)
        is ConversationAction.SetPrompt -> updateConversationSystemPrompt(id, action.text)
        is ConversationAction.Configure -> updateChatAssistant(id) { assistant ->
            assistant.copy(
                chatModelId = action.modelId ?: assistant.chatModelId,
                reasoningLevel = action.reasoning ?: assistant.reasoningLevel,
                mcpServers = action.mcpServers ?: assistant.mcpServers,
            )
        }
        is ConversationAction.Search -> updateChatSearch(id, action.web, action.builtIn)
        is ConversationAction.Context -> return ActionResult(context = manageContext(id, action.command))
        is ConversationAction.Policy -> updateContextPolicy(id, action.policy)
        is ConversationAction.Revise -> reviseCheckpoint(id, action.checkpoint, action.text, action.version)
        is ConversationAction.Trim -> trimHistory(id, action.keep).getOrThrow()
        is ConversationAction.Compress -> compressConversation(id, action.instructions, action.keep, requestId).getOrThrow()
        is ConversationAction.CompactAttachments -> compactAttachments(id, action.keep).getOrThrow()
        is ConversationAction.RestoreAttachment -> restoreAttachment(id, action.messageId, action.index).getOrThrow()
        is ConversationAction.IgnoreSignatures -> setGoogleThoughtSignaturesIgnored(id, action.messageId, action.ignored).getOrThrow()
        ConversationAction.DumpRequest -> error("dump_request requires dedicated cross-session approval")
    }
    return ActionResult()
}
