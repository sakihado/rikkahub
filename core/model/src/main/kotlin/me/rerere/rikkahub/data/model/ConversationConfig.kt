package me.rerere.rikkahub.data.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.local.LenientLocalToolOptionListSerializer
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import kotlin.uuid.Uuid

enum class SearchMode { OFF, EXTERNAL, BUILT_IN }

/** One identity per explicit command. Model selections carry this through unchanged. */
class SearchCommand(val mode: SearchMode)

/** Existing wire fields are the baseline, never a second writable copy of the effective choices. */
@OptIn(ExperimentalSerializationApi::class)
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
    // Tool defaults predate role capture. Neither an empty prompt nor a null temperature is a hole.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val role: ConversationRole? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bindingProblem: BindingProblem? = null,
    // Pin remembered and independent connections. Reopening is not permission to fall back to the owner.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val initialProviderId: Uuid? = null,
    // Set by new draft creation only. Neither legacy history nor a fork proves a new first send.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val pendingFirstSend: Boolean = false,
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
enum class BindingProblem { MISSING_PRESET, DAMAGED_CONFIG }

/** Raw templates, not rendered prompts, access grants, a model catalogue or a copy of the preset. */
@Serializable
data class ConversationRole(
    val name: String,
    val systemPrompt: String,
    val temperature: Float?,
    val topP: Float?,
    val maxTokens: Int?,
    val streamOutput: Boolean,
    val enableTimeReminder: Boolean,
    val timeReminderIntervalMinutes: Int,
    val sampling: List<SamplingParameter> = emptyList(),
    val requiresConnectionParameters: Boolean = false,
)

@Serializable
data class SamplingParameter(val key: String, val value: JsonPrimitive) {
    init {
        require(accepts(key, value))
    }

    companion object {
        // The same allowlist applies when reading a backup, not only when capturing a template.
        fun accepts(key: String, value: JsonPrimitive): Boolean {
            val number = value.takeUnless { it.isString }?.doubleOrNull ?: return false
            return when (key) {
                "temperature" -> number in 0.0..2.0
                "top_p" -> number in 0.0..1.0
                "frequency_penalty", "presence_penalty" -> number in -2.0..2.0
                else -> false
            }
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PresetDefaults(
    @Serializable(with = LenientLocalToolOptionListSerializer::class)
    val local: List<LocalToolOption>,
    val quickMessages: Set<Uuid> = emptySet(),
    val web: Boolean? = null, // Legacy snapshots have the preset value in enableWebSearch.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val delegateProviderId: Uuid? = null,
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

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ModelReference(
    val id: Uuid?,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val providerId: Uuid? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Overrides(
    val model: Uuid? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val providerId: Uuid? = null,
    val searchService: Uuid? = null,
    val reasoning: ReasoningLevel? = null,
    val web: Boolean? = null,
    val builtIn: Boolean? = null,
    val local: Selection<LocalToolOption> = Selection(),
    val target: ModelReference? = null,
    val servers: Selection<Uuid> = Selection(),
    val skills: Selection<String> = Selection(),
    val quickMessages: Selection<Uuid> = Selection(),
    // Text stays in custom_system_prompt. False preserves a saved but disabled legacy override.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val systemPrompt: Boolean? = null,
)

val LocalToolOption.key get() = if (this is LocalToolOption.Subagents) LocalToolOption.Subagents() else this
