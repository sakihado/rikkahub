package me.rerere.rikkahub.data.ai.subagent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSessionManager
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.LocalModelBackendAdapter
import me.rerere.rikkahub.service.PreparedTurn
import me.rerere.rikkahub.service.TurnEngine
import me.rerere.rikkahub.service.TurnOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

class SubagentActivitiesTest {
    @Test
    fun `durable approval then stopping one child leaves sibling and parent alive`() = runBlocking {
        withTimeout(15_000) {
            val source = Conversation.ofId(Uuid.random(), messages = listOf(UIMessage.user("ask").toMessageNode()))
            val store = FakeConversationStore(source)
            val manager = ConversationSessionManager(this, store, { Conversation.ofId(it) }, { _, _ -> })
            val id = source.id
            assertNull(manager.observeSubagentTask(id, Uuid.random(), 0).first())
            assertTrue(manager.snapshot().isEmpty())
            val session = manager.getOrCreate(id)
            session.initialize(load = { source })
            val engine = TurnEngine()
            val setting = ProviderSetting.OpenAI()
            val reader = CompletableDeferred<Unit>()
            val sibling = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var cancelled = false
            val files = ChildFiles(
                discover = { error("unexpected discovery") },
                read = {
                    reader.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                },
                confirmRead = false, cwd = null,
            )
            val child = Script { messages, _ ->
                if (messages[1].toText() == "explore task") {
                    reply(UIMessagePart.Tool("internal", "workspace_read_file", """{"path":"/workspace/private.txt"}"""))
                } else {
                    sibling.complete(Unit)
                    release.await()
                    reply(UIMessagePart.Text("sibling answer"))
                }
            }
            val delegate = SubagentRuntime(LocalExecutionTarget(Model("child"), setting, false), child, ChildAccess(files) { true })
                .delegateTool("test")
            var requests = 0
            fun task(name: String) = UIMessagePart.Tool(name, "delegate_task", Json.encodeToString(DelegateTask(name, "$name task")))
            val provider = Script { _, _ ->
                if (requests++ == 0) reply(task("explore"), task("review")) else reply(UIMessagePart.Text("parent done"))
            }
            val hooks = object : AgentHooks {
                override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, TextGenerationParams(Model("parent")))
            }
            suspend fun turn() = engine.runTurn(session, "turn") {
                PreparedTurn(LocalModelBackendAdapter(session.subagents) { history ->
                    AgentRequest(provider, setting, history, listOf(delegate), stream = false) to hooks
                })
            }
            try {
                assertTrue(turn() is TurnOutcome.AwaitingApproval)
                val pending = session.committed.value.currentMessages.last()
                val parent = pending.id
                val first = manager.observeSubagentTask(id, parent, 0)
                val second = manager.observeSubagentTask(id, parent, 1)
                assertEquals(TaskStatus.WAITING_APPROVAL, first.first()?.status)
                assertTrue(engine.resolveToolApproval(session, pending.getTools()[0].approvalId, ToolApprovalState.Approved) { error("early start") })
                assertEquals(TaskStatus.QUEUED, first.first()?.status)
                val outcome = async {
                    engine.resolveToolApproval(session, pending.getTools()[1].approvalId, ToolApprovalState.Approved) {
                        assertEquals(TurnOutcome.Completed, turn())
                    }
                }
                reader.await()
                sibling.await()
                val live = checkNotNull(first.first())
                val run = checkNotNull(live.runId)
                val other = checkNotNull(second.first()?.runId)
                assertTrue(live.canStop)
                assertEquals(live, first.first()) // unsubscribe and reopen without dispatch
                val activity = checkNotNull(live.activity)
                assertEquals(RunPhase.TOOLS, activity.phase)
                assertEquals(mapOf(0 to "workspace_read_file"), activity.runningTools)
                assertEquals(10, activity.usage?.totalTokens)
                assertFalse(activity.toString().contains("private.txt"))
                assertEquals(RunPhase.MODEL, second.first()?.activity?.phase)
                val durable = store.persisted!!.currentMessages.last()
                assertEquals(run, durable.getTools().first().delegation?.runId)
                assertTrue(durable.getTools().all { it.outcomeUnknown })
                assertFalse(manager.stopSubagent(Uuid.random(), parent, run))
                assertFalse(manager.stopSubagent(id, Uuid.random(), run))
                assertTrue(manager.stopSubagent(id, parent, run))
                assertFalse(manager.stopSubagent(id, parent, run))
                val stopped = checkNotNull(first.first { it?.status == TaskStatus.CANCELLED })
                assertTrue(cancelled)
                assertFalse(stopped.canStop)
                assertEquals(10, stopped.result?.usage?.totalTokens)
                assertEquals(other, second.first()?.runId)
                assertEquals(TaskStatus.RUNNING, second.first()?.status)
                release.complete(Unit)
                assertTrue(outcome.await())
                assertEquals(2, requests)
                assertEquals(TaskStatus.COMPLETED, second.first()?.status)
                assertEquals("sibling answer", second.first()?.result?.summary)
                assertFalse(manager.stopSubagent(id, parent, other))
                val saved = checkNotNull(store.persisted)
                manager.cleanup()
                assertTrue(session.subagents.state.value.isEmpty())
                assertNull(second.first())
                manager.getOrCreate(id).initialize(load = { saved })
                assertEquals(TaskStatus.CANCELLED, first.first()?.status)
                assertEquals(TaskStatus.COMPLETED, second.first()?.status)
                assertNull(second.first()?.activity)
                assertEquals(2, requests)
            } finally {
                release.complete(Unit)
                manager.cleanup()
            }
        }
    }

    @Test
    fun `retention evicts finished tasks but never loses a live stop handle`() {
        val activities = SubagentActivities()
        val parent = Uuid.random()
        fun start(job: Job): Uuid {
            val id = Uuid.random()
            activities.start(RunActivity(parent, id, "child", TimeSource.Monotonic.markNow()), job)
            return id
        }
        val job = Job()
        val live = start(job)
        repeat(48) { activities.progress(live, ActivityEntry(ActivityKind.MODEL_STARTED, it, it.toLong()), null) }
        repeat(13) {
            val other = Job()
            val id = start(other)
            other.complete()
            activities.finish(id, true, null)
        }
        assertEquals(8, activities.state.value.size)
        assertEquals(32, activities.state.value.getValue(live).trace.size)
        assertTrue(activities.stop(parent, live))
        assertTrue(job.isCancelled)
        activities.clear()
        activities.finish(live, false, null)
        assertTrue(activities.state.value.isEmpty())
    }

    @Test
    fun `session replacement drops traces and ignores delayed updates`() = runBlocking {
        val id = Uuid.random()
        val registry = ConversationSessionManager(this, FakeConversationStore(), { Conversation.ofId(it) }, { _, _ -> })
        try {
            val session = registry.getOrCreate(id)
            session.initialize(load = { Conversation.ofId(id) })
            val parent = Uuid.random()
            val run = Uuid.random()
            val activity = RunActivity(parent, run, "child", TimeSource.Monotonic.markNow())
            val child = Job()
            session.subagents.start(activity, child)
            child.complete()
            session.subagents.finish(run, true, null)
            assertEquals(1, session.subagents.state.value.size)
            session.replace(Conversation.ofId(id), true) {}
            session.subagents.progress(run, ActivityEntry(ActivityKind.MODEL_STARTED, 1, 1), null)
            session.subagents.finish(run, false, null)
            assertTrue(session.subagents.state.value.isEmpty())
            assertFalse(registry.stopSubagent(id, parent, run))
        } finally {
            registry.cleanup()
        }
    }

    @Test
    fun `stored results require matching identity and profile appropriate sources`() {
        val parent = Uuid.random()
        val run = Uuid.random()
        val result = SubagentResult(run, parent, "research", "child", "completed", "ok", null,
            listOf(Evidence("https://example.org/")), 1, 1, null, 10)
        fun read(value: SubagentResult): SubagentTask {
            val call = UIMessagePart.Tool(
                "tool", "delegate_task", Json.encodeToString(DelegateTask("research", "read")),
                output = listOf(UIMessagePart.Text(Json.encodeToString(value))), approvalState = ToolApprovalState.Approved,
                delegation = DelegationStamp("scope", 1, run),
            )
            return checkNotNull(UIMessage(parent, MessageRole.ASSISTANT, listOf(call)).subagentTask(0))
        }
        assertEquals(result, read(result).result)
        assertNull(read(result.copy(parentId = Uuid.random())).result)
        assertNull(read(result.copy(runId = Uuid.random())).result)
        assertNull(read(result.copy(profile = "explore", sources = emptyList())).result)
        for (location in listOf("file:///tmp/a", "/workspace/file", "https://user@example.org")) {
            assertNull(read(result.copy(sources = listOf(Evidence(location)))).result)
        }
        assertFalse(Evidence("/workspace/../x").isValidFor("explore"))
        assertFalse(Evidence("/workspace/a", 0).isValidFor("review"))
    }

    @Test
    fun `preview mirror stale identity and malformed history cannot authorize a task`() {
        val id = Uuid.random()
        val run = Uuid.random()
        val live = RunActivity(id, run, "child", TimeSource.Monotonic.markNow())
        val call = UIMessagePart.Tool(
            "id", "delegate_task", "{}", approvalState = ToolApprovalState.Approved, outcomeUnknown = true,
            delegation = DelegationStamp("binding", 1, run),
        )
        val base = UIMessage(id, MessageRole.ASSISTANT, listOf(call), committedPartCount = 1, stopReason = AssistantStopReason.RUNNING)
        fun project(tool: UIMessagePart.Tool) = base.copy(parts = listOf(tool)).subagentTask(0, live)
        assertNull(base.copy(committedPartCount = 0).subagentTask(0, live))
        assertNull(project(call.copy(owner = ToolExecutionOwner.SUBAGENT)))
        assertNull(project(call.copy(delegation = null)))
        assertEquals(TaskStatus.UNKNOWN, base.subagentTask(0)?.status)
        assertEquals(TaskStatus.UNKNOWN, base.subagentTask(0, live.copy(runId = Uuid.random()))?.status)
        assertEquals(TaskStatus.UNKNOWN, base.copy(stopReason = AssistantStopReason.ERROR).subagentTask(0, live)?.status)
        assertEquals(TaskStatus.SETTLING, base.subagentTask(0, live.copy(phase = RunPhase.RETURNED))?.status)
        assertEquals(TaskStatus.UNKNOWN, project(call.copy(isInterrupted = true))?.status)
        val bad = call.copy(outcomeUnknown = false, output = listOf(UIMessagePart.Text("{not JSON")))
        assertEquals(TaskStatus.UNAVAILABLE, project(bad)?.status)
        assertFalse(checkNotNull(project(bad)).canStop)
    }
}
