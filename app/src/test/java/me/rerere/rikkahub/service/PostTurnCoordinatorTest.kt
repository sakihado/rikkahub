package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AuxiliaryRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException
import java.util.Locale
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class PostTurnCoordinatorTest {
    private class Harness(
        private val scope: CoroutineScope,
        initial: Conversation,
    ) : PostTurnHost {
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, Conversation.ofId(initial.id), scope, store, {})
        var settings = Settings(enableAutoTitle = true, enableSuggestion = true)

        var titleRequests = 0
        var suggestionRequests = 0
        val persistedTitles = mutableListOf<String>()
        val persistedSuggestions = mutableListOf<List<String>>()
        val titleErrors = mutableListOf<Throwable>()
        val translationErrors = mutableListOf<Throwable>()
        val scheduledMemories = mutableListOf<Conversation>()
        val leftConversations = mutableListOf<Uuid>()
        val forkedConversations = mutableListOf<Conversation>()

        var onRequestTitle: suspend (AuxiliaryRequest, Conversation) -> String = { _, _ -> "Generated Title" }
        var onRequestSuggestions: suspend (AuxiliaryRequest, Conversation) -> List<String>? = { _, _ ->
            listOf("Follow up 1", "Follow up 2")
        }
        var onStreamTranslation: (AuxiliaryRequest, String, Locale, (String) -> Unit) -> Flow<Unit> =
            { _, _, _, onPartial ->
                flow {
                    onPartial("第一段")
                    emit(Unit)
                    onPartial("完整译文")
                    emit(Unit)
                }
            }

        val launchedJobs = mutableListOf<Job>()

        private fun request() = AuxiliaryRequest(null, "", settings.fastModelReasoningLevel) { null }
        override suspend fun titleRequest(force: Boolean) = request().takeIf { force || settings.enableAutoTitle }
        override suspend fun suggestionRequest() = request().takeIf { settings.enableSuggestion }
        override suspend fun translationRequest() = request()

        override fun launchWithSession(
            conversationId: Uuid,
            block: suspend (ConversationSession) -> Unit,
        ): Job = scope.launch {
            assertEquals(session.id, conversationId)
            block(session)
        }.also { launchedJobs += it }

        override suspend fun <T> withSession(
            conversationId: Uuid,
            block: suspend (ConversationSession) -> T,
        ): T {
            assertEquals(session.id, conversationId)
            return block(session)
        }

        override suspend fun <T> withLoadedSession(
            conversationId: Uuid,
            block: suspend (ConversationSession) -> T,
        ): T {
            assertEquals(session.id, conversationId)
            ensureInitialized(session)
            return block(session)
        }

        override suspend fun ensureInitialized(session: ConversationSession) {
            session.initialize(load = { store.persisted })
        }

        override suspend fun requestTitle(request: AuxiliaryRequest, conversation: Conversation): String {
            titleRequests++
            return onRequestTitle(request, conversation)
        }

        override suspend fun persistTitle(conversationId: Uuid, title: String) {
            persistedTitles += title
        }

        override fun onTitleError(conversationId: Uuid, error: Throwable) {
            titleErrors += error
        }

        override suspend fun requestSuggestions(
            request: AuxiliaryRequest,
            conversation: Conversation,
        ): List<String>? {
            suggestionRequests++
            return onRequestSuggestions(request, conversation)
        }

        override suspend fun persistSuggestions(conversationId: Uuid, suggestions: List<String>) {
            persistedSuggestions += suggestions
        }

        override fun translatingPlaceholder(): String = "Translating..."

        override fun streamTranslation(
            request: AuxiliaryRequest,
            sourceText: String,
            targetLanguage: Locale,
            onPartial: (String) -> Unit,
        ): Flow<*> = onStreamTranslation(request, sourceText, targetLanguage, onPartial)

        override fun onTranslationError(conversationId: Uuid, error: Throwable) {
            translationErrors += error
        }

        override fun scheduleMemoryOnTurnFinished(conversation: Conversation) {
            scheduledMemories += conversation
        }

        override fun notifyMemoryConversationLeft(conversationId: Uuid) {
            leftConversations += conversationId
        }

        override suspend fun notifyMemoryConversationForked(conversation: Conversation) {
            forkedConversations += conversation
        }
    }

    @Test
    fun `onTurnCompleted updates column metadata without flushing concurrent streaming preview`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val userMsg = UIMessage.user("Hello")
        val replyMsg = UIMessage.assistant("Hi there")
        val initial = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(userMsg), MessageNode.of(replyMsg)),
        )
        val harness = Harness(this, initial)
        harness.ensureInitialized(harness.session)
        val coordinator = PostTurnCoordinator(this, harness, ioDispatcher = dispatcher)

        val titleGate = CompletableDeferred<String>()
        val suggestionGate = CompletableDeferred<List<String>?>()
        harness.onRequestTitle = { _, _ -> titleGate.await() }
        harness.onRequestSuggestions = { _, _ -> suggestionGate.await() }

        coordinator.onTurnCompleted(
            conversationId = initial.id,
            enableMemory = true,
            committed = harness.session.committed.value,
            onlyTarget = null,
        )
        assertEquals(1, harness.scheduledMemories.size)
        coordinator.onConversationForked(initial)
        assertEquals(listOf(initial), harness.forkedConversations)
        coordinator.onSessionRemoved(initial.id)
        assertEquals(listOf(initial.id), harness.leftConversations)

        // Start a new streaming turn preview before post-turn metadata requests finish.
        val nextTurn = harness.session.beginReply("turn-2", harness.session.committed.value, Uuid.random(), null)
        val streamingReply = UIMessage.assistant("Uncommitted streaming preview")
        harness.session.showPreview(nextTurn, streamingReply)
        assertNotNull(harness.session.preview.value)

        titleGate.complete("Auto Title")
        suggestionGate.complete(listOf("Next Q1", "Next Q2"))
        harness.launchedJobs.forEach { it.join() }

        assertEquals(listOf("Auto Title"), harness.persistedTitles)
        assertEquals(listOf(listOf("Next Q1", "Next Q2")), harness.persistedSuggestions)
        assertEquals(0, harness.store.writes.size)
        assertEquals("Auto Title", harness.session.committed.value.title)
        assertEquals(listOf("Next Q1", "Next Q2"), harness.session.committed.value.chatSuggestions)
        assertEquals(2, harness.session.committed.value.messageNodes.size)
        assertEquals(streamingReply, harness.session.preview.value?.message)
    }

    @Test
    fun `generateTitle respects auto conditions, force override, incarnation barrier, and error callback`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val initial = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("Question"))),
        )
        val harness = Harness(this, initial)
        val coordinator = PostTurnCoordinator(this, harness, ioDispatcher = dispatcher)

        harness.settings = Settings(enableAutoTitle = false)
        coordinator.generateTitle(initial.id, force = false)
        assertEquals(0, harness.titleRequests)

        coordinator.generateTitle(initial.id, force = true)
        assertEquals(1, harness.titleRequests)
        assertEquals("Generated Title", harness.session.committed.value.title)

        harness.settings = Settings(enableAutoTitle = true)
        coordinator.generateTitle(initial.id, force = false)
        assertEquals(1, harness.titleRequests)

        val requestStarted = CompletableDeferred<Unit>()
        val lateTitleGate = CompletableDeferred<String>()
        harness.onRequestTitle = { _, _ ->
            requestStarted.complete(Unit)
            lateTitleGate.await()
        }
        val inFlight = launch { coordinator.generateTitle(initial.id, force = true) }
        requestStarted.await()
        harness.session.replace(Conversation.ofId(initial.id, newConversation = true), existsInDatabase = false) {}
        lateTitleGate.complete("Stale Title From Deleted Incarnation")
        inFlight.join()

        assertEquals(listOf("Generated Title"), harness.persistedTitles)
        assertEquals("", harness.session.committed.value.title)

        val failure = IOException("fast model timeout")
        harness.onRequestTitle = { _, _ -> throw failure }
        coordinator.generateTitle(initial.id, force = true)
        assertSame(failure, harness.titleErrors.single())
    }

    @Test
    fun `translateMessage streams partials, flushes once on completion, and clears on error`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val assistantMsg = UIMessage.assistant("Hello world")
        val initial = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(assistantMsg)),
        )
        val harness = Harness(this, initial)
        val coordinator = PostTurnCoordinator(this, harness, ioDispatcher = dispatcher)

        coordinator.translateMessage(initial.id, assistantMsg, Locale.SIMPLIFIED_CHINESE).join()
        assertEquals(
            "完整译文",
            harness.session.committed.value.messageNodes.single().currentMessage.translation,
        )
        assertEquals(1, harness.store.writes.size)

        val boom = IOException("translation stream failed")
        harness.onStreamTranslation = { _, _, _, onPartial ->
            flow {
                onPartial("半截译文")
                throw boom
            }
        }
        coordinator.translateMessage(initial.id, assistantMsg, Locale.SIMPLIFIED_CHINESE).join()
        assertNull(harness.session.committed.value.messageNodes.single().currentMessage.translation)
        assertEquals(1, harness.store.writes.size)
        assertSame(boom, harness.translationErrors.single())
    }
}
