package me.rerere.rikkahub.data.ai.subagent

import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.service.SettingsCatalog
import me.rerere.rikkahub.data.ai.usageStorage
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.HostAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.FakeUsageRecordDAO
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.ai.context.conversationHandoff
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.withToolApproval
import me.rerere.search.SearchServiceOptions
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.DiscoveryHit
import me.rerere.workspace.DiscoveryPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

internal class Script(
    val stream: (() -> Flow<StreamChunk>)? = null,
    val generate: suspend (List<UIMessage>, TextGenerationParams) -> TextGenerationResult,
) : Provider<ProviderSetting> {
    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
        checkNotNull(stream).invoke()
    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
        generate(messages, params)
}

internal fun reply(vararg parts: UIMessagePart, finish: String = "stop") = TextGenerationResult(
    "id", "model", UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList()), finish,
    TokenUsage(promptTokens = 7, completionTokens = 3, totalTokens = 10),
)

private fun text(value: String) = UIMessagePart.Text(value)
private fun tool(name: String, args: String = "{}") = UIMessagePart.Tool("tool", name, args)

class SubagentRuntimeTest {
    private val setting = ProviderSetting.OpenAI()
    private val model = Model(
        modelId = "child", abilities = listOf(ModelAbility.TOOL), tools = setOf(BuiltInTools.Search),
        customBodies = listOf(CustomBody("tools", Json.parseToJsonElement("[1]"))),
    )
    private val target = LocalExecutionTarget(model, setting, false)
    private val review = DelegateTask("review", "review this")
    private val explore = DelegateTask("explore", "inspect", "/workspace/src")
    private val parent = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
    private val reads = mutableListOf<String>()
    private fun files(confirm: Boolean = false) = ChildFiles(
        discover = { request ->
            reads += request.path
            DiscoveryPage(listOf(DiscoveryHit("${request.path}/A.kt", false, 42, "internal evidence")), 0, false)
        },
        read = { reads += it; "private file contents" },
        confirmRead = confirm,
        cwd = "/workspace/elsewhere",
    )

