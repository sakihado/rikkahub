package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.model.BindingProblem
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** A preference, not a connection, an approval or the source of a historical message. */
data class ModelChoice(val modelId: Uuid, val providerId: Uuid? = null) {
    fun accepts(model: Model, actualProvider: Uuid) =
        model.id == modelId && (providerId == null || providerId == actualProvider)
}

val ConversationConfig.modelChoice: ModelChoice?
    get() = modelId?.let { ModelChoice(it, if (overrides.model == null) initialProviderId else overrides.providerId) }

val ConversationConfig.delegateChoice: ModelChoice?
    get() = delegationTarget?.let { ModelChoice(it, if (overrides.target == null) defaults?.delegateProviderId else overrides.target?.providerId) }

val ConversationConfig.localProblem: String?
    get() = when {
        bindingProblem == BindingProblem.DAMAGED_CONFIG -> "会话配置损坏，已保留原件，请重新选择预设和模型"
        bindingProblem != null || role == null || defaults == null -> "缺少原预设，无法补齐会话配置，请重新选择预设"
        role?.requiresConnectionParameters == true ->
            "预设含额外请求头或请求体，已阻止发送。请将必要参数迁到模型或独立连接，清除预设中的额外参数后重新应用预设。"
        else -> null
    }

fun memoryStoreKey(id: String): String = fingerprint("memory:$id")

/** Separate grants. A memory store does not identify a set of readable conversations. */
data class DataAccess(
    val memoryId: String? = null,
    val historyScope: Uuid? = null,
    // Candidate call-v2 digests for this store, only for records predating materialSource.
    val legacyMemoryScopes: Set<String> = emptySet(),
) {
    val memorySource = memoryId?.let(::memoryStoreKey)
}

/** Keep the persisted binding identical when verifying older material against its original route. */
fun localToolScope(
    conversationId: Uuid, presetId: Uuid, modelId: Uuid?, route: String, name: String, resource: String?,
): String = fingerprint(JsonInstant.encodeToString(listOf(
    "call-v2", conversationId.toString(), presetId.toString(), modelId?.toString(), route,
    // Legacy slot: no preset headers. An approval made with extra headers must NOT match.
    "[]", name, resource,
)))

/** One client-driven turn. Only the original selection is resolved again, never the next choice. */
class LocalTurnBinding(
    source: Conversation,
    val target: LocalExecutionTarget,
    val access: DataAccess,
) {
    val choices = checkNotNull(source.config)
    val role = checkNotNull(choices.role)
    private val conversationId = source.id
    private val presetId = source.assistantId
    private val dataScope = source.dataScopeId
    private val route = target.routeKey()

    init {
        require(choices.acp == null && choices.localProblem == null)
        require(choices.modelChoice?.accepts(target.model, target.setting.id) == true)
    }

    fun current(chat: Conversation, original: LocalExecutionTarget?, grants: DataAccess): Boolean {
        val config = chat.config ?: return false
        return chat.id == conversationId && chat.assistantId == presetId && chat.dataScopeId == dataScope &&
            config.acp == null && config.localProblem == null && config.projectPrompt == choices.projectPrompt &&
            (access.memoryId == null || access.memoryId == grants.memoryId) &&
            (access.historyScope == null || access.historyScope == grants.historyScope) &&
            original?.requestKey == target.requestKey
    }

    fun searchCurrent(config: ConversationConfig, sameExternalService: Boolean): Boolean {
        // A model switch changes defaults, but only an explicit search command revokes a turn.
        if (choices.searchCommand !== config.searchCommand && config.searchCommand?.mode != choices.searchMode) return false
        return when (choices.searchMode) {
            SearchMode.OFF -> false
            SearchMode.EXTERNAL -> sameExternalService && target.capabilities.supportsFunctions
            SearchMode.BUILT_IN -> target.capabilities.supportsBuiltInSearch
        }
    }

    fun toolBinding(name: String, resource: String?): String =
        localToolScope(conversationId, presetId, choices.modelId, route, name, resource)

    fun params(tools: List<Tool> = emptyList(), resolution: ToolResolution? = null): TextGenerationParams {
        val model = target.model
        return TextGenerationParams(
            model = model, temperature = role.temperature, topP = role.topP, maxTokens = role.maxTokens,
            tools = tools, builtInTools = resolution?.builtIns ?: target.capabilities.allowedBuiltIns(model.tools, tools.isNotEmpty()),
            reasoningLevel = choices.reasoning, customHeaders = model.customHeaders,
            customBody = role.sampling.map { CustomBody(it.key, it.value) } + model.customBodies,
            sessionId = conversationId.toString(),
        )
    }
}
