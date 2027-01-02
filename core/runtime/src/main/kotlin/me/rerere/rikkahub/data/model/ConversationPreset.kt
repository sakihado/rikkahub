package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.SearchDefault
import me.rerere.rikkahub.service.ConversationCatalog
import me.rerere.rikkahub.service.bindConfig
import kotlin.uuid.Uuid
import me.rerere.rikkahub.service.modelSearch
import me.rerere.rikkahub.service.overwrite

/** Only the leaves consumed by explicit reapplication. No credentials or authority. */
data class ConversationPreset(
    val id: Uuid,
    val name: String,
    val role: ConversationRole,
    val defaults: PresetDefaults,
    val mcpServers: Set<Uuid>,
    val enabledSkills: Set<String>,
    val modeInjectionIds: Set<Uuid>,
    val lorebookIds: Set<Uuid>,
    val presetMessages: List<me.rerere.ai.ui.UIMessage>,
    val reasoningLevel: me.rerere.ai.core.ReasoningLevel,
    val workspaceId: Uuid?,
)

internal fun ConversationConfig.withoutPrivileges() = copy(workspaceHostAccess = false, androidShell = false, acp = null)

internal fun ConversationConfig.applyDefaults(preset: ConversationPreset, switch: Boolean, search: SearchDefault) = copy(
    defaults = preset.defaults.let {
        it.copy(
            quickMessages = if (switch) it.quickMessages else defaults?.quickMessages.orEmpty(),
        )
    },
    role = if (switch) preset.role else role,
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

internal fun Conversation.rebind(settings: ConversationCatalog, preset: ConversationPreset): Conversation {
    val base = bindConfig(settings)
    val config = checkNotNull(base.config)
    return base.copy(
        assistantId = preset.id,
        dataScopeId = base.dataScopeId.takeIf { preset.id == assistantId },
        modeInjectionIds = preset.modeInjectionIds,
        lorebookIds = preset.lorebookIds,
        config = config.applyDefaults(preset, switch = true, search = settings.modelSearch(config)).withoutPrivileges(),
    )
}


internal fun ConversationCatalog.newConversation(
    id: Uuid, assistantId: Uuid?, folder: Uuid?, modelId: Uuid? = null,
): Conversation {
    val assistant = assistantId?.let(::preset) ?: checkNotNull(preset(defaultPreset))
    val empty = Conversation.ofId(id, assistant.id, newConversation = true).copy(
        contextState = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 0)),
    )
    val draft = assistant.presetMessages.fold(empty) { chat, message ->
        val entry = AuthoredText(message.role, message.parts.map { it.asQuotation() })
        chat.addCandidate(Uuid.random(), HistoryCandidate(entry.id, null, listOf(entry)))
    }
    val choice = remembered(assistant.id)
    return draft.copy(
        config = initialConfig(assistant, choice.modelId, modelId, choice.providerId).copy(pendingFirstSend = true),
        modeInjectionIds = assistant.modeInjectionIds, lorebookIds = assistant.lorebookIds, folderId = folder,
    )
}

fun ConversationCatalog.initialConfig(
    preset: ConversationPreset,
    model: Uuid,
    explicitModel: Uuid? = null,
    provider: Uuid? = null,
): ConversationConfig {
    val config = ConversationConfig(
        defaultSearchService = defaultSearch,
        chatModelId = model, reasoningLevel = preset.reasoningLevel, workspaceId = preset.workspaceId,
        overrides = Overrides(model = explicitModel, providerId = overwrite(explicitModel)),
        initialProviderId = provider ?: overwrite(model),
    )
    return config.applyDefaults(preset, switch = true, search = modelSearch(config))
}
