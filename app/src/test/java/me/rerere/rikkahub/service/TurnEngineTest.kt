package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.context.userOrigin
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.usageStorage
import me.rerere.rikkahub.data.ai.selectedSource
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.retryPolicy
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.AttachmentSize
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.executionSource
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.CitationScope
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.ai.ui.executionSourceAt
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.ai.chatParams
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.context.usageSummary
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.requireChatTarget
import me.rerere.rikkahub.data.ai.tools.REQUEST_COMPACTION
import me.rerere.rikkahub.data.ai.tools.boundTo
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.ai.tools.local.buildAskUserTool
import me.rerere.rikkahub.data.ai.tools.local.androidShellApproval
import me.rerere.rikkahub.data.ai.tools.workspaceFileApproval
import me.rerere.rikkahub.data.ai.PromptCompiler
import me.rerere.rikkahub.data.ai.TurnAttachments
import me.rerere.rikkahub.data.ai.agentRequest
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.db.dao.UsageRecordDAO
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AuthoredText
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.rikkahub.data.model.CallDecision
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.addCandidate

import me.rerere.rikkahub.data.model.ExecutionEnd
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.recoverInterruptedTurn
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.snapshotModel
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.visibleMarks
import me.rerere.rikkahub.data.model.omitAttachments
import me.rerere.rikkahub.data.model.restoreAttachment
import me.rerere.rikkahub.data.model.hasOmittedAttachments
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.planLegacyWrites
import me.rerere.rikkahub.data.repository.readLegacyNodes
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.service.acp.AcpConnection
import me.rerere.rikkahub.service.acp.AcpSessionTransport
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.EditMessageRequest
import me.rerere.rikkahub.web.dto.MessageDto
import me.rerere.rikkahub.web.routes.webToolApprovalStatus
import me.rerere.rikkahub.web.routes.restoreWebParts
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

class TurnEngineTest {
    private val model = Model(modelId = "test-model", abilities = listOf(ModelAbility.TOOL))
    private val providerSetting = ProviderSetting.OpenAI()
    private val engine = TurnEngine()

    private fun opening(user: UIMessage) = MessageNode(candidates = listOf(
        HistoryCandidate.input(HistoryInput(InputOrigin.User, user.parts, user.id)),
    ))

    @Test
    fun `agent handoff waits for durable siblings and continues the same low pressure reply only once`() = runTest {
        handoffTurn()
    }

