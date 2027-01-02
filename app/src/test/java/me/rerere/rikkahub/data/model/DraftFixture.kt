package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.service.SettingsCatalog
import kotlin.uuid.Uuid

internal fun Settings.newConversation(
    id: Uuid, assistantId: Uuid?, project: Project?, modelId: Uuid? = null,
) = SettingsCatalog(this).newConversation(id, assistantId, project?.id, modelId)
