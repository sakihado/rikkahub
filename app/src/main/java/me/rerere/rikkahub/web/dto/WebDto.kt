package me.rerere.rikkahub.web.dto

import me.rerere.rikkahub.data.ai.HistoryActionScopes
import me.rerere.rikkahub.data.model.attemptOnly
import me.rerere.rikkahub.data.ai.context.displayCard
import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.ConversationOptions
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayAnnotations
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceFollowUp
import me.rerere.rikkahub.data.ai.context.maintenanceFollowUp
import me.rerere.rikkahub.data.ai.context.MessageContextStatus
import me.rerere.rikkahub.data.ai.context.slices
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.MaintenanceRecord
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.ReplyMark
import me.rerere.rikkahub.data.model.label
import me.rerere.rikkahub.data.model.publicPart
import me.rerere.rikkahub.data.model.visibleMarks
import me.rerere.rikkahub.data.model.replyNode

// ========== Request DTOs ==========

@Serializable
data class SendMessageRequest(
    val parts: List<UIMessagePart>,
    // Used only on creation, never when sending to existing history.
    val assistantId: String? = null,
    val folderId: String? = null,
)

@Serializable
data class RegenerateRequest(
    val messageId: String,
    val expectedScope: String? = null,
)

@Serializable
data class ToolApprovalRequest(
    val toolCallId: String,
    val approved: Boolean,
    val reason: String = "",
    val answer: String? = null,
)

@Serializable
data class EditMessageRequest(
    val parts: List<UIMessagePart>,
    val version: String? = null,
)

@Serializable
data class ForkConversationRequest(
    val messageId: String,
    val expectedPrefix: String? = null,
)

@Serializable
data class SelectMessageNodeRequest(
    val selectIndex: Int,
    val version: String? = null,
)

@Serializable
data class UpdateConversationTitleRequest(
    val title: String
)

// 只更新传了值的字段；不允许写回角色或供应商
@Serializable
data class UpdateConversationConfigRequest(
    val chatModelId: String? = null,
    val reasoningLevel: ReasoningLevel? = null,
    val enableWebSearch: Boolean? = null,
    val builtInSearch: Boolean? = null,
    val searchServiceId: String? = null,
    val quickMessageId: String? = null,
    val mcpServerId: String? = null,
    val enabled: Boolean? = null,
)

@Serializable
data class CreateFolderRequest(
    val name: String
)

@Serializable
data class RenameFolderRequest(
    val name: String
)

@Serializable
data class MoveConversationToFolderRequest(
    // null 表示移出文件夹（未归类）
    val folderId: String? = null
)

@Serializable
data class UpdateAssistantRequest(
    val assistantId: String
)

@Serializable
data class UpdateFavoriteModelsRequest(
    val modelIds: List<String>,
)

@Serializable
data class WebAuthTokenRequest(
    val password: String,
)

// ========== Response DTOs ==========

@Serializable
data class ConversationListDto(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val folderId: String? = null,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false
)

@Serializable
data class FolderDto(
    val id: String,
    val name: String,
    val sortIndex: Int,
    val createAt: Long,
)

@Serializable
data class PagedResult<T>(
    val items: List<T>,
    val nextOffset: Int? = null,
    val hasMore: Boolean = nextOffset != null
)

@Serializable
data class UploadedFileDto(
    val id: Long,
    val url: String,
    val fileName: String,
    val mime: String,
    val size: Long
)

@Serializable
data class UploadFilesResponseDto(
    val files: List<UploadedFileDto>
)

