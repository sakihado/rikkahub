package me.rerere.rikkahub.service

import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.forEachStoredParts
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.storedFileUrls
import kotlin.uuid.Uuid

data class RemovedConversationReferences(
    val attachmentUrls: Set<String> = emptySet(),
    val archiveIds: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = attachmentUrls.isEmpty() && archiveIds.isEmpty()

    operator fun plus(other: RemovedConversationReferences): RemovedConversationReferences = when {
        other.isEmpty -> this
        isEmpty -> other
        else -> RemovedConversationReferences(
            attachmentUrls = attachmentUrls + other.attachmentUrls,
            archiveIds = archiveIds + other.archiveIds,
        )
    }

    fun excludingLive(current: Conversation): RemovedConversationReferences = when {
        isEmpty -> this
        else -> RemovedConversationReferences(
            attachmentUrls = if (attachmentUrls.isEmpty()) emptySet() else attachmentUrls - current.attachmentUrls(),
            archiveIds = if (archiveIds.isEmpty()) emptySet() else archiveIds - current.toolArchiveIds(),
        )
    }
}

fun isValidToolArchiveId(value: String): Boolean =
    value.isNotBlank() && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

fun List<UIMessagePart>.toolArchiveIds(): Set<String> = buildSet {
    for (part in this@toolArchiveIds) {
        when (part) {
            is UIMessagePart.Text -> part.metadataAs<ToolOutputArchiveMetadata>()?.archiveId
                ?.takeIf(::isValidToolArchiveId)
                ?.let(::add)
            is UIMessagePart.Tool -> addAll(part.output.toolArchiveIds())
            else -> Unit
        }
    }
}

fun Conversation.attachmentUrls(): Set<String> = storedFileUrls()

fun Conversation.toolArchiveIds(): Set<String> = buildSet {
    for (node in messageNodes) node.forEachStoredParts { addAll(it.toolArchiveIds()) }
}

private fun MessageNode.collectReferences(
    attachments: MutableSet<String>,
    archives: MutableSet<String>,
) {
    forEachStoredParts { parts ->
        attachments.addAll(parts.localFileUrls())
        archives.addAll(parts.toolArchiveIds())
    }
}

private fun MessageNode.sameStoredContent(other: MessageNode) = this === other ||
    if (candidates == null) other.candidates == null && messages === other.messages else candidates === other.candidates

/**
 * Exact set difference `(previous.refs - current.refs)` that skips unchanged [MessageNode]s in O(1),
 * so streaming updates on long conversations do not rescan historical nodes.
 */
fun diffRemovedReferences(
    previous: Conversation?,
    current: Conversation,
): RemovedConversationReferences {
    val beforeNodes = previous?.messageNodes.orEmpty()
    val afterNodes = current.messageNodes
    if (beforeNodes.isEmpty() || beforeNodes === afterNodes) return RemovedConversationReferences()

    val candidateAttachments = LinkedHashSet<String>()
    val candidateArchives = LinkedHashSet<String>()

    val aligned = beforeNodes.size == afterNodes.size &&
        beforeNodes.indices.all { beforeNodes[it].id == afterNodes[it].id }
    if (aligned) {
        for (index in beforeNodes.indices) {
            val oldNode = beforeNodes[index]
            val newNode = afterNodes[index]
            if (oldNode.sameStoredContent(newNode)) continue
            diffSingleNode(oldNode, newNode, candidateAttachments, candidateArchives)
        }
    } else {
        val afterById = HashMap<Uuid, MessageNode>(afterNodes.size)
        for (node in afterNodes) {
            afterById[node.id] = node
        }
        for (oldNode in beforeNodes) {
            val newNode = afterById[oldNode.id]
            if (newNode != null && oldNode.sameStoredContent(newNode)) continue
            diffSingleNode(oldNode, newNode, candidateAttachments, candidateArchives)
        }
    }

    if (candidateAttachments.isEmpty() && candidateArchives.isEmpty()) {
        return RemovedConversationReferences()
    }
    return RemovedConversationReferences(
        attachmentUrls = candidateAttachments,
        archiveIds = candidateArchives,
    ).excludingLive(current)
}

private fun diffSingleNode(
    oldNode: MessageNode,
    newNode: MessageNode?,
    candidateAttachments: MutableSet<String>,
    candidateArchives: MutableSet<String>,
) {
    val oldAttachments = LinkedHashSet<String>()
    val oldArchives = LinkedHashSet<String>()
    oldNode.collectReferences(oldAttachments, oldArchives)
    if (oldAttachments.isEmpty() && oldArchives.isEmpty()) return
    if (newNode != null) {
        val newAttachments = LinkedHashSet<String>()
        val newArchives = LinkedHashSet<String>()
        newNode.collectReferences(newAttachments, newArchives)
        oldAttachments.removeAll(newAttachments)
        oldArchives.removeAll(newArchives)
    }
    candidateAttachments.addAll(oldAttachments)
    candidateArchives.addAll(oldArchives)
}
