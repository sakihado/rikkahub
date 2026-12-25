package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.tools.local.LenientLocalToolOptionListSerializer
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import kotlin.uuid.Uuid

/** Existing wire fields are the baseline, never a second writable copy of the effective choices. */
@Serializable
data class ConversationConfig(
    val chatModelId: Uuid? = null,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val enableWebSearch: Boolean = false,
    val builtInSearch: Boolean = false,
    val mcpServers: Set<Uuid> = emptySet(),
    val workspaceId: Uuid? = null,
    val enabledSkills: Set<String> = emptySet(),
    val workspaceHostAccess: Boolean = false,
    val acp: AcpConfig? = null,
    val projectPrompt: String? = null,
    // Null identifies a legacy snapshot. An empty list is an explicit empty baseline.
    val defaults: PresetDefaults? = null,
    val overrides: Overrides = Overrides(),
    val androidShell: Boolean = false,
    val defaultSearchService: Uuid? = null,
) {
    val searchService get() = overrides.searchService ?: defaultSearchService
    val modelId get() = overrides.model ?: chatModelId
    val reasoning get() = overrides.reasoning ?: reasoningLevel
    val web get() = overrides.web ?: enableWebSearch
    val builtIn get() = overrides.builtIn ?: builtInSearch
    val servers get() = overrides.servers.applyTo(mcpServers)
    val skills get() = overrides.skills.applyTo(enabledSkills)
    val quickMessages get() = overrides.quickMessages.applyTo(defaults?.quickMessages.orEmpty())
    val delegationTarget get() = if (overrides.target != null) overrides.target.id else defaults?.delegateModel
    val localTools: List<LocalToolOption> get() = buildList {
        for (key in overrides.local.applyTo(defaults?.local.orEmpty().mapTo(linkedSetOf()) { it.key })) {
            if (key == LocalToolOption.AndroidShell) continue
            add(if (key == LocalToolOption.Subagents()) LocalToolOption.Subagents(delegationTarget) else key)
        }
        if (androidShell && workspaceHostAccess && acp == null) add(LocalToolOption.AndroidShell)
    }
}

@Serializable
data class PresetDefaults(
    @Serializable(with = LenientLocalToolOptionListSerializer::class)
    val local: List<LocalToolOption>,
    val quickMessages: Set<Uuid> = emptySet(),
) {
    val delegateModel get() = local.filterIsInstance<LocalToolOption.Subagents>().singleOrNull()?.modelId
}

@Serializable
data class Selection<T>(val enabled: Set<T> = emptySet(), val disabled: Set<T> = emptySet()) {
    fun applyTo(base: Set<T>) = (base + enabled) - disabled
    fun set(key: T, value: Boolean?) = Selection(
        if (value == true) enabled + key else enabled - key,
        if (value == false) disabled + key else disabled - key,
    )
}

@Serializable
data class ModelReference(val id: Uuid?)

@Serializable
data class Overrides(
    val model: Uuid? = null,
    val searchService: Uuid? = null,
    val reasoning: ReasoningLevel? = null,
    val web: Boolean? = null,
    val builtIn: Boolean? = null,
    val local: Selection<LocalToolOption> = Selection(),
    val target: ModelReference? = null,
    val servers: Selection<Uuid> = Selection(),
    val skills: Selection<String> = Selection(),
    val quickMessages: Selection<Uuid> = Selection(),
)

internal val LocalToolOption.key get() = if (this is LocalToolOption.Subagents) LocalToolOption.Subagents() else this

private fun Assistant.defaults() = PresetDefaults(localTools.filterNot { it == LocalToolOption.AndroidShell }, quickMessageIds)

internal fun ConversationConfig.withoutPrivileges() = copy(workspaceHostAccess = false, androidShell = false, acp = null)

internal fun ConversationConfig.applyDefaults(preset: Assistant, switch: Boolean, search: Boolean) = copy(
    defaults = preset.defaults().let { if (switch) it else it.copy(quickMessages = defaults?.quickMessages.orEmpty()) },
    enableWebSearch = preset.enableWebSearch,
    builtInSearch = search,
    mcpServers = preset.mcpServers,
    enabledSkills = preset.enabledSkills,
    overrides = if (switch) overrides else Overrides(
        model = overrides.model, reasoning = overrides.reasoning, quickMessages = overrides.quickMessages,
    ),
)

internal fun Conversation.rebind(settings: Settings, preset: Assistant): Conversation {
    val base = bindConfig(settings)
    val config = checkNotNull(base.config)
    return base.copy(
        assistantId = preset.id,
        dataScopeId = base.dataScopeId.takeIf { preset.id == assistantId },
        modeInjectionIds = preset.modeInjectionIds,
        lorebookIds = preset.lorebookIds,
        config = config.applyDefaults(preset, switch = true, search = config.builtInSearch).withoutPrivileges(),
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
    val model = findModelById(config.modelId) ?: return null
    return model.copy(tools = if (config.builtIn) model.tools + BuiltInTools.Search else model.tools - BuiltInTools.Search)
}

internal fun Settings.modelSearch(id: Uuid?) = findModelById(id)?.tools?.contains(BuiltInTools.Search) == true

fun Conversation.bindConfig(settings: Settings): Conversation {
    val old = config
    if (old?.defaults != null) return this
    val preset = settings.getStoredAssistantOf(this)
    val model = settings.getAssistantById(assistantId)?.let { it.chatModelId ?: settings.chatModelId }
    if (old != null) return copy(config = old.copy(
        defaultSearchService = settings.searchServices.getOrNull(settings.searchServiceSelected)?.id,
        defaults = preset.defaults(), chatModelId = old.chatModelId ?: model,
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
