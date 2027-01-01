package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.executionSourceAt
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions

internal fun Settings.targetFor(model: Model, stream: Boolean = false): LocalExecutionTarget? {
    val owner = model.findProvider(providers, checkOverwrite = false) ?: return null
    return model.targetOn(owner, stream)
}

internal fun Settings.resolve(choice: ModelChoice?, stream: Boolean = false): LocalExecutionTarget? {
    choice ?: return null
    val model = findModelById(choice.modelId) ?: return null
    return targetFor(model, stream)?.takeIf { choice.accepts(it.model, it.setting.id) }
}

private fun Settings.resolveLocal(config: ConversationConfig?, stream: Boolean): LocalExecutionTarget? {
    if (config == null || config.acp != null || config.localProblem != null) return null
    return resolve(config.modelChoice, stream)
}

internal fun Settings.localTarget(
    conversation: Conversation,
    stream: Boolean = conversation.config?.role?.streamOutput == true,
): LocalExecutionTarget? = resolveLocal(conversation.bindConfig(this).config, stream)

internal fun Settings.requireChatTarget(chat: Conversation): LocalExecutionTarget {
    val bound = chat.bindConfig(this)
    return checkNotNull(localTarget(bound)) { bound.config?.localProblem ?: "当前模型或供应商不可用，请重新选择聊天模型" }
}

internal fun Settings.selectedSource(chat: Conversation) = localTarget(chat)?.source

internal fun Settings.dataAccess(chat: Conversation, includeLegacyMemory: Boolean = true): DataAccess {
    val scope = chat.dataScopeId?.takeIf { it == chat.assistantId } ?: return DataAccess()
    val grant = assistants.singleOrNull { it.id == scope } ?: return DataAccess()
    val memory = grant.memoryId.takeIf { grant.enableMemory }
    return DataAccess(
        memory, scope.takeIf { grant.enableRecentChatsReference },
        if (includeLegacyMemory && memory != null) legacyMemoryScopes(chat, memory) else emptySet(),
    )
}

/** A model id only locates a candidate route. Only an exact call-v2 match proves the store.
 * Keep the digests, not the old providers, and never rebind an approval to the new target. */
private fun Settings.legacyMemoryScopes(chat: Conversation, memory: String): Set<String> = buildSet {
    val checked = mutableSetOf<Pair<Uuid, String>>()
    fun candidate(id: Uuid?, name: String) {
        if (id == null || !checked.add(id to name)) return
        val model = findModelById(id) ?: return
        val provider = model.findProvider(providers) ?: return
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

internal fun Settings.retryPolicy() = if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE

/** App-side projections only. No settings, catalogue, preset or service locator survives resolution. */
internal class LocalResources(
    val target: LocalExecutionTarget?,
    val child: LocalExecutionTarget?,
    val access: DataAccess,
    val servers: List<McpServerConfig>,
    val search: SearchServiceOptions?,
    val searchCommon: SearchCommonOptions,
    val ocr: LocalExecutionTarget?,
) {
    fun bind(chat: Conversation) = LocalTurnBinding(chat, checkNotNull(target) {
        chat.config?.localProblem ?: "当前模型或供应商不可用，请重新选择聊天模型"
    }, access)
}

internal typealias LiveTurn = () -> Pair<LocalResources, Conversation>

/** Re-read the original choices, not the new selection. A missing resource remains missing. */
internal fun Settings.localResources(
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
    )
}

internal fun Settings.liveTurn(chat: Conversation, choices: ConversationConfig, compression: Boolean = false) =
    // Live checks compare the store grant. Don't rescan old messages on every tool or network dispatch.
    localResources(chat, choices, compression, includeLegacyMemory = false) to chat

/** Picker-only catalogue facts. Running tools and retries never need the other models. */
internal class ModelLabel(val id: Uuid, val displayName: String, val channel: String)
internal class LocalOptions(
    val resources: LocalResources, val models: Map<Uuid, ModelLabel>, val canReapply: Boolean,
    val searchOnly: Boolean = false,
)

internal fun Settings.localOptions(chat: Conversation) = LocalOptions(
    localResources(chat),
    buildMap {
        for (owner in providers) for (model in owner.models) {
            if (model.availableOn(owner)) put(model.id, ModelLabel(model.id, model.displayName, (model.providerOverwrite ?: owner).name))
        }
    },
    assistants.singleOrNull { it.id == chat.assistantId } != null,
)

/** Ephemeral inputs to request assembly; not the live resource check and never serialized. */
internal class TurnInputs(
    val resources: LocalResources,
    val retry: RetryPolicy,
    val nickname: String = "",
    val ocrPrompt: String = "",
    val useRoleName: Boolean = false,
    val quote: me.rerere.rikkahub.data.ai.context.TargetQuote? = null,
)

internal fun Settings.chatInputs(chat: Conversation): TurnInputs {
    val resources = localResources(chat)
    return TurnInputs(resources, retryPolicy(), displaySetting.userNickname, ocrPrompt,
        useRoleName = assistants.singleOrNull { it.id == chat.assistantId }?.useAssistantAvatar == true)
}

internal fun Settings.compressionInputs(chat: Conversation) =
    TurnInputs(localResources(chat, compression = true), retryPolicy())

/** Independent model tasks have no chat turn or preset. Only recheck the slot they selected. */
internal class AuxiliaryRequest(
    val target: LocalExecutionTarget?,
    val prompt: String,
    val reasoning: ReasoningLevel,
    private val current: () -> LocalExecutionTarget?,
) {
    fun requireCurrent() {
        check(target != null && current()?.requestKey == target.requestKey) { "模型或渠道已变更" }
    }
}

internal fun Settings.translationRequest(current: () -> LocalExecutionTarget?) = AuxiliaryRequest(
    resolve(ModelChoice(translateModeId)), translatePrompt, ReasoningLevel.fromBudgetTokens(translateThinkingBudget), current,
)
