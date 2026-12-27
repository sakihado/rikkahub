package me.rerere.rikkahub.data.model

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
): Conversation {
    val assistant = assistantId?.let(::getAssistantById) ?: getCurrentAssistant()
    val draft = Conversation.ofId(id, assistant.id, newConversation = true)
        .updateCurrentMessages(assistant.presetMessages)
    val bound = draft.bindNew(this, assistant, modelId)
    return if (project == null) bound else bound.copy(folderId = project.id)
}
