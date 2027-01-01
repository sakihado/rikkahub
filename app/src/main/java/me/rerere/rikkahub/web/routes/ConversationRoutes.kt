package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.data.ai.selectedSource
import me.rerere.ai.util.isAttachmentPart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.ConversationAction
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.service.ConversationFacade
import me.rerere.rikkahub.service.QueueReceipt
import me.rerere.rikkahub.service.continuation
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.EditMessageRequest
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.data.model.publicPart
import me.rerere.rikkahub.data.model.withWebMetadata
import me.rerere.rikkahub.web.dto.BulkContextRequest
import me.rerere.rikkahub.web.dto.MaintainRequest
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.web.dto.ReviseCheckpointRequest
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.ForkConversationRequest
import me.rerere.rikkahub.web.dto.ForkConversationResponse
import me.rerere.rikkahub.web.dto.MoveConversationToFolderRequest
import me.rerere.rikkahub.web.dto.PagedResult
import me.rerere.rikkahub.web.dto.RegenerateRequest
import me.rerere.rikkahub.web.dto.SelectMessageNodeRequest
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.dto.MessageSearchResultDto
import me.rerere.rikkahub.web.dto.UpdateConversationConfigRequest
import me.rerere.rikkahub.web.dto.UpdateConversationTitleRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.web.dto.webOptions
import kotlin.uuid.Uuid

internal fun QueueReceipt?.webSendStatus(): String = when (this) {
    QueueReceipt.ACCEPTED -> "accepted"
    QueueReceipt.PAUSED -> "queued_paused"
    else -> error("Personal send did not produce a durable receipt")
}

/** Keep the same enclosing authentication as the other conversation commands. */
internal fun Route.conversationStopRoute(stop: suspend (Uuid, Uuid) -> Boolean) {
    post("/{id}/stop") {
        val id = call.parameters["id"].toUuid("conversation id")
        // Never resolve a missing/stale target against the current job: it may be the next turn.
        val target = call.request.queryParameters["target"].toUuid("stop target")
        if (!stop(id, target)) throw ConflictException("Generation has changed")
        call.respond(HttpStatusCode.OK, mapOf("status" to "stopped"))
    }
}

