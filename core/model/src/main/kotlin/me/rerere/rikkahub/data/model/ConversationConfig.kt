package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.local.LenientLocalToolOptionListSerializer
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import kotlin.uuid.Uuid

enum class SearchMode { OFF, EXTERNAL, BUILT_IN }

/** One identity per explicit command. Model selections carry this through unchanged. */
class SearchCommand(val mode: SearchMode)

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
    // Only a live turn needs to distinguish explicit permission changes from model defaults.
    @Transient val searchCommand: SearchCommand? = null,
) {
    val searchService get() = overrides.searchService ?: defaultSearchService
    val modelId get() = overrides.model ?: chatModelId
    val reasoning get() = overrides.reasoning ?: reasoningLevel
    // Old snapshots could have both flags set; their picker gave built-in search priority.
    val searchMode get() = when {
        overrides.builtIn ?: builtInSearch -> SearchMode.BUILT_IN
        overrides.web ?: enableWebSearch -> SearchMode.EXTERNAL
        else -> SearchMode.OFF
    }
    val web get() = searchMode == SearchMode.EXTERNAL
    val builtIn get() = searchMode == SearchMode.BUILT_IN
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
    val web: Boolean? = null, // Legacy snapshots have the preset value in enableWebSearch.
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

val LocalToolOption.key get() = if (this is LocalToolOption.Subagents) LocalToolOption.Subagents() else this
