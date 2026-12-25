package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getChatModelOf
import kotlin.uuid.Uuid

/** Resolved for one local execution. Not a serializable conversation setting or a permission grant. */
internal data class LocalExecutionTarget(
    val model: Model,
    val setting: ProviderSetting,
    val stream: Boolean,
) {
    override fun toString() = "LocalExecutionTarget(model=${model.id}, provider=${setting.id}, stream=$stream)"
}

/** A missing or disabled selection never redirects history to another provider. */
internal fun Settings.localTarget(
    conversation: Conversation,
    stream: Boolean,
    explicitModelId: Uuid? = null,
): LocalExecutionTarget? {
    if (conversation.config?.acp != null) return null
    val model = if (explicitModelId == null) getChatModelOf(conversation) else findModelById(explicitModelId)
    model ?: return null
    if (model.type != me.rerere.ai.provider.ModelType.CHAT || model.modelId.isBlank() ||
        model.findProvider(providers, checkOverwrite = false)?.enabled != true) return null
    val setting = model.findProvider(providers) ?: return null
    return LocalExecutionTarget(model, setting, stream).takeIf { setting.enabled }
}
