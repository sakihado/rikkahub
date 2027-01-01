package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.service.FolderMembershipConsistencyTest.SqliteFolderHarness
import kotlin.io.path.createTempDirectory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.selectBranch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

class ConversationCheckpointPersistenceTest {
    @Test fun `personal queue survives take and SQL rollback but never replays acknowledged originals`() = runTest {
        val dir = createTempDirectory().toFile()
        val db = dir.resolve("chat.db")
        val id = Uuid.random()
        val shared = "file:///sample/a.png"
        val parts = listOf(UIMessagePart.Text("same"), UIMessagePart.Image(shared))
        val a = QueuedInput(Uuid.random(), parts, true, searchOnly = true)
        val b = a.copy(id = Uuid.random(), answer = false, searchOnly = false)
        suspend fun open(block: suspend ConversationSession.(SqliteFolderHarness) -> Unit) {
            SqliteFolderHarness(dir, db).use { h ->
                val source = Conversation.ofId(id)
                val session = ConversationSession(id, source, backgroundScope, h.store, {})
                session.initialize(load = { h.conversationRepo.getConversationById(id) }, create = { source })
                session.block(h)
            }
        }
        fun ConversationSession.take(): QueuedMessage {
            inbox.resume()
            inbox.resume()
            return (inbox.takeNext() as InboxTurn.Message).message.also { submittingMessage = it }
        }
        try {
            open { h ->
                val grant = Uuid.random()
                enqueuePersonal(a, submittedGrant = grant)
                enqueuePersonal(b)
                assertEquals(grant, inbox.state.value.messages.first().submittedGrant)
                assertEquals(listOf(a, b), h.conversationRepo.readQueue(id))
                assertTrue(h.conversationRepo.hasFileReference(shared))
                assertTrue(committed.value.messageNodes.isEmpty())
                assertEquals(a.id, take().id)
            }
            open { h ->
                assertEquals(listOf(a, b), inbox.state.value.messages.map { it.durable() })
                assertTrue(inbox.state.value.messages.all { it.submittedGrant == null })
                repeat(2) { assertEquals(null, inbox.takeNext()) }
                val input = take()
                h.execSql("CREATE TRIGGER block_remove BEFORE DELETE ON conversation_queue BEGIN SELECT RAISE(ABORT,'fail'); END")
                assertTrue(runCatching { commitQueuedMessage(input) }.isFailure)
                assertTrue(committed.value.messageNodes.isEmpty())
                assertTrue(inbox.state.value.paused)
                assertEquals(listOf(a, b), inbox.state.value.messages.map { it.durable() })
                h.execSql("DROP TRIGGER block_remove")
                assertTrue(h.conversationRepo.hasFileReference(shared))
                val held = checkNotNull(inbox.beginEdit(a.id))
                changeQueued(held, parts + UIMessagePart.Text("edited"), null)
                assertTrue(h.conversationRepo.readQueue(id).first().searchOnly)
                inbox.beginEdit(a.id)
                inbox.resume()
                assertEquals(null, inbox.takeNext())
            }
            open { h ->
                assertTrue(inbox.state.value.paused)
                assertTrue(inbox.state.value.messages.none { it.isEditing })
                val input = take()
                commitQueuedMessage(input)
                returnUncommitted(input) // cancellation/late job callback after the write
                assertEquals(listOf(b), h.conversationRepo.readQueue(id))
                assertEquals(listOf(a.id), committed.value.messageNodes.map { it.selectedId })
            }
            val revised = b.copy(parts = listOf(UIMessagePart.Text("edit")))
            open { h ->
                assertEquals(listOf(a.id), committed.value.messageNodes.map { it.selectedId })
                assertTrue(committed.value.turnAccess().searchOnly)
                assertEquals(null, inbox.takeNext())
                val held = checkNotNull(inbox.beginEdit(b.id))
                h.execSql("CREATE TRIGGER block_edit BEFORE UPDATE ON conversation_queue BEGIN SELECT RAISE(ABORT,'fail'); END")
                assertTrue(runCatching { changeQueued(held, revised.parts, null) }.isFailure)
                assertEquals(b, inbox.state.value.messages.single().durable())
                assertTrue(inbox.state.value.messages.single().isEditing)
                assertEquals(listOf(b), h.conversationRepo.readQueue(id))
                h.execSql("DROP TRIGGER block_edit")
                changeQueued(held, revised.parts, null)
                assertTrue(h.conversationRepo.hasFileReference(shared))
                val fork = Conversation.ofId(Uuid.random()).copy(title = "fork")
                h.conversationRepo.insertFork(id, fork)
                assertTrue(h.conversationRepo.readQueue(fork.id).isEmpty())
            }
            open { h ->
                assertEquals(revised, inbox.state.value.messages.single().durable())
                assertFalse(take().also { commitQueuedMessage(it) }.answer)
                assertFalse(committed.value.turnAccess().searchOnly)
                assertEquals(listOf(a.id, b.id), committed.value.messageNodes.map { it.selectedId })
                assertTrue(h.conversationRepo.readQueue(id).isEmpty())
                enqueuePersonal(a.copy(id = Uuid.random()))
                val held = checkNotNull(inbox.beginEdit(inbox.state.value.messages.single().id))
                assertEquals(QueueReceipt.REMOVED, changeQueued(held, null, null))
                assertTrue(h.conversationRepo.readQueue(id).isEmpty())
                enqueuePersonal(a.copy(id = Uuid.random()), submittedGrant = Uuid.random())
                val edited = checkNotNull(inbox.beginEdit(inbox.state.value.messages.single().id))
                assertTrue(edited.submittedGrant != null)
                assertEquals(QueueReceipt.TRANSIENT, changeQueued(edited, revised.parts, "debug"))
                assertFalse(inbox.state.value.messages.single().searchOnly)
                assertTrue(inbox.state.value.messages.single().isDelegated)
                assertEquals(null, inbox.state.value.messages.single().submittedGrant)
                assertTrue(h.conversationRepo.readQueue(id).isEmpty())
            }
            open { h ->
                assertTrue(inbox.state.value.messages.isEmpty())
                val old = incarnation
                enqueuePersonal(a.copy(id = Uuid.random()))
                replace(Conversation.ofId(id), false) { previous -> h.conversationRepo.deleteConversationRecord(checkNotNull(previous)) }
                assertTrue(runCatching { enqueuePersonal(b, old) }.isFailure)
                assertTrue(h.conversationRepo.readQueue(id).isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `stopping A while B is waiting for the session writer preserves B without dispatch`() = runTest {
        val dir = createTempDirectory().toFile()
        val chat = Conversation.ofId(Uuid.random())
        val input = QueuedInput(Uuid.random(), listOf(UIMessagePart.Text("B")), true)
        try {
            SqliteFolderHarness(dir, dir.resolve("writer.db")).use { h ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val delayed = object : ConversationStore by h.store {
                    override suspend fun prepareWrite(): (Conversation) -> Conversation {
                        entered.complete(Unit)
                        release.await()
                        return h.store.prepareWrite()
                    }
                }
                val session = ConversationSession(chat.id, chat, backgroundScope, delayed, {})
                session.initialize(load = { null }, create = { chat })
                val a = kotlinx.coroutines.Job()
                session.setJob(a)
                val running = checkNotNull(session.executionIdFor(a))
                val writer = launch { session.retainDraft() }
                entered.await()
                val sender = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    session.enqueuePersonal(input)
                }
                try {
                    assertFalse(sender.isCompleted)
                    assertTrue(session.stop(running).contains(a))
                    assertTrue(session.inbox.state.value.paused)
                } finally { release.complete(Unit) }
                writer.join()
                sender.join()
                assertEquals(listOf(input), h.conversationRepo.readQueue(chat.id))
                assertTrue(session.inbox.state.value.paused)
                assertEquals(null, session.inbox.takeNext())
                repeat(2) { session.inbox.resume() }
                val held = (session.inbox.takeNext() as InboxTurn.Message).message
                assertEquals(input.id, held.id)
                session.submittingMessage = held
                session.commitQueuedMessage(held)
                assertEquals(null, session.inbox.takeNext())
                assertTrue(h.conversationRepo.readQueue(chat.id).isEmpty())
                session.stop()
                val later = input.copy(id = Uuid.random())
                val paused = session.enqueuePersonal(later) { session.stop() }
                assertEquals(QueueReceipt.PAUSED, paused)
                assertEquals(null, session.inbox.takeNext())
                assertEquals(listOf(later), h.conversationRepo.readQueue(chat.id))
                session.changeQueued(checkNotNull(session.inbox.beginEdit(later.id)), null, null)
                assertEquals(QueueReceipt.ACCEPTED, session.enqueuePersonal(input.copy(id = Uuid.random())))
                assertFalse("a fresh send after an empty stop can start", session.inbox.state.value.paused)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun `a stop during enqueue wins and failed indexing cannot put the acknowledged head back`() = runTest {
        val dir = createTempDirectory().toFile()
        val db = dir.resolve("index.db")
        val chat = Conversation.ofId(Uuid.random())
        val saved = QueuedInput(Uuid.random(), listOf(UIMessagePart.Text("ack")), false)
        try {
            SqliteFolderHarness(dir, db).use { h ->
                lateinit var session: ConversationSession
                val delayed = object : ConversationStore by h.store {
                    override suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?) {
                        h.store.changeQueue(id, previous, next)
                        session.stop()
                    }

                    override suspend fun afterWrite(
                        previous: Conversation?, current: Conversation, removed: RemovedConversationReferences,
                        reason: ConversationWriteReason,
                    ): Boolean {
                        if (current.messageNodes.isNotEmpty()) error("index unavailable")
                        return true
                    }
                }
                session = ConversationSession(chat.id, chat, backgroundScope, delayed, {})
                session.initialize(load = { null }, create = { chat })
                session.inbox.pause()
                assertEquals(QueueReceipt.PAUSED, session.enqueuePersonal(saved))
                assertEquals(null, session.inbox.takeNext())
                session.inbox.resume()
                val item = (session.inbox.takeNext() as InboxTurn.Message).message
                session.submittingMessage = item
                assertEquals("index unavailable", runCatching { session.commitQueuedMessage(item) }.exceptionOrNull()?.message)
                session.returnUncommitted(item)
                assertTrue(session.inbox.state.value.messages.isEmpty())
                assertEquals(saved.id, session.committed.value.messageNodes.single().selectedId)
            }
            SqliteFolderHarness(dir, db).use { h ->
                assertTrue(h.conversationRepo.readQueue(chat.id).isEmpty())
                assertEquals(saved.id, h.conversationRepo.getConversationById(chat.id)!!.messageNodes.single().selectedId)
            }
        } finally { dir.deleteRecursively() }
    }

    private val reply = UIMessage.assistant("same").copy(committedPartCount = 1, stepCount = 1)
    private val other = reply.copy(id = Uuid.random())
    private val node = MessageNode(messages = listOf(reply, other))
    private val initial = Conversation.ofId(Uuid.random(), messages = listOf(node))
    private val store = FakeConversationStore(initial)

    private fun scenario(test: suspend ConversationSession.() -> Unit) = runTest {
        val session = ConversationSession(initial.id, Conversation.ofId(initial.id), this, store, {})
        session.initialize(load = { initial })
        session.test()
    }

    @Test
    fun `a checkpoint cannot acknowledge an uninitialized session`() = runTest {
        val session = ConversationSession(initial.id, initial, this, store, {})
        val failure = runCatching { session.checkpoint(node.id, reply) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `a preset on a new conversation is not an acknowledged database row`() = runTest {
        val fresh = FakeConversationStore()
        val session = ConversationSession(initial.id, initial, this, fresh, {})
        session.initialize(load = { null }, create = { initial })
        session.flush()
        assertTrue(fresh.writes.isEmpty())
        session.checkpoint(node.id, reply)
        assertTrue(session.existsInDatabase)
        assertEquals(1, fresh.writes.size)
        assertEquals(null, fresh.writes.single().first)
        assertEquals(reply, fresh.persisted!!.currentMessages.single())
    }

    @Test
    fun `ambiguous message identity cannot acknowledge a selected branch`() = scenario {
        update { it.copy(messageNodes = listOf(node.copy(messages = listOf(reply, reply)))) }
        assertTrue(runCatching { checkpoint(node.id, reply) }.exceptionOrNull() is IllegalStateException)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `identical parts on an unselected branch cannot acknowledge a checkpoint`() = scenario {
        update { it.selectBranch(node.id, 1) }
        assertTrue(runCatching { checkpoint(node.id, reply) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, store.writes.size)
    }

    @Test
    fun `same message on a different node is not the target`() = scenario {
        assertTrue(runCatching { checkpoint(Uuid.random(), reply) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, store.writes.size)
    }

    @Test
    fun `a preview with matching parts but another commit boundary cannot pass`() = scenario {
        update { it.upsertMessage(node.id, reply.copy(committedPartCount = 0)) }
        assertTrue(runCatching { checkpoint(node.id, reply) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, store.writes.size)
    }

    @Test
    fun `switch while committing blocks continuation without rewinding the acknowledged baseline`() = scenario {
        val next = reply.copy(stepCount = 2)
        val first = update { it.upsertMessage(node.id, next) }
        store.beforeWrite = { update { it.selectBranch(node.id, 1) } }
        val failure = runCatching { checkpoint(node.id, next) }.exceptionOrNull()
        assertSame(first, store.persisted)
        assertTrue(failure is IllegalStateException)
        store.beforeWrite = {}
        flush()
        assertSame(first, store.writes.last().first)
        assertEquals(other, store.persisted!!.currentMessages.single())
    }

    @Test
    fun `no checkpoint returns before commit and a clean user flush drains maintenance once`() = runTest {
        val session = ConversationSession(initial.id, initial, this, store, {})
        session.initialize(load = { initial })
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        store.beforeWrite = { entered.complete(Unit); release.await() }
        store.afterCommit = { calls++ }
        val next = reply.copy(stepCount = 2)
        session.update { it.upsertMessage(node.id, next) }
        val writer = launch { session.checkpoint(node.id, next) }
        entered.await()
        assertFalse(writer.isCompleted)
        assertSame(initial, store.persisted)
        release.complete(Unit)
        writer.join()
        assertEquals(next, store.persisted!!.currentMessages.single())
        session.checkpoint(node.id, next)
        assertEquals(0, calls)
        session.flush()
        session.flush()
        assertEquals(1, calls)
        assertEquals(1, store.writes.size)
    }

    @Test
    fun `five tool barriers commit synchronously and terminal maintenance runs once`() = scenario {
        var calls = 0
        store.afterCommit = { calls++ }
        repeat(5) { step ->
            val message = reply.copy(stepCount = step + 2)
            update { it.upsertMessage(node.id, message) }
            checkpoint(node.id, message)
            assertEquals(message, store.persisted!!.currentMessages.single())
        }
        finishGeneration()
        println("checkpoint sequence: writes=${store.writes.size} maintenance=$calls")
        assertEquals(6, store.writes.size)
        assertEquals(1, calls)
    }

    @Test
    fun `a branch switch during the second context write also stops tool continuation`() = scenario {
        val next = reply.copy(stepCount = 2)
        update { it.upsertMessage(node.id, next) }
        var ran = false
        var continued = false
        val failure = runCatching {
            checkpoint(node.id, next) {
                ran = true
                assertEquals(next, store.persisted!!.currentMessages.single())
                store.beforeWrite = { update { it.selectBranch(node.id, 1) } }
                update { it.copy(title = "context changed") }
                flush(ConversationWriteReason.CHECKPOINT)
            }
            continued = true
        }.exceptionOrNull()
        assertTrue(ran)
        assertFalse(continued)
        assertTrue(failure is IllegalStateException)
        assertEquals(2, store.writes.size)
    }

    @Test
    fun `prepareWrite cannot substitute execution history before a tool barrier`() = scenario {
        val source = ProviderSetting.Claude().executionSource(Model(modelId = "model"))
        val expected = reply.copy(stepCount = 2, executionSegments = listOf(ExecutionSegment(0, 1, source)))
        update { it.upsertMessage(node.id, expected) }
        val swapped = expected.copy(executionSegments = listOf(ExecutionSegment(0, 1, source.copy(providerId = Uuid.random()))))
        store.prepare = { it.upsertMessage(node.id, swapped) }
        assertTrue(runCatching { checkpoint(node.id, expected) }.exceptionOrNull() is IllegalStateException)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `derived failure on terminal retries without replaying the durable step`() = scenario {
        val message = reply.copy(stepCount = 2)
        var acknowledged = 0
        var attempts = 0
        store.maintenanceComplete = false
        store.afterCommit = { attempts++ }
        update { it.upsertMessage(node.id, message) }
        checkpoint(node.id, message) { acknowledged++ }
        finishGeneration()
        assertEquals(1, attempts)
        store.maintenanceComplete = true
        flush()
        flush()
        assertEquals(2, attempts)
        assertEquals(1, acknowledged)
        assertEquals(2, store.writes.size)
    }

    @Test
    fun `failed barrier does not advance baseline or permit the next tool`() = scenario {
        val failure = IOException("main write failed")
        store.beforeWrite = { throw failure }
        val message = reply.copy(stepCount = 2)
        update { it.upsertMessage(node.id, message) }
        var acknowledged = false
        val result = runCatching { checkpoint(node.id, message) { acknowledged = true } }
        assertFalse(acknowledged)
        assertSame(failure, result.exceptionOrNull())
        assertSame(initial, store.persisted)
        store.beforeWrite = {}
        checkpoint(node.id, message)
        assertSame(initial, store.writes.single().first)
    }
}
