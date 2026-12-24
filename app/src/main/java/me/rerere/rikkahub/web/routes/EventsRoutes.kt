package me.rerere.rikkahub.web.routes

import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.service.ConversationFacade
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationListInvalidateEvent
import me.rerere.rikkahub.web.dto.FolderListEvent
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.web.dto.toWebSettings
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Multiplexed server-sent events stream.
 *
 * A single `/api/events` connection carries several event types, distinguished by the
 * SSE `event:` field, so new event kinds can be added without opening a new connection:
 *  - `settings`                     -> allowlisted Web settings
 *  - `conversation_list_invalidate` -> global conversation summaries changed
 *  - `folders`                      -> the global project directory changed
 *
 * Per-conversation streaming (generation updates) keeps its own dedicated connection
 * at `/api/conversations/{id}/stream`.
 */
fun Route.eventsRoutes(
    chatService: ConversationFacade,
    conversationRepo: ConversationRepository,
    projectRepo: ProjectRepository,
    settingsStore: SettingsStore,
) {
    val directory = directoryEvents(
        conversationRepo.observeDirectory(),
        chatService.getConversationJobs().map { it.keys },
        projectRepo,
    )
    eventStream(settingsStore.settingsFlow, directory)
}

internal fun directoryEvents(
    conversations: Flow<List<ConversationSummary>>,
    generating: Flow<Set<Uuid>>,
    projectRepo: ProjectRepository,
): Flow<EventPayload> {
    val invalidations = combine(conversations, generating.distinctUntilChanged()) { rows, jobs ->
        // Include title, pin and membership even if the edit didn't change update_at.
        rows.map { it.toListDto(isGenerating = it.id in jobs) }
    }.distinctUntilChanged().map {
        EventPayload(
            event = "conversation_list_invalidate",
            json = JsonInstant.encodeToString(ConversationListInvalidateEvent(timestamp = System.currentTimeMillis())),
        )
    }
    val folders = projectRepo.projects.map { rows -> FolderListEvent(rows.map { it.toDto() }) }
        .distinctUntilChanged()
        .map { EventPayload(event = "folders", json = JsonInstant.encodeToString(it)) }
    return merge(invalidations, folders)
}

internal fun Route.eventStream(settings: Flow<Settings>, otherEvents: Flow<EventPayload>) {
    sse("/events") {
        heartbeat { period = 15.seconds }
        // Both the initial StateFlow value and every update use the same output boundary.
        val settingsEvents = settings.map { it.toWebSettings() }.distinctUntilChanged().map {
            EventPayload(event = "settings", json = JsonInstant.encodeToString(it))
        }
        merge(settingsEvents, otherEvents).collect { payload ->
            send(data = payload.json, event = payload.event)
        }
    }
}

internal data class EventPayload(
    val event: String,
    val json: String,
)
