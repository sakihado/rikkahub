package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation

/** Index repair and reference checks are independent. Cancellation still stops both. */
suspend fun maintainCommittedConversation(
    previous: Conversation?,
    current: Conversation,
    reconcileIndex: suspend (String) -> Boolean,
    cleanup: suspend (Set<String>) -> Boolean,
): Boolean {
    val removed = diffRemovedReferences(previous, current).excludingLive(current)
    return maintainCommittedConversation(
        current = current,
        removed = removed,
        reconcileIndex = reconcileIndex,
        reconcileReferences = { candidates ->
            candidates.attachmentUrls.isEmpty() || cleanup(candidates.attachmentUrls)
        },
    )
}

suspend fun maintainCommittedConversation(
    current: Conversation,
    removed: RemovedConversationReferences,
    reconcileIndex: suspend (String) -> Boolean,
    reconcileReferences: suspend (RemovedConversationReferences) -> Boolean,
): Boolean {
    val indexed = reconcileIndex(current.id.toString())
    val cleaned = reconcileReferences(removed.excludingLive(current))
    return indexed && cleaned
}
