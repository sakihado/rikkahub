package me.rerere.rikkahub.web.routes

import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ConversationRevision
import me.rerere.rikkahub.service.ConversationStreamState
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.ReplyActionEvent
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal fun Route.conversationStreamRoute(
    initialize: suspend (Uuid, Uuid?, Uuid?) -> Unit = { _, _, _ -> },
    replyAction: (Conversation) -> String? = { null },
    observe: (Uuid) -> Flow<ConversationStreamState>,
) {
    sse("/{id}/stream") {
        val id = call.parameters["id"]?.let { Uuid.parseOrNull(it) } ?: return@sse
        val query = call.request.queryParameters
        if (query["draft"] == "true") initialize(id, query["preset"]?.toUuid("preset"), query["project"]?.toUuid("project"))
        heartbeat { period = 1.seconds }
        observe(id).conversationEvents(replyAction).collect { send(data = it.json, event = it.event) }
    }
}

/** One writer per connection. Missed revisions are never diffed against a stale baseline. */
internal fun Flow<ConversationStreamState>.conversationEvents(
    replyAction: (Conversation) -> String? = { null },
    snapshot: (Conversation, Boolean) -> ConversationDto = { conversation, generating -> conversation.toDto(generating) },
): Flow<EventPayload> = flow {
    var previous: ConversationRevision? = null
    var generating = false
    var action: String? = null
    var shown: TurnPreview? = null
    collect { state ->
        val base = previous
        val current = state.revision
        // Settings wake the existing writer. Never resolve the endpoint on a token tick or
        // invent a new commit to update a hint for an unchanged revision.
        val nextAction = if (current === base && state.previewTick) action else replyAction(current.conversation)
        val preview = state.preview
        val last = shown
        val keep = last != null && preview != null && last.baseVersion == preview.baseVersion &&
            last.turnId == preview.turnId && last.nodeId == preview.nodeId && last.messageId == preview.messageId
        val commit = if (base != null && current !== base) state.commitSince(base, keep) else null
        when {
            commit != null -> {
                val delta = commit.delta.copy(replyAction = nextAction)
                emit(EventPayload(commit.type, JsonInstant.encodeToString(commit.copy(delta = delta))))
                if (!keep) shown = null
            }
            current !== base || generating != state.isGenerating || state.failed -> {
                // A job-only transition does not invent a commit. Never serialize raw exceptions.
                val event = ConversationSnapshotEvent(
                    current.incarnation, current.commitSeq, snapshot(current.conversation, state.isGenerating)
                        .copy(replyAction = nextAction),
                    preview?.toEvent(current), state.failed,
                )
                emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
                shown = preview
            }
            nextAction != null && nextAction != action -> {
                val event = ReplyActionEvent(current.incarnation, current.commitSeq, nextAction)
                emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
            }
        }
        action = nextAction
        previous = current
        generating = state.isGenerating
        if (state.previewTick && preview != null && preview !== shown) {
            val event = preview.toEvent(current)
            emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
            shown = preview
        }
    }
}
