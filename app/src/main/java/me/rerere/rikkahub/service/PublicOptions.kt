package me.rerere.rikkahub.service

import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.rikkahub.data.ai.SearchDelivery
import me.rerere.rikkahub.data.ai.ToolResolution
import me.rerere.ai.provider.ReasoningOptions
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.SearchMode

/** Common read-only values, not a grant. Never serialize a target, connection, original
 * custom field, full config or execution ID into an options response. */
@Serializable
internal data class PublicReasoning(
    val selected: ReasoningLevel,
    val enabled: Boolean,
    val declared: List<String>?,
    val choices: List<ReasoningLevel>,
    val requested: Map<String, String>,
    val equivalents: List<ReasoningLevel>,
    val overridden: Boolean,
    val protected: Boolean,
)

internal fun ReasoningOptions.publicReasoning() = PublicReasoning(
    selected, enabledOnModel, declaredEfforts?.filter { value ->
        value == "minimal" || ReasoningLevel.entries.any { it.effort == value }
    }, controls, requested.fields, equivalent(selected), requested.overridden, requested.protected,
)

@Serializable
data class PublicSelection(
    val chatModelId: String?,
    val reasoningLevel: ReasoningLevel,
    val enableWebSearch: Boolean,
    val builtInSearch: Boolean,
    val mcpServers: Set<String>,
    val quickMessageIds: Set<String>,
    val searchServiceId: String?,
)

internal fun publicSelection(config: ConversationConfig) = PublicSelection(
    config.modelId?.toString(), config.reasoning, config.web, config.builtIn,
    config.servers.mapTo(linkedSetOf()) { it.toString() },
    config.quickMessages.mapTo(linkedSetOf()) { it.toString() }, config.searchService?.toString(),
)

/** Only the offered method and fixed names of omitted built-ins, not protocol or client identity. */
@Serializable
data class SearchPlan(val delivery: SearchDelivery, val suppressed: Set<String>)

internal fun ToolResolution.searchPlan() = SearchPlan(delivery, suppressed.mapTo(linkedSetOf()) {
    when (it) {
        BuiltInTools.UrlContext -> "URL Context"
        BuiltInTools.ImageGeneration -> "Image generation"
        BuiltInTools.Search -> "Search"
    }
})

/** Remote clients cannot grant host access, change roles or inspect private workspace/skill state. */
@Serializable
internal data class PublicOptions(
    val selected: PublicSelection,
    val manual: Set<String>,
    val canGenerate: Boolean,
    val modelUnavailable: Boolean,
    val requiresMigration: Boolean,
    val supportsBuiltInSearch: Boolean,
    val builtInSearch: Boolean,
    val externalSearch: Boolean,
    val searchUnavailable: String?,
    val exposedServers: Set<String>,
    val availableModels: Set<String>,
    val nextReasoning: PublicReasoning?,
    val runningReasoning: PublicReasoning?,
    val nextSearch: SearchPlan,
    val runningSearch: SearchPlan?,
)

internal fun ConversationOptions.publicOptions(execution: RunningExecution? = null) = PublicOptions(
    publicSelection(selected), restore.mapNotNullTo(linkedSetOf()) { choice ->
        when (choice) {
            is Choice.Restore -> choice.field.takeUnless { it == Choice.Field.TARGET }?.name
            is Choice.Server -> "MCP:${choice.id}"
            is Choice.Quick -> "QUICK:${choice.id}"
            else -> null
        }
    }, canGenerate, modelUnavailable, selected.role?.requiresConnectionParameters == true, supportsBuiltInSearch,
    exposed.search == SearchMode.BUILT_IN, exposed.search == SearchMode.EXTERNAL, exposed.searchUnavailable,
    exposed.servers.keys.mapTo(linkedSetOf()) { it.toString() }, availableModels.mapTo(linkedSetOf()) { it.toString() },
    reasoning?.publicReasoning(), execution?.reasoning?.publicReasoning(),
    resolution.searchPlan(), execution?.search,
)
