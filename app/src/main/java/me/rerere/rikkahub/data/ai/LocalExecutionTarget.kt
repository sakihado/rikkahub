package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.withoutModels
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
    val capabilities: ProviderCapabilities = ProviderCapabilities.resolve(setting, model)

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
    return model?.let { targetFor(it, stream) }
}

internal fun Settings.targetFor(model: Model, stream: Boolean = false): LocalExecutionTarget? {
    val owner = model.findProvider(providers, checkOverwrite = false) ?: return null
    return model.targetOn(owner, stream)
}

internal fun Model.targetOn(owner: ProviderSetting, stream: Boolean = false): LocalExecutionTarget? {
    if (type != me.rerere.ai.provider.ModelType.CHAT || modelId.isBlank() || !owner.enabled) return null
    val setting = providerOverwrite?.withoutModels() ?: owner
    if (!setting.enabled || (setting is ProviderSetting.Account && setting.credential == null)) return null
    return LocalExecutionTarget(this, setting, stream)
}

internal fun Settings.requireChatTarget(chat: Conversation): LocalExecutionTarget {
    val role = checkNotNull(assistants.firstOrNull { it.id == chat.assistantId }) { "预设已删除，请重新选择预设" }
    return checkNotNull(localTarget(chat, role.streamOutput)) { "当前模型或供应商不可用，请重新选择聊天模型" }
}

/** Only the selected route/identity, never sibling models, display names or sampling defaults.
 * Compare in memory; persist only an opaque digest for pending approvals. */
internal fun LocalExecutionTarget.routeKey(): String {
    val endpoint = setting as? ProviderSetting.ApiKey
    val fields = listOf(
        setting.id.toString(), model.id.toString(), model.modelId, endpoint?.baseUrl, endpoint?.apiKey,
        JsonInstant.encodeToString(setting.customHeaders), JsonInstant.encodeToString(model.customHeaders),
    ) + when (val p = setting) {
        is ProviderSetting.Google -> listOf("google", p.vertexAI.toString(), p.projectId, p.location,
            p.useServiceAccount.toString(), p.serviceAccountEmail, p.privateKey, capabilities.protocol.toString())
        is ProviderSetting.OpenAI -> listOf("openai", capabilities.protocol.toString(),
            if (capabilities.protocol == ProviderProtocol.OPENAI_RESPONSES) p.responsesPath else p.chatCompletionsPath)
        is ProviderSetting.Claude -> listOf("claude")
        is ProviderSetting.Account -> listOf(if (p is ProviderSetting.ChatGPT) "chatgpt" else "grok",
            p.credential?.let { it.accountId ?: it.email ?: it.accessToken })
    }
    return fingerprint(JsonInstant.encodeToString(fields))
}
