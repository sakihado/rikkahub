package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import kotlin.uuid.Uuid

private fun Assistant.defaults() = PresetDefaults(localTools.filterNot { it == LocalToolOption.AndroidShell }, quickMessageIds, enableWebSearch)

internal fun ConversationConfig.withoutPrivileges() = copy(workspaceHostAccess = false, androidShell = false, acp = null)

internal fun ConversationConfig.applyDefaults(preset: Assistant, switch: Boolean, search: SearchDefault) = copy(
    defaults = preset.defaults().let { if (switch) it else it.copy(quickMessages = defaults?.quickMessages.orEmpty()) },
    mcpServers = preset.mcpServers,
    enabledSkills = preset.enabledSkills,
    overrides = if (switch) overrides else Overrides(
        model = overrides.model, reasoning = overrides.reasoning, quickMessages = overrides.quickMessages,
    ),
).withSearchDefault(search)

internal fun ConversationConfig.withSearchDefault(search: SearchDefault): ConversationConfig {
    val presetWeb = defaults?.web ?: enableWebSearch
    return copy(
        defaults = defaults?.copy(web = presetWeb),
        enableWebSearch = if (search == SearchDefault.PRESET) presetWeb else search == SearchDefault.EXTERNAL,
        builtInSearch = search == SearchDefault.BUILT_IN,
    )
}

internal fun Conversation.rebind(settings: Settings, preset: Assistant): Conversation {
    val base = bindConfig(settings)
    val config = checkNotNull(base.config)
    return base.copy(
        assistantId = preset.id,
        dataScopeId = base.dataScopeId.takeIf { preset.id == assistantId },
        modeInjectionIds = preset.modeInjectionIds,
        lorebookIds = preset.lorebookIds,
        config = config.applyDefaults(preset, switch = true, search = settings.modelSearch(config.modelId)).withoutPrivileges(),
    )
}

/** Display compatibility only; execution uses the original role and the resolved selections separately. */
fun Assistant.withConversation(conversation: Conversation): Assistant {
    val config = conversation.config ?: return this
    return copy(
        chatModelId = config.modelId, reasoningLevel = config.reasoning,
        enableWebSearch = config.web, mcpServers = config.servers,
        workspaceId = config.workspaceId, enabledSkills = config.skills,
        localTools = config.localTools, quickMessageIds = config.quickMessages,
        modeInjectionIds = conversation.modeInjectionIds, lorebookIds = conversation.lorebookIds,
        enableMemory = enableMemory && conversation.dataScopeId == id,
        enableRecentChatsReference = enableRecentChatsReference && conversation.dataScopeId == id,
    )
}

fun Settings.getStoredAssistantOf(conversation: Conversation): Assistant =
    getAssistantById(conversation.assistantId) ?: Assistant(
        id = conversation.assistantId, name = "预设已删除，请重新选择", localTools = emptyList(),
    )

fun Settings.getAssistantOf(conversation: Conversation): Assistant {
    val assistant = getStoredAssistantOf(conversation).withConversation(conversation)
    if (conversation.config == null) return assistant
    return assistant.copy(
        mcpServers = assistant.mcpServers.filterTo(mutableSetOf()) { id -> mcpServers.any { it.id == id } },
        modeInjectionIds = assistant.modeInjectionIds.filterTo(mutableSetOf()) { id -> modeInjections.any { it.id == id } },
        lorebookIds = assistant.lorebookIds.filterTo(mutableSetOf()) { id -> lorebooks.any { it.id == id } },
    )
}

fun Settings.getChatModelOf(conversation: Conversation): Model? {
    val config = conversation.config ?: return getAssistantById(conversation.assistantId)?.let {
        findModelById(it.chatModelId ?: chatModelId)
    }
    return findModelById(config.modelId)
}

internal fun Settings.modelSearch(id: Uuid?) = findModelById(id)?.searchDefault ?: SearchDefault.PRESET

fun Conversation.bindConfig(settings: Settings): Conversation {
    val old = config
    if (old?.defaults != null) return this
    val preset = settings.getStoredAssistantOf(this)
    val model = settings.getAssistantById(assistantId)?.let { it.chatModelId ?: settings.chatModelId }
    if (old != null) return copy(config = old.copy(
        defaultSearchService = old.defaultSearchService ?: settings.searchServices.getOrNull(settings.searchServiceSelected)?.id,
        defaults = preset.defaults().copy(web = old.enableWebSearch), chatModelId = old.chatModelId ?: model,
        workspaceHostAccess = false, androidShell = false,
    ))
    return copy(
        config = ConversationConfig(
            defaultSearchService = settings.searchServices.getOrNull(settings.searchServiceSelected)?.id,
            chatModelId = model, reasoningLevel = preset.reasoningLevel, workspaceId = preset.workspaceId,
        ).applyDefaults(preset, switch = true, search = settings.modelSearch(model)),
        modeInjectionIds = modeInjectionIds.ifEmpty { preset.modeInjectionIds },
        lorebookIds = lorebookIds.ifEmpty { preset.lorebookIds },
    )
}
