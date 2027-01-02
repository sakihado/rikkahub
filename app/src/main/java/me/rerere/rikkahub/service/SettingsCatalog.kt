package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.ai.retryPolicy
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.model.newChatChoice
import me.rerere.ai.provider.reasoningOptions
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.datastore.FirstChatModel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.legacyPreset
import me.rerere.rikkahub.data.model.projectPreset
import kotlin.uuid.Uuid

internal class SettingsSource(private val store: SettingsStore) : CatalogSource {
    override val changes = store.settingsFlow.map { Unit }
    override val current get() = SettingsCatalog(store.settingsFlow.value)
    override suspend fun loaded() = SettingsCatalog(store.awaitLoaded())
    override suspend fun selectAssistant(id: Uuid) { store.selectAssistant(id) }
    override suspend fun rememberFirstSend(preset: Uuid, target: LocalExecutionTarget) {
        store.update { it.rememberFirstSend(preset, target) }
    }
}

internal class SettingsCatalog(private val settings: Settings) : ConversationCatalog {
    override val assistantId get() = settings.assistantId
    override val defaultPreset get() = settings.getCurrentAssistant().id
    override val defaultSearch get() = settings.searchServices.getOrNull(settings.searchServiceSelected)?.id
    override val searchIds get() = settings.searchServices.mapTo(mutableSetOf()) { it.id }
    override val serverIds get() = settings.mcpServers.mapTo(mutableSetOf()) { it.id }
    override val quickIds get() = settings.quickMessages.mapTo(mutableSetOf()) { it.id }
    override fun preset(id: Uuid) = settings.getAssistantById(id)?.projectPreset(settings)
    override fun legacyPreset(id: Uuid) = settings.legacyPreset(id)
    override val providers get() = settings.providers
    override val mcpServers get() = settings.mcpServers
    override val searchServices get() = settings.searchServices
    override val searchCommonOptions get() = settings.searchCommonOptions
    override val ocrModelId get() = settings.ocrModelId
    override val retry get() = settings.retryPolicy()
    override val nickname get() = settings.displaySetting.userNickname
    override val ocrPrompt get() = settings.ocrPrompt
    override fun remembered(preset: Uuid) = settings.newChatChoice(preset)
    override fun grant(id: Uuid) = settings.assistants.singleOrNull { it.id == id }?.let {
        DataGrant(it.memoryId.takeIf { _ -> it.enableMemory }, it.enableRecentChatsReference, it.useAssistantAvatar)
    }
    override val reasoning = { route: LocalExecutionTarget, params: me.rerere.ai.provider.TextGenerationParams ->
        route.setting.reasoningOptions(params, route.capabilities)
    }
}

internal fun Settings.rememberFirstSend(preset: Uuid, target: LocalExecutionTarget): Settings {
    val actual = FirstChatModel(target.model.id, target.setting.id)
    return copy(firstChatModels = firstChatModels + (preset to actual))
}
