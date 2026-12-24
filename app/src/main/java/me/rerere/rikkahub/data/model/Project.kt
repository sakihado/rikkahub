package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import java.time.Instant
import kotlin.uuid.Uuid

/** Defaults apply at creation only. Moving a conversation never rebinds its environment. */
data class Project(
    val id: Uuid = Uuid.random(),
    val name: String,
    val sortIndex: Int = 0,
    val createAt: Instant = Instant.now(),
    val workspaceId: Uuid? = null,
    val defaultAssistantId: Uuid? = null,
    val systemPrompt: String? = null,
)

internal fun Settings.newConversation(
    id: Uuid,
    assistantId: Uuid?,
    project: Project?,
): Conversation {
    val assistant = assistantId?.let(::getAssistantById)
        ?: project?.defaultAssistantId?.let(::getAssistantById)
        ?: getCurrentAssistant()
    val draft = Conversation.ofId(id, assistant.id, newConversation = true)
        .updateCurrentMessages(assistant.presetMessages)
    if (project == null) return draft
    val bound = draft.bindConfig(this)
    val config = checkNotNull(bound.config)
    return bound.copy(
        folderId = project.id,
        config = config.copy(
            workspaceId = project.workspaceId ?: config.workspaceId,
            projectPrompt = project.systemPrompt?.takeIf { it.isNotBlank() },
        ),
    )
}