@Serializable
data class ConversationDto(
    val id: String,
    val assistantId: String,
    val title: String,
    val messages: List<MessageNodeDto>,
    val chatSuggestions: List<String>,
    val isPinned: Boolean,
    val customSystemPrompt: String? = null,
    val config: WebConversationConfig? = null,
    val workspaceCwd: String? = null,
    val folderId: String? = null,
    val createAt: Long,
    val updateAt: Long,
    val isGenerating: Boolean = false,
    val replyAction: String? = null,
    val replyMessageId: String? = null,
    val contextPolicy: ConversationContextPolicy = ConversationContextPolicy(),
    val handoffs: List<CheckpointDto> = emptyList(),
    val maintenance: List<MaintenanceRecordDto> = emptyList(),
    val maintenanceFollowUp: MaintenanceFollowUp? = null,
    val selectionStateVersion: String = "",
)

/** Only counters and outcome codes cross the Web boundary, never planner fingerprints or sources. */
@Serializable
data class MaintenanceRecordDto(
    val time: Long,
    val reason: String,
    val result: String,
    val before: Int,
    val afterTrim: Int,
    val after: Int,
    val target: Int,
    val recentTokens: Int,
    val protectedCount: Int,
    val batches: Int,
    val candidateGroups: Int,
    val trimmed: Int,
    val elapsedMs: Long,
    val softRelaxed: Boolean,
    val estimatedNetTokens: Long?,
    val attachments: Int,
    val shortfall: Long?,
    val summaryCalls: Int?,
    val manualIntent: String?,
    val indexed: Int?,
    val folded: Int?,
)

private fun MaintenanceRecord.toWebRecord() = MaintenanceRecordDto(
    time, reason, result, before, afterTrim, after, target, recentTokens, protectedCount, batches,
    candidateGroups, trimmed, elapsedMs, softRelaxed, estimatedNetTokens, attachments, shortfall,
    summaryCalls, manualIntent, indexed, folded,
)

@Serializable
data class CheckpointDto(
    val version: String,
    val id: String,
    val handoff: String,
    val parentId: String?,
    val automatic: Boolean?,
    val createdAt: Long?,
    val messages: Int,
    val units: Int,
    val descendants: Int,
    val inputTokens: Int?,
    val outputTokens: Int?,
    val durationMs: Long?,
)

@Serializable
data class BulkContextRequest(val keep: Int, val instructions: String = "", val trim: Boolean = false)

@Serializable
internal data class MaintainRequest(val options: MaintenanceOptions, val version: String, val confirmModel: Boolean = false)

@Serializable
data class ReviseCheckpointRequest(val text: String?, val version: String)

@Serializable
data class MessageNodeDto(
    val contextStatus: MessageContextStatus? = null,
    val id: String,
    val messages: List<MessageDto>,
    val selectIndex: Int,
    val prefixVersion: String = "",
    val regenerateScope: String? = null,
)

@Serializable
data class MessageDto(
    val id: String,
    val role: String,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: String,
    val finishedAt: String? = null,
    val modelId: String? = null,
    val modelSnapshot: ModelSnapshot? = null,
    val marks: List<ReplyMark> = emptyList(),
    val lastSource: String? = null,
    val usage: TokenUsage? = null,
    val generationTimeMs: Long? = null,
    // usage 是多步累计值，lastUsage 是最后一次请求自己的
    val lastUsage: TokenUsage? = null,
    val stepCount: Int? = null,
    val translation: String? = null,
    val supplementIndices: List<Int> = emptyList(),
    val attemptOnly: Boolean = false,
)

@Serializable
data class ForkConversationResponse(
    val conversationId: String
)

@Serializable
data class MessageSearchResultDto(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Long,
    val snippet: String,
)

@Serializable
data class WebAuthTokenResponse(
    val token: String,
    val expiresAt: Long,
)

// ========== Error Response ==========

@Serializable
data class ErrorResponse(
    val error: String,
    val code: Int
)

// ========== SSE Event DTOs ==========

@Serializable
internal data class ConversationSnapshotEvent(
    val incarnation: Int,
    val commitSeq: Long,
    val conversation: ConversationDto,
    val preview: MessagePreviewEvent?,
    val failed: Boolean,
    val serverTime: Long = System.currentTimeMillis(),
    val type: String = "snapshot",
)

