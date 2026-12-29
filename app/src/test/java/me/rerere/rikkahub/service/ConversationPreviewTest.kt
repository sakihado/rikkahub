package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.prepareForResume
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.repository.applyTo
import me.rerere.rikkahub.data.repository.planLegacyWrites
import me.rerere.rikkahub.web.dto.PreviewTarget
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.routes.toEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.uuid.Uuid

class ConversationPreviewTest {
    private val user = MessageNode.of(UIMessage.user("hello"))
    private val source = Conversation.ofId(Uuid.random(), messages = listOf(user))
    private val store = FakeConversationStore(source)
    private val nodeId = Uuid.random()
    private val reply = UIMessage.assistant("visible").copy(committedPartCount = 0, stopReason = AssistantStopReason.RUNNING)

    @Test
    fun `20 chunks plus title flush write zero DAO nodes before the exact checkpoint`() = runTest {
        val writes = mutableListOf<String>()
        val dao = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MessageNodeDAO::class.java)) { _, method, _ ->
            writes.add(method.name)
            when (method.name) {
                "insertAll" -> Unit
                "updateInConversation", "deleteInConversation" -> 1
                else -> error("Unexpected DAO call: ${method.name}")
            }
        } as MessageNodeDAO
        val countingStore = object : ConversationStore by store {
            override suspend fun write(
                previous: Conversation?,
                current: Conversation,
                reason: ConversationWriteReason,
            ): Conversation {
                planLegacyWrites(previous, current).applyTo(dao, current.id.toString()) { error("Unexpected removal") }
                return store.write(previous, current, reason)
            }
        }
        val session = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, countingStore, {})
        session.initialize(load = { source })
        val turn = session.beginReply("turn", source, nodeId, null)
        var base = source
        repeat(20) { i ->
            val chunk = reply.copy(
                parts = listOf(
                    UIMessagePart.Reasoning("thinking $i"), UIMessagePart.Text("chunk $i"),
                    UIMessagePart.Tool("id", "write", "{\"x\":$i"),
                ),
                generationTimeMs = i.toLong(),
            )
            session.showPreview(turn, chunk)
            assertSame(base, session.committed.value)
            val overlay = checkNotNull(session.preview.value)
            assertEquals(source.id, overlay.conversationId)
            assertEquals(session.incarnation, overlay.incarnation)
            assertEquals("turn", overlay.turnId)
            assertEquals(nodeId, overlay.nodeId)
            assertEquals(reply.id, overlay.messageId)
            assertSame(chunk, overlay.message)
            if (i == 9) {
                base = session.update { it.copy(title = "named") }
                session.flush()
                assertSame(base, store.persisted)
                assertEquals("named", store.persisted!!.title)
                assertSame(source.messageNodes, store.persisted!!.messageNodes)
                assertSame(overlay, session.preview.value)
            }
            assertTrue(writes.isEmpty())
        }
        session.flush()
        assertEquals(1, store.writes.size)
        assertEquals(0, writes.size)
        val display = session.observeDisplay().first()
        assertEquals("chunk 19", display.nodes.last().currentMessage.toText())
        val web = checkNotNull(display.preview).toEvent(session.revisions.value)
        assertEquals(PreviewTarget.APPEND, web.target)
        assertEquals(reply.id.toString(), web.message.id)
        assertEquals(1L, web.commitSeq)
        assertEquals(1, display.committed.toDto().messages.size)
        val exact = reply.copy(committedPartCount = 1, stepCount = 1)
        session.showPreview(turn, exact)
        val version = session.preview.value!!.baseVersion
        session.checkpoint(turn, exact) {
            assertEquals(exact, store.persisted!!.currentMessages.last())
            assertNull(session.preview.value)
        }
        assertEquals(listOf("insertAll"), writes)
        session.showPreview(turn, exact.copy(generationTimeMs = 123))
        assertTrue(session.preview.value!!.baseVersion > version)
        session.flush()
        assertEquals(1, writes.size)
        session.commitReply(turn, exact)
        session.finishGeneration(turn)
        assertNull(session.preview.value)
        assertEquals("named", store.persisted!!.title)
        assertEquals(listOf("insertAll"), writes)
    }

    @Test
    fun `stop before the first checkpoint preserves visible text but not partial tool input`() = runTest {
        val session = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, store, {})
        session.initialize(load = { source })
        val visible = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        store.beforeWrite = { entered.complete(Unit); acknowledge.await() }
        val job = launch {
            val turn = session.beginReply("stop", source, nodeId, null)
            try {
                session.showPreview(turn, reply.copy(parts = reply.parts + UIMessagePart.Tool("a", "write", "{\"x\":")))
                visible.complete(Unit)
                awaitCancellation()
            } finally {
                session.interruptBaseline(turn, AssistantStopReason.CANCELLED)
                session.finishGeneration(turn)
            }
        }
        session.setJob(job)
        visible.await()
        job.cancel()
        entered.await()
        assertFalse(job.isCompleted)
        assertSame(source, store.persisted)
        acknowledge.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        val saved = store.persisted!!.currentMessages.last()
        assertEquals(AssistantStopReason.CANCELLED, saved.stopReason)
        assertEquals("visible", saved.toText())
        assertEquals(0, saved.committedPartCount)
        assertTrue(saved.getTools().isEmpty())
        assertNull(saved.prepareForResume())
        assertNull(session.preview.value)
    }

    @Test
    fun `stop after a checkpoint keeps its exact prefix and never promotes a parseable tool fragment`() = runTest {
        val session = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, store, {})
        session.initialize(load = { source })
        val turn = session.beginReply("stop", source, nodeId, null)
        val executed = UIMessagePart.Tool("old", "read", "{}", output = listOf(UIMessagePart.Text("ok")))
        val step = reply.copy(parts = listOf(executed), committedPartCount = 1, stepCount = 1)
        session.showPreview(turn, step)
        session.checkpoint(turn, step)
        session.showPreview(turn, step.copy(parts = step.parts + reply.parts + UIMessagePart.Tool("new", "write", "{}")))
        session.interruptBaseline(turn, AssistantStopReason.CANCELLED)
        session.finishGeneration(turn)
        val saved = store.persisted!!.currentMessages.last()
        assertEquals("visible", saved.toText())
        assertEquals(1, saved.committedPartCount)
        assertEquals(listOf(executed), saved.getTools())
        assertEquals(step.parts, saved.prepareForResume()!!.parts)
    }

    @Test
    fun `regeneration overlays one branch and survives metadata but not selection changes or stale callbacks`() = runTest {
        val old = MessageNode(nodeId, listOf(UIMessage.assistant("one"), UIMessage.assistant("two")))
        val chat = source.copy(messageNodes = listOf(user, old, MessageNode.of(UIMessage.user("later"))))
        val session = ConversationSession(chat.id, Conversation.ofId(chat.id), backgroundScope, store, {})
        session.initialize(load = { chat })
        val first = session.beginReply("first", chat, nodeId, null)
        session.showPreview(first, reply)
        session.updateMetadata({ it.withNodeFavorite(nodeId, true).copy(isPinned = true) }, { snapshot ->
            assertEquals(old.messages, snapshot.messageNodes[1].messages)
        })
        session.update { it.copy(contextState = it.contextState.copy(policy = it.contextState.policy.copy(enabled = false))) }
        session.flush()
        val display = session.observeDisplay().first()
        assertTrue(display.committed.isPinned)
        assertTrue(display.nodes[1].isFavorite)
        assertEquals(reply, display.nodes[1].currentMessage)
        assertSame(chat.messageNodes.last(), display.nodes.last())
        assertEquals(old.messages, store.persisted!!.messageNodes[1].messages)
        session.update { it.selectBranch(nodeId, 1) }
        assertNull(session.preview.value)
        assertTrue(runCatching { session.checkpoint(first, reply) }.exceptionOrNull() is IllegalStateException)
        val newBase = session.update { it.selectBranch(nodeId, 0) }
        val second = session.beginReply("second", newBase, nodeId, null)
        val successor = reply.copy(id = Uuid.random())
        session.showPreview(second, successor)
        assertFalse(session.interruptBaseline(first, AssistantStopReason.CANCELLED))
        session.finishGeneration(first)
        assertSame(successor, session.preview.value!!.message)
        assertSame(newBase, session.committed.value)
        assertTrue(runCatching { session.commitReply(first, reply) }.isFailure)
        session.replace(source, true) {}
        assertNull(session.preview.value)
        assertTrue(runCatching { session.showPreview(second, successor) }.isFailure)
        assertEquals(source, session.committed.value)
    }

    @Test
    fun `a blocked title write does not stall streaming and a disconnected subscriber releases its reference`() = runTest {
        val manager = ConversationSessionManager(backgroundScope, store, { Conversation.ofId(it) }, { _, _ -> })
        val session = manager.getOrCreate(source.id)
        session.initialize(load = { source })
        val turn = session.beginReply("concurrent", source, nodeId, null)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        store.beforeWrite = { entered.complete(Unit); release.await() }
        val writer = launch {
            session.update { it.copy(title = "in flight") }
            session.flush()
        }
        entered.await()
        val observed = CompletableDeferred<UIMessage>()
        val subscriber = launch {
            manager.withSession(source.id) {
                manager.observeDisplay(source.id).collect { display ->
                    display.preview?.message?.let { observed.complete(it) }
                }
            }
        }
        session.showPreview(turn, reply)
        assertSame(reply, observed.await())
        assertTrue(session.isInUse)
        assertFalse(writer.isCompleted)
        subscriber.cancelAndJoin()
        assertFalse(session.isInUse)
        release.complete(Unit)
        writer.join()
        assertEquals("in flight", store.persisted!!.title)
        assertSame(source.messageNodes, store.persisted!!.messageNodes)
        assertSame(reply, session.observeDisplay().first().preview!!.message)
        manager.removeIfIdle(session)
        assertNull(session.preview.value)
        assertNull(manager.get(source.id))
        assertEquals(1, store.writes.size)
    }

    @Test
    fun `translating a historical message cannot cancel a reply or capture its streamed body`() = runTest {
        val session = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, store, {})
        session.initialize(load = { source })
        val turn = session.beginReply("translation", source, nodeId, null)
        session.showPreview(turn, reply)
        session.update { it.withTranslation(user.currentMessage.id, "translated") }
        session.flush()
        assertEquals("translated", store.persisted!!.currentMessages.single().translation)
        assertSame(reply, session.preview.value!!.message)
        val finished = reply.copy(committedPartCount = 1, stopReason = AssistantStopReason.COMPLETED)
        session.showPreview(turn, finished)
        session.checkpoint(turn, finished)
        session.commitReply(turn, finished)
        session.finishGeneration(turn)
        assertEquals("translated", store.persisted!!.currentMessages.first().translation)
        assertEquals(finished, store.persisted!!.currentMessages.last())
    }

    @Test
    fun `switching away and back during checkpoint SQL permanently invalidates the old turn`() = runTest {
        val step = reply.copy(committedPartCount = 1)
        val target = MessageNode(nodeId, listOf(step, UIMessage.assistant("alternative")))
        val chat = source.copy(messageNodes = source.messageNodes + target)
        val session = ConversationSession(chat.id, Conversation.ofId(chat.id), backgroundScope, store, {})
        session.initialize(load = { chat })
        val turn = session.beginReply("switch", chat, nodeId, step.id)
        val next = step.copy(stepCount = 2)
        session.showPreview(turn, next)
        store.beforeWrite = {
            session.update { it.selectBranch(nodeId, 1) }
            session.update { it.selectBranch(nodeId, 0) }
        }
        var acknowledged = 0
        val failure = runCatching { session.checkpoint(turn, next) { acknowledged++ } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, acknowledged)
        assertEquals(next, store.persisted!!.currentMessages.last())
        assertNull(session.preview.value)
        assertFalse(session.interruptBaseline(turn, AssistantStopReason.ERROR))
    }

    @Test
    fun `mismatched checkpoint and failed checkpoint never acknowledge or advance the tool`() = runTest {
        val session = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, store, {})
        session.initialize(load = { source })
        val turn = session.beginReply("step", source, nodeId, null)
        val exact = reply.copy(committedPartCount = 1, stepCount = 1)
        session.showPreview(turn, reply)
        assertTrue(runCatching { session.checkpoint(turn, exact) }.isFailure)
        assertSame(source, session.committed.value)
        assertTrue(store.writes.isEmpty())
        session.showPreview(turn, exact)
        store.beforeWrite = { throw IOException("simulated failure") }
        var acknowledged = 0
        val failure = runCatching { session.checkpoint(turn, exact) { acknowledged++ } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(0, acknowledged)
        assertSame(source, store.persisted)
    }

    @Test
    fun `cancelled preview does not inflate resumed reply usage`() {
        val base = reply.copy(usage = me.rerere.ai.core.TokenUsage(12, 4), stepCount = 1)
        val preview = base.copy(usage = me.rerere.ai.core.TokenUsage(44, 8))
        val interrupted = preview.interruptedReply(base, AssistantStopReason.CANCELLED)
        assertEquals(base.usage, interrupted.usage)
        assertNull(interrupted.lastUsage)
        assertNull(preview.interruptedReply(null, AssistantStopReason.CANCELLED).usage)
    }
}
