package me.rerere.rikkahub.service

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.AcpSessionBinding
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.ExecutionEnd
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.service.acp.AcpException
import me.rerere.rikkahub.service.acp.AcpFailure
import me.rerere.rikkahub.service.acp.workspaceTarget
import me.rerere.rikkahub.service.acp.AcpTurnHost
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AcpTurnHostTest {
    private val question = UIMessage.user("Count")
    private val answer = UIMessage.assistant("Two").copy(stopReason = AssistantStopReason.COMPLETED)
    private val branch = MessageNode(messages = listOf(question, UIMessage.user("other")))
    private val initial = Conversation.ofId(Uuid.random()).copy(
        config = ConversationConfig(workspaceId = Uuid.random(), acp = AcpConfig()),
    )
    private val binding = AcpSessionBinding(AcpConfig.LOCAL, "s-1", "fixture", answer.id)
    private val existing = initial.copy(
        messageNodes = listOf(branch, MessageNode.of(answer)),
        config = initial.config!!.copy(acp = AcpConfig(binding = binding)),
    )
    private val queued = QueuedMessage(parts = question.parts, savedPersonal = true)

    private suspend fun CoroutineScope.loaded(store: FakeConversationStore): ConversationSession =
        ConversationSession(initial.id, initial, this, store, {}).also {
            it.initialize(load = { store.persisted }, create = { initial })
        }

    // Mirror dispatchInbox: even the tests that call the host directly must claim the exact
    // queue item before it can be handed to history.
    private fun ConversationSession.claimInput(): QueuedMessage =
        (if (committed.value.messageNodes.any { it.selectedId == queued.id }) queued.copy(id = Uuid.random()) else queued)
            .also { submittingMessage = it }

    private suspend fun ConversationSession.send(pipe: AgentPipe, fingerprint: String = "fixture"): TurnOutcome =
        AcpTurnHost { workspaceTarget("/fixture", fingerprint) { pipe } }.send(this, claimInput()) { prepared ->
            TurnEngine().runTurn(this, "test-${Uuid.random()}") { prepared }
        }

    @Test fun `durable ACP handshake failure preserves only unaccepted inputs and never restores a binding`() = runBlocking {
        for (first in listOf(true, false)) {
            val dir = kotlin.io.path.createTempDirectory().toFile()
            val file = dir.resolve("acp.db")
            try {
                val owner = me.rerere.ai.provider.ProviderSetting.OpenAI().executionSource(me.rerere.ai.provider.Model("fixture"))
                val start = ExecutionStart(initial.id, owner, 1, "fixture")
                val step = ModelStep(start.id, owner)
                val attempt = me.rerere.rikkahub.data.model.ModelAttempt(step.id)
                val opening = HistoryCandidate.input(QueuedMessage(parts = question.parts).asHistoryInput())
                val reply = HistoryCandidate.answer(opening.id, answer.id).append(start, step, attempt,
                    ModelResponse(step.id, answer.parts.map { ResponseBlock.Content(it) }, attemptId = attempt.id),
                    ExecutionEnd(start.id, AssistantStopReason.COMPLETED))
                val source = if (first) initial else existing.copy(messageNodes = listOf(
                    MessageNode(candidates = listOf(opening)), MessageNode(candidates = listOf(reply)),
                ))
                val pending = me.rerere.rikkahub.data.model.QueuedInput(queued.id, queued.parts, true)
                FolderMembershipConsistencyTest.SqliteFolderHarness(dir, file).use { h ->
                    h.conversationRepo.insertConversation(source)
                    val session = ConversationSession(source.id, source, this, h.store, {})
                    session.initialize(load = { h.conversationRepo.getConversationById(source.id) })
                    session.enqueuePersonal(pending)
                    val next = (session.inbox.takeNext() as InboxTurn.Message).message
                    session.submittingMessage = next
                    var opened = false
                    val host = AcpTurnHost { workspaceTarget("/fixture", "fixture") { opened = true; error("offline") } }
                    assertTrue(runCatching { host.send(session, next) { error("no dispatch") } }.isFailure)
                    assertTrue(opened)
                    assertEquals(if (first) 0 else 1, session.inbox.state.value.messages.size)
                }
                FolderMembershipConsistencyTest.SqliteFolderHarness(dir, file).use { h ->
                    val chat = checkNotNull(h.conversationRepo.getConversationById(source.id))
                    assertNull(chat.config?.acp?.binding)
                    assertEquals(if (first) 1 else 0, chat.messageNodes.count { it.selectedId == queued.id })
                    assertEquals(if (first) emptyList() else listOf(pending), h.conversationRepo.readQueue(source.id))
                }
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun `fresh then reloaded host sends only the new text and ignores all historical events`() = resume(false)
    @Test fun `v2 ACP reload uses observations without inventing internal model steps`() = resume(true)

    private fun resume(roundTrip: Boolean) = runBlocking {
        val store = FakeConversationStore()
        val first = AgentPipe("A2-message") { it.replace("\"loadSession\":false", "\"loadSession\":true") }
        val session = loaded(store)
        assertEquals(TurnOutcome.Completed, session.send(first))
        first.verify()
        val before = checkNotNull(store.persisted)
        assertEquals(2, before.messageNodes.size)
        val config = JsonInstant.decodeFromString<ConversationConfig>(JsonInstant.encodeToString(before.config!!))
        assertEquals(before.currentMessages.last().id, config.acp?.binding?.tailMessageId)
        assertNull(JsonInstant.decodeFromString<ConversationConfig>("{}").acp)
        assertNull(before.fork(before.currentMessages.last().id, emptySet()) { it }!!.config?.acp)
        store.persisted = if (roundTrip) JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(before)) else before.copy(config = config)
        store.writes.clear()
        val reopened = loaded(store)
        val continuation = AgentPipe("A2-message") { frame ->
            if ("\"sessionId\":\"s-1\"" in frame && "\"id\":1" in frame) {
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"OLD"}}}}
                   |{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"tool_call","toolCallId":"never","status":"pending"}}}
                   |{"jsonrpc":"2.0","id":1,"result":{}}""".trimMargin()
            } else frame.replace("\"loadSession\":false", "\"loadSession\":true")
        }
        assertEquals(TurnOutcome.Completed, reopened.send(continuation))
        assertEquals(listOf("initialize", "session/load", "session/prompt"), continuation.sent.map { it["method"].toString().trim('"') })
        assertEquals(JsonPrimitive("s-1"), continuation.sent[1].getValue("params").jsonObject["sessionId"])
        assertEquals(continuation.expected.last(), continuation.sent.last())
        assertEquals(listOf("Count", "Two", "Count", "Two"), store.persisted!!.currentMessages.map { it.toText() })
        assertTrue(store.writes.all { (_, c) -> c.messageNodes.take(2) == before.messageNodes && c.currentMessages.none { it.getTools().isNotEmpty() } })
        if (roundTrip) {
            val answer = store.persisted!!.messageNodes.last().candidates!!.single()
            assertTrue(answer.originals.all { it is me.rerere.rikkahub.data.model.RemoteObservation })
            assertTrue(answer.calls.isEmpty())
            assertNull(reopened.committed.value.supplementTarget())
        }
        assertNull(reopened.acpPermission.value)
        assertEquals(store.persisted!!.currentMessages.last().id, store.persisted!!.config!!.acp!!.binding!!.tailMessageId)
    }

    @Test fun `local edit delete branch context cwd workspace and interrupted state never load or rewrite history`() = runBlocking {
        val changes = listOf<(Conversation) -> Conversation>(
            { it.editMessage(question.id, listOf(UIMessagePart.Text("changed"))) },
            { it.deleteMessage(question.id)!! },
            { it.selectBranch(branch.id, 1) },
            { it.copy(contextState = it.contextState.copy(excludedMessages = setOf(question.id))) },
            { it.copy(workspaceCwd = "/workspace/new") },
            { it.copy(config = it.config!!.copy(workspaceId = Uuid.random())) },
            { it.copy(config = it.config!!.copy(workspaceHostAccess = true)) },
        )
        for (change in changes) {
            val store = FakeConversationStore(existing)
            val session = loaded(store)
            val edited = session.update(change)
            session.flush()
            val acp = requireNotNull(edited.config?.acp)
            assertTrue(acp.needsReset)
            assertNull(acp.binding)
            val pipe = AgentPipe("A8-load")
            val error = runCatching { session.send(pipe) }.exceptionOrNull()
            assertEquals(AcpFailure.RESET, (error as AcpException).kind)
            assertTrue(pipe.sent.isEmpty())
            assertEquals(edited, store.persisted)
            assertEquals(edited, session.committed.value)
            assertEquals(queued, session.inbox.state.value.messages.single())
            assertTrue(session.inbox.state.value.paused)
        }
        for (invalid in listOf(binding.copy(backendId = "other"), binding.copy(tailMessageId = Uuid.random()),
            binding.copy(workspaceFingerprint = "moved"), binding.copy(remoteSessionId = ""))) {
            val store = FakeConversationStore(existing.copy(config = existing.config!!.copy(acp = AcpConfig(binding = invalid))))
            val session = loaded(store)
            val pipe = AgentPipe("A8-load")
            assertTrue(runCatching { session.send(pipe) }.exceptionOrNull() is AcpException)
            assertTrue(pipe.sent.isEmpty())
            assertEquals(existing.messageNodes, store.persisted!!.messageNodes)
            assertNull(store.persisted!!.config!!.acp!!.binding)
        }
    }

    @Test fun `no load support auth failure lost session and EOF preserve every node and never retry`() = runBlocking {
        for (failure in listOf("unavailable", "auth", "lost", "eof")) {
            val store = FakeConversationStore(existing)
            val session = loaded(store)
            val pipe = AgentPipe("A1-auth") { frame ->
                when {
                    failure == "unavailable" -> frame
                    "protocolVersion" in frame -> frame.replace("\"loadSession\":false", "\"loadSession\":true")
                    failure == "eof" -> ""
                    failure == "lost" -> frame.replace("-32000", "-32002")
                    else -> frame
                }
            }
            val error = runCatching { session.send(pipe) }.exceptionOrNull() as AcpException
            assertEquals(when (failure) {
                "auth" -> AcpFailure.AUTH
                "eof" -> AcpFailure.IO
                else -> AcpFailure.RESET
            }, error.kind)
            assertEquals(if (failure == "unavailable") 1 else 2, pipe.sent.size)
            assertTrue(pipe.sent.none { it["method"] == JsonPrimitive("session/new") })
            assertEquals(existing.messageNodes, session.committed.value.messageNodes)
            assertEquals(existing.messageNodes, store.persisted!!.messageNodes)
            assertTrue(store.persisted!!.config!!.acp!!.needsReset)
            assertNull(store.persisted!!.config!!.acp!!.binding)
            assertNull(session.preview.value)
            assertNull(session.acpPermission.value)
            assertTrue(pipe.closed)
        }
    }

    @Test fun `a failed launch barrier starts zero processes and a failed approval barrier never selects`() = runBlocking {
        val failed = FakeConversationStore(existing).apply { beforeWrite = { throw IOException("barrier") } }
        val session = loaded(failed)
        var opened = 0
        val host = AcpTurnHost { workspaceTarget("/fixture", "fixture") { opened++; AgentPipe("A5-allow") } }
        val error = runCatching { host.send(session, session.claimInput()) { error("not dispatched") } }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(0, opened)
        withTimeout(8000) {
            for (fail in listOf(false, true)) {
                val store = FakeConversationStore(initial)
                val active = loaded(store)
                val pipe = AgentPipe("A5-allow")
                var barrier = false
                store.beforeWrite = {
                    val candidate = active.committed.value.currentMessages.lastOrNull()?.getTools()?.singleOrNull()
                    if (candidate?.outcomeUnknown == true && !barrier) {
                        barrier = true
                        assertTrue(pipe.sent.none { "result" in it })
                        if (fail) throw IOException("barrier")
                    }
                }
                val run = async { active.send(pipe) }
                val card = active.acpPermission.filterNotNull().first()
                assertFalse(active.committed.value.isAwaitingToolApproval)
                assertTrue(active.selectPermission(card, card.options.first()))
                val outcome = run.await()
                assertTrue(barrier)
                assertEquals(fail, outcome is TurnOutcome.Failed)
                assertFalse(active.selectPermission(card, card.options.last()))
                assertNull(active.acpPermission.value)
                val result = pipe.sent.single { "result" in it }.getValue("result").jsonObject.getValue("outcome").jsonObject
                assertEquals(JsonPrimitive(if (fail) "cancelled" else "selected"), result["outcome"])
                val final = store.persisted!!
                assertEquals(fail, final.config!!.acp!!.needsReset)
                assertEquals(ToolExecutionOwner.ACP_REMOTE_AGENT, final.currentMessages.last().getTools().single().owner)
                if (!fail) pipe.verify()
            }
        }
    }

    @Test fun `add without answering also retires the remote binding before acknowledgement`() = runBlocking {
        val store = FakeConversationStore(existing)
        val session = loaded(store)
        val pending = queued.copy(answer = false)
        session.submittingMessage = pending
        session.commitQueuedMessage(pending)
        assertNull(session.submittingMessage)
        val persisted = checkNotNull(store.persisted)
        assertEquals(pending.id, persisted.messageNodes.last().selectedId)
        assertNull(persisted.config!!.acp!!.binding)
        assertTrue(persisted.config!!.acp!!.needsReset)
        assertEquals(persisted, session.committed.value)
    }

    @Test fun `first send is durable before CLI launch and auth failure creates no empty placeholder`() = runBlocking {
        val store = FakeConversationStore()
        val session = loaded(store)
        val pipe = AgentPipe("A1-auth")
        val host = AcpTurnHost {
            workspaceTarget("/fixture", "fixture") {
                assertEquals("Count", store.writes.single().second.currentMessages.single().toText())
                pipe
            }
        }
        val error = runCatching { host.send(session, session.claimInput()) { error("not dispatched") } }.exceptionOrNull()
        assertEquals(AcpFailure.AUTH, (error as AcpException).kind)
        pipe.verify()
        assertEquals("Count", store.persisted!!.currentMessages.single().toText())
        assertTrue(session.inbox.state.value.messages.isEmpty())
        assertNull(session.acpPermission.value)
        assertTrue(store.persisted!!.config!!.acp!!.needsReset)
    }

    @Test fun `branch change during a permission cancels the owner and retires the old card`() = runBlocking {
        withTimeout(8000) {
            val store = FakeConversationStore(initial.copy(messageNodes = listOf(branch)))
            val session = loaded(store)
            session.acquire()
            val pipe = AgentPipe("A7-cancel")
            val owner = launch(start = CoroutineStart.LAZY) { session.send(pipe) }
            session.setJob(owner)
            val card = session.acpPermission.filterNotNull().first()
            val edited = session.update { it.selectBranch(branch.id, 1) }
            session.flush()
            owner.join()
            assertTrue(owner.isCancelled)
            assertFalse(session.selectPermission(card, card.options.first()))
            assertEquals(pipe.expected.take(5), pipe.sent.toList())
            assertEquals(edited.messageNodes, store.persisted!!.messageNodes)
            assertEquals(1, store.persisted!!.messageNodes.first().selectIndex)
            assertTrue(store.persisted!!.config!!.acp!!.needsReset)
            assertNull(session.acpPermission.value)
            assertNull(session.preview.value)
        }
    }

    @Test fun `remote rejection saves one failed tool without body and failed rebind never permits load`() = runBlocking {
        withTimeout(8000) {
            val store = FakeConversationStore(initial)
            val session = loaded(store)
            val pipe = AgentPipe("A6-reject") { it.replace("\"loadSession\":false", "\"loadSession\":true") }
            store.beforeWrite = {
                if (session.committed.value.config?.acp?.binding != null) throw IOException("binding")
            }
            val outcome = async { session.send(pipe) }
            val card = session.acpPermission.filterNotNull().first()
            assertTrue(session.selectPermission(card, card.options.last()))
            assertEquals(TurnOutcome.Completed, outcome.await())
            assertFalse(session.inbox.state.value.paused)
            pipe.verify()
            val saved = store.persisted!!.currentMessages.last()
            assertEquals(AssistantStopReason.COMPLETED, saved.stopReason)
            val tool = saved.parts.single() as UIMessagePart.Tool
            assertEquals(JsonPrimitive("failed"), tool.metadata!!["status"])
            assertFalse(tool.outcomeUnknown)
            assertTrue(store.persisted!!.config!!.acp!!.needsReset)
            assertTrue(session.committed.value.config!!.acp!!.needsReset)
        }
    }

    @Test fun `stop retires the exact card and never binds the interrupted branch`() = runBlocking {
        withTimeout(5000) {
            val store = FakeConversationStore(initial)
            val session = loaded(store)
            val pipe = AgentPipe("A7-cancel")
            val run = launch { session.send(pipe) }
            val card = session.acpPermission.filterNotNull().first()
            run.cancelAndJoin()
            assertTrue(pipe.closed)
            assertEquals(pipe.expected.take(5), pipe.sent.toList())
            assertNull(session.acpPermission.value)
            assertFalse(session.selectPermission(card, card.options.first()))
            assertNull(session.preview.value)
            assertTrue(store.persisted!!.config!!.acp!!.needsReset)
            assertTrue(store.persisted!!.currentMessages.none { "late" in it.toText() })
        }
    }

    @Test fun `persisted empty draft commits first input before ACP launch too`() = runBlocking {
        val store = FakeConversationStore(initial)
        val session = loaded(store)
        val pipe = AgentPipe("A1-auth")
        val host = AcpTurnHost {
            workspaceTarget("/fixture", "fixture") {
                assertEquals("Count", store.persisted!!.currentMessages.single().toText())
                pipe
            }
        }
        val failure = runCatching { host.send(session, session.claimInput()) { error("not dispatched") } }.exceptionOrNull()
        assertEquals(AcpFailure.AUTH, (failure as AcpException).kind)
        assertEquals("Count", store.persisted!!.currentMessages.single().toText())
        pipe.verify()
    }
}