/** Only invalidates the options read. Never send the private inputs that caused the change. */
@Serializable
internal data class OptionsChangedEvent(
    val incarnation: Int,
    val commitSeq: Long,
    val type: String = "options_changed",
)

/** Non-persistent hint for the same acknowledged revision. No transcript or settings. */
@Serializable
internal data class ReplyActionEvent(
    val incarnation: Int,
    val commitSeq: Long,
    val replyAction: String,
    val type: String = "reply_action",
)

@Serializable
internal data class MessagePreviewEvent(
    val incarnation: Int,
    val commitSeq: Long,
    val turnId: String,
    val nodeId: String,
    val messageId: String,
    // New replies have no durable node yet. Never infer an append from a missing target.
    val target: PreviewTarget,
    val message: MessageDto,
    val type: String = "message_preview",
)

@Serializable
internal enum class PreviewTarget { APPEND, BRANCH, REPLACE }

@Serializable
internal data class NodeCommitEvent(
    val incarnation: Int,
    val prevCommitSeq: Long,
    val commitSeq: Long,
    // All header fields (including nullable ones); messages contains replacements only.
    val delta: ConversationDto,
    val appended: List<MessageNodeDto>,
    val removedNodeIds: List<String>,
    // Changing the selected message IDs invalidates even untouched rows' command versions.
    val retainedContext: List<MessageContextStatus>,
    val keepPreview: Boolean,
    val failed: Boolean,
    val serverTime: Long = System.currentTimeMillis(),
    val type: String = "node_commit",
)

@Serializable
data class ConversationListInvalidateEvent(
    val type: String = "invalidate",
    val timestamp: Long
)

@Serializable
data class FolderListEvent(
    val folders: List<FolderDto>,
)

// ========== Conversion Extensions ==========

fun ConversationSummary.toListDto(isGenerating: Boolean = false) = ConversationListDto(
    id = id.toString(),
    assistantId = assistantId.toString(),
    title = title,
    isPinned = isPinned,
    folderId = folderId?.toString(),
    createAt = createAt.toEpochMilli(),
    updateAt = updateAt.toEpochMilli(),
    isGenerating = isGenerating
)

// Directory metadata is public to the Web client; legacy project columns never cross the wire.
fun Project.toDto() = FolderDto(
    id = id.toString(),
    name = name,
    sortIndex = sortIndex,
    createAt = createAt.toEpochMilli(),
)

fun Conversation.toDto(isGenerating: Boolean = false): ConversationDto {
    val history = ContextHistory(this)
    val scopes = HistoryActionScopes(this)
    return webView(isGenerating, history, messageNodes.mapIndexed { index, node -> node.toDto(history, scopes, index) }, scopes)
}

internal fun Conversation.webView(
    isGenerating: Boolean,
    history: ContextHistory,
    nodes: List<MessageNodeDto>,
    scopes: HistoryActionScopes,
): ConversationDto {
    val sources = mutableSetOf<kotlin.uuid.Uuid>()
    var units = 0
    return ConversationDto(
        id = id.toString(),
        assistantId = assistantId.toString(),
        title = title,
        messages = nodes,
        contextPolicy = contextState.policy,
        replyMessageId = replyNode?.currentMessage?.id?.toString(),
        maintenance = contextState.records.map { it.toWebRecord() },
        maintenanceFollowUp = history.maintenanceFollowUp(),
        selectionStateVersion = scopes.truncation,
        handoffs = history.checkpoints.map { entry ->
            val inputs = entry.evidence
            if (inputs == null) for (slice in entry.slices()) {
                sources += slice.messageId
                units += slice.parts.size
            }
            CheckpointDto(history.branchVersion, entry.id.toString(), entry.handoff, entry.parentId?.toString(), entry.automatic, entry.createdAt,
                inputs?.size ?: sources.size, inputs?.sumOf { it.parts.size } ?: units,
                contextState.descendants(entry.id).size, entry.inputTokens, entry.outputTokens, entry.durationMs)
        },
        chatSuggestions = chatSuggestions,
        isPinned = isPinned,
        customSystemPrompt = customSystemPrompt,
        config = config?.let(::webConfig),
        workspaceCwd = workspaceCwd,
        folderId = folderId?.toString(),
        createAt = createAt.toEpochMilli(),
        updateAt = updateAt.toEpochMilli(),
        isGenerating = isGenerating
    )
}

