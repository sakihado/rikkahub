package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.ModelChoice
import me.rerere.rikkahub.data.ai.modelChoice
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import kotlin.uuid.Uuid

private fun Assistant.defaults() = PresetDefaults(localTools.filterNot { it == LocalToolOption.AndroidShell }, quickMessageIds, enableWebSearch)

// Never infer safety from a header name or an arbitrary JSON key. Keep ordered numeric sampling
// overrides distinct from the role's typed defaults (the protocol merges model parameters last).
internal fun Assistant.conversationRole(): ConversationRole {
    val sampling = customBodies.mapNotNull { body ->
        val value = body.value as? JsonPrimitive ?: return@mapNotNull null
        if (SamplingParameter.accepts(body.key, value)) SamplingParameter(body.key, value) else null
    }
    return ConversationRole(
        name = name, systemPrompt = systemPrompt, temperature = temperature, topP = topP,
        maxTokens = maxTokens, streamOutput = streamOutput, enableTimeReminder = enableTimeReminder,
        timeReminderIntervalMinutes = timeReminderIntervalMinutes, sampling = sampling,
        requiresConnectionParameters = customHeaders.isNotEmpty() || sampling.size != customBodies.size,
    )
}

internal fun ConversationConfig.withoutPrivileges() = copy(workspaceHostAccess = false, androidShell = false, acp = null)

internal fun ConversationConfig.applyDefaults(preset: Assistant, settings: Settings, switch: Boolean, search: SearchDefault) = copy(
    defaults = preset.defaults().let {
        it.copy(
            quickMessages = if (switch) it.quickMessages else defaults?.quickMessages.orEmpty(),
            delegateProviderId = settings.findModelById(it.delegateModel)?.providerOverwrite?.id,
        )
    },
    role = if (switch) preset.conversationRole() else role,
    bindingProblem = if (switch) null else bindingProblem,
    mcpServers = preset.mcpServers,
    enabledSkills = preset.enabledSkills,
    overrides = if (switch) overrides else Overrides(
        systemPrompt = overrides.systemPrompt, model = overrides.model, providerId = overrides.providerId,
        reasoning = overrides.reasoning, quickMessages = overrides.quickMessages,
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
        config = config.applyDefaults(preset, settings, switch = true, search = settings.modelSearch(config)).withoutPrivileges(),
    )
}

/** Display compatibility only. No execution consumer reads this projection. */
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
        id = conversation.assistantId, name = conversation.config?.role?.name ?: "原预设已删除", localTools = emptyList(),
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
    if (config.bindingProblem != null) return null
    return selectedModel(config)
}

internal fun Settings.selectedModel(config: ConversationConfig): Model? {
    val selected = findModelById(config.modelId) ?: return null
    val actual = selected.findProvider(providers)?.id ?: return null
    if (config.modelChoice?.accepts(selected, actual) != true) return null
    return selected
}

internal fun Settings.modelSearch(id: Uuid?) = findModelById(id)?.searchDefault ?: SearchDefault.PRESET

internal fun Settings.modelSearch(config: ConversationConfig) = selectedModel(config)?.searchDefault ?: SearchDefault.PRESET

/** Shared by draft creation and the home card. A broken remembered route is not an absent preference. */
internal fun Settings.newChatChoice(presetId: Uuid): ModelChoice =
    firstChatModels[presetId]?.let { ModelChoice(it.modelId, it.providerId) } ?: ModelChoice(chatModelId)

internal fun Conversation.bindNew(settings: Settings, preset: Assistant, explicitModelId: Uuid?): Conversation {
    val choice = settings.newChatChoice(preset.id)
    val config = settings.initialConfig(preset, choice.modelId, explicitModelId, choice.providerId).copy(pendingFirstSend = true)
    return copy(config = config, modeInjectionIds = preset.modeInjectionIds, lorebookIds = preset.lorebookIds)
}

private fun Settings.initialConfig(
    preset: Assistant,
    model: Uuid,
    explicitModel: Uuid? = null,
    provider: Uuid? = null,
): ConversationConfig {
    val config = ConversationConfig(
        defaultSearchService = searchServices.getOrNull(searchServiceSelected)?.id,
        chatModelId = model, reasoningLevel = preset.reasoningLevel, workspaceId = preset.workspaceId,
        overrides = Overrides(model = explicitModel, providerId = findModelById(explicitModel)?.providerOverwrite?.id),
        initialProviderId = provider ?: findModelById(model)?.providerOverwrite?.id,
    )
    return config.applyDefaults(preset, this, switch = true, search = modelSearch(config))
}

/** Compatibility only. Old roles could specify a fixed model; never infer a first send from history. */
fun Conversation.bindConfig(settings: Settings): Conversation {
    val old = config
    if (old?.bindingProblem != null || (old?.defaults != null && old.role != null)) return this
    val preset = settings.assistants.singleOrNull { it.id == assistantId }
        ?: return copy(
            dataScopeId = null,
            config = (old ?: ConversationConfig()).copy(bindingProblem = BindingProblem.MISSING_PRESET),
        )
    val legacyModel = preset.chatModelId ?: settings.chatModelId
    val base = when {
        old == null -> settings.initialConfig(preset, legacyModel)
        old.defaults != null -> old
        else -> old.copy(
            defaultSearchService = old.defaultSearchService ?: settings.searchServices.getOrNull(settings.searchServiceSelected)?.id,
            defaults = preset.defaults().copy(web = old.enableWebSearch), chatModelId = old.chatModelId ?: legacyModel,
            workspaceHostAccess = false, androidShell = false,
        )
    }
    val prompt = base.overrides.systemPrompt ?: preset.allowConversationSystemPrompt.takeIf { !customSystemPrompt.isNullOrBlank() }
    return copy(
        config = base.copy(
            role = base.role ?: preset.conversationRole(),
            overrides = base.overrides.copy(systemPrompt = prompt),
        ),
        modeInjectionIds = if (old == null) modeInjectionIds.ifEmpty { preset.modeInjectionIds } else modeInjectionIds,
        lorebookIds = if (old == null) lorebookIds.ifEmpty { preset.lorebookIds } else lorebookIds,
    )
}