fun Route.conversationRoutes(
    chatService: ConversationFacade,
    conversationRepo: ConversationRepository,
    projectRepo: ProjectRepository,
    settingsStore: SettingsStore,
) {
    route("/conversations") {
        // GET /api/conversations - Global directory
        get {
            val runningIds = chatService.observeRunningIds().first()
            val conversations = conversationRepo
                .observeDirectory()
                .first()
                .map { conversation ->
                    conversation.toListDto(isGenerating = conversation.id in runningIds)
                }
            call.respond(conversations)
        }

        // GET /api/conversations/paged?offset=0&limit=20&query=foo&folderId=none|<uuid>
        // folderId: absent = all conversations, "none" = unfiled only, <uuid> = that folder
        get("/paged") {
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            val folderParam = call.request.queryParameters["folderId"]?.trim()

            if (offset < 0) {
                throw BadRequestException("offset must be >= 0")
            }
            if (limit !in 1..100) {
                throw BadRequestException("limit must be in 1..100")
            }

            val page = conversationRepo.directoryPage(
                filter = directoryFilter(folderParam, call.request.queryParameters["assistantId"]),
                query = query,
                offset = offset,
                limit = limit,
            )
            val runningIds = chatService.observeRunningIds().first()

            call.respond(
                PagedResult(
                    items = page.items.map { conversation ->
                        conversation.toListDto(isGenerating = conversation.id in runningIds)
                    },
                    nextOffset = page.nextOffset
                )
            )
        }

        // GET /api/conversations/search?query=foo - Full-text search messages
        get("/search") {
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            if (query.isBlank()) {
                call.respond(emptyList<MessageSearchResultDto>())
                return@get
            }
            val results = conversationRepo.searchMessages(query)
            call.respond(results.map { result ->
                MessageSearchResultDto(
                    nodeId = result.nodeId,
                    messageId = result.messageId,
                    conversationId = result.conversationId,
                    title = result.title,
                    updateAt = result.updateAt.toEpochMilli(),
                    snippet = result.snippet,
                )
            })
        }

        // GET /api/conversations/{id} - Get single conversation
        get("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val conversation = chatService.getConversation(uuid)
                ?: throw NotFoundException("Conversation not found")

            val execution = chatService.observeExecution(uuid).first()
            call.respond(conversation.toDto(execution != null).copy(
                stopTarget = execution?.id?.toString(),
                replyAction = conversation.continuation(settingsStore.settingsFlow.value.selectedSource(conversation)).name,
            ))
        }

        // DELETE /api/conversations/{id} - Delete conversation
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            conversationRepo.requireConversation(uuid)

            chatService.deleteConversation(uuid)
            call.respond(HttpStatusCode.NoContent)
        }

        // POST /api/conversations/{id}/pin - Toggle pinned status
        post("/{id}/pin") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            chatService.toggleConversationPinned(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate-title - Regenerate conversation title
        post("/{id}/regenerate-title") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            conversationRepo.requireConversation(uuid)

            chatService.generateTitle(uuid, force = true)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/title - Update conversation title
        post("/{id}/title") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationTitleRequest>()
            val title = request.title.trim()

            if (title.isEmpty()) {
                throw BadRequestException("Title must not be blank")
            }

            conversationRepo.requireConversation(uuid)

            chatService.perform(uuid, ConversationAction.SetTitle(title))
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        get("/{id}/options") {
            val id = call.parameters["id"].toUuid("conversation id")
            val result = chatService.perform(id, ConversationAction.Options)
            call.respond(checkNotNull(result.options).webOptions(result.execution))
        }

        // The browser owns unsent input. Keep its conversation baseline, not the text, on the device.
        post("/{id}/draft") {
            val id = call.parameters["id"].toUuid("conversation id")
            chatService.perform(id, ConversationAction.RetainDraft)
            call.respond(mapOf("status" to "ok"))
        }

        // POST /api/conversations/{id}/config - Update the chat configuration held by the conversation
        post("/{id}/config") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationConfigRequest>()
            if (chatService.getConversation(uuid) == null) throw NotFoundException("Conversation not found")

            val change = ConversationAction.Configure(
                modelId = request.chatModelId?.toUuid("chatModelId"),
                reasoning = request.reasoningLevel,
                web = request.enableWebSearch,
                builtIn = request.builtInSearch,
                searchService = request.searchServiceId?.toUuid("search service"),
                quick = request.quickMessageId?.let { Choice.Quick(it.toUuid("quick message"), request.enabled) },
                server = request.mcpServerId?.let { Choice.Server(it.toUuid("mcp server"), request.enabled) },
            )
            try {
                chatService.perform(uuid, change)
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid conversation choice")
            }
            // Clients already consume the acknowledged delta over SSE; never reparse the transcript here.
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/folder - Move conversation to a folder (null = unfiled)
        post("/{id}/folder") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<MoveConversationToFolderRequest>()

            conversationRepo.requireConversation(uuid)
            val targetFolderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            if (targetFolderId != null && projectRepo.getById(targetFolderId) == null) {
                throw NotFoundException("Folder not found")
            }
            chatService.moveConversationToFolder(uuid, targetFolderId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/messages - Send a message
        post("/{id}/messages") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val result = chatService.perform(uuid, call.receive<SendMessageRequest>().sendAction())
            call.respond(HttpStatusCode.Accepted, mapOf("status" to result.queue.webSendStatus()))
        }

        post("/{id}/context") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            call.respond(chatService.perform(uuid, ConversationAction.Context(call.receive<ContextCommand>())).context!!)
        }

        post("/{id}/context-policy") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val fields = call.receive<JsonObject>()
            val action = try {
                // Strict partial decoding: null or an unknown field must not silently select a default.
                ConversationAction.Policy.decode(fields)
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid maintenance policy")
            }
            chatService.perform(uuid, action)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        post("/{id}/maintenance/preview") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val body = call.receive<JsonObject>()
            val plan = maintenanceRequest {
                val options = Json.decodeFromJsonElement<MaintenanceOptions>(body)
                checkNotNull(chatService.perform(uuid, ConversationAction.PreviewMaintenance(options)).maintenance)
            }
            call.respond(plan)
        }

        post("/{id}/maintenance") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val body = call.receive<JsonObject>()
            val plan = maintenanceRequest {
                val request = Json.decodeFromJsonElement<MaintainRequest>(body)
                val action = ConversationAction.Maintain(request.options, request.version, request.confirmModel)
                checkNotNull(chatService.perform(uuid, action).maintenance)
            }
            call.respond(if (plan.requiresModel) HttpStatusCode.Accepted else HttpStatusCode.OK, plan)
        }

        post("/{id}/context-bulk") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<BulkContextRequest>()
            if (request.keep < 0) throw BadRequestException("Invalid history range")
            if (request.trim) chatService.perform(uuid, ConversationAction.Trim(request.keep))
            else chatService.perform(uuid, ConversationAction.Compress(request.instructions, request.keep))
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        post("/{id}/checkpoints/{checkpointId}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val checkpointId = call.parameters["checkpointId"].toUuid("checkpoint id")
            val request = call.receive<ReviseCheckpointRequest>()
            chatService.initializeConversation(uuid)
            chatService.perform(uuid, ConversationAction.Revise(checkpointId, request.text, request.version))
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/messages/{messageId}/edit - Edit a message as a new branch version
        post("/{id}/messages/{messageId}/edit") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receive<EditMessageRequest>()

            chatService.initializeConversation(uuid)
            val original = chatService.getConversation(uuid)?.getMessageNodeByMessageId(messageId)
                ?.messages?.singleOrNull { it.id == messageId } ?: throw NotFoundException("Message not found")
            chatService.perform(uuid, ConversationAction.Edit(messageId, original.restoreWebParts(request.parts), expected = original, version = request.version))

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/fork - Create a forked conversation up to message
        post("/{id}/fork") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<ForkConversationRequest>()
            val messageId = request.messageId.toUuid("message id")

            chatService.initializeConversation(uuid)
            val fork = chatService.perform(uuid, ConversationAction.Fork(messageId, request.expectedPrefix ?: throw ConflictException("Refresh the conversation before retrying"))).fork!!

            call.respond(HttpStatusCode.Created, ForkConversationResponse(conversationId = fork.id.toString()))
        }

        // DELETE /api/conversations/{id}/messages/{messageId} - Delete a message
        delete("/{id}/messages/{messageId}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")

            val scope = call.request.queryParameters["expectedScope"]?.takeIf(String::isNotBlank)
                ?: throw ConflictException("Refresh the conversation before deleting")
            chatService.initializeConversation(uuid)
            chatService.perform(uuid, ConversationAction.Delete(messageId, scope))

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/select - Switch branch selection for a message node
        post("/{id}/nodes/{nodeId}/select") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val nodeId = call.parameters["nodeId"].toUuid("node id")
            val request = call.receive<SelectMessageNodeRequest>()

            chatService.initializeConversation(uuid)
            chatService.perform(uuid, ConversationAction.Select(nodeId, request.selectIndex, request.version))

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/regenerate - Regenerate message
        post("/{id}/regenerate") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<RegenerateRequest>()
            val messageId = request.messageId.toUuid("message id")

            chatService.initializeConversation(uuid)
            val conversation = chatService.getConversation(uuid)
                ?: throw NotFoundException("Conversation not found")
            if (conversation.getMessageNodeByMessageId(messageId) == null) {
                throw NotFoundException("Message not found")
            }

            chatService.perform(uuid, ConversationAction.Regenerate(messageId, request.expectedScope ?: throw ConflictException("Refresh the conversation before retrying")))
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        conversationStopRoute(chatService::stopExecution)

        // POST /api/conversations/{id}/tool-approval - Handle tool approval
        post("/{id}/tool-approval") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<ToolApprovalRequest>()
            val status = webToolApprovalStatus(request) { toolCallId, approved, reason, answer ->
                chatService.handleToolApproval(uuid, toolCallId, approved, reason, answer)
            }
            if (status == HttpStatusCode.Accepted) {
                call.respond(status, mapOf("status" to "accepted"))
            } else {
                call.respond(status, ErrorResponse("Tool decision is not allowed or is no longer pending", status.value))
            }
        }

        conversationStreamRoute(initialize = { id, preset, project ->
            chatService.initialize(id, preset, project)
        }, observe = chatService::observeStream, hints = { settingsStore.settingsFlow.value.streamHints(it) })
    }
}

