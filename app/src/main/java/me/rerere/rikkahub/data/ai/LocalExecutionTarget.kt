package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.ExecutionSource
import kotlin.uuid.Uuid
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.activeClientCompat
import me.rerere.ai.provider.requestPath
import me.rerere.ai.provider.usesInteractionsApi
import me.rerere.ai.provider.usesResponsesApi
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant

/** Resolved for one local execution. Not a serializable conversation setting or a permission grant. */
internal class LocalExecutionTarget(
    model: Model,
    setting: ProviderSetting,
    val stream: Boolean,
) {
    // ProviderSetting is mutable and Model may point back to a complete provider graph. Keep only
    // detached request values; Provider still receives its existing setting type at dispatch.
    val model = model.executionSnapshot()
    val setting = setting.executionSnapshot()
    val capabilities: ProviderCapabilities = ProviderCapabilities.resolve(this.setting, this.model)

    fun copy(
        model: Model = this.model,
        setting: ProviderSetting = this.setting,
        stream: Boolean = this.stream,
    ) = LocalExecutionTarget(model, setting, stream)

    override fun toString() = "LocalExecutionTarget(model=${model.id}, provider=${setting.id}, stream=$stream)"
}

private fun Model.executionSnapshot() = copy(
    customHeaders = customHeaders.toList(),
    customBodies = customBodies.toList(),
    inputModalities = inputModalities.toList(),
    outputModalities = outputModalities.toList(),
    abilities = abilities.toList(),
    tools = tools - BuiltInTools.Search,
    providerOverwrite = null,
)

private fun ProviderSetting.executionSnapshot(): ProviderSetting {
    val detached = copyProvider(models = emptyList(), customHeaders = customHeaders.toList())
    return if (detached is ProviderSetting.ApiKey) {
        detached.withQuotaQuery(detached.quotaQuery.copy(headers = detached.quotaQuery.headers.toList()))
    } else {
        detached
    }
}

/** A missing or disabled selection never redirects history to another provider. */
internal fun Settings.localTarget(
    conversation: Conversation,
    stream: Boolean,
    explicitModelId: Uuid? = null,
): LocalExecutionTarget? {
    if (conversation.config?.acp != null || conversation.config?.bindingProblem != null) return null
    val model = if (explicitModelId == null) getChatModelOf(conversation) else findModelById(explicitModelId)
    return model?.let { targetFor(it, stream) }
}

internal fun Settings.targetFor(model: Model, stream: Boolean = false): LocalExecutionTarget? {
    val owner = model.findProvider(providers, checkOverwrite = false) ?: return null
    return model.targetOn(owner, stream)
}

internal fun Model.targetOn(owner: ProviderSetting, stream: Boolean = false): LocalExecutionTarget? {
    if (!availableOn(owner)) return null
    return LocalExecutionTarget(this, providerOverwrite ?: owner, stream)
}

internal fun Model.availableOn(owner: ProviderSetting): Boolean {
    if (type != me.rerere.ai.provider.ModelType.CHAT || modelId.isBlank() || !owner.enabled) return false
    val setting = providerOverwrite ?: owner
    return setting.enabled && (setting !is ProviderSetting.Account || setting.credential != null)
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
        // call-v2 stored boolean strings, not enum names. Vertex fallback predates gateway
        // mode: keep its raw flag (service account and location are already bound below).
        is ProviderSetting.Google -> listOf("google", p.vertexAI.toString(), p.projectId, p.location,
            p.useServiceAccount.toString(), p.serviceAccountEmail, p.privateKey,
            (if (p.vertexAI) p.useInteractionsApi else p.usesInteractionsApi()).toString())
        is ProviderSetting.OpenAI -> listOf("openai", p.usesResponsesApi().toString(), p.requestPath)
        is ProviderSetting.Claude -> listOf("claude")
        is ProviderSetting.Account -> listOf(if (p is ProviderSetting.ChatGPT) "chatgpt" else "grok",
            p.credential?.let { it.accountId ?: it.email ?: it.accessToken })
    } + if (setting.activeClientCompat != ClientCompatProfile.NONE) {
        listOf("compat:${setting.activeClientCompat.name}")
    } else emptyList()
    return fingerprint(JsonInstant.encodeToString(fields))
}

/** Same override, assistant headers and model headers as ChatTurnContext. No tool discovery or I/O. */
internal fun Settings.selectedSource(chat: Conversation): ExecutionSource? {
    val assistant = getAssistantById(chat.assistantId) ?: return null
    val target = localTarget(chat, assistant.streamOutput) ?: return null
    return target.setting.executionSource(target.model, target.requestHeaders(assistant))
}

internal fun LocalExecutionTarget.requestHeaders(assistant: Assistant) = assistant.customHeaders + model.customHeaders
