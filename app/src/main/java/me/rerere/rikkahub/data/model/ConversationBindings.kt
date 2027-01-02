package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.ModelChoice
import me.rerere.rikkahub.service.SettingsCatalog
import me.rerere.rikkahub.service.selectedModel
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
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

internal fun Assistant.projectPreset(settings: Settings): ConversationPreset {
    val values = defaults()
    return ConversationPreset(id, name, conversationRole(), values.copy(
        delegateProviderId = settings.findModelById(values.delegateModel)?.providerOverwrite?.id,
    ), mcpServers, enabledSkills, modeInjectionIds, lorebookIds, presetMessages, reasoningLevel, workspaceId)
}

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

internal fun Settings.selectedModel(config: ConversationConfig) = SettingsCatalog(this).selectedModel(config)

/** Shared by draft creation and the home card. A broken remembered route is not an absent preference. */
internal fun Settings.newChatChoice(presetId: Uuid): ModelChoice =
    firstChatModels[presetId]?.let { ModelChoice(it.modelId, it.providerId) } ?: ModelChoice(chatModelId)

/** One adapter for startup, ordinary loads and fork. No decisions based on the current preset. */
internal fun Settings.legacyPreset(id: Uuid): LegacyPreset? {
    val preset = assistants.singleOrNull { it.id == id } ?: return null
    return LegacyPreset(
        initial = SettingsCatalog(this).initialConfig(preset.projectPreset(this), preset.chatModelId ?: chatModelId),
        defaults = preset.defaults(),
        allowSystemPrompt = preset.allowConversationSystemPrompt,
        modeInjectionIds = preset.modeInjectionIds,
        lorebookIds = preset.lorebookIds,
    )
}

fun Conversation.bindConfig(settings: Settings) = completeConfiguration(settings::legacyPreset)
