package me.rerere.rikkahub.service

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.ReasoningOptions
import me.rerere.rikkahub.data.ai.ModelChoice
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.ModelLabel
import me.rerere.rikkahub.data.ai.modelChoice
import me.rerere.rikkahub.data.ai.delegateChoice
import me.rerere.rikkahub.data.ai.localToolScope
import me.rerere.rikkahub.data.ai.targetOn
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.ai.availableOn
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.executionSourceAt
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import kotlinx.coroutines.flow.Flow
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.SearchDefault
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.TurnInputs
import me.rerere.rikkahub.data.ai.localProblem
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.ConversationPreset
import me.rerere.rikkahub.data.model.LegacyPreset
import me.rerere.rikkahub.data.model.completeConfiguration
import kotlin.uuid.Uuid

interface CatalogSource {
    val changes: Flow<Unit>
    val current: ConversationCatalog
    suspend fun loaded(): ConversationCatalog
    suspend fun selectAssistant(id: Uuid)
    suspend fun rememberFirstSend(preset: Uuid, target: LocalExecutionTarget)
}

/** One immutable read. Explicit selection and legacy completion never consult a later snapshot. */
interface ConversationCatalog {
    val assistantId: Uuid
    val defaultPreset: Uuid
    val defaultSearch: Uuid?
    val searchIds: Set<Uuid>
    val serverIds: Set<Uuid>
    val quickIds: Set<Uuid>
    fun preset(id: Uuid): ConversationPreset?
    fun legacyPreset(id: Uuid): LegacyPreset?
    val providers: List<ProviderSetting>
    val mcpServers: List<McpServerConfig>
    val searchServices: List<SearchServiceOptions>
    val searchCommonOptions: SearchCommonOptions
    val ocrModelId: Uuid
    val retry: RetryPolicy
    val nickname: String
    val ocrPrompt: String
    fun grant(id: Uuid): DataGrant?
    fun remembered(preset: Uuid): ModelChoice
    // A stateless protocol function, not a bound reference to the settings snapshot.
    val reasoning: (LocalExecutionTarget, TextGenerationParams) -> ReasoningOptions?
}

data class DataGrant(val memory: String?, val recent: Boolean, val useRoleName: Boolean)

internal fun Conversation.bindConfig(snapshot: ConversationCatalog) = completeConfiguration(snapshot::legacyPreset)

private fun ConversationCatalog.findModelById(id: Uuid?) =
    id?.let { providers.firstNotNullOfOrNull { owner -> owner.models.firstOrNull { it.id == id } } }

private fun ConversationCatalog.owner(model: Model) = providers.firstOrNull { owner -> owner.models.any { it.id == model.id } }

fun ConversationCatalog.selectedModel(config: ConversationConfig): Model? {
    val model = findModelById(config.modelId) ?: return null
    val actual = model.providerOverwrite ?: owner(model) ?: return null
    return model.takeIf { config.modelChoice?.accepts(it, actual.id) == true }
}

internal fun ConversationCatalog.modelSearch(id: Uuid?) = findModelById(id)?.searchDefault ?: SearchDefault.PRESET
internal fun ConversationCatalog.modelSearch(config: ConversationConfig) = selectedModel(config)?.searchDefault ?: SearchDefault.PRESET
internal fun ConversationCatalog.overwrite(id: Uuid?) = findModelById(id)?.providerOverwrite?.id

internal fun ConversationCatalog.selectableModel(id: Uuid) = requireNotNull(providers.firstNotNullOfOrNull { owner ->
    owner.models.firstOrNull { it.id == id && it.availableOn(owner) }
}) { "请选择可用的聊天模型" }

fun ConversationCatalog.targetFor(model: Model, stream: Boolean = false): LocalExecutionTarget? {
    val owner = owner(model) ?: return null
    return model.targetOn(owner, stream)
}

fun ConversationCatalog.resolve(choice: ModelChoice?, stream: Boolean = false): LocalExecutionTarget? {
    choice ?: return null
    val model = findModelById(choice.modelId) ?: return null
    return targetFor(model, stream)?.takeIf { choice.accepts(it.model, it.setting.id) }
}

private fun ConversationCatalog.resolveLocal(config: ConversationConfig?, stream: Boolean): LocalExecutionTarget? {
    if (config == null || config.acp != null || config.localProblem != null) return null
    return resolve(config.modelChoice, stream)
}

fun ConversationCatalog.localTarget(
    conversation: Conversation,
    stream: Boolean = conversation.config?.role?.streamOutput == true,
): LocalExecutionTarget? = resolveLocal(conversation.bindConfig(this).config, stream)

