package me.rerere.rikkahub.service

import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatDiagnosticsTest {
    @Test
    fun `only explicitly authorized targets are listed and readable`() {
        val root = File(System.getProperty("java.io.tmpdir"), "chat-diagnostics-${Uuid.random()}")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val diagnostics = ChatDiagnostics(scope) { root }
            val observer = Uuid.random()
            val target = Uuid.random()
            val other = Uuid.random()
            val token = diagnostics.authorize(
                observer,
                target,
                DebugTargetSnapshot(target, shortId = "", title = "A", model = "fake"),
            )

            assertEquals("d1", token)
            diagnostics.updateSnapshot(DebugTargetSnapshot(target, "", title = "A", model = "fake", phase = "running"))
            diagnostics.record(target, "running", "first_chunk", count = 1)

            val sessions = diagnostics.sessionsJson(observer)
            assertTrue(sessions.contains("d1"))
            assertFalse(sessions.contains(target.toString()))
            assertTrue(diagnostics.conversationJson(observer, "d1", null).contains("running"))
            assertTrue(diagnostics.conversationJson(observer, "d2", null).contains("unknown_target"))
            assertTrue(diagnostics.conversationJson(observer, other.toString(), null).contains("unknown_target"))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `trace is bounded and reports an evicted prefix`() {
        val root = File(System.getProperty("java.io.tmpdir"), "chat-diagnostics-${Uuid.random()}")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val diagnostics = ChatDiagnostics(scope) { root }
            val observer = Uuid.random()
            val target = Uuid.random()
            diagnostics.authorize(observer, target, DebugTargetSnapshot(target, ""))
            repeat(300) { index -> diagnostics.record(target, "phase", "event-$index") }

            val trace = diagnostics.traceJson(observer, "d1", afterSeq = 0, limit = 256)
            assertTrue(trace.contains("\"truncated\":true"))
            assertTrue(trace.contains("event-299"))
            assertFalse(trace.contains("event-0"))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `proposal can only be consumed once`() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val diagnostics = ChatDiagnostics(scope) { File("unused") }
        val observer = Uuid.random()
        val target = Uuid.random()
        diagnostics.authorize(observer, target, DebugTargetSnapshot(target, ""))
        val proposal = diagnostics.ensureProposal(observer, "tool-race", "d1", "PING", "test", false, "9")

        assertNotNull(diagnostics.consumeProposal(observer, "tool-race", false))
        assertNull(diagnostics.consumeProposal(observer, "tool-race", false))
        assertEquals(DebugRequestStatus.CONSUMED, diagnostics.request(proposal.requestId)?.status)
        scope.cancel()
    }

    @Test
    fun `a proposal can be consumed only once and revocation invalidates it`() {
        val root = File(System.getProperty("java.io.tmpdir"), "chat-diagnostics-${Uuid.random()}")
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val diagnostics = ChatDiagnostics(scope) { root }
            val observer = Uuid.random()
            val target = Uuid.random()
            diagnostics.authorize(
                observer,
                target,
                DebugTargetSnapshot(target, "", title = "A", model = "fake"),
            )
            val proposal = diagnostics.ensureProposal(observer, "tool-1", "d1", "PONG", "first chunk", false, "9")

            assertNotNull(proposal.targetId)
            assertEquals("PONG", proposal.text)
            assertNotNull(diagnostics.consumeProposal(observer, "tool-1", false))
            assertNull(diagnostics.consumeProposal(observer, "tool-1", false))
            assertEquals(
                DebugRequestStatus.CONSUMED,
                diagnostics.request(proposal.requestId)?.status,
            )

            diagnostics.revoke(observer, target)
            assertTrue(diagnostics.sessionsJson(observer).contains("\"targets\":[]"))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `approval follows the selected history but not preview or storage timestamps`() {
        val node = MessageNode(messages = listOf(UIMessage.user("hello"), UIMessage.user("alternate")))
        val initial = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node))
        val model = Model(modelId = "model")
        val key = initial.debugApprovalKey(model, "new")
        val loaded = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(initial))
            .copy(preview = "recomputed", title = "new title", updateAt = java.time.Instant.EPOCH)
        assertEquals(key, loaded.debugApprovalKey(model, "new"))
        assertFalse(key == loaded.copy(workspaceCwd = "/test").debugApprovalKey(model, "new"))
        assertFalse(key == loaded.copy(messageNodes = listOf(node.copy(selectIndex = 1))).debugApprovalKey(model, "new"))
        assertFalse(key == loaded.debugApprovalKey(model.copy(id = Uuid.random()), "new"))
        assertFalse(key == loaded.debugApprovalKey(model, "changed"))
    }

    @Test
    fun `input uses target user rules before approval`() {
        val assistant = Assistant(id = Uuid.random(), regexes = listOf(AssistantRegex(
            id = Uuid.random(), findRegex = "x", replaceString = "xx", affectingScope = setOf(AssistantAffectScope.USER),
        )))
        assertEquals("xx", assistant.debugInput("x"))
    }

    @Test
    fun `approval resumes only its reply and waiting wakes on completion or revoke`() = runTest {
        val observer = Uuid.random()
        val target = Uuid.random()
        val diagnostics = ChatDiagnostics(this) { File("unused") }
        diagnostics.authorize(observer, target, DebugTargetSnapshot(target, ""))
        fun accepted(call: String, share: Boolean): String {
            val id = diagnostics.ensureProposal(observer, call, "d1", "test", "", true, "9").requestId
            diagnostics.consumeProposal(observer, call, share)
            diagnostics.updateRequest(id, DebugRequestStatus.ACCEPTED, id)
            return id
        }
        val first = accepted("first", true)
        val reply = Uuid.random()
        diagnostics.progress(first, "waiting_approval", DebugExecution.WAITING_APPROVAL, reply)
        assertEquals(first, diagnostics.continuation(target, reply))
        assertNull(diagnostics.continuation(target, Uuid.random()))
        assertTrue(diagnostics.awaitConversation(observer, "d1", first, 30).contains("waiting_approval"))
        diagnostics.progress(first, "tool_started")
        val result = async { diagnostics.awaitConversation(observer, "d1", first, 30) }
        yield()
        assertFalse(result.isCompleted)
        diagnostics.progress(first, "completed", DebugExecution.COMPLETED, reply, "visible", persisted = true)
        assertTrue(result.await().contains("visible"))
        assertNull(diagnostics.continuation(target, reply))
        val second = accepted("second", false)
        diagnostics.progress(second, "completed", DebugExecution.COMPLETED, Uuid.random(), "private")
        assertFalse(diagnostics.conversationJson(observer, "d1", second).contains("private"))
        val failed = accepted("failed", true)
        diagnostics.progress(failed, "provider_call", DebugExecution.FAILED)
        assertNull(diagnostics.request(failed)?.replyPreview)
        val third = accepted("third", true)
        val revoked = async { diagnostics.awaitConversation(observer, "d1", third, 30) }
        yield()
        diagnostics.revoke(observer, target)
        assertTrue(revoked.await().contains("unknown_target"))
    }

    @Test
    fun `journal restores only authorized target events after process and short id changes`() = kotlinx.coroutines.runBlocking {
        val root = java.nio.file.Files.createTempDirectory("diagnostic-journal").toFile()
        val observer = Uuid.random()
        val target = Uuid.random()
        val other = Uuid.random()
        try {
            val first = ChatDiagnostics(this) { root }
            first.authorize(observer, target, DebugTargetSnapshot(target, "", title = "private title"))
            first.authorize(observer, other, DebugTargetSnapshot(other, ""))
            val id = first.ensureProposal(observer, "card", "d1", "private input", "private reason", true, "v").requestId
            first.markShown(observer, "card")
            first.markShown(observer, "card")
            first.record(other, "agent", "other_target")
            first.record(target, "agent", "first_chunk", requestId = id)
            first.consumeProposal(observer, "card", true)
            first.progress(id, "completed", DebugExecution.COMPLETED, Uuid.random(), "private reply")
            coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            val second = ChatDiagnostics(this) { root }
            assertTrue(second.traceJson(observer, "d1", 0, 10).contains("unknown_target"))
            second.authorizeWithHistory(observer, other, DebugTargetSnapshot(other, ""))
            val shortId = second.authorizeWithHistory(observer, target, DebugTargetSnapshot(target, ""))!!
            assertEquals("d2", shortId)
            val trace = second.traceJson(observer, shortId, 0, 10)
            assertTrue(trace.contains("first_chunk"))
            assertTrue(trace.contains("\"truncated\":false"))
            assertFalse(trace.contains("other_target"))
            assertEquals(1, Regex("ui_shown").findAll(trace).count())
            assertFalse(root.listFiles().orEmpty().any { it.readText().contains("private") })
            assertNull(second.request(id))
            assertNull(second.consumeProposal(observer, "card", true))
            second.revoke(observer, target)
            coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            assertFalse(File(root, "$target.events").exists())
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}