// Reject unknown options rather than falling back to a broader range. Never echo a supplied prompt.
private inline fun <T> maintenanceRequest(block: () -> T): T = try {
    block()
} catch (error: ContextStateException) {
    throw ConflictException(if (error.errorCode == "CONFIRM_MODEL") "Confirm the model call first" else "Plan changed; preview again")
} catch (_: IllegalArgumentException) {
    throw BadRequestException("Invalid maintenance options or range")
}

internal fun directoryFilter(folder: String?, assistant: String?) = ConversationFilter(
    scope = when (folder) {
        null -> ProjectScope.All
        "", "none" -> ProjectScope.Unfiled
        else -> ProjectScope.InProject(folder.toUuid("folderId"))
    },
    assistantId = assistant?.toUuid("assistantId"),
)

private suspend fun ConversationRepository.requireConversation(id: Uuid) {
    if (!existsConversationById(id)) throw NotFoundException("Conversation not found")
}

/** Only generic approvals are exposed to Web; the host must durably accept the decision. */
internal suspend fun webToolApprovalStatus(
    request: ToolApprovalRequest,
    submitDecision: (toolCallId: String, approved: Boolean, reason: String, answer: String?) -> Deferred<Boolean>,
): HttpStatusCode = if (submitDecision(request.toolCallId, request.approved, request.reason, request.answer).await()) {
    HttpStatusCode.Accepted
} else HttpStatusCode.Forbidden

