package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationSessionManagerTest {
    private class Rig {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val completions = mutableListOf<ConversationSession>()
        val manager = ConversationSessionManager(
            scope = scope,
            store = FakeConversationStore(),
            createInitialConversation = { Conversation.ofId(it) },
            onGenerationFinished = { session, _ -> completions.add(session) },
        )

        fun close() {
            manager.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `same conversation shares a session while different conversations stay isolated`() {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val first = rig.manager.getOrCreate(id)
            val other = rig.manager.getOrCreate(Uuid.random())
            runBlocking { first.initialize(load = { Conversation.ofId(id) }) }
            first.update { it.copy(title = "first") }
            assertSame(first, rig.manager.getOrCreate(id))
            assertNotSame(first, other)
            assertEquals("", other.committed.value.title)
            assertEquals(2, rig.manager.snapshot().size)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `idle removal waits for every UI or SSE reference to be released`() {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val session = rig.manager.acquire(id)
            assertSame(session, rig.manager.acquire(id))
            rig.manager.release(id)
            rig.manager.removeIfIdle(session)
            assertSame(session, rig.manager.get(id))
            rig.manager.release(id)
            rig.manager.removeIfIdle(session)
            assertNull(rig.manager.get(id))

            val replacement = rig.manager.getOrCreate(id)
            rig.manager.removeIfIdle(session)
            assertSame(replacement, rig.manager.get(id))
        } finally {
            rig.close()
        }
    }

    @Test
    fun `cancelled scoped operation releases its session reference`() = runBlocking {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val operation = rig.manager.launchWithSession(id) { awaitCancellation() }
            val session = requireNotNull(rig.manager.get(id))
            assertTrue(session.isInUse)
            operation.cancel()
            operation.join()
            assertFalse(session.isInUse)
            rig.manager.removeIfIdle(session)
            assertNull(rig.manager.get(id))
        } finally {
            rig.close()
        }
    }

    @Test
    fun `generation and queued messages retain sessions after observers leave`() {
        val rig = Rig()
        try {
            val session = rig.manager.getOrCreate(Uuid.random())
            val job = rig.scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(job)
            rig.manager.removeIfIdle(session)
            assertSame(session, rig.manager.get(session.id))
            session.inbox.enqueue(listOf(UIMessagePart.Text("next")))
            job.cancel()
            session.inbox.pause()
            rig.manager.removeIfIdle(session)
            assertSame(session, rig.manager.get(session.id))
            assertEquals(listOf(session), rig.completions)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `execution observer follows sessions created and recreated after subscription`() = runBlocking {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val observed = mutableListOf<RunningExecution?>()
            val observer = rig.scope.launch {
                rig.manager.observeExecution(id).collect { observed.add(it) }
            }
            withTimeout(2_000) {
                rig.manager.observeExecution(id).first { it == null }
                val first = rig.manager.getOrCreate(id)
                val firstJob = rig.scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
                first.setJob(firstJob)
                rig.manager.observeExecution(id).first { it?.id == first.executionIdFor(firstJob) }
                assertEquals(first.jobToken, observed.last()?.id)

                firstJob.cancel()
                firstJob.join()
                rig.manager.removeIfIdle(first)
                assertNull(observed.last())

                val second = rig.manager.getOrCreate(id)
                val secondJob = rig.scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
                second.setJob(secondJob)
                rig.manager.observeExecution(id).first { it?.id == second.executionIdFor(secondJob) }
                assertEquals(second.jobToken, observed.last()?.id)
                assertNotSame(first, second)
            }
            observer.cancel()
        } finally {
            rig.close()
        }
    }

    @Test
    fun `reobserving does not send or cancel and a late stop cannot pause the successor`() = runBlocking {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val session = rig.manager.getOrCreate(id)
            var starts = 0
            fun start() = rig.scope.launch(start = CoroutineStart.LAZY) {
                starts++
                awaitCancellation()
            }.also { session.setJob(it) }
            val first = start()
            val observed = checkNotNull(rig.manager.observeExecution(id).first())
            session.inbox.enqueue(listOf(UIMessagePart.Text("queued")))
            session.setActivity(SessionActivity.Compressing)
            val again = checkNotNull(rig.manager.observeExecution(id).first())
            assertEquals(observed.copy(activity = SessionActivity.Compressing), again)
            assertEquals(1, starts)
            assertTrue(first.isActive)
            val second = start()
            assertTrue(session.stop(observed.id).isEmpty())
            assertFalse(session.inbox.state.value.paused)
            assertTrue(second.isActive)
            assertNull(session.executionIdFor(first))
            assertEquals(1, session.inbox.state.value.messages.size)
            session.stop(checkNotNull(session.executionIdFor(second))).forEach { it.join() }
            assertTrue(second.isCancelled)
            assertTrue(session.inbox.state.value.paused)
            assertNull(session.inbox.takeNext())
            repeat(2) { session.inbox.resume() }
            assertEquals(1, listOfNotNull(session.inbox.takeNext(), session.inbox.takeNext()).size)
            assertEquals(2, starts)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `a new page observes progress and the original pending permission without owning the turn`() = runBlocking {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val session = rig.manager.acquire(id)
            session.initialize(load = { Conversation.ofId(id) })
            val active = rig.scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(active)
            val turn = session.beginReply("one", session.committed.value, Uuid.random(), null)
            val request = me.rerere.rikkahub.service.acp.AcpPermission(
                kotlinx.serialization.json.JsonPrimitive(1), "call", "tool", "details", emptyList(),
            )
            session.offerPermission(turn, request)
            session.processingStatus.value = "waiting"
            session.inbox.enqueue(listOf(UIMessagePart.Text("next")))
            val before = rig.manager.observeExecution(id).first()
            rig.manager.release(id)
            rig.manager.removeIfIdle(session)
            val next = rig.manager.acquire(id)
            assertEquals(before, rig.manager.observeExecution(id).first())
            assertSame(request, next.acpPermission.first())
            assertEquals("waiting", rig.manager.getProcessingStatusFlow(id).first())
            assertEquals(1, rig.manager.getInboxFlow(id).first().messages.size)
            assertFalse(request.decision.isCompleted)
            assertTrue(active.isActive)
            val successor = rig.scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(successor)
            assertTrue(session.stopPermission(request).isEmpty())
            assertFalse(session.inbox.state.value.paused)
            assertTrue(successor.isActive)
            rig.manager.release(id)
        } finally {
            rig.close()
        }
    }

    @Test
    fun `cleanup clears observed job registry and cancels every generation`() = runBlocking {
        val rig = Rig()
        try {
            val jobs = mutableMapOf<Uuid, Job?>()
            var observed: Set<Uuid> = emptySet()
            val observer = rig.scope.launch {
                rig.manager.observeRunningIds().collect { observed = it }
            }
            repeat(2) {
                val session = rig.manager.getOrCreate(Uuid.random())
                val job = rig.scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
                jobs[session.id] = job
                session.setJob(job)
            }
            assertEquals(jobs.keys, observed)
            rig.manager.cleanup()
            assertTrue(observed.isEmpty())
            assertTrue(rig.manager.snapshot().isEmpty())
            jobs.values.forEach { assertTrue(it!!.isCancelled) }
            observer.cancel()
        } finally {
            rig.close()
        }
    }

    @Test
    fun `read only projection never creates a draft and prefers a session loaded during IO`() = runBlocking {
        val rig = Rig()
        try {
            val id = Uuid.random()
            val row = Conversation.ofId(id)
            assertNull(rig.manager.readCommitted(id) { null })
            assertSame(row, rig.manager.readCommitted(id) { row })
            assertTrue(rig.manager.snapshot().isEmpty())
            val current = row.copy(title = "committed during lookup")
            val read = rig.manager.readCommitted(id) {
                rig.manager.getOrCreate(id).initialize(load = { current })
                row
            }
            assertSame(current, read)
            assertSame(current, rig.manager.readCommitted(id) { error("already loaded") })
        } finally {
            rig.close()
        }
    }
}
