package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation

/** Rebase only changes made by a deferred publication (opening or context) and the folder
 * checked by storage. Original deltas are already published and own their rollback. */
fun Conversation.mergeAfterWrite(base: Conversation, live: Conversation, opening: Boolean): Conversation {
    if (live === base) return this
    if (this === base) return live
    val before = base.contextState
    val now = live.contextState
    val saved = contextState
    val context = when {
        saved == before -> now
        now == before -> saved
        else -> saved.copy(
            policy = if (now.policy == before.policy) saved.policy else now.policy,
            regeneratingReplyId = if (now.regeneratingReplyId == before.regeneratingReplyId) saved.regeneratingReplyId else now.regeneratingReplyId,
            ignoreSignatures = mergeSet(before.ignoreSignatures, saved.ignoreSignatures, now.ignoreSignatures),
            omitted = mergeSet(before.omitted, saved.omitted, now.omitted),
            retain = mergeSet(before.retain, saved.retain, now.retain),
        )
    }
    return live.copy(
        messageNodes = when {
            !opening -> live.messageNodes
            live.messageNodes === base.messageNodes -> messageNodes
            else -> live.messageNodes + messageNodes.drop(base.messageNodes.size)
        },
        config = if (live.config == base.config) config else live.config,
        updateAt = if (live.updateAt == base.updateAt) updateAt else live.updateAt,
        contextState = context,
        folderId = if (live.folderId == base.folderId) folderId else live.folderId,
        chatSuggestions = if (live.chatSuggestions == base.chatSuggestions) chatSuggestions else live.chatSuggestions,
    )
}

private fun <T> mergeSet(base: Set<T>, saved: Set<T>, live: Set<T>) = (saved - (base - live)) + (live - base)

/** Only the fields written by ConversationDAO.updateConfig. The original bytes never change here. */
fun Conversation.withSavedConfiguration(after: Conversation): Conversation = copy(
    assistantId = after.assistantId,
    dataScopeId = after.dataScopeId,
    customSystemPrompt = after.customSystemPrompt,
    config = after.config,
    workspaceCwd = after.workspaceCwd,
    modeInjectionIds = after.modeInjectionIds,
    lorebookIds = after.lorebookIds,
)

/** Only used when another edit is already dirty at the start of a successful column write. */
fun Conversation.withSavedColumns(before: Conversation, after: Conversation): Conversation = copy(
    title = if (before.title != after.title) after.title else title,
    chatSuggestions = if (before.chatSuggestions != after.chatSuggestions) after.chatSuggestions else chatSuggestions,
    isPinned = if (before.isPinned != after.isPinned) after.isPinned else isPinned,
    folderId = if (before.folderId != after.folderId) after.folderId else folderId,
)