internal fun ConversationCatalog.requireChatTarget(chat: Conversation): LocalExecutionTarget {
    val bound = chat.bindConfig(this)
    return checkNotNull(localTarget(bound)) { bound.config?.localProblem ?: "当前模型或供应商不可用，请重新选择聊天模型" }
}

fun ConversationCatalog.selectedSource(chat: Conversation) = localTarget(chat)?.source

internal fun ConversationCatalog.dataAccess(chat: Conversation, includeLegacyMemory: Boolean = true): DataAccess {
    val scope = chat.dataScopeId?.takeIf { it == chat.assistantId } ?: return DataAccess()
    val grant = grant(scope) ?: return DataAccess()
    val memory = grant.memory
    return DataAccess(
        memory, scope.takeIf { grant.recent },
        if (includeLegacyMemory && memory != null) legacyMemoryScopes(chat, memory) else emptySet(),
    )
}

/** A model id only locates a candidate route. Only an exact call-v2 match proves the store.
 * Keep the digests, not the old providers, and never rebind an approval to the new target. */
private fun ConversationCatalog.legacyMemoryScopes(chat: Conversation, memory: String): Set<String> = buildSet {
    val checked = mutableSetOf<Pair<Uuid, String>>()
    fun candidate(id: Uuid?, name: String) {
        if (id == null || !checked.add(id to name)) return
        val model = findModelById(id) ?: return
        val provider = model.providerOverwrite ?: owner(model) ?: return
        val route = LocalExecutionTarget(model, provider, false).routeKey()
        add(localToolScope(chat.id, chat.assistantId, id, route, name, memory))
    }
    for (node in chat.messageNodes) {
        val message = node.currentMessage
        for ((index, part) in message.parts.withIndex()) {
            if (part !is UIMessagePart.Tool || part.materialSource != null || part.executionScope == null ||
                !part.isLocallyOwned || part.toolName !in MemoryToolNames.ALL) continue
            val recorded = message.executionSourceAt(index)?.modelId ?: message.legacyModelId
            candidate(recorded ?: chat.config?.modelId, part.toolName)
            if (recorded == null) candidate(chat.config?.chatModelId, part.toolName)
        }
    }
}


/** Re-read the original choices, not the new selection. A missing resource remains missing. */
fun ConversationCatalog.localResources(
    chat: Conversation,
    choices: ConversationConfig? = chat.config,
    compression: Boolean = false,
    includeLegacyMemory: Boolean = true,
): LocalResources {
    val target = resolveLocal(choices, choices?.role?.streamOutput == true)
    val child = if (!compression && target != null && choices != null && choices.localTools.any { it is LocalToolOption.Subagents }) {
        val fixed = choices.delegateChoice
        (if (fixed == null) target else resolve(fixed, target.stream))
            ?.takeIf { Modality.TEXT in it.model.outputModalities }
    } else null
    return LocalResources(
        // No tools or memory lookup for compression, but existing evidence still needs its grants.
        target, child, dataAccess(chat, includeLegacyMemory),
        if (compression || choices == null) emptyList() else mcpServers.filter { it.id in choices.servers },
        if (compression || choices == null || !choices.web) null else searchServices.singleOrNull { it.id == choices.searchService },
        searchCommonOptions, if (compression) null else resolve(ModelChoice(ocrModelId)),
        reasoning = reasoning,
    )
}

internal fun ConversationCatalog.liveTurn(chat: Conversation, choices: ConversationConfig, compression: Boolean = false) =
    // Live checks compare the store grant. Don't rescan old messages on every tool or network dispatch.
    localResources(chat, choices, compression, includeLegacyMemory = false) to chat

internal fun ConversationCatalog.localOptions(chat: Conversation) = LocalOptions(
    localResources(chat),
    buildMap {
        for (owner in providers) for (model in owner.models) {
            if (model.availableOn(owner)) put(model.id, ModelLabel(model.id, model.displayName, (model.providerOverwrite ?: owner).name))
        }
    },
    grant(chat.assistantId) != null,
)

/** Ephemeral inputs to request assembly; not the live resource check and never serialized. */
internal fun ConversationCatalog.chatInputs(chat: Conversation): TurnInputs {
    val resources = localResources(chat)
    return TurnInputs(resources, retry, nickname, ocrPrompt,
        useRoleName = grant(chat.assistantId)?.useRoleName == true)
}

internal fun ConversationCatalog.compressionInputs(chat: Conversation) =
    TurnInputs(localResources(chat, compression = true), retry)