    // Request measurement switches to Dispatchers.IO. A virtual clock could fast-forward the
    // child timeout before real IO returns, so these integration tests run on a real event loop.
    // Go through the real parent loop, durable identity and application approval path, not Tool.execute().
    private suspend fun runTask(
        task: DelegateTask = review,
        access: ChildAccess = ChildAccess(files()) { true },
        limits: RunLimits = RunLimits(),
        child: LocalExecutionTarget = target,
        delegate: Tool? = null,
        script: Provider<ProviderSetting> = Script { _, _ -> error("Unexpected request") },
    ): SubagentResult {
        val definition = delegate ?: SubagentRuntime(child, script, access, limits, meter = AppRequestMeter).delegateTool("test")
        var parentCalls = 0
        val provider = Script { _, _ ->
            if (parentCalls++ == 0) reply(tool("delegate_task", Json.encodeToString(task))) else reply(text("parent done"))
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, TextGenerationParams(Model("parent")))
        }
        val input = listOf(UIMessage.system("parent secret"), UIMessage.user("unrelated user history"))
        val request = AgentRequest(provider, setting, input, listOf(definition), stream = false)
        val wait = runAgent(request, hooks).filterIsInstance<AgentEvent.Finished>().single()
        val approvalId = checkNotNull(wait.message.getTools().single().interactionId)
        assertEquals(AgentFinishReason.AwaitingApproval(setOf(approvalId)), wait.reason)
        val stamp = checkNotNull(wait.message.getTools().single().delegation)
        assertEquals(definition.delegation?.modelLabel, stamp.modelLabel)
        assertEquals(definition.delegation?.workspaceRef, stamp.workspaceRef)
        val pending = parent.copy(messageNodes = listOf(wait.message.toMessageNode()))
        val approved = checkNotNull(pending.withToolApproval(approvalId, ToolApprovalState.Approved)).currentMessages.single()
        val done = runAgent(request.copy(messages = input + approved), hooks).filterIsInstance<AgentEvent.Finished>().single()
        assertEquals(AgentFinishReason.Completed, done.reason)
        val call = done.message.getTools().single()
        assertEquals("delegate_task", call.toolName)
        assertFalse(call.outcomeUnknown)
        val result = Json.decodeFromString<SubagentResult>((call.output.single() as UIMessagePart.Text).text)
        assertEquals(call.delegation?.runId, result.runId)
        assertEquals(done.message.id, result.parentId)
        assertEquals(2, parentCalls)
        return result
    }

    @Test
    fun `real delegation isolates the child and charges its requests to the parent conversation`() = runBlocking {
        val dao = FakeUsageRecordDAO()
        val sessions = mutableSetOf<String?>()
        val script = Script { messages, params ->
            sessions += params.sessionId
            assertTrue(params.model.tools.isEmpty() && params.customBody.isEmpty() && params.model.customBodies.isEmpty())
            assertEquals("child", params.model.modelId)
            assertEquals(setOf("workspace_read_file", "workspace_search", "workspace_list_files"), params.tools.map { it.name }.toSet())
            assertEquals("inspect", messages[1].toText())
            assertFalse(messages.toString().contains("parent secret"))
            assertFalse(messages.toString().contains("unrelated user history"))
            assertFalse(messages.first().toText().contains("elsewhere"))
            when (messages.last().getTools().size) {
                0 -> reply(text("intermediate"), tool("workspace_search", """{"query":"code"}"""))
                1 -> reply(tool("workspace_read_file", """{"path":"/workspace/src/A.kt"}"""))
                else -> reply(text("<think>hidden</think>findings"))
            }
        }
        val result = runTask(explore, script = usageStorage(dao, this).wrap(
            script, UsageTag(UsageSource.SUBAGENT, parent.assistantId, parent.id),
        ))
        yield()
        assertEquals("completed", result.status)
        assertEquals("findings", result.summary)
        assertEquals(listOf("/workspace/src", "/workspace/src/A.kt"), reads)
        assertEquals(Evidence("/workspace/src/A.kt", 42), result.sources.first())
        assertEquals(setOf(result.runId.toString()), sessions)
        assertEquals(3, result.steps)
        assertEquals(2, result.toolCalls)
        assertEquals(30, result.usage?.totalTokens)
        assertEquals(3, dao.records.size)
        assertTrue(dao.records.all { it.source == "SUBAGENT" && it.modelId == model.id.toString() && it.conversationId == parent.id.toString() })
    }

    @Test
    fun `review has no implicit permissions and forbidden tools including delegation cannot execute`() = runBlocking {
        for (name in listOf("delegate_task", "workspace_shell", "workspace_read_file", "conversation_history", "search_web", "mcp__x")) {
            val result = runTask(script = Script { _, params ->
                assertTrue(params.tools.isEmpty())
                reply(tool(name))
            })
            assertEquals("blocked", result.status)
        }
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `disallowed sibling directory traversal read confirmation and revoked access are blocked`() = runBlocking {
        for (path in listOf("/workspace/src2/a", "/workspace/src/../a", "/root/file", "/workspace/src/a")) {
            val confirmation = path.endsWith("/src/a")
            val result = runTask(explore, ChildAccess(files(confirmation)) { true }, script = Script { _, _ ->
                reply(tool("workspace_read_file", """{"path":"$path"}"""))
            })
            assertEquals("blocked", result.status)
        }
        var allowed = true
        val result = runTask(explore, ChildAccess(files()) { allowed }, script = Script { _, _ ->
            allowed = false
            reply(tool("workspace_list_files"))
        })
        assertEquals("blocked", result.status)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `research returns only validated source URLs not the search payload`() = runBlocking {
        val search = Tool("search_web", "test", isReadOnly = true) {
            listOf(text("""{"items":[{"url":"file:///x"},{"url":"https://example.org/a","text":"long evidence"}]}"""))
        }
        val access = ChildAccess(files(), search) { true }
        assertTrue(access.reject(DelegateTask("research", "ask", "/workspace")) != null)
        val result = runTask(DelegateTask("research", "ask"), access, script = Script { messages, params ->
            assertEquals(listOf("search_web"), params.tools.map { it.name })
            if (messages.size == 2) reply(tool("search_web")) else reply(text("summary"))
        })
        assertEquals(listOf(Evidence("https://example.org/a")), result.sources)
        assertFalse(Json.encodeToString(result).contains("long evidence"))
    }

    @Test
    fun `no retries on provider failures limits truncation or timeout`() = runBlocking {
        val failure = runTask(script = Script { _, _ -> error("private payload") })
        assertEquals("failed", failure.status)
        assertEquals(1, failure.steps)
        assertFalse(Json.encodeToString(failure).contains("private payload"))
        val truncated = runTask(script = Script { _, _ -> reply(text("partial"), finish = "length") })
        assertEquals("truncated", truncated.status)
        assertTrue(truncated.summary.isEmpty())
        assertEquals("timeout", runTask(limits = RunLimits(timeoutMs = 20), script = Script { _, _ -> delay(50); reply(text("late")) }).status)
        assertEquals(0, runTask(limits = RunLimits(estimatedTokens = 1)).steps)
        val list = Script { _, _ -> reply(tool("workspace_list_files")) }
        assertEquals("limited", runTask(explore, limits = RunLimits(tools = 0), script = list).status)
        assertTrue(reads.isEmpty())
        assertEquals("limited", runTask(explore, limits = RunLimits(steps = 1), script = list).status)
        assertEquals(1, reads.size)
    }

    @Test
    fun `parent cancellation propagates to child and streaming usage merges once`() = runBlocking {
        val start = CompletableDeferred<Unit>()
        var stopped = false
        val activities = SubagentActivities()
        val job = launch(activities) {
            runTask(script = Script { _, _ ->
                start.complete(Unit)
                try { awaitCancellation() } finally { stopped = true }
            })
        }
        kotlinx.coroutines.withTimeout(5000) { start.await() }
        job.cancelAndJoin()
        assertTrue(stopped)
        val interrupted = activities.state.value.values.single()
        assertEquals(RunPhase.INTERRUPTED, interrupted.phase)
        assertFalse(activities.stop(interrupted.parentId, interrupted.runId))
        val script = Script(stream = { flow {
            emit(StreamChunk.Usage(TokenUsage(promptTokens = 10)))
            emit(StreamChunk.TextStart("t")); emit(StreamChunk.TextDelta("t", "ok")); emit(StreamChunk.TextEnd("t"))
            emit(StreamChunk.Usage(TokenUsage(completionTokens = 5)))
            emit(StreamChunk.Finish("stop"))
        } }) { _, _ -> error("not a non-stream request") }
        val streamed = runTask(child = target.copy(stream = true), script = script)
        assertEquals("ok", streamed.summary)
        assertEquals(15, streamed.usage?.totalTokens)
    }

    @Test
    fun `production binding intersects the live option with parent tools and selected provider`() = runBlocking {
        val workspaceId = Uuid.random()
        val workspace = WorkspaceEntity(
            id = workspaceId.toString(), name = "local", root = "test", createdAt = 1L, updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.READY.name,
        )
        val assistant = Assistant(
            id = parent.assistantId, chatModelId = model.id, workspaceId = workspaceId, enableWebSearch = true, streamOutput = false,
            localTools = listOf(LocalToolOption.Subagents(model.id)),
        )
        val enabled = Settings(
            providers = listOf(setting.copy(models = listOf(model.copy(searchDefault = me.rerere.ai.provider.SearchDefault.EXTERNAL)))), assistants = listOf(assistant),
            searchServices = listOf(SearchServiceOptions.BingLocalOptions()), searchServiceSelected = 0,
        )
        var chat = parent.bindConfig(enabled)
        var latest = enabled
        val names = listOf("workspace_search", "workspace_list_files", "workspace_read_file", "search_web")
        val table = names.map { name -> Tool(name, "parent", isReadOnly = true) { error("must not use parent's file reader") } }
        var requests = 0
        suspend fun bind(tools: List<Tool> = table, entity: WorkspaceEntity = workspace) = bindDelegation(
            resources = latest.localResources(chat), conversation = chat, parentTools = tools,
            loadWorkspace = { id -> entity.takeIf { it.id == id }?.childWorkspace { files() } },
            live = { latest.liveTurn(chat, checkNotNull(chat.config)) },
            requestMeter = AppRequestMeter,
        ) { selected ->
            assertEquals(setting.id, selected.id)
            Script { messages, params ->
                requests++
                assertEquals(model.id, params.model.id)
                assertTrue(params.tools.none { it.name == "search_web" })
                if (messages.size == 2) reply(tool("workspace_search", """{"query":"code"}""")) else reply(text("ok"))
            }
        }
        fun Tool.gate(task: DelegateTask) = checkNotNull(approvalPolicy)(Json.parseToJsonElement(Json.encodeToString(task)))
        val research = DelegateTask("research", "look up")
        val bound = checkNotNull(bind())
        assertEquals(workspace.sourceRef(), bound.delegation?.workspaceRef)
        assertTrue(checkNotNull(bound.delegation?.modelLabel).contains(model.modelId))
        assertEquals(Requirement.Confirm, bound.gate(explore))
        assertEquals(Requirement.Confirm, bound.gate(research))
        assertEquals("completed", runTask(explore, delegate = bound).status)
        assertEquals(2, requests)
        assertEquals(listOf("/workspace/src"), reads)
        assertTrue(checkNotNull(bind(table.dropLast(1))).gate(research) is Requirement.Reject)
        assertTrue(checkNotNull(bind(table.drop(1))).gate(explore) is Requirement.Reject)
        assertTrue(checkNotNull(bind(entity = workspace.copy(type = "SSH"))).gate(explore) is Requirement.Reject)
        latest = enabled.copy(searchServices = listOf(SearchServiceOptions.ExaOptions()))
        // Losing the search object only revokes research; supplied text and file access still work.
        assertTrue(bound.gate(research) is Requirement.Reject)
        assertEquals(Requirement.Confirm, bound.gate(review))
        assertEquals(Requirement.Confirm, bound.gate(explore))
        assertTrue(checkNotNull(bind()).gate(research) is Requirement.Reject)
        latest = enabled.copy(providers = listOf(setting.copy(models = listOf(model), baseUrl = "https://new.invalid")))
        assertTrue(bound.gate(review) is Requirement.Reject)
        assertNotEquals(bound.delegation?.scope, bind()?.delegation?.scope)
        latest = enabled.copy(assistants = emptyList())
        assertEquals(Requirement.Confirm, bound.gate(explore))
        chat = chat.choose(SettingsCatalog(latest), Choice.Local(LocalToolOption.Subagents(), false))
        assertTrue(bound.gate(explore) is Requirement.Reject)
        assertNull(bind())
        assertEquals(2, requests)
    }

    @Test
    fun `rebuilt approval follows the conversation snapshot not its folder or live project defaults`() = runBlocking {
        val assistant = Assistant(
            id = parent.assistantId, chatModelId = model.id, streamOutput = false,
            localTools = listOf(LocalToolOption.Subagents()),
        )
        val settings = Settings(assistants = listOf(assistant), providers = listOf(setting.copy(models = listOf(model))))
        val retainedWorkspace = Uuid.random()
        val folder = Project(name = "private folder")
        val original = settings.newConversation(parent.id, assistant.id, folder, model.id).let {
            it.copy(
                config = checkNotNull(it.config).copy(
                    workspaceId = retainedWorkspace,
                    projectPrompt = "private project instructions",
                ),
            )
        }.choose(SettingsCatalog(settings), Choice.Shield(HostAccess.PROBE, retainedWorkspace))
        var live = original
        var childRequests = 0
        suspend fun rebuild() = checkNotNull(bindDelegation(
            resources = settings.localResources(live), conversation = live, parentTools = emptyList(),
            loadWorkspace = { error("no file grants") },
            live = { settings.liveTurn(live, checkNotNull(original.config)) },
            requestMeter = AppRequestMeter,
        ) {
            Script { messages, params ->
                childRequests++
                assertTrue(params.tools.isEmpty())
                assertEquals(model.id, params.model.id)
                assertFalse(messages.toString().contains("private"))
                assertFalse(messages.toString().contains(retainedWorkspace.toString()))
                reply(text("reviewed"))
            }
        })
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, TextGenerationParams(model))
        }
        val input = listOf(UIMessage.system("private project instructions"), UIMessage.user("private parent history"))
        val provider = Script { messages, _ ->
            if (messages.last().role == MessageRole.USER) reply(tool("delegate_task", Json.encodeToString(review)))
            else reply(text("done"))
        }
        val initial = rebuild()
        val request = AgentRequest(provider, setting, input, listOf(initial), stream = false)
        val waiting = runAgent(request, hooks).filterIsInstance<AgentEvent.Finished>().single()
        val approvalId = checkNotNull(waiting.message.getTools().single().interactionId)
        assertEquals(AgentFinishReason.AwaitingApproval(setOf(approvalId)), waiting.reason)
        assertFalse(Json.encodeToString(waiting.message).contains("private project instructions"))
        val pending = original.copy(messageNodes = listOf(waiting.message.toMessageNode()))
        val approved = checkNotNull(pending.withToolApproval(approvalId, ToolApprovalState.Approved))
        suspend fun resume(next: Conversation): UIMessage {
            live = next
            val resumed = request.copy(messages = input + next.currentMessages.single(), tools = listOf(rebuild()))
            return runAgent(resumed, hooks).filterIsInstance<AgentEvent.Finished>().single().message
        }
        val config = checkNotNull(approved.config)
        val pendingFork = checkNotNull(pending.fork(waiting.message.id, emptySet()) { error("no attachments") })
        for (changed in listOf(
            approved.copy(config = config.copy(projectPrompt = "changed")),
            approved.copy(config = config.copy(projectPrompt = null)),
            approved.copy(config = config.copy(workspaceId = Uuid.random())),
            approved.choose(SettingsCatalog(settings), Choice.Shield(HostAccess.OFF, null)),
            checkNotNull(approved.fork(waiting.message.id, emptySet()) { error("no attachments") }),
            checkNotNull(pendingFork.withToolApproval(approvalId, ToolApprovalState.Approved)),
        )) {
            val rejected = resume(changed).getTools().single()
            assertTrue(rejected.approvalState is ToolApprovalState.Denied)
            assertNull(rejected.delegation?.runId)
            assertEquals(0, childRequests)
        }
        val moved = approved.copy(folderId = Uuid.random())
        val completed = resume(moved)
        val result = checkNotNull(completed.getTools().single().subagentResult(completed.id))
        assertEquals("completed", result.status)
        val saved = moved.copy(messageNodes = listOf(completed.toMessageNode()))
        val fork = checkNotNull(saved.fork(completed.id, emptySet()) { error("no attachments") })
        val receipt = checkNotNull(fork.currentMessages.single().subagentTask(0))
        assertEquals(result, receipt.result)
        assertFalse(receipt.canStop)
        val handoff = fork.conversationHandoff().toString()
        assertTrue(handoff.contains(result.runId.toString()) && handoff.contains("reviewed"))
        assertFalse(handoff.contains("private project instructions"))
        assertEquals(1, childRequests)
    }

    @Test
    fun `an error after eight sources remains blocked`() = runBlocking {
        val access = ChildAccess(files = ChildFiles(
            discover = { DiscoveryPage(List(8) { DiscoveryHit("/workspace/src/$it", false, 1) }, 0, false) },
            read = { error("private reason") }, confirmRead = false, cwd = null,
        )) { true }
        val result = runTask(explore, access, script = Script { messages, _ ->
            when (messages.last().getTools().size) {
                0 -> reply(tool("workspace_search", """{"query":"a"}"""))
                1 -> reply(tool("workspace_read_file", """{"path":"/workspace/src/a"}"""))
                else -> reply(text("must not get here"))
            }
        })
        assertEquals(8, result.sources.size)
        assertEquals("blocked", result.status)
        assertEquals(2, result.steps)
        assertFalse(Json.encodeToString(result).contains("private reason"))
    }

    @Test
    fun `target is opt in supports independent model and never silently falls back`() {
        val parentModel = Model("parent")
        val assistant = Assistant(id = parent.assistantId, chatModelId = parentModel.id, localTools = emptyList())
        val childProvider = ProviderSetting.Claude(models = listOf(model))
        val settings = Settings(assistants = listOf(assistant), providers = listOf(setting.copy(models = listOf(parentModel)), childProvider))
        fun Settings.child() = localResources(parent.bindConfig(this)).child
        assertNull(settings.child())
        fun select(id: Uuid?) = settings.copy(assistants = listOf(assistant.copy(localTools = listOf(LocalToolOption.Subagents(id)))))
        assertEquals(parentModel.id, select(null).child()?.model?.id)
        assertNull(select(Uuid.random()).child())
        val explicit = checkNotNull(select(model.id).child())
        assertEquals(childProvider.id, explicit.setting.id)
        assertNotEquals(explicit.bindingId(parent, null, null), target.bindingId(parent, null, null))
    }
}
