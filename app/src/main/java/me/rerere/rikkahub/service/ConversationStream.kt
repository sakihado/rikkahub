package me.rerere.rikkahub.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.emptyFlow
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

/** One acknowledged write (or the loaded baseline), shared by all observers of this session. */
class ConversationRevision internal constructor(
    val incarnation: Int,
    val commitSeq: Long,
    val conversation: Conversation,
)

class ConversationStreamState internal constructor(
    val revision: ConversationRevision,
    val preview: TurnPreview?,
    val isGenerating: Boolean,
    val previewTick: Boolean,
    val failed: Boolean,
)

private enum class Wake { REVISION, PREVIEW, ERRORS, SETTINGS }

/**
 * Keep only wake-ups in flight. In particular, never hold the sampled message across a send:
 * a checkpoint, replacement or a newer turn may already have invalidated it. The timer and
 * every subscription are children of the collector, inside the same session lease.
 */
internal fun ConversationSessionManager.observeStream(
    id: Uuid,
    errors: StateFlow<List<ChatError>>,
    settings: Flow<*> = emptyFlow<Unit>(),
    initialize: suspend (ConversationSession) -> Unit,
): Flow<ConversationStreamState> = flow {
    withSession(id) { session ->
        var known = errors.value.mapTo(mutableSetOf()) { it.id }
        initialize(session)
        merge(
            session.revisions.map { Wake.REVISION },
            session.generationJob.map { Wake.REVISION },
            settings.map { Wake.SETTINGS },
            // StateFlow conflates while delayed. Do not wake the phone every 40 ms when idle.
            session.preview.filterNotNull().map { delay(40L); Wake.PREVIEW },
            errors.map { Wake.ERRORS },
        ).buffer(0).collect { wake ->
            val failed = if (wake == Wake.ERRORS) {
                val current = errors.value
                val fresh = current.any { it.conversationId == id && it.id !in known }
                known = current.mapTo(mutableSetOf()) { it.id }
                fresh
            } else false
            emit(session.streamState(previewTick = wake == Wake.PREVIEW, failed = failed))
        }
    }
}

/** Only used when another edit is already dirty at the start of a successful column write. */
internal fun Conversation.withSavedColumns(before: Conversation, after: Conversation): Conversation = copy(
    title = if (before.title != after.title) after.title else title,
    chatSuggestions = if (before.chatSuggestions != after.chatSuggestions) after.chatSuggestions else chatSuggestions,
    isPinned = if (before.isPinned != after.isPinned) after.isPinned else isPinned,
    dataScopeId = if (before.dataScopeId != after.dataScopeId) after.dataScopeId else dataScopeId,
    assistantId = if (before.assistantId != after.assistantId) after.assistantId else assistantId,
    folderId = if (before.folderId != after.folderId) after.folderId else folderId,
    customSystemPrompt = if (before.customSystemPrompt != after.customSystemPrompt) after.customSystemPrompt else customSystemPrompt,
    config = if (before.config != after.config) after.config else config,
    workspaceCwd = if (before.workspaceCwd != after.workspaceCwd) after.workspaceCwd else workspaceCwd,
    modeInjectionIds = if (before.modeInjectionIds != after.modeInjectionIds) after.modeInjectionIds else modeInjectionIds,
    lorebookIds = if (before.lorebookIds != after.lorebookIds) after.lorebookIds else lorebookIds,
)