    @Test
    fun `no next step or disabling maintenance after acceptance never starts a summary`() = runTest {
        handoffTurn(maxSteps = 4)
        handoffTurn(disable = true)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.handoffTurn(maxSteps: Int = 6, disable: Boolean = false) {
        val assistant = Assistant(chatModelId = model.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id,
            providers = listOf(providerSetting.copy(models = listOf(model))))
        val question = UIMessage.user("finish the original task")
        val initial = Conversation(assistantId = assistant.id, messageNodes = listOf(opening(question)),
            contextState = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 2))).bindConfig(settings)
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })
        val provider = ScriptedProvider()
        val input = """{"reason":"close investigation","focus":"preserve private findings"}"""
        repeat(3) { i ->
            provider.enqueueStream {
                emitToolCall("earlier$i", "inspect", "{}")
                emit(StreamChunk.Finish("tool_calls"))
            }
        }
        provider.enqueueStream {
            emitToolCall("compact", REQUEST_COMPACTION, input)
            emitToolCall("duplicate", REQUEST_COMPACTION, input)
            emitToolCall("sibling", "inspect", "{}")
            emit(StreamChunk.Finish("tool_calls"))
        }
        provider.enqueueStream {
            emitToolCall("continue", "inspect", "{}")
            emit(StreamChunk.Finish("tool_calls"))
        }
        provider.enqueueStream { emitText("answer", "task complete"); emit(StreamChunk.Finish("stop")) }
        var summaries = 0
        var inspections = 0
        val requests = mutableListOf<List<UIMessage>>()
        val outcome = engine.runTurn(session, "handoff") { chat ->
            val scope = LocalTurnScope(settings.localResources(chat), chat)
            val binding = scope.toolBinding(REQUEST_COMPACTION, scope.compaction.execution)
            val request = scope.compaction.definition(binding) {
                ContextHistory(session.committed.value) to session.replyMessageId.value
            }.boundTo(binding) { true }
            val inspect = buildTool("inspect", isReadOnly = true) {
                if (++inspections == 4) {
                    assertEquals(0, summaries)
                    assertTrue(store.persisted!!.currentMessages.last().getTools()[3].isExecuted)
                    if (disable) session.update { current ->
                        val state = current.contextState
                        current.copy(contextState = state.copy(policy = state.policy.copy(enabled = false)))
                    }
                }
                listOf(UIMessagePart.Text("finding-$inspections".repeat(90)))
            }
            val tools = listOf(request, inspect)
            val turn = ChatTurnContext(settings.retryPolicy(), chat, null, scope, { true }, tools, meter = AppRequestMeter)
            val maintenance = SessionContext(session.contextPort(), turn, { _, source, prompt, _ ->
                summaries++
                val durable = store.persisted!!.currentMessages.last()
                assertEquals(4, durable.stepCount)
                assertTrue(durable.getTools().all { it.isExecuted })
                assertEquals(4, inspections)
                assertEquals(question.id, source.first().id)
                assertEquals(listOf("earlier0", "earlier1"), source.flatMap { it.getTools() }.map { it.toolCallId })
                assertTrue(prompt.contains("preserve private findings"))
                "investigation handoff"
            }, "compressing")
            PreparedTurn(resumeTarget = ResumeTarget(providerSetting.executionSource(model), tools),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider, providerSetting, history, tools, maxSteps = maxSteps) to object : AgentHooks {
                    override suspend fun prepareStep(messages: List<UIMessage>) = maintenance.prepare(messages, null) { projection ->
                        StepRequest(projection.render(), TextGenerationParams(model, tools = tools)).measure(providerSetting, meter = me.rerere.rikkahub.data.ai.AppRequestMeter)
                    }.also { requests += it.messages }
                }
            }, onDurableStep = maintenance::onDurableStep)
        }
        val saved = store.persisted!!
        val reply = saved.currentMessages.last()
        assertEquals(input, reply.getTools()[3].input)
        assertTrue("accepted" in reply.getTools()[3].output.toString())
        assertTrue("already requested" in reply.getTools()[4].output.toString())
        assertFalse("private findings" in JsonInstant.encodeToString(reply.toDto()))
        if (maxSteps == 4 || disable) {
            assertEquals(if (disable) TurnOutcome.Completed else TurnOutcome.StepLimitReached, outcome)
            assertEquals(0, summaries)
            assertTrue(saved.contextState.checkpoints.isEmpty())
            if (disable) assertTrue("maintenance disabled" in requests[4].last().toText())
            return
        }
        assertEquals(TurnOutcome.Completed, outcome)
        assertEquals(1, summaries)
        assertEquals(5, inspections)
        assertEquals(6, provider.calls)
        val next = requests[4]
        assertTrue(next.any { it.id == question.id })
        assertTrue(next.any { "investigation handoff" in it.toText() })
        assertTrue(next.last().isSynthetic && "request_compaction: completed" in next.last().toText())
        assertEquals(listOf("earlier2", "compact", "duplicate", "sibling"), next.flatMap { it.getTools() }.map { it.toolCallId })
        assertFalse("private findings" in next.toString())
        assertFalse(requests.last().any { "request_compaction: completed" in it.toText() })
        assertEquals("task complete", reply.toText())
        assertEquals(7, reply.getTools().size)
        val boundary = checkNotNull(saved.contextState.checkpoints.single().batch)
        // v2 has a row per response, not a growing aggregate part index.
        assertEquals("earlier1", boundary.lastCallId)
        assertEquals(1, boundary.throughParts)
        assertEquals("agent", saved.contextState.records.single().reason)
        assertEquals("handoff", saved.contextState.records.single().result)
    }

    @Test
    fun `side-effect barrier commits outcomeUnknown synchronously before dispatch, aborts with zero calls on DB failure, and never auto-replays on reopen`() = runTest {
        // 1. Injected DB write failure on the outcomeUnknown=true barrier -> 0 tool executions.
        val initial = Conversation.ofId(Uuid.random(), messages = listOf(opening(UIMessage.user("deploy"))))
        val failingStore = FakeConversationStore(initial)
        val failingSession = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, failingStore, {})
        failingSession.initialize(load = { initial })

        var failedToolCalls = 0
        val writeTool = buildTool("write_file", isReadOnly = false) {
            failedToolCalls++
            listOf(UIMessagePart.Text("written"))
        }
        val provider1 = ScriptedProvider()
        provider1.enqueueStream {
            emitToolCall("call-1", "write_file", """{"path":"a.txt"}""")
            emit(StreamChunk.Finish("tool_calls"))
        }
        var sawOutcomeUnknownBarrier = false
        failingStore.beforeWrite = {
            val candidate = failingSession.committed.value.currentMessages.lastOrNull()
                ?.getTools()?.singleOrNull { it.toolCallId == "call-1" }
            if (candidate?.outcomeUnknown == true) {
                sawOutcomeUnknownBarrier = true
                assertEquals("Tool must not execute before its write-ahead barrier finishes", 0, failedToolCalls)
                throw IOException("injected barrier write failure")
            }
        }

        val failedOutcome = engine.runTurn(failingSession, turnId = "t-fail") {
            PreparedTurn(
                resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(writeTool)),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                    AgentRequest(
                        provider = provider1,
                        providerSetting = providerSetting,
                        messages = history,
                        tools = listOf(writeTool),
                    ) to SimpleHooks(model)
                }
            )
        }
        assertTrue(sawOutcomeUnknownBarrier)
        assertTrue(failedOutcome is TurnOutcome.Failed)
        assertEquals(0, failedToolCalls)
        assertTrue(failingSession.inbox.state.value.paused)

        // 2. Write-ahead barrier succeeds, tool hangs / process crashes -> reopen + resume never auto-replays.
        val source = Conversation.ofId(Uuid.random(), messages = listOf(opening(UIMessage.user("deploy"))))
        val liveStore = FakeConversationStore(source)
        val liveSession = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, liveStore, {})
        liveSession.initialize(load = { source })

        var crashedToolCalls = 0
        val toolStarted = CompletableDeferred<Unit>()
        val hangingWriteTool = buildTool("write_file", isReadOnly = false, needsApproval = true) {
            crashedToolCalls++
            toolStarted.complete(Unit)
            awaitCancellation()
        }
        val provider2 = ScriptedProvider()
        provider2.enqueueStream {
            emitToolCall("call-2", "write_file", """{"path":"b.txt"}""")
            emit(StreamChunk.Finish("tool_calls"))
        }

        suspend fun writeTurn(claim: ReplyClaim? = null) = engine.runTurn(liveSession, turnId = "t-crash", claim = claim) {
            PreparedTurn(resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(hangingWriteTool)),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider2, providerSetting, history, listOf(hangingWriteTool)) to SimpleHooks(model)
            })
        }
        val originalApproval = (writeTurn() as TurnOutcome.AwaitingApproval).approvalIds.single()
        val runningJob = launch {
            engine.resolveToolApproval(liveSession, originalApproval, ToolApprovalState.Approved) { writeTurn(it) }
        }
        kotlinx.coroutines.withTimeout(5000) { toolStarted.await() }
        assertEquals(1, crashedToolCalls)
        // Snapshot the exact durable database state at the moment of crash (while tool is mid-flight).
        val crashedDbSnapshot = checkNotNull(liveStore.persisted)
        val durableTool = crashedDbSnapshot.currentMessages.last().getTools().single()
        assertTrue("outcomeUnknown must already be durable on disk before tool executes", durableTool.outcomeUnknown)
        // The new execution owns the running dispatch, not the suspended approval.
        assertEquals(AssistantStopReason.RUNNING, crashedDbSnapshot.currentMessages.last().stopReason)
        assertFalse(crashedDbSnapshot.isAwaitingToolApproval)
        assertEquals(ToolApprovalState.Approved, durableTool.approvalState)
        runningJob.cancelAndJoin()

        // Reopen from crashed database row: recovery marks it interrupted without executing any tool.
        val reopenedConversation = crashedDbSnapshot.recoverInterruptedTurn()
        val reopenedStore = FakeConversationStore(reopenedConversation)
        val reopenedSession = ConversationSession(source.id, Conversation.ofId(source.id), backgroundScope, reopenedStore, {})
        reopenedSession.initialize(load = { reopenedConversation })
        assertEquals(1, crashedToolCalls)
        val recoveredReply = reopenedSession.committed.value.currentMessages.last()
        assertEquals(AssistantStopReason.ERROR, recoveredReply.stopReason)
        assertTrue(recoveredReply.getTools().single().outcomeUnknown)

        // v2 never turns an unknown side effect back into a runnable proposal.
        val replaySafeTool = buildTool("write_file", isReadOnly = false) {
            crashedToolCalls++
            listOf(UIMessagePart.Text("replayed"))
        }
        assertFalse(engine.resolveToolApproval(reopenedSession, originalApproval, ToolApprovalState.Approved) {
            error("already dispatched")
        })
        assertFalse(reopenedSession.committed.value.isAwaitingToolApproval)
        assertEquals(1, crashedToolCalls)
        assertEquals(1, provider2.calls)

        // Same model UUID on a different endpoint is a handover, not an approval retry.
        val other = providerSetting.copy(baseUrl = "https://new.example/v1")
        val next = ScriptedProvider().apply {
            enqueueStream { emitText("status", "check the file"); emit(StreamChunk.Finish("stop")) }
        }
        val pending = reopenedSession.committed.value.currentMessages.last()
        val handover = engine.runTurn(reopenedSession, "new-route", breakpoint = pending) {
            PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(next, other, history, listOf(replaySafeTool)) to object : AgentHooks {
                    override suspend fun prepareStep(messages: List<UIMessage>) =
                        StepRequest(messages, TextGenerationParams(model, tools = listOf(replaySafeTool))).measure(other, meter = me.rerere.rikkahub.data.ai.AppRequestMeter).step
                }
            }, resumeTarget = ResumeTarget(other.executionSource(model), listOf(replaySafeTool)))
        }
        assertEquals(TurnOutcome.Completed, handover)
        assertEquals(1, crashedToolCalls)
        val evidence = next.inputs.single().last()
        assertTrue(evidence.getTools().isEmpty() && "Outcome unknown" in evidence.toText())
        val closed = reopenedStore.persisted!!.currentMessages.last().getTools().single()
        assertTrue(closed.retired && closed.outcomeUnknown && !closed.isPending && !closed.isExecuted)
    }

    @Test
    fun `pending approval persists across reopen, respects branch and pending boundaries, and starts exactly one continuation collector`() = runTest {
        val initial = Conversation.ofId(Uuid.random(), messages = listOf(opening(UIMessage.user("run batch"))))
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, store, {})
        session.initialize(load = { initial })

        var alphaCalls = 0
        var betaCalls = 0
        var activeCollectors = 0
        var maxConcurrentCollectors = 0
        val tools = listOf(
            buildTool("alpha", isReadOnly = false, needsApproval = true) {
                alphaCalls++
                listOf(UIMessagePart.Text("alpha-ok"))
            },
            buildTool("beta", isReadOnly = false, needsApproval = true) {
                betaCalls++
                listOf(UIMessagePart.Text("beta-ok"))
            },
            buildDebugActionToolStub(),
        )
        val provider = ScriptedProvider(
            onStreamEntered = {
                activeCollectors++
                maxConcurrentCollectors = maxOf(maxConcurrentCollectors, activeCollectors)
            },
            onStreamExited = { activeCollectors-- },
        )
        provider.enqueueStream {
            emitToolCall("call-a", "alpha", "{}")
            emitToolCall("call-b", "beta", "{}")
            emit(StreamChunk.Finish("tool_calls"))
        }

        var completedCount = 0
        val firstOutcome = engine.runTurn(session, turnId = "t-await") {
            PreparedTurn(
                resumeTarget = ResumeTarget(providerSetting.executionSource(model), tools),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                    AgentRequest(provider, providerSetting, history, tools) to SimpleHooks(model)
                },
                onCompleted = { completedCount++ },
            )
        }
        val waiting = checkNotNull(store.persisted).currentMessages.last()
        val (alpha, beta) = waiting.getTools().map { checkNotNull(it.interactionId) }
        assertEquals(TurnOutcome.AwaitingApproval(setOf(alpha, beta)), firstOutcome)
        assertEquals(0, completedCount)
        assertEquals(0, activeCollectors)
        assertEquals(1, maxConcurrentCollectors)
        assertEquals(0, alphaCalls)
        assertEquals(0, betaCalls)
        assertFalse(session.canStartNextTurn)
        assertEquals(AssistantStopReason.AWAITING_APPROVAL, store.persisted!!.currentMessages.last().stopReason)

        // Simulate process restart & reopen: pending approval survives recoverInterruptedTurn().
        val reopenedData = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(store.persisted!!)).recoverInterruptedTurn()
        val reopenedStore = FakeConversationStore(reopenedData)
        val reopened = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, reopenedStore, {})
        reopened.initialize(load = { reopenedData })
        assertTrue(reopened.committed.value.isAwaitingToolApproval)
        val awaitingNode = reopened.committed.value.messageNodes.last()
        val awaitingMessageId = awaitingNode.currentMessage.id

        // Add an alternate branch and select it: approving call-a on the wrong branch must be rejected.
        reopened.update { chat ->
            val alternate = AuthoredText(MessageRole.ASSISTANT, listOf(UIMessagePart.Text("other branch")))
            chat.addCandidate(awaitingNode.id, HistoryCandidate(alternate.id, null, listOf(alternate)))
        }
        reopened.flush()
        val writesBeforeWrongBranch = reopenedStore.writes.size
        var continuations = 0
        assertFalse(
            engine.resolveToolApproval(reopened, alpha, ToolApprovalState.Approved) { continuations++ }
        )
        assertEquals(writesBeforeWrongBranch, reopenedStore.writes.size)
        assertEquals(0, continuations)
        val inactive = reopened.committed.value.messageNodes.last().candidates!!.first()
        assertEquals(setOf(alpha, beta), inactive.calls.keys.map { it.toString() }.toSet())
        assertTrue(inactive.originals.none { it is CallDecision })

        // Switch back to branch 0.
        reopened.update { it.selectBranch(awaitingNode.id, 0) }
        reopened.flush()

        // Unknown call ID does nothing.
        assertFalse(engine.resolveToolApproval(reopened, "missing", ToolApprovalState.Approved) { continuations++ })
        assertEquals(0, continuations)

        // Approve call-a: persists decision, but call-b is still pending -> 0 continuations.
        assertTrue(engine.resolveToolApproval(reopened, alpha, ToolApprovalState.Approved) { continuations++ })
        assertEquals(0, continuations)
        assertEquals(
            ToolApprovalState.Approved,
            reopenedStore.persisted!!.currentMessages.last().getTools().first { it.toolCallId == "call-a" }.approvalState,
        )

        // Duplicate / conflicting decision on already-decided call-a is ignored.
        assertFalse(engine.resolveToolApproval(reopened, alpha, ToolApprovalState.Denied("too late")) { continuations++ })
        assertEquals(
            ToolApprovalState.Approved,
            reopenedStore.persisted!!.currentMessages.last().getTools().first { it.toolCallId == "call-a" }.approvalState,
        )

        // Deny call-b: decision must be persisted BEFORE the single continuation starts.
        provider.enqueueStream {
            emitText("t1", "batch finished")
            emit(StreamChunk.Finish("stop"))
        }
        var secondOutcome: TurnOutcome? = null
        val decided = engine.resolveToolApproval(reopened, beta, ToolApprovalState.Denied("rejected")) { persistedBeforeRun ->
            continuations++
            val persistedTools = checkNotNull(reopenedStore.persisted).currentMessages.last().getTools()
            assertEquals(ToolApprovalState.Approved, persistedTools.first { it.toolCallId == "call-a" }.approvalState)
            assertEquals(ToolApprovalState.Denied("rejected"), persistedTools.first { it.toolCallId == "call-b" }.approvalState)
            assertFalse(persistedBeforeRun.snapshot.isAwaitingToolApproval)
            secondOutcome = engine.runTurn(reopened, turnId = "t-continue", claim = persistedBeforeRun) {
                PreparedTurn(
                    resumeTarget = ResumeTarget(providerSetting.executionSource(model), tools),
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                        AgentRequest(provider, providerSetting, history, tools) to SimpleHooks(model)
                    },
                    onCompleted = { completedCount++ },
                )
            }
        }
        assertTrue(decided)
        assertEquals(1, continuations)
        assertEquals(TurnOutcome.Completed, secondOutcome)
        assertEquals(1, completedCount)
        assertEquals(1, maxConcurrentCollectors)
        assertEquals(0, activeCollectors)
        assertEquals(1, alphaCalls)
        assertEquals(0, betaCalls)
        val finalReply = checkNotNull(reopenedStore.persisted).currentMessages.last()
        assertEquals(awaitingMessageId, finalReply.id)
        assertEquals(AssistantStopReason.COMPLETED, finalReply.stopReason)
        assertEquals("batch finished", finalReply.toText())
    }

    @Test
    fun `Web approvals reject every diagnostic and nonlocal call without writes or continuations`() = runTest {
        val pending = ToolApprovalState.Pending
        val local = UIMessagePart.Tool("same", "write", "{}", approvalState = pending)
        val mirrored = listOf("ACP_REMOTE_AGENT", "FUTURE_AGENT", "ACP_CLIENT_BRIDGE", "SUBAGENT").map { wireOwner ->
            JsonInstant.decodeFromString<UIMessagePart.Tool>(
                """{"toolCallId":"same","toolName":"write","input":"{}","approvalState":{"type":"pending"},"owner":"$wireOwner"}""",
            )
        }
        val blocked = mirrored.map { listOf(it) } + listOf(
            listOf(local.copy(toolName = DEBUG_ACTION_TOOL_NAME)),
            listOf(local.copy(toolName = "debug_send_request")),
            listOf(local, mirrored.first()), // a mirrored call id must not select a different local call
        )
        for (calls in blocked) {
            val reply = UIMessage(role = MessageRole.ASSISTANT, parts = calls, committedPartCount = calls.size)
            val initial = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(reply)))
            val store = FakeConversationStore(initial)
            val session = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, store, {})
            session.initialize(load = { initial })
            val writesBefore = store.writes.size
            var continuations = 0
            val attempts = listOf(
                ToolApprovalRequest("same", true),
                ToolApprovalRequest("same", false, "denied"),
                ToolApprovalRequest("same", true, answer = "answer"),
            )
            val statuses = attempts.map { request ->
                webToolApprovalStatus(request) { callId, approved, reason, answer ->
                    async {
                        val decision = when {
                            !approved -> ToolApprovalState.Denied(reason)
                            answer != null -> ToolApprovalState.Answered(answer)
                            else -> ToolApprovalState.Approved
                        }
                        engine.resolveToolApproval(session, callId, decision) { continuations++ }
                    }
                }
            }
            assertEquals(List(attempts.size) { HttpStatusCode.Forbidden }, statuses)
            assertEquals(0, continuations)
            assertEquals(writesBefore, store.writes.size)
            assertEquals(initial, session.committed.value)
        }
        val dto = UIMessage(role = MessageRole.ASSISTANT, parts = mirrored + local).toDto()
        val webJson = JsonInstant.parseToJsonElement(JsonInstant.encodeToString(dto)).jsonObject
        assertEquals(
            listOf("ACP_REMOTE_AGENT", "UNKNOWN", "ACP_CLIENT_BRIDGE", "SUBAGENT", "RIKKAHUB_LOCAL"),
            webJson.getValue("parts").jsonArray.map { it.jsonObject.getValue("owner").jsonPrimitive.content },
        )
    }

    @Test
    fun `workspace and shell hard rejections never dispatch while ask_user keeps whole-batch Answered semantics`() = runTest {
        val session = newLoadedSession()
        val layout = WorkspaceLayout(
            workspaceDir = "/workspace", writableRoots = listOf("/workspace"),
            readOnlyRoots = listOf("/upload"), unavailableRoots = listOf("/host"),
        )
        var writes = 0
        var shellCalls = 0
        var askCalls = 0
        var allowedWrites = 0
        val tools = listOf(
            buildTool("workspace_write_file", isReadOnly = false) {
                writes++
                listOf(UIMessagePart.Text("must not write"))
            }.copy(approvalPolicy = { workspaceFileApproval(layout, it, writing = true, requiresConfirmation = true) }),
            buildTool("android_shell", isReadOnly = false) {
                shellCalls++
                listOf(UIMessagePart.Text("must not execute"))
            }.copy(approvalPolicy = { androidShellApproval(it, ShellApprovalStore(), session.id.toString()) }),
            buildAskUserTool().copy(execute = { askCalls++; error("must use Answered") }),
            buildTool("allowed_write", isReadOnly = false) {
                allowedWrites++
                listOf(UIMessagePart.Text("written"))
            },
        )
        val provider = ScriptedProvider().apply {
            enqueueStream {
                emitToolCall("host", "workspace_write_file", """{"path":"/host/file"}""")
                emitToolCall("cross", "workspace_write_file", """{"path":"/workspace/../other/file"}""")
                emitToolCall("readonly", "workspace_write_file", """{"path":"/upload/file"}""")
                emitToolCall("shell", "android_shell", """{"command":""}""")
                emitToolCall("ask", "ask_user", "{}")
                emitToolCall("safe", "allowed_write", "{}")
                emit(StreamChunk.Finish("tool_calls"))
            }
            enqueueStream { emitText("done", "ok"); emit(StreamChunk.Finish("stop")) }
        }
        suspend fun turn(id: String, claim: ReplyClaim? = null) = engine.runTurn(session, id, claim = claim) {
            PreparedTurn(resumeTarget = ResumeTarget(providerSetting.executionSource(model), tools),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider, providerSetting, history, tools) to SimpleHooks(model)
            })
        }
        val first = turn("first")
        val ask = session.committed.value.currentMessages.last().getTools().single { it.toolCallId == "ask" }.approvalId
        assertEquals(TurnOutcome.AwaitingApproval(setOf(ask)), first)
        assertEquals(0, allowedWrites)
        assertEquals(0, writes + shellCalls + askCalls)
        val before = session.committed.value.messageNodes.last().selectedCandidate!!.calls.values
        assertTrue(before.none { it.dispatch != null })
        assertFalse(engine.resolveToolApproval(session, ask, ToolApprovalState.Approved) { error("must not run") })
        val answer = """{"choice":"yes"}"""
        assertTrue(engine.resolveToolApproval(session, ask, ToolApprovalState.Answered(answer)) {
            assertEquals(TurnOutcome.Completed, turn("after-answer", it))
        })
        val after = session.committed.value.currentMessages.last().getTools().associateBy { it.toolCallId }
        assertEquals(0, writes + shellCalls + askCalls)
        assertEquals(1, allowedWrites)
        assertEquals(answer, (after.getValue("ask").output.single() as UIMessagePart.Text).text)
        val results = session.committed.value.messageNodes.last().selectedCandidate!!.calls.values
        assertEquals(LocalResult.Outcome.FAILED, results.single { it.declaration.protocolId == "readonly" }.result?.outcome)
        assertEquals(setOf("host", "cross", "shell"), results.filter {
            it.result?.outcome == LocalResult.Outcome.DENIED
        }.map { it.declaration.protocolId }.toSet())
        val shellResult = (after.getValue("shell").output.single() as UIMessagePart.Text).text
        assertEquals("true", JsonInstant.parseToJsonElement(shellResult).jsonObject.getValue("blocked").jsonPrimitive.content)
        assertTrue(listOf("host", "cross", "readonly", "shell", "ask").all { id ->
            after.getValue(id).let { it.isExecuted && it.startedAt == null && !it.outcomeUnknown }
        })
    }

    @Test
    fun `previously approved workspace path is denied after host scope is no longer available`() = runTest {
        val session = newLoadedSession()
        val call = UIMessagePart.Tool("old", "workspace_read_file", """{"path":"/host/old.txt"}""",
            approvalState = ToolApprovalState.Approved)
        val declaration = ResponseBlock.Call("old", call.toolName, call.input, true)
        session.update { it.withTestResponse(providerSetting.executionSource(model), listOf(declaration)) }
        var executions = 0
        val layout = WorkspaceLayout("/workspace", listOf("/workspace"), unavailableRoots = listOf("/host"))
        val read = buildTool(call.toolName, isReadOnly = true) {
            executions++
            listOf(UIMessagePart.Text("must not read"))
        }.copy(approvalPolicy = { workspaceFileApproval(layout, it, requiresConfirmation = false) })
        val provider = ScriptedProvider().apply { enqueueStream { emitText("done", "ok"); emit(StreamChunk.Finish("stop")) } }
        var outcome: TurnOutcome? = null
        assertTrue(engine.resolveToolApproval(session, declaration.id.toString(), ToolApprovalState.Approved) { claim ->
            outcome = engine.runTurn(session, "revoked", claim = claim) {
            PreparedTurn(resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(read)),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider, providerSetting, history, listOf(read)) to SimpleHooks(model)
            })
            }
        })
        assertEquals(TurnOutcome.Completed, outcome)
        val blocked = session.committed.value.currentMessages.last().getTools().single()
        assertEquals(0, executions)
        assertEquals(ToolApprovalState.Approved, blocked.approvalState)
        assertEquals(LocalResult.Outcome.DENIED, session.committed.value.messageNodes.last().selectedCandidate!!.calls.values.single().result?.outcome)
        assertTrue(blocked.isExecuted)
        assertFalse(blocked.isPending)
        assertNull(blocked.startedAt)
    }

    @Test fun `low input cannot dispatch a tool continuation over the strict limit`() = runTest {
        val route = model.copy(contextLength = 1_000_000, contextLengthExplicit = true)
        val channel = providerSetting.copy(models = listOf(route), useResponseApi = true)
        val assistant = Assistant(chatModelId = route.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id, providers = listOf(channel))
        for (limit in listOf(250_000, 300_000)) {
            val policy = ConversationContextPolicy(enabled = false, strictInputTokens = limit)
            val initial = Conversation(assistantId = assistant.id, contextState = ConversationContext(policy = policy),
                messageNodes = listOf(opening(UIMessage.user("文".repeat(246_000))))).bindConfig(settings)
            val store = FakeConversationStore(initial)
            val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
            session.initialize(load = { initial })
            val provider = ScriptedProvider()
            provider.enqueueStream {
                emitToolCall("local", "inspect", "{}")
                emit(StreamChunk.Usage(TokenUsage(4000, 99, cachedTokens = 3900)))
                emit(StreamChunk.Finish("tool_calls"))
            }
            provider.enqueueStream {
                emitText("done", "ok")
                emit(StreamChunk.Usage(TokenUsage(254_000, 5)))
                emit(StreamChunk.Finish("stop"))
            }
            val tools = listOf(buildTool("inspect", isReadOnly = true) { listOf(UIMessagePart.Text("新".repeat(8000))) })
            val outcome = engine.runTurn(session, "low") { localTurn(session, it, settings, provider, tools) }
            val samples = session.mainInputs.samples
            assertEquals(4000, samples.first().reported)
            assertNull(samples.first().measured)
            assertNull(samples.first().cacheRead)
            if (limit == 250_000) {
                assertTrue(outcome is TurnOutcome.Failed)
                assertEquals(1, provider.calls)
            } else {
                assertEquals(TurnOutcome.Completed, outcome)
                assertEquals(2, provider.calls)
                assertTrue(samples.last().estimated in 254_000..260_000)
                assertEquals(254_000, samples.last().measured)
                assertEquals(258_000, store.persisted!!.currentMessages.last().usage?.promptTokens)
            }
        }
    }

    @Test
    fun `aggregate server search usage cannot interrupt the next tool step or change accounting`() = runTest {
        val route = model.copy(contextLength = 1_000_000, contextLengthExplicit = true,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val channel = providerSetting.copy(models = listOf(route), useResponseApi = true)
        val assistant = Assistant(chatModelId = route.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id, providers = listOf(channel))
        val initial = Conversation(assistantId = assistant.id,
            messageNodes = listOf(opening(UIMessage.user("文".repeat(50_000)))),
            contextState = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 100_000))).bindConfig(settings)
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })
        val provider = ScriptedProvider()
        provider.enqueueStream {
            repeat(4) { i ->
                emit(StreamChunk.ServerToolStart("web-$i", "web_search"))
                emit(StreamChunk.ServerToolEnd("web-$i", status = ServerToolStatus.COMPLETED))
            }
            emitToolCall("local", "inspect", "{}")
            emit(StreamChunk.Usage(TokenUsage(1_050_000, 99, cachedTokens = 1_000_000)))
            emit(StreamChunk.Finish("tool_calls"))
        }
        provider.enqueueStream {
            emitText("done", "ok")
            emit(StreamChunk.Usage(TokenUsage(52_000, 5)))
            emit(StreamChunk.Finish("stop"))
        }
        var ran = 0
        val tools = listOf(buildTool("inspect", isReadOnly = true) {
            ran++
            listOf(UIMessagePart.Text("result"), UIMessagePart.Image("data:image/png;base64,AQID"))
        })
        val requests = mutableListOf<StepRequest>()
        val outcome = engine.compareWire(session, "outlier", originals = false) { chat ->
            val turn = ChatTurnContext(settings.retryPolicy(), chat, null,
                LocalTurnScope(settings.localResources(chat), chat), { true }, tools, meter = AppRequestMeter)
            val maintenance = SessionContext(session.contextPort(), turn, { _, _, _, _ -> error("unexpected handoff") }, "compressing")
            PreparedTurn(resumeTarget = ResumeTarget(channel.executionSource(route), tools),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider, channel, history, tools) to object : AgentHooks {
                    override suspend fun prepareStep(messages: List<UIMessage>) = maintenance.prepare(messages, null) { projection ->
                        StepRequest(projection.render(), TextGenerationParams(route, tools = tools)).measure(channel, trackPrefix = true, meter = me.rerere.rikkahub.data.ai.AppRequestMeter)
                    }.also { requests += it }
                }
            }, onDurableStep = maintenance::onDurableStep)
        }
        assertEquals(TurnOutcome.Completed, outcome)
        assertEquals(1, ran)
        assertEquals(2, requests.size)
        assertTrue(checkNotNull(requests.last().estimatedInput) in 50_000..60_000)
        assertTrue(requests.last().messages.last().getTools().single().isExecuted)
        val saved = checkNotNull(store.persisted)
        assertTrue(saved.contextState.records.isEmpty())
        assertFalse(requests.first().newInputMedia)
        assertTrue(requests.last().newInputMedia && saved.currentMessages.last().newInputMedia)
        assertEquals(1_102_000, saved.currentMessages.last().usage?.promptTokens)
        assertEquals(52_000, session.inputObservation?.reported)
        assertEquals(listOf(null, 52_000), session.mainInputs.samples.map { it.measured })
        assertEquals(1, session.mainInputs.feedback!!.measured)
        assertEquals(2, session.mainInputs.feedback!!.steps)
    }

    @Test
    fun `preserves reasoning signatures, server tools, annotations, images, notices, tool batches, and non-duplicated UsageRecorder accounting`() = runTest {
        val initial = Conversation.ofId(Uuid.random(), messages = listOf(opening(UIMessage.user("research"))))
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, store, {})
        session.initialize(load = { initial })

        val recordedUsages = mutableListOf<UsageRecordEntity>()
        val usageDao = recordingDao(recordedUsages)
        val usageRecorder = usageStorage(usageDao, backgroundScope)

        val step1ReasoningMeta = buildJsonObject {
            put("signature", "sig-step-1")
            put("encrypted_content", "enc-payload-1")
            put("origin", "anthropic")
        }
        val step2ReasoningMeta = buildJsonObject {
            put("signature", "sig-step-2")
            put("origin", "anthropic")
        }
        val serverToolMeta = buildJsonObject { put("provider_search_id", "srv-meta-1") }
        val citation = UIMessageAnnotation.UrlCitation(title = "Spec", url = "https://example.com/spec")
        val notice = UIMessagePart.Notice(title = "Shell", text = "background job finished")

        val rawProvider = ScriptedProvider()
        rawProvider.enqueueStream {
            emit(StreamChunk.ReasoningStart("r1", metadata = step1ReasoningMeta))
            emit(StreamChunk.ReasoningDelta("r1", "thinking first", metadata = step1ReasoningMeta))
            emit(StreamChunk.ReasoningEnd("r1", metadata = step1ReasoningMeta))
            emit(StreamChunk.ServerToolStart("srv-1", "web_search", input = buildJsonObject { put("q", "acp") }, metadata = serverToolMeta))
            emit(
                StreamChunk.ServerToolEnd(
                    id = "srv-1",
                    input = buildJsonObject { put("q", "acp") },
                    output = buildJsonObject { put("hits", 3) },
                    status = ServerToolStatus.COMPLETED,
                    metadata = serverToolMeta,
                )
            )
            emitToolCall("c1", "fetch_chart", """{"id":1}""")
            emitToolCall("c2", "read_note", """{"id":2}""")
            emit(StreamChunk.Usage(TokenUsage(promptTokens = 120, completionTokens = 45, cachedTokens = 30)))
            emit(StreamChunk.Finish("tool_calls"))
        }
        rawProvider.enqueueStream {
            emit(StreamChunk.ReasoningStart("r2", metadata = step2ReasoningMeta))
            emit(StreamChunk.ReasoningDelta("r2", "thinking second", metadata = step2ReasoningMeta))
            emit(StreamChunk.ReasoningEnd("r2", metadata = step2ReasoningMeta))
            emitText("t2", "Here is the report.")
            emit(StreamChunk.ImageSnapshot("img-1", "data:image/png;base64,AAAA"))
            emit(StreamChunk.ImageEnd("img-1"))
            emit(StreamChunk.Annotations(listOf(citation)))
            emit(StreamChunk.Usage(TokenUsage(promptTokens = 200, completionTokens = 60, cachedTokens = 100)))
            emit(StreamChunk.Finish("stop"))
        }

        val tools = listOf(
            buildTool("fetch_chart", isReadOnly = true) {
                listOf(UIMessagePart.Text("chart-ready"), UIMessagePart.Image("file:///tmp/chart.png"))
            },
            buildTool("read_note", isReadOnly = true) {
                listOf(UIMessagePart.Text("note-body"))
            },
        )
        var noticePending = true
        val wrappedProvider = usageRecorder.wrap(
            rawProvider,
            UsageTag(UsageSource.CHAT, assistantId = initial.assistantId, conversationId = initial.id),
        )

        val outcome = engine.compareWire(session, turnId = "t-fidelity", originals = false) {
            PreparedTurn(
                resumeTarget = ResumeTarget(providerSetting.executionSource(model), tools),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                    val hooks = object : AgentHooks by SimpleHooks(model) {
                        override suspend fun pendingParts(): List<UIMessagePart> =
                            if (noticePending && rawProvider.calls == 1) {
                                noticePending = false
                                listOf(notice)
                            } else {
                                emptyList()
                            }
                    }
                    AgentRequest(wrappedProvider, providerSetting, history, tools) to hooks
                }
            )
        }
        runCurrent()

        assertEquals(TurnOutcome.Completed, outcome)
        val saved = checkNotNull(store.persisted).currentMessages.last()
        val segment = saved.executionSegments.single()
        assertEquals(0, segment.start)
        assertEquals(saved.parts.size, segment.endExclusive)
        assertEquals(providerSetting.id, segment.source.providerId)
        assertEquals("openai_chat_completions", segment.source.protocol)
        assertEquals(model.id, saved.lastRequestSource?.modelId)
        saved.parts.forEachIndexed { index, part ->
            assertEquals(if (part is UIMessagePart.Notice) null else segment.source, saved.executionSourceAt(index))
        }
        val split = listOf(saved).expandNotices()
        assertNull(split.first().lastRequestSource)
        assertEquals(5, split.last().executionSegmentAt(0)?.originalIndex(0))
        assertEquals(segment.source, split.last().lastRequestSource)
        // Includes the synchronous tool barriers and the intervening notice-only checkpoint.
        for ((_, committed) in store.writes) {
            val reply = committed.currentMessages.last()
            assertEquals(segment.source, reply.executionSegments.single().source)
            assertEquals(if (reply.stepCount == 1) 4 else saved.parts.size, reply.executionSegments.single().endExclusive)
        }
        val reasonings = saved.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(2, reasonings.size)
        assertEquals("sig-step-1", reasonings[0].metadata?.get("signature")?.toString()?.trim('"'))
        assertEquals("enc-payload-1", reasonings[0].metadata?.get("encrypted_content")?.toString()?.trim('"'))
        assertEquals("anthropic", reasonings[0].metadata?.get("origin")?.toString()?.trim('"'))
        assertEquals("sig-step-2", reasonings[1].metadata?.get("signature")?.toString()?.trim('"'))

        val serverTool = saved.parts.filterIsInstance<UIMessagePart.ServerTool>().single()
        assertEquals("srv-1", serverTool.toolCallId)
        assertEquals(ServerToolStatus.COMPLETED, serverTool.status)
        assertEquals(serverToolMeta, serverTool.metadata)

        val savedNotices = saved.parts.filterIsInstance<UIMessagePart.Notice>()
        assertEquals(listOf(notice), savedNotices)

        val savedTools = saved.getTools()
        assertEquals(listOf("c1", "c2"), savedTools.map { it.toolCallId })
        assertTrue(savedTools[0].output.any { it is UIMessagePart.Image && it.url == "file:///tmp/chart.png" })

        val topImages = saved.parts.filterIsInstance<UIMessagePart.Image>()
        assertEquals(1, topImages.size)
        assertEquals(listOf(citation.copy(scope = CitationScope(saved.outputStart, saved.parts.size))), saved.annotations)

        assertEquals(320, saved.usage?.promptTokens)
        assertEquals(105, saved.usage?.completionTokens)
        assertEquals(200, saved.lastUsage?.promptTokens)
        assertEquals(60, saved.lastUsage?.completionTokens)

        // UsageRecorder must record each provider call exactly once (never double-counted).
        assertEquals(2, recordedUsages.size)
        assertEquals(listOf(120, 200), recordedUsages.map { it.promptTokens })
        assertEquals(listOf(45, 60), recordedUsages.map { it.completionTokens })
        assertEquals(listOf(30, 100), recordedUsages.map { it.cachedTokens })
    }

    @Test
    fun `committed sources survive an interrupted draft node reload and edit without a model catalogue`() = runTest {
        val prior = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Reasoning("legacy")))
        val imported = me.rerere.rikkahub.data.model.ImportedMaterial(
            prior.id, prior.role, prior.userOrigin, prior.parts, prior.createdAt, prior.finishedAt,
            prior.stopReason, emptyList(), null, null, null, null, emptyList(),
        )
        val priorNode = MessageNode(candidates = listOf(HistoryCandidate(prior.id, null, listOf(imported))))
        val older = priorNode.currentMessage
        val first = model.copy(displayName = "First")
        val assistant = Assistant(chatModelId = first.id)
        val initial = Conversation(assistantId = assistant.id,
            messageNodes = listOf(priorNode, opening(UIMessage.user("research"))))
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })
        val a = ProviderSetting.Google(name = "Channel A", useInteractionsApi = true, gatewayCompatibility = true,
            baseUrl = "https://hidden.example", apiKey = "not-a-real-key")
        val provider = ScriptedProvider().apply {
            enqueueStream {
                emitToolCall("id", "write", "{}")
                emitText("text", "A")
                emit(StreamChunk.Usage(TokenUsage(12, 4)))
                emit(StreamChunk.Finish("tool_calls"))
            }
            enqueueStream {
                emitText("text", "draft")
                emit(StreamChunk.Usage(TokenUsage(999, 9)))
                throw IOException("offline")
            }
        }
        var writes = 0
        val write = buildTool("write", isReadOnly = false) {
            writes++
            listOf(UIMessagePart.Text("write-receipt"))
        }
        val stopped = engine.runTurn(session, "A") {
            PreparedTurn(resumeTarget = ResumeTarget(a.executionSource(first), listOf(write)),
                backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider, a, history, listOf(write)) to SimpleHooks(first)
            })
        }
        assertTrue(stopped is TurnOutcome.Failed)
        val interrupted = store.persisted!!.currentMessages.last()
        // v2 never promotes the second attempt's unconfirmed partial to an accepted block.
        assertEquals("A", (interrupted.parts.last() as UIMessagePart.Text).text)
        assertFalse("draft" in interrupted.toText())
        assertNull(interrupted.executionSourceAt(2))
        assertEquals(2, interrupted.executionSegments.single().endExclusive)
        assertEquals(12, interrupted.lastUsage?.promptTokens)
        val node = store.persisted!!.messageNodes.last()
        val second = Model(modelId = "second", displayName = "Second", abilities = listOf(ModelAbility.TOOL))
        val b = ProviderSetting.Claude(name = "Channel B", models = listOf(second))
        val settings = Settings(assistants = listOf(assistant), providers = listOf(b)) // A was deleted.
        val next = ScriptedProvider()
        session.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(modelId = second.id)) }
        assertEquals(node, session.committed.value.messageNodes.last())
        assertEquals(0, next.calls)
        next.enqueueStream { throw IOException("first packet failed") }
        val failed = engine.runTurn(session, "B-fail", breakpoint = interrupted) { chat ->
            localTurn(session, chat, settings, next, listOf(write))
        }
        assertEquals(interrupted.id, (failed as TurnOutcome.Failed).resumeMessageId)
        assertEquals(failed.error.stackTraceToString(), "first packet failed", failed.error.message)
        val prefix = store.persisted!!.currentMessages.last()
        assertEquals(interrupted.parts.take(2), prefix.parts)
        assertEquals(interrupted.executionSegments, prefix.executionSegments)
        assertEquals(interrupted.usage, prefix.usage)
        val attempts = store.persisted!!.messageNodes.last().selectedCandidate!!.originals
        assertEquals(listOf(a.id, b.id), attempts.filterIsInstance<me.rerere.rikkahub.data.model.ExecutionStart>().map { it.source.providerId })
        assertEquals(List(2) { AssistantStopReason.ERROR }, attempts.filterIsInstance<ExecutionEnd>().map { it.reason })
        session.update { it.copy(contextState = it.contextState.copy(excludedMessages = setOf(prefix.id))) }
        val excluded = engine.runTurn(session, "excluded", breakpoint = prefix) { chat ->
            localTurn(session, chat, settings, next, listOf(write))
        }
        assertTrue("重新纳入上下文" in (excluded as TurnOutcome.Failed).error.message.orEmpty())
        assertNull(excluded.resumeMessageId)
        assertEquals(prefix, session.committed.value.currentMessages.last())
        assertEquals(setOf(prefix.id), session.committed.value.contextState.excludedMessages)
        assertEquals(1, next.calls)
        session.update { it.copy(contextState = it.contextState.copy(excludedMessages = setOf(older.id))) }
        next.enqueueStream {
            emitText("text", "B")
            emit(StreamChunk.Usage(TokenUsage(21, 3)))
            emit(StreamChunk.Finish("stop"))
        }
        val completed = engine.runTurn(session, "B", breakpoint = prefix) { chat ->
            localTurn(session, chat, settings, next, listOf(write))
        }
        assertEquals(TurnOutcome.Completed, completed)
        assertEquals(1, writes)
        assertEquals(2, provider.calls)
        assertEquals(2, next.calls)
        for (request in next.inputs) {
            val assistantInput = request.last { it.role == MessageRole.ASSISTANT }
            assertEquals("write-receipt", (assistantInput.getTools().single().output.single() as UIMessagePart.Text).text)
            assertFalse("draft" in assistantInput.toText())
        }
        assertFalse(next.inputs.last().any { it.id == older.id })
        assertEquals(node.id, store.persisted!!.messageNodes.last().id)
        assertEquals(1, store.persisted!!.messageNodes.last().messages.size)
        assertEquals(3, store.persisted!!.messageNodes.size)
        val wire = JsonInstant.encodeToString(store.persisted!!)
        assertFalse(wire.contains("hidden.example"))
        assertFalse(wire.contains("not-a-real-key"))
        val reopened = JsonInstant.decodeFromString<Conversation>(wire)
        assertEquals(attempts, reopened.messageNodes.last().selectedCandidate!!.originals.take(attempts.size))
        val reply = reopened.currentMessages.last()
        assertEquals(older, reopened.currentMessages.first())
        assertEquals(prefix.id, reply.id)
        assertEquals(prefix.resumePoints, reply.resumePoints)
        assertEquals(listOf("A", "B"), reply.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(listOf(0, 2), reply.executionSegments.map { it.start })
        assertEquals(listOf(2, 3), reply.executionSegments.map { it.endExclusive })
        assertEquals(listOf(a.id, b.id), reply.executionSegments.map { it.source.providerId })
        assertEquals(listOf("First", "Second"), reply.executionSegments.map { it.source.model.displayName })
        assertEquals("google_generate_content", reply.executionSourceAt(0)?.protocol)
        assertEquals("Channel A", reply.executionSourceAt(1)?.providerName)
        assertEquals("claude_messages", reply.executionSourceAt(2)?.protocol)
        assertEquals("Second", reply.snapshotModel()?.displayName)
        assertEquals(33, reply.usage?.promptTokens)
        assertEquals(21, reply.lastUsage?.promptTokens)
        assertEquals(b.id, reply.lastRequestSource?.providerId)
        val fork = checkNotNull(reopened.fork(reply.id, emptySet()) { it })
        assertEquals(reply, fork.currentMessages.last())
        val branch = fork.editMessage(reply.id, listOf(UIMessagePart.Text("edit"), reply.parts[0], reply.parts[2]))
        val edited = branch.currentMessages.last()
        // A v2 authored quotation points back to its source. It is not a new execution.
        val revised = branch.messageNodes.last()
        assertEquals(reply.id, revised.selectedCandidate!!.authored?.revised)
        assertTrue(edited.executionSegments.isEmpty())
        assertTrue(edited.getTools().single().retired)
        assertNull(edited.getTools().single().interactionId)
        val original = revised.messages.first()
        assertEquals(reply, original)
        assertEquals(a.id, original.executionSourceAt(1)?.providerId)
        assertEquals(b.id, original.executionSourceAt(2)?.providerId)
    }

    @Test
    fun `ordinary approval cannot implicitly switch models and the original target can still resume`() = runTest {
        val session = newLoadedSession()
        val provider = ScriptedProvider().apply {
            enqueueStream { emitToolCall("write", "write", "{}"); emit(StreamChunk.Finish("tool_calls")) }
            enqueueStream { emitText("done", "saved"); emit(StreamChunk.Finish("stop")) }
        }
        var writes = 0
        val tools = listOf(buildTool("write", isReadOnly = false, needsApproval = true) {
            writes++
            listOf(UIMessagePart.Text("receipt"))
        })
        fun prepared(target: Model) = PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
            AgentRequest(provider, providerSetting, history, tools) to SimpleHooks(target)
        }, resumeTarget = ResumeTarget(providerSetting.executionSource(target), tools))
        assertTrue(engine.runTurn(session, "A") { prepared(model) } is TurnOutcome.AwaitingApproval)
        val card = session.committed.value.currentMessages.last().getTools().single().approvalId
        assertTrue(engine.resolveToolApproval(session, card, ToolApprovalState.Approved) {
            val blocked = engine.runTurn(session, "approval", claim = it) { prepared(model.copy(id = Uuid.random())) }
            assertTrue(blocked is TurnOutcome.Failed)
        })
        assertEquals(0, writes)
        assertEquals(1, provider.calls)
        val tail = session.committed.value.currentMessages.last()
        assertEquals(TurnOutcome.Completed, engine.runTurn(session, "resume-A", breakpoint = tail) { prepared(model) })
        assertEquals(1, writes)
        val segments = session.committed.value.currentMessages.last().executionSegments
        assertEquals(2, segments.size)
        assertTrue(segments.all { it.source.modelId == model.id })
    }

    @Test
    fun `handover closes the old batch before dispatch and a reused provider id requires a new decision`() = runTest {
        // Both targets expose exactly the same tools, even the same (null) scope. A stale
        // approval would execute here if we relied on a changed permission digest alone.
        val other = model.copy(id = Uuid.random())
        val assistant = Assistant(chatModelId = model.id)
        val settings = Settings(assistants = listOf(assistant), providers = listOf(
            providerSetting.copy(models = listOf(model, other)),
        ))
        val input = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("publish after review")))
        val initial = Conversation(assistantId = assistant.id,
            messageNodes = listOf(MessageNode(candidates = listOf(HistoryCandidate.input(input))))).bindConfig(settings)
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })
        val executed = mutableListOf<String>()
        val tools = listOf(buildAskUserTool(), buildTool("publish", isReadOnly = false, needsApproval = true) { input ->
            assertTrue(store.persisted!!.currentMessages.last().getTools().last().outcomeUnknown)
            executed += input.jsonObject.getValue("item").jsonPrimitive.content
            listOf(UIMessagePart.Text("published"))
        })
        val a = ScriptedProvider().apply {
            enqueueStream {
                emitToolCall("pending", "publish", """{"item":"alternative"}""")
                emit(StreamChunk.Finish("tool_calls"))
            }
            enqueueStream {
                emitToolCall("approved", "publish", """{"item":"old"}""")
                emitToolCall("question", "ask_user", "{}")
                emitToolCall("sibling", "publish", """{"item":"stale"}""")
                emit(StreamChunk.Finish("tool_calls"))
            }
        }
        val b = ScriptedProvider().apply {
            enqueueStream {
                emitToolCall("pending", "publish", """{"item":"fresh"}""")
                emit(StreamChunk.Finish("tool_calls"))
            }
            enqueueStream { emitText("done", "done"); emit(StreamChunk.Finish("stop")) }
        }
        // The colliding card lives only on the abandoned candidate, outside B's input history.
        val first = engine.runTurn(session, "alternative") { localTurn(session, it, settings, a, tools) }
        val hiddenCard = (first as TurnOutcome.AwaitingApproval).approvalIds.single()
        val node = store.persisted!!.messageNodes.last()
        val waiting = engine.runTurn(session, "A", regenerateNodeId = node.id) { localTurn(session, it, settings, a, tools) }
        assertTrue(waiting is TurnOutcome.AwaitingApproval)
        val (oldApproval, question, oldPending) = session.committed.value.currentMessages.last().getTools().map { it.approvalId }
        assertTrue(engine.resolveToolApproval(session, oldApproval, ToolApprovalState.Approved) { error("pending sibling") })
        assertTrue(engine.resolveToolApproval(session, question, ToolApprovalState.Answered("only fresh")) { error("pending sibling") })
        val original = store.persisted!!.currentMessages.last()
        val priorCalls = store.persisted!!.messageNodes.last().selectedCandidate!!.calls
        session.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(modelId = other.id)) }
        assertEquals(original, session.committed.value.currentMessages.last())
        assertTrue(engine.runTurn(session, "setup", breakpoint = original) { throw IOException("unavailable") } is TurnOutcome.Failed)
        assertEquals(original, session.committed.value.currentMessages.last())

        val result = CompletableDeferred<TurnOutcome>()
        assertTrue(session.startBreakpointJob(original.id, settings::selectedSource) { stopped ->
            launch(start = CoroutineStart.LAZY) {
                result.complete(engine.runTurn(session, "B", breakpoint = stopped) { localTurn(session, it, settings, b, tools) })
            }
        })
        val pending = result.await() as TurnOutcome.AwaitingApproval
        assertTrue(executed.isEmpty())
        val firstInput = b.inputs.single().last()
        assertTrue(firstInput.getTools().isEmpty())
        assertTrue("User answer: only fresh" in firstInput.toText())
        assertTrue("NOT_EXECUTED" in firstInput.toText())
        val saved = checkNotNull(store.persisted)
        val reopened = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(saved))
        val fresh = reopened.pendingToolCalls.single()
        assertEquals("pending", fresh.toolCallId)
        assertEquals(setOf(fresh.approvalId), pending.approvalIds)
        assertTrue(fresh.isPending && fresh.approvalId != "pending")
        // A retired declaration is not a pending card. Preserve decisions and the absence of a decision.
        val calls = reopened.messageNodes.last().selectedCandidate!!.calls
        assertEquals(priorCalls.mapValues { it.value.copy(retired = true) }, calls - Uuid.parse(fresh.approvalId))
        assertTrue(reopened.currentMessages.last().getTools().all { it.retired })
        assertEquals(node.currentMessage, reopened.messageNodes.last().messages.first())
        suspend fun approve(id: String) = engine.resolveToolApproval(session, id, ToolApprovalState.Approved) { claim ->
            assertEquals(TurnOutcome.Completed, engine.runTurn(session, "B-approved", claim = claim) { chat ->
                localTurn(session, chat, settings, b, tools)
            })
        }
        assertFalse(approve(oldPending))
        assertFalse(approve(hiddenCard))
        assertFalse(approve(fresh.toolCallId))
        assertTrue(executed.isEmpty())
        assertTrue(approve(fresh.approvalId))
        assertEquals(listOf("fresh"), executed)
        assertEquals(2, a.calls)
        assertEquals("pending", b.inputs.last().last().getTools().single().toolCallId)
        // One adopted response from A, then B's declaration and B's post-approval answer.
        assertEquals(listOf(model.id, other.id, other.id), store.persisted!!.currentMessages.last().executionSegments.map { it.source.modelId })
    }

    @Test
    fun `accurately distinguishes StepLimitReached, Truncated, Paused, Cancelled, and Failed terminal outcomes`() = runTest {
        val readTool = buildTool("ping", isReadOnly = true) { listOf(UIMessagePart.Text("pong")) }

        // 1. StepLimitReached -> pauses inbox, does not fire onCompleted.
        run {
            val session = newLoadedSession()
            val provider = ScriptedProvider().apply {
                enqueueStream { emitToolCall("c1", "ping", "{}"); emit(StreamChunk.Finish("tool_calls")) }
            }
            var completed = 0
            val outcome = engine.runTurn(session, "t-limit") {
                PreparedTurn(
                    resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(readTool)),
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                        AgentRequest(provider, providerSetting, history, listOf(readTool), maxSteps = 1) to SimpleHooks(model)
                    },
                    onCompleted = { completed++ },
                )
            }
            assertEquals(TurnOutcome.StepLimitReached, outcome)
            assertEquals(0, completed)
            assertTrue(session.inbox.state.value.paused)
            assertEquals(AssistantStopReason.STEP_LIMIT, session.committed.value.currentMessages.last().stopReason)
        }

        // 2. Truncated -> pauses inbox, tool is not executed, does not fire onCompleted.
        run {
            var calls = 0
            val writeTool = buildTool("write", isReadOnly = false) { calls++; listOf(UIMessagePart.Text("ok")) }
            val session = newLoadedSession()
            val provider = ScriptedProvider().apply {
                enqueueStream { emitToolCall("c1", "write", "{}"); emit(StreamChunk.Finish("max_tokens")) }
            }
            var completed = 0
            val outcome = engine.runTurn(session, "t-trunc") {
                PreparedTurn(
                    resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(writeTool)),
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                        AgentRequest(provider, providerSetting, history, listOf(writeTool)) to SimpleHooks(model)
                    },
                    onCompleted = { completed++ },
                )
            }
            assertEquals(TurnOutcome.Truncated, outcome)
            assertEquals(0, calls)
            assertEquals(0, completed)
            assertTrue(session.inbox.state.value.paused)
            assertEquals(AssistantStopReason.TRUNCATED, session.committed.value.currentMessages.last().stopReason)
        }

        // 3. Paused -> keeps inbox unpaused, stopReason RUNNING, does not fire onCompleted.
        run {
            val session = newLoadedSession()
            val provider = ScriptedProvider().apply {
                enqueueStream { emitToolCall("c1", "ping", "{}"); emit(StreamChunk.Finish("tool_calls")) }
            }
            var completed = 0
            val outcome = engine.runTurn(session, "t-pause") {
                PreparedTurn(
                    resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(readTool)),
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                        val hooks = object : AgentHooks by SimpleHooks(model) {
                            override suspend fun shouldPause(message: UIMessage): Boolean = true
                        }
                        AgentRequest(provider, providerSetting, history, listOf(readTool)) to hooks
                    },
                    onCompleted = { completed++ },
                )
            }
            assertEquals(TurnOutcome.Paused, outcome)
            assertEquals(0, completed)
            assertFalse(session.inbox.state.value.paused)
            assertEquals(AssistantStopReason.RUNNING, session.committed.value.currentMessages.last().stopReason)
        }

        // 4. Cancelled -> salvages visible text, reports Cancelled outcome, and rethrows CancellationException.
        run {
            val session = newLoadedSession()
            val chunkVisible = CompletableDeferred<Unit>()
            val provider = ScriptedProvider().apply {
                enqueueStream {
                    emitText("t1", "salvaged partial")
                    chunkVisible.complete(Unit)
                    awaitCancellation()
                }
            }
            val outcomes = mutableListOf<TurnOutcome>()
            var caughtCancellation = false
            val job = launch {
                try {
                    engine.runTurn(
                        session = session,
                        turnId = "t-cancel",
                        callbacks = object : TurnCallbacks {
                            override fun onOutcome(turnId: String, outcome: TurnOutcome, generatedReplyId: Uuid?) {
                                outcomes += outcome
                            }
                        },
                    ) {
                        PreparedTurn(
                            resumeTarget = ResumeTarget(providerSetting.executionSource(model), emptyList()),
                            backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                                AgentRequest(provider, providerSetting, history) to SimpleHooks(model)
                            }
                        )
                    }
                } catch (e: CancellationException) {
                    caughtCancellation = true
                    throw e
                }
            }
            chunkVisible.await()
            job.cancelAndJoin()
            assertTrue(caughtCancellation)
            assertTrue(outcomes.single() is TurnOutcome.Cancelled)
            val saved = session.committed.value.currentMessages.last()
            assertEquals(AssistantStopReason.CANCELLED, saved.stopReason)
            assertEquals("salvaged partial", saved.toText())
        }

        // 5. Failed after a completed tool checkpoint -> pauses inbox and returns resumable Failed outcome.
        run {
            val session = newLoadedSession()
            val provider = ScriptedProvider().apply {
                enqueueStream { emitToolCall("c1", "ping", "{}"); emit(StreamChunk.Finish("tool_calls")) }
                enqueueStream { throw IOException("network down") }
            }
            val outcome = engine.runTurn(session, "t-failed") {
                PreparedTurn(
                    resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(readTool)),
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                        AgentRequest(provider, providerSetting, history, listOf(readTool)) to SimpleHooks(model)
                    }
                )
            }
            assertTrue(outcome is TurnOutcome.Failed)
            val failed = outcome as TurnOutcome.Failed
            assertTrue(session.inbox.state.value.paused)
            val saved = session.committed.value.currentMessages.last()
            assertEquals(AssistantStopReason.ERROR, saved.stopReason)
            assertEquals(saved.id, failed.resumeMessageId)
        }
    }

    @Test
    fun `actual ACP mirrors on the local provider path never call a matching tool or policy`() = runBlocking {
        var lookups = 0
        var executions = 0
        val local = buildTool("ACP · Count items", isReadOnly = false) {
            executions++
            listOf(UIMessagePart.Text("unexpected"))
        }.copy(needsApproval = { lookups++; false })
        val pipe = AgentPipe("A4-updates")
        val snapshots = mutableListOf<UIMessage>()
        AcpSessionTransport.connect({ pipe }) {
            val connection = AcpConnection(it)
            connection.initialize()
            connection.session("/fixture", null).run(listOf(UIMessage.user("Count")), object : TurnEventSink {
                override suspend fun onEvent(event: TurnEvent) {
                    snapshots += when (event) {
                        is TurnEvent.PreviewUpdated -> event.message
                        is TurnEvent.Finished -> event.message
                        else -> error("Unexpected local activity: $event")
                    }
                }
            })
        }
        pipe.verify()
        assertEquals(7, snapshots.size)
        for (mirror in snapshots) {
            assertEquals(local.name, mirror.getTools().single().toolName)
            val provider = ScriptedProvider().apply {
                enqueueStream { emitText("m", "done"); emit(StreamChunk.Finish("stop")) }
            }
            val adapter = LocalModelBackendAdapter(EmptyCoroutineContext) { messages ->
                AgentRequest(provider = provider, providerSetting = providerSetting, messages = messages,
                    tools = listOf(local)) to SimpleHooks(model)
            }
            adapter.run(listOf(UIMessage.user("test"), mirror), object : TurnEventSink {
                override suspend fun onEvent(event: TurnEvent) = Unit
            })
            assertEquals(1, provider.calls)
            assertEquals(0, lookups)
            assertEquals(0, executions)
        }
    }

    @Test
    fun `selected channel drives send stop handover reload and approval on the same reply`() = runTest {
        val a = model.copy(modelId = "a-wire", displayName = "Twin")
        val b = model.copy(id = Uuid.random(), modelId = "b-wire", displayName = "Twin")
        val first = providerSetting.copy(name = "East", baseUrl = "https://a.invalid/v1", apiKey = "key-a", models = listOf(a))
        val second = ProviderSetting.Claude(name = "West", baseUrl = "https://b.invalid/v1", apiKey = "key-b", models = listOf(b))
        val assistant = Assistant(chatModelId = b.id, streamOutput = false)
        val creation = Settings(assistants = listOf(assistant), chatModelId = b.id, providers = listOf(first, second),
            networkSetting = NetworkSetting(enableAutoRetry = false))
        val initial = creation.newConversation(Uuid.random(), assistant.id, null)
        val settings = creation.copy(assistants = emptyList())
        val store = FakeConversationStore(initial)
        suspend fun open() = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, store, {}).also {
            it.initialize(load = { store.persisted })
        }
        var session = open()
        val urls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        fun call(name: String, id: String, tokens: Int) = """{"choices":[{"message":{"role":"assistant","reasoning_content":"private-a","tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":"{}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":$tokens,"completion_tokens":2}}"""
        fun claude(name: String, id: String, tokens: Int) = """{"content":[{"type":"tool_use","id":"$id","name":"$name","input":{}}],"stop_reason":"tool_use","usage":{"input_tokens":$tokens,"output_tokens":2}}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            urls += request.url.toString()
            bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val response = when (urls.size) {
                1 -> call("inspect", "read", 10)
                2 -> call("write", "once", 20)
                3 -> call("sync", "uncertain", 30)
                4 -> claude("verify", "check", 40)
                5 -> claude("publish", "shared", 50)
                6 -> call("publish", "shared", 60)
                7 -> """{"choices":[{"message":{"role":"assistant","content":"all done"},"finish_reason":"stop"}],"usage":{"prompt_tokens":70,"completion_tokens":2}}"""
                else -> error("unexpected request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("no account") }
        val ledger = mutableListOf<UsageRecordEntity>()
        val recorder = usageStorage(recordingDao(ledger), backgroundScope)
        val runs = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val tools = listOf("inspect", "write", "sync", "verify", "publish").map { name ->
            buildTool(name, isReadOnly = name == "inspect" || name == "verify", needsApproval = name == "publish") {
                runs += name
                if (name == "sync") {
                    started.complete(Unit)
                    awaitCancellation()
                }
                listOf(UIMessagePart.Text("receipt-$name"))
            }
        }
        suspend fun select(model: Model) {
            val before = urls.size
            val command = ConversationAction.Configure(modelId = model.id)
            assertTrue(session.updateConfiguration(transform = { it.choose(SettingsCatalog(settings), command) }, persist = { store.persisted = it }))
            assertEquals(before, urls.size)
        }
        suspend fun turn(token: String, stopped: UIMessage? = null, claim: ReplyClaim? = null) = engine.runTurn(session, token, breakpoint = stopped, claim = claim) { chat ->
            httpTurn(session, chat, settings, manager, recorder, tools)
        }
        suspend fun resume(token: String): String {
            val chat = session.committed.value
            val action = ConversationAction.Continue(chat.currentMessages.last().id)
            assertFalse(action.blocked(chat, false, settings.selectedSource(chat)))
            val result = CompletableDeferred<TurnOutcome>()
            assertTrue(session.startBreakpointJob(action.messageId, settings::selectedSource) { stopped ->
                launch(start = CoroutineStart.LAZY) { result.complete(turn(token, stopped)) }
            })
            val outcome = result.await()
            assertTrue(outcome.toString(), outcome is TurnOutcome.AwaitingApproval)
            return (outcome as TurnOutcome.AwaitingApproval).approvalIds.single()
        }

        select(a)
        val send = ConversationAction.Send(listOf(UIMessagePart.Text("publish only after checking")))
        session.inbox.enqueue(send.parts, send.answer)
        session.commitQueuedMessage((session.inbox.takeNext() as InboxTurn.Message).message)
        val job = launch { turn("send") }
        started.await()
        job.cancelAndJoin()
        val node = store.persisted!!.messageNodes.last()
        val original = node.currentMessage
        assertEquals(3, urls.size)
        assertTrue(original.getTools().last().outcomeUnknown)
        select(b)
        assertEquals(node, session.committed.value.messageNodes.last())
        val oldCard = resume("takeover")
        assertTrue("receipt-write" in bodies[3] && "UNKNOWN" in bodies[3] && "private-a" !in bodies[3])
        assertEquals(ReplyContinuation.APPROVAL, session.committed.value.continuation(settings.selectedSource(session.committed.value)))
        assertFalse(session.startBreakpointJob(original.id, settings::selectedSource) { error("same target must wait") })
        val saved = checkNotNull(store.persisted)
        me.rerere.rikkahub.data.repository.HistoryDatabase().use { db ->
            db.create()
            db.repo.insertConversation(saved)
            store.persisted = db.reopen(saved.id)
        }
        session = open()
        assertEquals(5, urls.size)
        select(a)
        val waiting = session.committed.value
        assertEquals(ReplyContinuation.HANDOVER, waiting.continuation(settings.selectedSource(waiting)))
        assertEquals(saved.currentMessages, waiting.currentMessages)
        val summary = waiting.usageSummary(null)
        assertEquals(50, summary.lastRequest?.promptTokens)
        assertEquals("Twin · West", summary.lastSource)
        assertEquals(150, summary.branch?.promptTokens)
        assertFalse(summary.reported)
        val fresh = resume("return")
        assertTrue("receipt-verify" in bodies[5] && "NOT_EXECUTED" in bodies[5] && "UNKNOWN" in bodies[5])
        assertFalse(engine.resolveToolApproval(session, oldCard, ToolApprovalState.Approved) { error("stale card") })
        assertTrue(engine.resolveToolApproval(session, fresh, ToolApprovalState.Approved) {
            assertEquals(TurnOutcome.Completed, turn("approved", claim = it))
        })
        runCurrent()
        assertEquals(listOf("inspect", "write", "sync", "verify", "publish"), runs)
        val east = "https://a.invalid/v1/chat/completions"
        val west = "https://b.invalid/v1/messages"
        assertEquals(listOf(east, east, east, west, west, east, east), urls)
        assertEquals(listOf(a, a, a, b, b, a, a).map { it.modelId }, bodies.map {
            JsonInstant.parseToJsonElement(it).jsonObject.getValue("model").jsonPrimitive.content
        })
        val final = store.persisted!!.messageNodes.last()
        assertEquals(node.id, final.id)
        val reply = final.messages.single()
        assertEquals(original.id, reply.id)
        assertEquals(original.parts.dropLast(1), reply.parts.take(original.parts.lastIndex))
        assertEquals(listOf("Twin · East", "Twin · West", "Twin · East"), reply.visibleMarks().map { it.label })
        assertEquals(listOf(AssistantStopReason.CANCELLED, AssistantStopReason.AWAITING_APPROVAL,
            AssistantStopReason.AWAITING_APPROVAL, AssistantStopReason.COMPLETED),
            final.candidates!!.single().originals.filterIsInstance<ExecutionEnd>().map { it.reason })
        assertEquals(reply.visibleMarks(), reply.toDto().marks)
        assertEquals("Twin · East", reply.toDto().lastSource)
        assertEquals(280, reply.usage?.promptTokens)
        assertEquals(14, reply.usage?.completionTokens)
        assertEquals(70, reply.lastRequestUsage()?.promptTokens)
        assertEquals(first.id, reply.lastRequestSource?.providerId)
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 70), ledger.map { it.promptTokens })
        assertEquals(listOf(first, first, first, second, second, first, first).map { it.id.toString() }, ledger.map { it.providerId })
    }

    @Test
    fun `approving regenerated history after reload runs its tool and resumes only that prefix`() = runTest {
        val role = Assistant(chatModelId = model.id)
        val settings = Settings(assistants = listOf(role), chatModelId = model.id, providers = listOf(providerSetting.copy(models = listOf(model))))
        val first = UIMessage.user("original question")
        fun input(row: UIMessage) = MessageNode(candidates = listOf(HistoryCandidate.input(
            HistoryInput(InputOrigin.User, row.parts, row.id),
        )))
        fun answer(question: Uuid, parts: List<UIMessagePart>): MessageNode {
            val entry = AuthoredText(MessageRole.ASSISTANT, parts)
            return MessageNode(candidates = listOf(HistoryCandidate(entry.id, question, listOf(entry))))
        }
        val node = answer(first.id, listOf(UIMessagePart.Text("earlier answer")))
        val suffix = UIMessage.user("unrelated later question")
        val later = listOf(input(suffix), answer(suffix.id, listOf(
            UIMessagePart.Reasoning("untouched", finishedAt = null), UIMessagePart.Text("unrelated reply"),
        )))
        val initial = settings.newConversation(Uuid.random(), role.id, null).copy(messageNodes = listOf(input(first), node) + later)
        val store = FakeConversationStore(initial)
        suspend fun open() = ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, store, {}).also {
            it.initialize(load = { JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(store.persisted!!)).recoverInterruptedTurn() })
        }
        var session = open()
        val writes = mutableListOf<String>()
        val tools = listOf(buildTool("publish", false, true) { input ->
            val durable = checkNotNull(store.persisted).replyNode!!
            assertEquals(node.id, durable.id)
            assertEquals(session.replyMessageId.value, durable.currentMessage.id)
            assertTrue(durable.currentMessage.getTools().single().outcomeUnknown)
            writes += input.jsonObject.getValue("item").jsonPrimitive.content
            listOf(UIMessagePart.Text("published"))
        })
        val provider = ScriptedProvider()
        provider.enqueueStream { emitToolCall("a", "publish", """{"item":"first"}"""); emit(StreamChunk.Finish("tool_calls")) }
        provider.enqueueStream { emitText("b", "after approval"); emit(StreamChunk.Finish("stop")) }
        val outcome = engine.runTurn(session, "regenerate", regenerateNodeId = node.id) {
            localTurn(session, it, settings, provider, tools)
        }
        val card = (outcome as TurnOutcome.AwaitingApproval).approvalIds.single()
        session = open()
        val waiting = session.committed.value
        val original = waiting.messageNodes[1].currentMessage
        assertEquals(ReplyContinuation.APPROVAL, waiting.continuation(settings.selectedSource(waiting)))
        assertFalse(session.canStartNextTurn)
        assertTrue(engine.resolveToolApproval(session, card, ToolApprovalState.Approved) { claim ->
            assertEquals(node.id, claim.node.id)
            assertEquals(TurnOutcome.Completed, engine.runTurn(session, "approved", claim = claim) {
                localTurn(session, it, settings, provider, tools)
            })
        })
        assertEquals(listOf("first"), writes)
        val response = waiting.messageNodes[1].candidates!!.last().originals.filterIsInstance<ModelResponse>().single()
        assertEquals(listOf(first.id, response.id), provider.inputs.last().map { it.id })
        assertTrue(provider.inputs.last().last().getTools().single().isExecuted)
        val result = store.persisted!!
        assertEquals(later, result.messageNodes.drop(2))
        assertEquals(node.id, result.messageNodes[1].id)
        assertEquals(original.id, result.messageNodes[1].currentMessage.id)
        assertEquals("after approval", result.messageNodes[1].currentMessage.toText())
        assertEquals(node.currentMessage, result.messageNodes[1].messages.first())
        assertNull(result.contextState.regeneratingReplyId)
    }

    @Test
    fun `switch during approval SQL and edited copies cannot redirect or consume another candidate`() = runTest {
        val source = Conversation.ofId(Uuid.random(), messages = listOf(opening(UIMessage.user("task"))))
        val store = FakeConversationStore(source)
        val session = ConversationSession(source.id, source, backgroundScope, store, {}).also { it.initialize(load = { source }) }
        val provider = ScriptedProvider()
        val write = buildTool("publish", false, true) { error("stale approval dispatched") }
        suspend fun propose(regenerate: Uuid? = null): UIMessage {
            provider.enqueueStream {
                emitText("text", "intro")
                emitToolCall("same", "publish", "{}")
                emit(StreamChunk.Finish("tool_calls"))
            }
            val outcome = engine.runTurn(session, "turn", regenerateNodeId = regenerate) {
                PreparedTurn(resumeTarget = ResumeTarget(providerSetting.executionSource(model), listOf(write)),
                    backend = LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                    AgentRequest(provider, providerSetting, history, listOf(write)) to SimpleHooks(model)
                })
            }
            assertTrue(outcome is TurnOutcome.AwaitingApproval)
            return session.committed.value.currentMessages.last()
        }
        val first = propose()
        val node = session.committed.value.messageNodes.last().id
        val second = propose(node)
        val card = second.getTools().single().approvalId
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        store.beforeWrite = { writing.complete(Unit); release.await() }
        val result = async {
            engine.resolveToolApproval(session, card, ToolApprovalState.Approved) { error("wrong candidate") }
        }
        writing.await()
        session.update { it.selectBranch(node, 0) }
        release.complete(Unit)
        assertFalse(result.await())
        session.flush()
        assertEquals(first, store.persisted!!.currentMessages.last())
        val oldCard = first.getTools().single().approvalId
        session.update { it.editMessage(first.id, first.parts.map { p -> if (p is UIMessagePart.Text) p.copy(text = "edited") else p }) }
        val edited = session.committed.value.currentMessages.last().getTools().single()
        assertTrue(edited.retired && !edited.isPending && edited.interactionId == null)
        assertFalse(engine.resolveToolApproval(session, oldCard, ToolApprovalState.Approved) { error("edited card") })
        assertTrue(session.canStartNextTurn)
        assertEquals(2, provider.calls)
        assertEquals(first, session.committed.value.messageNodes.last().messages.first())
    }

    @Test
    fun `an old selected proposal does not block or become the destination of tail continue`() = runTest {
        val session = newLoadedSession()
        val proposal = UIMessagePart.Tool("old", "publish", "{}", approvalState = ToolApprovalState.Pending)
        val earlier = UIMessage.assistant("").copy(parts = listOf(proposal), committedPartCount = 1,
            stopReason = AssistantStopReason.AWAITING_APPROVAL)
        val oldNode = MessageNode(messages = listOf(earlier, UIMessage.assistant("alternate")), selectIndex = 1)
        val done = ResponseBlock.Call("read", "lookup", "{}", false)
        session.update { it.copy(messageNodes = it.messageNodes + oldNode).selectBranch(oldNode.id, 0)
            .withTestResponse(providerSetting.executionSource(model), listOf(done), AssistantStopReason.ERROR)
        }
        val tail = session.committed.value.currentMessages.last()
        assertTrue(session.canStartNextTurn)
        assertFalse(engine.resolveToolApproval(session, proposal.approvalId, ToolApprovalState.Approved) { error("historical card") })
        val provider = ScriptedProvider().apply { enqueueStream { emitText("text", "continued"); emit(StreamChunk.Finish("stop")) } }
        val outcome = engine.runTurn(session, "resume", breakpoint = tail) {
            PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
                AgentRequest(provider, providerSetting, history, emptyList()) to SimpleHooks(model)
            }, resumeTarget = ResumeTarget(providerSetting.executionSource(model), emptyList()))
        }
        assertEquals(TurnOutcome.Completed, outcome)
        val messages = session.committed.value.currentMessages
        assertEquals(earlier, messages[1])
        assertEquals(tail.id, messages.last().id)
        assertEquals(AssistantStopReason.COMPLETED, messages.last().stopReason)
        assertEquals(1, provider.calls)
    }

    @Test
    fun `Web text edit round trip cannot reattach omitted content to another channel`() = runTest {
        val a = model.copy(modelId = "east")
        val b = model.copy(id = Uuid.random(), modelId = "west")
        val role = Assistant(chatModelId = a.id, streamOutput = false)
        val settings = Settings(assistants = listOf(role), chatModelId = a.id, providers = listOf(
            providerSetting.copy(models = listOf(a)),
            ProviderSetting.Claude(baseUrl = "https://west.invalid/v1", models = listOf(b), apiKey = "offline"),
        ), networkSetting = NetworkSetting(enableAutoRetry = false))
        val file = java.io.File.createTempFile("sample", ".txt").apply { writeText("sentinel-only-on-disk") }
        try {
            val doc = UIMessagePart.Document(file.toURI().toString(), file.name, "text/plain")
            val question = UIMessage.user("original").copy(parts = listOf(doc, UIMessagePart.Text("original"), doc))
            val omitted = question.omitAttachments(listOf(AttachmentSize(question.id, 0, 2, "document", file.length(), false)))
            val initial = settings.newConversation(Uuid.random(), role.id, null).copy(messageNodes = listOf(
                MessageNode.of(omitted), MessageNode.of(UIMessage.assistant("already read")),
            ))
            val store = FakeConversationStore(initial)
            suspend fun open() = ConversationSession(initial.id, initial, backgroundScope, store, {}).also { session ->
                val saved = checkNotNull(store.persisted)
                val rows = planLegacyWrites(null, saved).inserts
                session.initialize(load = { saved.copy(messageNodes = readLegacyNodes(forIndex = false) { limit, offset ->
                    rows.drop(offset).take(limit)
                }) })
            }
            var session = open()
            val original = session.committed.value.currentMessages.first()
            val dto = JsonInstant.decodeFromString<MessageDto>(JsonInstant.encodeToString(original.toDto()))
            val keep = dto.parts.last() as UIMessagePart.Document
            assertTrue(keep.isOmitted())
            assertNull(keep.metadata?.get("omitted_bytes"))
            // Delete the first, identical-looking document. The retained one moved; even a
            // client removing the omitted bit cannot restore the file or inject a signature.
            val stripped = keep.copy(metadata = buildJsonObject { put("sourcePart", 2); put("signature", "forged") })
            val added = UIMessagePart.Image("https://static.invalid/new.jpg")
            val edited = EditMessageRequest(listOf(UIMessagePart.Text("new text"), stripped, added))
            val input = JsonInstant.decodeFromString<EditMessageRequest>(JsonInstant.encodeToString(edited))
            val parts = original.restoreWebParts(input.parts)
            assertEquals(original.parts.last(), parts[1])
            assertEquals(added, parts.last())
            assertTrue(runCatching { original.restoreWebParts(listOf(keep.copy(url = "file:///another"))) }.isFailure)
            assertTrue(runCatching { original.restoreWebParts(listOf(doc)) }.isFailure)
            assertEquals(doc, parts[1].restoreAttachment())
            session.update { it.editMessage(original.id, parts.dropLast(1)) }
            session.flush()
            session = open()
            assertTrue(session.committed.value.currentMessages.first().hasOmittedAttachments())
            session.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(modelId = b.id)) }
            session.inbox.enqueue(listOf(UIMessagePart.Text("unrelated follow-up")), true)
            session.commitQueuedMessage((session.inbox.takeNext() as InboxTurn.Message).message)
            val bodies = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "west.invalid")
                bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val response = """{"content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":2}}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toResponseBody("application/json".toMediaType())).build()
            }.build()
            val manager = ProviderManager(client, null) { _, _ -> error("no account") }
            val recorder = usageStorage(recordingDao(mutableListOf()), backgroundScope)
            var reads = 0
            val result = engine.runTurn(session, "send") { chat ->
                httpTurn(session, chat, settings, manager, recorder, emptyList()) { _, local -> reads++; local.readText() }
            }
            assertEquals(TurnOutcome.Completed, result)
            val body = bodies.single()
            assertTrue("new text" in body && "附件已省略" in body && "unrelated follow-up" in body)
            assertFalse(file.readText() in body)
            assertEquals(0, reads)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `completed memory read survives losing its model and channel but not switching stores`() = runTest {
        val role = Assistant(enableMemory = true)
        val settings = Settings(chatModelId = model.id, assistants = listOf(role),
            providers = listOf(providerSetting.copy(models = listOf(model))))
        val chat = settings.newConversation(Uuid.random(), role.id, null).copy(messageNodes = listOf(opening(UIMessage.user("go"))))
        val scope = LocalTurnScope(settings.localResources(chat), chat)
        val memory = checkNotNull(scope.memoryId)
        val repository = MemoryRepository(FakeMemoryDAO())
        repository.writeFile(memory, "/original.md", "original value")
        val read = buildMemoryTools(repository, memory).single { it.name == "memory_read" }
            .boundTo(scope.toolBinding("memory_read", memory)) { true }
        val first = ScriptedProvider().apply {
            enqueueStream { emitToolCall("m", read.name, """{"path":"/original.md"}"""); emit(StreamChunk.Finish("tool_calls")) }
            enqueueStream { throw IOException("interrupted after reading") }
        }
        val store = FakeConversationStore(chat)
        val initial = ConversationSession(chat.id, chat, backgroundScope, store, {}).also { it.initialize(load = { chat }) }
        assertTrue(engine.runTurn(initial, "read") { localTurn(initial, it, settings, first, listOf(read)) } is TurnOutcome.Failed)
        val row = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(checkNotNull(store.persisted)))
        val stopped = row.currentMessages.last()
        val original = stopped.getTools().single()
        assertTrue(original.isExecuted)
        assertNotNull(original.materialSource)
        assertFalse(JsonInstant.encodeToString(stopped.toDto()).contains("materialSource"))

        val other = Model("new-model", abilities = listOf(ModelAbility.TOOL))
        val channel = ProviderSetting.Claude(models = listOf(other))
        for (switched in listOf(true, false)) {
            val live = settings.copy(providers = listOf(channel), assistants = listOf(role.copy(useGlobalMemory = switched)))
            val selected = row.choose(SettingsCatalog(live), ConversationAction.Configure(other.id))
            val reopened = ConversationSession(row.id, selected, backgroundScope, FakeConversationStore(selected), {})
                .also { it.initialize(load = { selected }) }
            val next = ScriptedProvider().apply { enqueueStream { emitText("text", "done"); emit(StreamChunk.Finish("stop")) } }
            assertEquals(TurnOutcome.Completed, engine.runTurn(reopened, "continue", breakpoint = stopped) {
                localTurn(reopened, it, live, next, emptyList())
            })
            val sent = next.inputs.single().flatMap { it.getTools() }.single()
            assertEquals(!switched, "/original.md" in sent.input)
            assertEquals(!switched, "original value" in (sent.output.single() as UIMessagePart.Text).text)
            assertEquals(original, reopened.committed.value.currentMessages.last().getTools().single())
        }
    }

    @Test
    fun `reopened reply sends only still authorized results and stages without replaying tools`() = runTest {
        for (global in listOf(false, true)) reopenHistory(global)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.reopenHistory(global: Boolean) {
        val role = Assistant(enableMemory = true, useGlobalMemory = global, enableRecentChatsReference = true, streamOutput = false)
        val route = providerSetting.copy(baseUrl = "https://unit.invalid/v1", apiKey = "test", models = listOf(model))
        val settings = Settings(chatModelId = model.id, providers = listOf(route), assistants = listOf(role))
        val draft = settings.newConversation(Uuid.random(), role.id, null)
        val old = LocalTurnScope(settings.localResources(draft), draft)
        val memory = UIMessagePart.Tool("mem", "memory_read", """{"path":"mem-arg"}""",
            listOf(UIMessagePart.Text("mem-result")), stepIndex = 1, executionScope = old.toolBinding("memory_read", old.memoryId),
            materialSource = old.binding.access.memorySource)
        val search = UIMessagePart.Tool("past", "conversation_search", """{"query":"past-arg"}""",
            listOf(UIMessagePart.Text("past-result")), stepIndex = 1,
            executionScope = old.toolBinding("conversation_search", old.historyScope.toString()))
        // The covered call predates the independent source stamp; the interrupted tail has both fields.
        val legacy = memory.copy(toolCallId = "m0", materialSource = null)
        val prior = listOf(UIMessage.user("first"), UIMessage.assistant("").copy(parts = listOf(legacy)),
            UIMessage.user("second"), UIMessage.assistant("").copy(parts = listOf(search.copy(toolCallId = "s0"))))
        val stages = ContextHistory(prior, draft.contextState).compacted(2, "mem-stage").compacted(2, "past-stage")
        val reply = UIMessage.assistant("")
        fun lookup(call: UIMessagePart.Tool, content: String) = UIMessagePart.Tool("lookup-${call.toolCallId}",
            "conversation_history", "{}", listOf(UIMessagePart.Text(
                """{"action":"read","ref":"${historyRef(reply.id, call)}","content":"$content"}""")), stepIndex = 2)
        val ask = UIMessagePart.Tool("ask", "ask_user", "{}", approvalState = ToolApprovalState.Pending,
            stepIndex = 3, executionScope = old.toolBinding("ask_user"))
        val bodies = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val response = """{"choices":[{"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("no account") }
        val recorder = usageStorage(recordingDao(mutableListOf()), backgroundScope)
        var runs = 0
        for (waiting in listOf(false, true)) for (grant in listOf(role, role.copy(enableRecentChatsReference = false),
            role.copy(enableMemory = false), role.copy(useGlobalMemory = !global), null)) {
            val live = settings.copy(assistants = listOfNotNull(grant))
            val sameStore = grant?.enableMemory == true && grant.useGlobalMemory == global
            val calls = listOfNotNull(memory, search, lookup(memory, "mem-copy"), lookup(search, "past-copy"), ask.takeIf { waiting })
            val tail = reply.copy(parts = calls, committedPartCount = calls.size, stepCount = calls.last().stepIndex,
                stopReason = if (waiting) AssistantStopReason.AWAITING_APPROVAL else AssistantStopReason.CANCELLED)
            val saved = draft.copy(contextState = stages.state).updateCurrentMessages(prior + UIMessage.user("continue task") + tail)
            val row = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(saved))
            val store = FakeConversationStore(row)
            val session = ConversationSession(row.id, row, backgroundScope, store, {}).also { it.initialize(load = { row }) }
            val current = LocalTurnScope(live.localResources(row), row)
            val tools = buildList {
                add(buildAskUserTool().copy(executionScope = current.toolBinding("ask_user")))
                fun guard(name: String, resource: String) {
                    add(buildTool(name, true) { runs++; error("replayed") }.boundTo(current.toolBinding(name, resource)) { true })
                }
                current.memoryId?.let { guard(memory.toolName, it) }
                current.historyScope?.let { guard(search.toolName, it.toString()) }
            }
            bodies.clear()
            suspend fun resume() {
                // Pre-cutover rows compare the wire, not resumability of imported tools.
                val outcome = engine.compareWire(session, "aggregate-wire", breakpoint = row.currentMessages.last().takeUnless { waiting }, originals = false) {
                    httpTurn(session, it, live, manager, recorder, tools)
                }
                assertEquals(TurnOutcome.Completed, outcome)
            }
            if (waiting) assertTrue(engine.resolveToolApproval(session, "ask", ToolApprovalState.Answered("my answer")) { resume() })
            else resume()
            val body = bodies.single()
            assertFalse(checkNotNull(memory.materialSource) in body)
            for (marker in listOf("mem-arg", "mem-result", "mem-stage", "mem-copy")) {
                assertEquals(marker, sameStore, marker in body)
            }
            for (marker in listOf("past-arg", "past-result", "past-stage", "past-copy")) {
                assertEquals(marker, grant?.enableRecentChatsReference == true, marker in body)
            }
            assertEquals(waiting, "my answer" in body)
            val messages = JsonInstant.parseToJsonElement(body).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }
            val ids = messages.flatMap { it["tool_calls"]?.jsonArray.orEmpty() }.map { it.jsonObject.getValue("id") }
            // An invalidated stage uncovers its old call, but only with a paired withholding notice.
            val uncovered = listOfNotNull("m0".takeUnless { sameStore },
                "s0".takeUnless { grant?.enableRecentChatsReference == true })
            assertEquals(uncovered + calls.map { it.toolCallId }, ids.map { it.jsonPrimitive.content })
            assertEquals(ids, messages.mapNotNull { it["tool_call_id"] })
            val committed = checkNotNull(store.persisted)
            assertEquals(reply.id, committed.currentMessages.last().id)
            val completed = calls.filter { it.isExecuted }
            assertEquals(completed, committed.currentMessages.last().getTools().take(completed.size))
            assertEquals(stages.state.checkpoints, committed.contextState.checkpoints)
            assertEquals(0, runs)
        }
    }

    private fun httpTurn(
        session: ConversationSession,
        chat: Conversation,
        settings: Settings,
        manager: ProviderManager,
        recorder: UsageRecorder,
        tools: List<Tool>,
        read: (UIMessagePart.Document, java.io.File) -> String = { _, _ -> error("no files") },
    ): PreparedTurn {
        val target = settings.requireChatTarget(chat)
        val scope = LocalTurnScope(settings.localResources(chat), chat)
        val compiler = PromptCompiler("finish the task", null, null, TurnAttachments(target.capabilities,
            render = { _, _, _, _ -> error("no files") }, ocr = { error("no images") }, read = read, mediaRevision = AppRequestMeter.files::mediaRevision))
        val turn = ChatTurnContext(settings.retryPolicy(), chat, compiler, scope,
            { scope.requestCurrent(settings.localResources(session.committed.value, scope.choices), session.committed.value) }, tools, meter = AppRequestMeter)
        val executors = turn.executorTools(emptySet())
        val context = SessionContext(session.contextPort(), turn, { _, _, _, _ -> error("paid summary") }, "compressing")
        return PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
            turn.agentRequest(manager::getProviderByType, recorder, history, executors) {} to object : AgentHooks {
                override suspend fun prepareStep(input: me.rerere.ai.agent.StepInput, rejected: StepRequest?) =
                    context.prepare(input.history, rejected) { projection ->
                        compiler.compile(projection, turn.chatParams(executors), null)
                            .measure(turn.providerSetting, trackPrefix = true, meter = turn.meter)
                    }
                override suspend fun prepareStep(messages: List<UIMessage>) = context.prepare(messages, null) { projection ->
                    compiler.compile(projection, turn.chatParams(executors), null).measure(turn.providerSetting, trackPrefix = true, meter = turn.meter)
                }
            }
        }, resumeTarget = turn.resumeTarget(executors), onDurableStep = context::onDurableStep)
    }

    private fun recordingDao(recordedUsages: MutableList<UsageRecordEntity>) =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(UsageRecordDAO::class.java)) { _, method, args ->
            if (method.name == "insert") {
                recordedUsages += args[0] as UsageRecordEntity
                Unit
            } else error("Unexpected UsageRecordDAO call: ${method.name}")
        } as UsageRecordDAO

    private fun localTurn(
        session: ConversationSession,
        chat: Conversation,
        settings: Settings,
        provider: ScriptedProvider,
        tools: List<Tool>,
    ): PreparedTurn {
        val scope = LocalTurnScope(settings.localResources(chat), chat)
        val turn = ChatTurnContext(settings.retryPolicy(), chat, null, scope,
            { scope.requestCurrent(settings.localResources(session.committed.value, scope.choices), session.committed.value) }, tools, meter = AppRequestMeter)
        val maintenance = SessionContext(session.contextPort(), turn, { _, _, _, _ -> error("unexpected paid summary") }, "compressing")
        return PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
            AgentRequest(provider, turn.providerSetting, history, tools) to object : AgentHooks {
                override suspend fun prepareStep(input: me.rerere.ai.agent.StepInput, rejected: StepRequest?) = prepareStep(input.history)
                override suspend fun prepareStep(messages: List<UIMessage>) = maintenance.prepare(messages, null) { projection ->
                    StepRequest(projection.render(), turn.chatParams(tools)).measure(turn.providerSetting, trackPrefix = true, meter = turn.meter)
                }
            }
        }, resumeTarget = turn.resumeTarget(tools), onDurableStep = maintenance::onDurableStep)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.newLoadedSession(): ConversationSession {
        val initial = Conversation.ofId(Uuid.random(), messages = listOf(opening(UIMessage.user("go"))))
        val store = FakeConversationStore(initial)
        return ConversationSession(initial.id, Conversation.ofId(initial.id), backgroundScope, store, {}).also {
            it.initialize(load = { initial })
        }
    }

    private fun buildTool(
        name: String,
        isReadOnly: Boolean,
        needsApproval: Boolean = false,
        block: suspend (JsonElement) -> List<UIMessagePart>,
    ): Tool = Tool(
        name = name,
        description = name,
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        isReadOnly = isReadOnly,
        needsApproval = { needsApproval },
        execute = block,
    )

    private fun buildDebugActionToolStub(): Tool = Tool(
        name = DEBUG_ACTION_TOOL_NAME,
        description = "stub",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        isReadOnly = false,
        needsApproval = { true },
        execute = { error("debug_action must not execute generically") },
    )

    private class SimpleHooks(private val model: Model) : AgentHooks {
        override suspend fun prepareStep(messages: List<UIMessage>): StepRequest =
            StepRequest(messages, TextGenerationParams(model = model))
    }

    private class ScriptedProvider(
        private val onStreamEntered: () -> Unit = {},
        private val onStreamExited: () -> Unit = {},
    ) : Provider<ProviderSetting> {
        private val scripts = ArrayDeque<suspend FlowCollector<StreamChunk>.() -> Unit>()
        val inputs = mutableListOf<List<UIMessage>>()
        val calls get() = inputs.size

        fun enqueueStream(script: suspend FlowCollector<StreamChunk>.() -> Unit) {
            scripts.addLast(script)
        }

        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = error("Unexpected non-streaming call")

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> {
            inputs += messages
            val script = scripts.removeFirst()
            return flow {
                onStreamEntered()
                try {
                    script()
                } finally {
                    onStreamExited()
                }
            }
        }
    }
}

private suspend fun FlowCollector<StreamChunk>.emitText(id: String, text: String) {
    emit(StreamChunk.TextStart(id))
    emit(StreamChunk.TextDelta(id, text))
    emit(StreamChunk.TextEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.emitToolCall(id: String, name: String, input: String) {
    emit(StreamChunk.ToolCallStart(id, name))
    emit(StreamChunk.ToolCallDelta(id, inputDelta = input))
    emit(StreamChunk.ToolCallEnd(id))
}
