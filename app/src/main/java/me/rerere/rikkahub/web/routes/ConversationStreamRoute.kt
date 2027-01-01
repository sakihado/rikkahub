package me.rerere.rikkahub.web.routes

import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.rikkahub.data.ai.availableOn
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.rikkahub.service.SearchPlan
import me.rerere.rikkahub.service.chatTools
import me.rerere.rikkahub.service.searchPlan
import me.rerere.rikkahub.service.nextReasoning
import me.rerere.rikkahub.service.publicReasoning
import me.rerere.rikkahub.service.PublicReasoning
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.continuation
import me.rerere.rikkahub.service.ConversationRevision
import me.rerere.rikkahub.service.ConversationStreamState
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.OptionsChangedEvent
import me.rerere.rikkahub.web.dto.ReplyActionEvent
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.webConfig
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** Compare capabilities locally, not connection identities or credentials on the wire. */
internal data class ModelOptionsHint(
    val availableModels: Set<Uuid>,
    val selectedAvailable: Boolean,
    val reasoning: PublicReasoning?,
    val manual: Boolean,
    val supportsBuiltIn: Boolean,
    val supportsFunctions: Boolean,
    val googleTools: GoogleToolOptions?,
    val search: SearchPlan?,
)

internal class StreamHints(val replyAction: String? = null, val options: ModelOptionsHint? = null)

internal fun Settings.streamHints(chat: Conversation): StreamHints {
    val resources = localResources(chat, includeLegacyMemory = false)
    val target = resources.target
    val capabilities = target?.capabilities
    return StreamHints(
        chat.continuation(target?.source).name,
        ModelOptionsHint(
            availableModels = buildSet {
                for (owner in providers) for (model in owner.models) if (model.availableOn(owner)) add(model.id)
            },
            selectedAvailable = target != null,
            reasoning = chat.nextReasoning(resources)?.publicReasoning(),
            manual = chat.config?.overrides?.model != null,
            supportsBuiltIn = capabilities?.supportsBuiltInSearch == true,
            supportsFunctions = capabilities?.supportsFunctions == true,
            googleTools = capabilities?.google?.options,
            search = chat.config?.chatTools(resources)?.searchPlan(),
        ),
    )
}

internal fun Route.conversationStreamRoute(
    initialize: suspend (Uuid, Uuid?, Uuid?) -> Unit = { _, _, _ -> },
    hints: (Conversation) -> StreamHints = { StreamHints() },
    observe: (Uuid) -> Flow<ConversationStreamState>,
) {
    sse("/{id}/stream") {
        val id = call.parameters["id"]?.let { Uuid.parseOrNull(it) } ?: return@sse
        val query = call.request.queryParameters
        if (query["draft"] == "true") initialize(id, query["preset"]?.toUuid("preset"), query["project"]?.toUuid("project"))
        heartbeat { period = 1.seconds }
        observe(id).conversationEvents(hints).collect { send(data = it.json, event = it.event) }
    }
}

/** One writer per connection. Missed revisions are never diffed against a stale baseline. */
internal fun Flow<ConversationStreamState>.conversationEvents(
    hints: (Conversation) -> StreamHints = { StreamHints() },
    snapshot: (Conversation, Boolean) -> ConversationDto = { conversation, generating -> conversation.toDto(generating) },
): Flow<EventPayload> = flow {
    var previous: ConversationRevision? = null
    var priorTarget: String? = null
    var prior = StreamHints()
    var priorRunning: Pair<PublicReasoning?, SearchPlan?> = null to null
    var shown: TurnPreview? = null
    collect { state ->
        val stopTarget = state.execution?.id?.toString()
        val base = previous
        val current = state.revision
        // Settings wake the existing writer. Never resolve the endpoint on a token tick or
        // invent a new commit to update a hint for an unchanged revision.
        val next = if (current === base && state.previewTick) prior else hints(current.conversation)
        val nextAction = next.replyAction
        val preview = state.preview
        val last = shown
        val keep = last != null && preview != null && last.baseVersion == preview.baseVersion &&
            last.turnId == preview.turnId && last.nodeId == preview.nodeId && last.messageId == preview.messageId
        val commit = if (base != null && current !== base) state.commitSince(base, keep) else null
        when {
            commit != null -> {
                val delta = commit.delta.copy(replyAction = nextAction, stopTarget = stopTarget)
                emit(EventPayload(commit.type, JsonInstant.encodeToString(commit.copy(delta = delta))))
                if (!keep) shown = null
            }
            current !== base || priorTarget != stopTarget || state.failed -> {
                // A job-only transition does not invent a commit. Never serialize raw exceptions.
                val event = ConversationSnapshotEvent(
                    current.incarnation, current.commitSeq, snapshot(current.conversation, state.isGenerating)
                        .copy(replyAction = nextAction, stopTarget = stopTarget),
                    preview?.toEvent(current), state.failed,
                )
                emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
                shown = preview
            }
            nextAction != null && nextAction != prior.replyAction -> {
                val event = ReplyActionEvent(current.incarnation, current.commitSeq, nextAction)
                emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
            }
        }
        // The browser already re-queries when the public selection changes. A private rebind
        // can also ride on a commit: send the hint *after* that revision, never instead of it.
        val running = state.execution?.reasoning?.publicReasoning() to state.execution?.search
        if (base != null && (next.options != prior.options || running != priorRunning) &&
            current.conversation.assistantId == base.conversation.assistantId &&
            current.conversation.config?.let(::webConfig) == base.conversation.config?.let(::webConfig)
        ) {
            val event = OptionsChangedEvent(current.incarnation, current.commitSeq)
            emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
        }
        priorRunning = running
        prior = next
        previous = current
        priorTarget = stopTarget
        if (state.previewTick && preview != null && preview !== shown) {
            val event = preview.toEvent(current)
            emit(EventPayload(event.type, JsonInstant.encodeToString(event)))
            shown = preview
        }
    }
}
