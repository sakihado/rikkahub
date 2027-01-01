package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.model.Conversation

/** This boundary is for derived work only. A failed probe also leaves work pending. */
suspend fun <T> maintenanceOr(fallback: T, operation: suspend () -> T): T = try {
    operation()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    fallback
}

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
    val indexed = maintenanceOr(false) { reconcileIndex(current.id.toString()) }
    val cleaned = maintenanceOr(false) { reconcileReferences(removed.excludingLive(current)) }
    return indexed && cleaned
}
