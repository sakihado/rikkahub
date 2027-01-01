package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid

/** A projection of one exact legacy source, not a new-chat choice or a settings catalogue. */
class LegacyPreset(
    val initial: ConversationConfig,
    val defaults: PresetDefaults,
    val allowSystemPrompt: Boolean,
    val modeInjectionIds: Set<Uuid>,
    val lorebookIds: Set<Uuid>,
)

/** Compatibility only. Never reapply a preset or infer new privileges from a partially stored role. */
fun Conversation.completeConfiguration(lookup: (Uuid) -> LegacyPreset?): Conversation {
    val old = config
    if (old?.bindingProblem != null || (old?.defaults != null && old.role != null)) return this
    val preset = lookup(assistantId) ?: return copy(
        dataScopeId = null,
        config = (old ?: ConversationConfig()).copy(bindingProblem = BindingProblem.MISSING_PRESET),
    )
    val defaults = preset.initial
    val base = when {
        old == null -> defaults
        old.defaults != null -> old
        else -> old.copy(
            defaultSearchService = old.defaultSearchService ?: defaults.defaultSearchService,
            defaults = preset.defaults.copy(web = old.enableWebSearch),
            chatModelId = old.chatModelId ?: defaults.chatModelId,
            workspaceHostAccess = false, androidShell = false,
        )
    }
    val prompt = base.overrides.systemPrompt ?: preset.allowSystemPrompt.takeIf { !customSystemPrompt.isNullOrBlank() }
    return copy(
        config = base.copy(
            role = base.role ?: defaults.role,
            overrides = base.overrides.copy(systemPrompt = prompt),
        ),
        modeInjectionIds = if (old == null) modeInjectionIds.ifEmpty { preset.modeInjectionIds } else modeInjectionIds,
        lorebookIds = if (old == null) lorebookIds.ifEmpty { preset.lorebookIds } else lorebookIds,
    )
}
