package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import java.time.Instant
import kotlin.uuid.Uuid

/** Folders only organize conversations and choose where a new draft is filed. */
data class Project(
    val id: Uuid = Uuid.random(),
    val name: String,
    val sortIndex: Int = 0,
    val createAt: Instant = Instant.now(),
)

internal fun Settings.newConversation(
    id: Uuid,
    assistantId: Uuid?,
    project: Project?,
    modelId: Uuid? = null,
    originals: Boolean = false,
): Conversation {
    val assistant = assistantId?.let(::getAssistantById) ?: getCurrentAssistant()
    val empty = Conversation.ofId(id, assistant.id, newConversation = true)
    val draft = if (!originals) empty.updateCurrentMessages(assistant.presetMessages) else {
        assistant.presetMessages.fold(empty) { chat, message ->
            val entry = AuthoredText(message.role, message.parts.map { it.asQuotation() })
            chat.addCandidate(Uuid.random(), HistoryCandidate(entry.id, null, listOf(entry)))
        }
    }
    val bound = draft.bindNew(this, assistant, modelId)
    return if (project == null) bound else bound.copy(folderId = project.id)
}

internal fun UIMessagePart.asQuotation(): UIMessagePart = if (this is UIMessagePart.Tool) {
    copy(retired = true, interactionId = null, executionScope = null, delegation = null)
} else this
