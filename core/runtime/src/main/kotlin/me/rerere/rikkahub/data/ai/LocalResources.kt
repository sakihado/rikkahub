package me.rerere.rikkahub.data.ai
import kotlin.uuid.Uuid
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions

class LocalResources(
    val target: LocalExecutionTarget?,
    val child: LocalExecutionTarget?,
    val access: DataAccess,
    val servers: List<McpServerConfig>,
    val search: SearchServiceOptions?,
    val searchCommon: SearchCommonOptions,
    val ocr: LocalExecutionTarget?,
    val reasoning: (LocalExecutionTarget, me.rerere.ai.provider.TextGenerationParams) -> me.rerere.ai.provider.ReasoningOptions? = { _, _ -> null },
) {
    fun bind(chat: Conversation) = LocalTurnBinding(chat, checkNotNull(target) {
        chat.config?.localProblem ?: "当前模型或供应商不可用，请重新选择聊天模型"
    }, access)
}

typealias LiveTurn = () -> Pair<LocalResources, Conversation>


/** Picker-only catalogue facts. Running tools and retries never need the other models. */
class ModelLabel(val id: Uuid, val displayName: String, val channel: String)
class LocalOptions(
    val resources: LocalResources, val models: Map<Uuid, ModelLabel>, val canReapply: Boolean,
    val searchOnly: Boolean = false,
)


class TurnInputs(
    val resources: LocalResources,
    val retry: RetryPolicy,
    val nickname: String = "",
    val ocrPrompt: String = "",
    val useRoleName: Boolean = false,
    val quote: me.rerere.rikkahub.data.ai.context.TargetQuote? = null,
)


class AuxiliaryRequest(
    val target: LocalExecutionTarget?,
    val prompt: String,
    val reasoning: ReasoningLevel,
    private val current: () -> LocalExecutionTarget?,
) {
    internal fun guardedBy(checkSource: () -> Unit) = AuxiliaryRequest(target, prompt, reasoning) {
        current().also { checkSource() }
    }

    fun requireCurrent() {
        check(target != null && current()?.requestKey == target.requestKey) { "模型或渠道已变更" }
    }
}
