package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AuxiliaryRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val sessions = ConversationSessionManager(scope, store, { Conversation.ofId(it) }, { _, _ -> })
        val session = sessions.acquire(initial.id)
        var autoTitle = true
        var suggestions = true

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


        private fun request() = AuxiliaryRequest(null, "", me.rerere.ai.core.ReasoningLevel.AUTO) { null }
        override suspend fun titleRequest(force: Boolean) = request().takeIf { force || autoTitle }
        override suspend fun suggestionRequest() = request().takeIf { suggestions }
        override suspend fun translationRequest() = request()

        suspend fun ensureInitialized(session: ConversationSession) {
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
    fun `same session rejects a late automatic title and suggestions for a replaced answer`() = runTest {
        val initial = Conversation.ofId(Uuid.random(), messages = listOf(
            MessageNode.of(UIMessage.user("question")), MessageNode.of(UIMessage.assistant("first")),
        ))
        val host = Harness(this, initial)
        host.ensureInitialized(host.session)
        val post = PostTurnCoordinator(this, host, host.sessions, host::ensureInitialized, ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        val title = CompletableDeferred<String>()
        val suggestions = CompletableDeferred<List<String>?>()
        host.onRequestTitle = { _, _ -> title.await() }
        host.onRequestSuggestions = { _, _ -> suggestions.await() }
        post.onTurnCompleted(initial.id, false, host.session.committed.value, null)
        testScheduler.runCurrent()
        assertEquals(1, host.titleRequests)
        assertEquals(1, host.suggestionRequests)
        host.session.setTitle("manual") { host.persistTitle(initial.id, it) }
        title.complete("stale")
        testScheduler.runCurrent()
        assertEquals("manual", host.session.committed.value.title)
        assertEquals(listOf("manual"), host.persistedTitles)
        host.session.update { it.copy(messageNodes = it.messageNodes + MessageNode.of(UIMessage.user("next"))) }
        suggestions.complete(listOf("stale"))
        testScheduler.runCurrent()
        assertTrue(host.session.committed.value.chatSuggestions.isEmpty())
        assertTrue(host.persistedSuggestions.isEmpty())
        assertTrue(host.store.writes.isEmpty())
    }

    @Test
    fun `forced title waiting behind an exclusion write rechecks the committed input under the lock`() = runTest {
        val question = UIMessage.user("private-marker")
        val initial = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(question)))
        val host = Harness(this, initial)
        host.ensureInitialized(host.session)
        val post = PostTurnCoordinator(this, host, host.sessions, host::ensureInitialized, UnconfinedTestDispatcher(testScheduler))
        val response = CompletableDeferred<String>()
        val commit = CompletableDeferred<Unit>()
        host.onRequestTitle = { _, _ -> response.await() }
        host.store.beforeWrite = { commit.await() }
        val title = launch { post.generateTitle(initial.id, force = true) }
        testScheduler.runCurrent()
        assertEquals(1, host.titleRequests)
        val exclusion = launch {
            host.session.writeContext { chat ->
                chat.copy(contextState = chat.contextState.copy(excludedMessages = setOf(question.id)))
            }
        }
        testScheduler.runCurrent()
        response.complete("too late")
        testScheduler.runCurrent()
        // The response is already available, but SQL has not yet acknowledged the edit.
        assertTrue(title.isActive && exclusion.isActive)
        assertTrue(host.session.committed.value.contextState.excludedMessages.isEmpty())
        commit.complete(Unit)
        exclusion.join()
        title.join()
        assertEquals(setOf(question.id), host.session.committed.value.contextState.excludedMessages)
        assertTrue(host.session.committed.value.title.isBlank())
        assertTrue(host.persistedTitles.isEmpty())
        assertTrue(host.titleErrors.isEmpty())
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
        val coordinator = PostTurnCoordinator(this, harness, harness.sessions, harness::ensureInitialized, ioDispatcher = dispatcher)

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
        testScheduler.runCurrent()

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
        val coordinator = PostTurnCoordinator(this, harness, harness.sessions, harness::ensureInitialized, ioDispatcher = dispatcher)

        harness.autoTitle = false
        harness.suggestions = false
        coordinator.generateTitle(initial.id, force = false)
        assertEquals(0, harness.titleRequests)

        coordinator.generateTitle(initial.id, force = true)
        assertEquals(1, harness.titleRequests)
        assertEquals("Generated Title", harness.session.committed.value.title)

        harness.autoTitle = true
        harness.suggestions = false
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

        // Do not ask a deleted session to generate a title to exercise the error path.
        coordinator.generateTitle(initial.id, force = true)
        assertEquals(2, harness.titleRequests)
        harness.session.replace(initial, existsInDatabase = true) {}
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
        val coordinator = PostTurnCoordinator(this, harness, harness.sessions, harness::ensureInitialized, ioDispatcher = dispatcher)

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
