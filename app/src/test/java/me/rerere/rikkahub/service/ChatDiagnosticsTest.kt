package me.rerere.rikkahub.service

import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    private fun testAction() = ConversationAction.Send(listOf(me.rerere.ai.ui.UIMessagePart.Text("test")))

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
        val proposal = diagnostics.ensureProposal(observer, "tool-race", "d1", "PING", "test", "9", testAction())

        assertNotNull(diagnostics.consumeProposal(observer, "tool-race", approved = true))
        assertNull(diagnostics.consumeProposal(observer, "tool-race", approved = true))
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
            val proposal = diagnostics.ensureProposal(observer, "tool-1", "d1", "PONG", "first chunk", "9", testAction())

            assertNotNull(proposal.targetId)
            assertEquals("PONG", proposal.preview)
            assertNotNull(diagnostics.consumeProposal(observer, "tool-1", approved = true))
            assertNull(diagnostics.consumeProposal(observer, "tool-1", approved = true))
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
    fun `diagnostic previews and queued input ignore legacy user rules`() {
        val assistant = Assistant(id = Uuid.random(), regexes = listOf(AssistantRegex(
            id = Uuid.random(), findRegex = "x", replaceString = "xx", affectingScope = setOf(AssistantAffectScope.USER),
        )))
        val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val command = parseDebugCommand(buildJsonObject {
            put("action", "send")
            put("text", "x {{user}}")
        }, chat, Settings(assistants = listOf(assistant), assistantId = assistant.id))
        assertFalse(command.preview.contains("After input rules"))
        val sent = command.action as ConversationAction.Send
        assertEquals(listOf(UIMessagePart.Text("x {{user}}")), sent.parts)
        assertEquals("x {{user}}", QueuedMessage(parts = sent.parts, debugRequestId = "d1").asUserMessage().toText())
    }

    @Test
    fun `approval resumes only its reply and waiting wakes on completion or revoke`() = runTest {
        val observer = Uuid.random()
        val target = Uuid.random()
        val diagnostics = ChatDiagnostics(this) { File("unused") }
        diagnostics.authorize(observer, target, DebugTargetSnapshot(target, ""))
        fun accepted(call: String): String {
            val id = diagnostics.ensureProposal(observer, call, "d1", "test", "", "9", testAction()).requestId
            diagnostics.consumeProposal(observer, call, approved = true)
            diagnostics.updateRequest(id, DebugRequestStatus.ACCEPTED, id)
            return id
        }
        val first = accepted("first")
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
        val second = accepted("second")
        diagnostics.progress(second, "completed", DebugExecution.COMPLETED, Uuid.random(), "private")
        assertTrue(diagnostics.conversationJson(observer, "d1", second).contains("private"))
        assertFalse(diagnostics.conversationJson(Uuid.random(), "d1", second).contains("private"))
        val failed = accepted("failed")
        diagnostics.progress(failed, "provider_call", DebugExecution.FAILED)
        assertNull(diagnostics.request(failed)?.replyPreview)
        val third = accepted("third")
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
            val id = first.ensureProposal(observer, "card", "d1", "private input", "private reason", "v", testAction()).requestId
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

    @Test
    fun `temporary execution is isolated by both chats and cannot revive earlier cards`() {
        val observer = Uuid.random()
        val other = Uuid.random()
        val first = Uuid.random()
        val second = Uuid.random()
        val policy = ContinuousDebug { 5L }
        val diagnostics = ChatDiagnostics(CoroutineScope(Dispatchers.Unconfined), { File("unused") }, policy)
        val target = DebugGrantTarget(DebugTargetSnapshot(first, "d1"), "scope")
        val narrow = DebugGrantOptions(30)
        assertFalse(diagnostics.startContinuous(observer, target, narrow))
        diagnostics.authorize(observer, first, target.snapshot)
        diagnostics.authorize(other, first, target.snapshot)
        diagnostics.authorize(observer, second, DebugTargetSnapshot(second, ""))
        fun propose(who: Uuid, id: String, short: String = "d1") =
            diagnostics.ensureProposal(who, id, short, "test", "", "v", testAction(), scopeKey = "scope")
        val old = propose(observer, "old")
        assertTrue(diagnostics.startContinuous(observer, target, narrow))
        assertNull(old.leaseId)
        assertNull(propose(other, "other").leaseId)
        assertNull(propose(observer, "second", "d2").leaseId)
        val live = propose(observer, "live")
        assertNotNull(live.leaseId)
        assertNull(diagnostics.consumeProposal(observer, "live", true, live.requestId))
        assertNull(diagnostics.consumeProposal(observer, "live", true, old.requestId, automatic = true))
        val accepted = diagnostics.consumeProposal(observer, "live", true, live.requestId, automatic = true)!!
        assertNull(diagnostics.consumeProposal(observer, "live", true, live.requestId, automatic = true))
        var dispatches = 0
        repeat(2) { diagnostics.schedule(accepted, "scope", null) { dispatches++ } }
        assertEquals(1, dispatches)
        assertTrue(diagnostics.sessionsJson(observer).contains("\"remaining\":29"))
        assertFalse(diagnostics.sessionsJson(other).contains("continuous"))
        diagnostics.revoke(observer, first)
        assertTrue(diagnostics.leases.value.isEmpty())
        assertNull(diagnostics.request(live.requestId))
        assertTrue(diagnostics.isAuthorized(other, first))
    }

    @Test
    fun `manual shortcut activates only after a successful handoff and binds the lease to the action`() {
        val observer = Uuid.random()
        val target = Uuid.random()
        val d = ChatDiagnostics(CoroutineScope(Dispatchers.Unconfined), { File("unused") }, ContinuousDebug { 0L })
        d.authorize(observer, target, DebugTargetSnapshot(target, ""))
        fun send(id: String) =
            d.ensureProposal(observer, id, "d1", "hi", "test", "v", testAction(), scopeKey = "scope")
        val first = send("1")
        val options = DebugGrantOptions(15)
        d.consumeProposal(observer, "1", true, first.requestId)
        assertFalse(d.schedule(first, "changed", options) { error("must not run") })
        assertTrue(d.leases.value.isEmpty())
        assertTrue(d.schedule(first, "scope", options) { assertTrue(d.leases.value.isEmpty()) })
        val second = send("2")
        assertNotNull(second.leaseId)
        d.consumeProposal(observer, "2", true, second.requestId, automatic = true)
        d.stopContinuous(observer, target)
        assertFalse(d.schedule(second, "scope", null) { error("disabled") })
        assertNull(send("3").leaseId)
        val confirmed = DebugGrantTarget(d.snapshotFor(observer, "d1")!!, "scope")
        assertTrue(d.startContinuous(observer, confirmed, options))
        assertFalse(d.schedule(second, "scope", null) { error("old lease") })
        d.validateScope(target, "updated")
        assertTrue(d.leases.value.isEmpty())
        assertTrue(d.startContinuous(observer, confirmed, options))
        d.revokeConversation(observer)
        assertTrue(d.leases.value.isEmpty())
    }

    @Test
    fun `lease uses monotonic deadlines and enforces sliding and total budgets`() {
        var now = 100L
        val policy = ContinuousDebug { now }
        val observer = Uuid.random()
        val target = Uuid.random()
        val options = DebugGrantOptions(15)
        val old = policy.start(observer, target, "v", options)
        now = old.deadline - 1
        assertEquals(old.id, policy.candidate(observer, target, "v"))
        now++
        assertFalse(policy.charge(observer, target, old.id, "v"))
        assertTrue(policy.state.value.isEmpty())
        val lease = policy.start(observer, target, "v", options)
        repeat(DEBUG_MAX_ACTIONS) { index ->
            if (index > 0 && index % DEBUG_PER_MINUTE == 0) {
                now += 59_999L
                assertNull(policy.candidate(observer, target, "v"))
                assertFalse(policy.charge(observer, target, lease.id, "v"))
                now++
            }
            assertEquals(lease.id, policy.candidate(observer, target, "v"))
            assertTrue(policy.charge(observer, target, lease.id, "v"))
        }
        assertNull(policy.candidate(observer, target, "v"))
        assertTrue(policy.state.value.isEmpty())
        assertTrue(runCatching { DebugGrantOptions(0) }.isFailure)
        assertTrue(runCatching { DebugGrantOptions(120) }.isFailure)
    }

    @Test
    fun `normal cancellation does not mask earlier error and earlier error stays historical`() = kotlinx.coroutines.runBlocking {
        val root = java.nio.file.Files.createTempDirectory("diag-errors").toFile()
        val observer = Uuid.random()
        val target = Uuid.random()
        try {
            val d = ChatDiagnostics(this) { root }
            d.authorize(observer, target, DebugTargetSnapshot(target, ""))
            d.record(target, "provider_call", "request_failed", "t1", error = IllegalStateException("secret"))
            assertTrue(d.conversationJson(observer, "d1", null).contains("\"lastError\""))
            d.record(target, "turn", "cancelled", "t2", error = kotlinx.coroutines.CancellationException("stop"))
            d.record(target, "turn", "completed", "t3")
            val snapshot = d.conversationJson(observer, "d1", null)
            assertFalse(snapshot.contains("\"lastError\""))
            assertTrue(snapshot.contains("\"historicalError\""))
            assertTrue(snapshot.contains("\"turn\":\"t1\""))
            assertFalse(snapshot.contains("secret"))
            assertFalse(d.traceJson(observer, "d1", 0, 64).contains("CancellationException"))
            val codedId = d.ensureProposal(observer, "compress-1", "d1", "compress", "", "v", ConversationAction.Compress("", 16)).requestId
            d.consumeProposal(observer, "compress-1", approved = true)
            d.updateRequest(codedId, DebugRequestStatus.ACCEPTED, codedId)
            val codedError = me.rerere.rikkahub.data.ai.context.ContextStateException("NO_COMPACTABLE_HISTORY", "sensitive internal hint")
            d.progress(codedId, "compress", DebugExecution.FAILED, error = codedError)
            d.record(target, "compress", "failed", requestId = codedId, error = codedError)
            val receiptJson = d.conversationJson(observer, "d1", codedId)
            assertTrue(receiptJson.contains("\"errorClass\":\"IllegalStateException\""))
            assertTrue(receiptJson.contains("\"errorCode\":\"NO_COMPACTABLE_HISTORY\""))
            assertFalse(receiptJson.contains("sensitive internal hint"))
            coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}