internal fun MessageNode.toDto(
    history: ContextHistory,
    scopes: HistoryActionScopes,
    index: Int,
) = MessageNodeDto(
    contextStatus = history.statusFor(currentMessage.id),
    id = id.toString(),
    messages = messages.mapIndexed { i, message ->
        val dto = history.displayCard(message).toDto()
        candidates?.get(i)?.let { dto.copy(supplementIndices = message.supplementPartIndices.toList(), attemptOnly = attemptOnly) } ?: dto
    },
    selectIndex = selectIndex,
    prefixVersion = scopes.prefix(index),
    regenerateScope = scopes.regenerate(index),
)

fun UIMessage.toDto(preview: Boolean = false): MessageDto {
    val marks = visibleMarks()
    val hint = previewSource?.takeIf { outputStart < parts.size }
    return MessageDto(
        id = id.toString(),
        role = role.name,
        parts = parts.mapIndexed { index, part -> part.publicPart(index) },
        annotations = annotations.displayAnnotations(),
        createdAt = createdAt.toString(),
        finishedAt = finishedAt?.toString(),
        modelId = (hint?.modelId ?: modelId)?.toString().takeIf { marks.isEmpty() },
        modelSnapshot = (hint?.model ?: modelSnapshot).takeIf { marks.isEmpty() },
        marks = marks,
        usage = usage.takeUnless { preview },
        generationTimeMs = generationTimeMs.takeUnless { preview },
        lastUsage = lastRequestUsage().takeUnless { preview },
        lastSource = lastRequestSource?.label().takeUnless { preview },
        stepCount = stepCount.takeUnless { preview },
        translation = translation,
    )
}

@Serializable
data class WebConversationConfig(
    val chatModelId: String?,
    val reasoningLevel: me.rerere.ai.core.ReasoningLevel,
    val enableWebSearch: Boolean,
    val builtInSearch: Boolean,
    val mcpServers: Set<String>,
    val quickMessageIds: Set<String>,
    val searchServiceId: String?,
)

internal fun webConfig(config: ConversationConfig) = WebConversationConfig(
    config.modelId?.toString(), config.reasoning, config.web, config.builtIn,
    config.servers.mapTo(linkedSetOf()) { it.toString() },
    config.quickMessages.mapTo(linkedSetOf()) { it.toString() }, config.searchService?.toString(),
)

/** Remote clients cannot grant host access, change roles or inspect private workspace/skill state. */
@Serializable
internal data class WebOptions(
    val selected: WebConversationConfig,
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
)

internal fun ConversationOptions.webOptions() = WebOptions(
    webConfig(selected), restore.mapNotNullTo(linkedSetOf()) { choice ->
        when (choice) {
            is Choice.Restore -> choice.field.takeUnless { it == Choice.Field.TARGET }?.name
            is Choice.Server -> "MCP:${choice.id}"
            is Choice.Quick -> "QUICK:${choice.id}"
            else -> null
        }
    }, canGenerate, modelUnavailable, selected.role?.requiresConnectionParameters == true, supportsBuiltInSearch,
    exposed.search == SearchMode.BUILT_IN, exposed.search == SearchMode.EXTERNAL, exposed.searchUnavailable,
    exposed.servers.keys.mapTo(linkedSetOf()) { it.toString() }, availableModels.mapTo(linkedSetOf()) { it.toString() },
)