/** Web never receives an execution scope. Resolve unchanged protected slots only from this
 * reply, in order; normal edit validation still checks the originals against latest committed. */
internal fun UIMessage.restoreWebParts(edited: List<UIMessagePart>): List<UIMessagePart> {
    fun protected(part: UIMessagePart) = part is UIMessagePart.Tool || part is UIMessagePart.ServerTool ||
        part is UIMessagePart.Reasoning || part is UIMessagePart.Notice
    val kept = parts.filter(::protected).iterator()
    val used = mutableSetOf<Int>()
    return edited.map { part ->
        if (part.isAttachmentPart()) {
            // Coordinates survive insertions/deletions and equal-looking duplicates. They are
            // hints, not grants. Omission (including bytes) comes only from the original.
            val source = part.metadata?.get("sourcePart")
            val visible = part.withWebMetadata(null)
            if (source != null) {
                val index = (source as? JsonPrimitive)?.intOrNull ?: throw BadRequestException("Invalid source part")
                val original = parts.getOrNull(index)
                if (!used.add(index) || original == null || !original.isAttachmentPart() ||
                    original.withWebMetadata(null) != visible) throw BadRequestException("Attachment changed")
                return@map original
            }
            // Older Web drafts did not carry coordinates. Never reinterpret an omitted
            // original as a new upload. A genuine new part can carry only public file data.
            val matches = parts.indices.filter { parts[it].isAttachmentPart() && parts[it].withWebMetadata(null) == visible }
            if (matches.isNotEmpty()) {
                val index = matches.singleOrNull()?.takeIf(used::add) ?: throw BadRequestException("Ambiguous attachment")
                return@map parts[index]
            }
            val fileId = part.metadata?.get("fileId") as? JsonPrimitive
            return@map part.withWebMetadata(fileId?.let { JsonObject(mapOf("fileId" to it)) })
        }
        if (!protected(part)) return@map part.publicPart()
        if (!kept.hasNext()) throw BadRequestException("Invalid retained part")
        val original = kept.next()
        if (original.publicPart() != part) throw BadRequestException("Retained part changed")
        original
    }
}

internal fun SendMessageRequest.sendAction(): ConversationAction.Send {
    if (parts.any { it is UIMessagePart.Tool }) throw BadRequestException("Tool calls are not user input")
    return ConversationAction.Send(
        parts, assistantId = assistantId?.toUuid("assistant id"),
        projectId = folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id"), searchOnly = searchOnly,
    )
}
