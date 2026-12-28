package me.rerere.ai.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolField
import me.rerere.ai.core.typedTool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ContinuationUsage
import me.rerere.ai.ui.executionSourceAt
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.prepareForResume
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isInputRejection
import me.rerere.ai.util.json
import me.rerere.ai.util.parseErrorDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AgentLoopTest {
    private val model = Model(modelId = "test-model")
    private val provider = FakeProvider()
    private val hooks = RecordingHooks(model)

    private fun request(
        messages: List<UIMessage> = listOf(UIMessage.user("hi")),
        tools: List<Tool> = emptyList(),
        stream: Boolean = true,
        maxSteps: Int = 256,
        retry: RetryPolicy = RetryPolicy.NONE,
    ) = AgentRequest(
        provider = provider,
        providerSetting = ProviderSetting.OpenAI(),
        messages = messages,
        tools = tools,
        stream = stream,
        maxSteps = maxSteps,
        retry = retry,
    )

    private suspend fun runToEnd(
        request: AgentRequest = request(),
        hooks: AgentHooks = this.hooks,
    ) = runAgent(request, hooks).toList()

    // 模拟会改内容的输出转换：给这一步新增的文本加后缀，之前步骤的文本不能被重复处理，也不能漏掉
    private val suffixHooks = object : AgentHooks by hooks {
        override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) = message.copy(
            parts = message.parts.mapIndexed { index, part ->
                if (index >= newPartsFrom && part is UIMessagePart.Text) part.copy(text = part.text + "!") else part
            }
        )
    }

    @Test
    fun `transport EOF and length limit never dispatch a partial batch`() = runTest {
        var calls = 0
        val write = tool("write") { calls++; ok() }
        provider.stream { toolCall("a", "write"); emit(StreamChunk.Finish(protocolCompleted = false)) }
        assertTrue(runCatching { runToEnd(request(tools = listOf(write))) }.exceptionOrNull() is IOException)
        provider.stream { toolCall("b", "write"); emit(StreamChunk.Finish("max_tokens")) }
        assertEquals(AgentFinishReason.Truncated, runToEnd(request(tools = listOf(write))).finished().reason)
        assertEquals(0, calls)
    }

    @Test
    fun `failed persistence barrier prevents dispatch and orphaned attempt needs a fresh decision`() = runTest {
        var calls = 0
        val write = tool("write") { calls++; ok() }
        provider.stream { toolCall("a", "write"); finish() }
        var atBarrier: UIMessage? = null
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) {
                if (message.tool("a").outcomeUnknown) {
                    atBarrier = message
                    throw IOException("storage offline")
                }
            }
        }
        val failure = runCatching { runToEnd(request(tools = listOf(write)), storage) }.exceptionOrNull()
        assertEquals("storage offline", failure?.message)
        val saved = checkNotNull(atBarrier)
        val restarted = runToEnd(request(messages = listOf(saved), tools = listOf(write))).finished()
        restarted.assertWaitingFor("a")
        assertEquals(0, calls)
    }

    @Test
    fun `resume keeps completed output and rolls back uncommitted text only`() = runTest {
        var calls = 0
        val read = tool("read") { calls++; ok() }
        provider.stream { toolCall("a", "read"); finish() }
        provider.stream { text("draft"); throw IOException("offline") }
        val events = mutableListOf<AgentEvent>()
        assertTrue(runCatching { runAgent(request(tools = listOf(read)), hooks).toList(events) }.isFailure)
        val interrupted = (events.last() as AgentEvent.MessageUpdated).message.copy(stopReason = AssistantStopReason.ERROR)
        val safe = checkNotNull(interrupted.prepareForResume())
        assertEquals(listOf(interrupted.tool("a")), safe.parts)
        provider.stream { text("answer"); finish() }
        val done = runToEnd(request(messages = listOf(safe), tools = listOf(read))).finished().message
        assertEquals(safe.id, done.id)
        assertEquals(1, calls)
        assertEquals(listOf("answer"), done.texts())
        assertNull(done.prepareForResume())
    }

    @Test
    fun `reply without tool calls completes after one request`() = runTest {
        provider.stream {
            text("hello")
            finish()
        }

        val events = runToEnd()

        val finished = events.finished()
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("hello"), finished.message.texts())
        assertEquals(MessageRole.ASSISTANT, finished.message.role)
        assertEquals(model.id, finished.message.modelId)
        assertNotNull(finished.message.finishedAt)
        assertEquals(1, provider.requests.size)
        // 第一步还没有内容的助手消息不能发给模型
        assertEquals(listOf(MessageRole.USER), hooks.prepared.single().map { it.role })
        assertEquals(setOf(finished.message.id), events.messageIds())
    }

    @Test
    fun `tool results go back to the model inside the same assistant message`() = runTest {
        val received = mutableListOf<JsonElement>()
        val search = tool("search") { args ->
            received += args
            listOf(UIMessagePart.Text("result"))
        }
        provider.stream {
            toolCall("call-1", "search", """{"q":"kotlin"}""")
            finish()
        }
        provider.stream {
            text("answer")
            finish()
        }

        val finished = runToEnd(request(tools = listOf(search))).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals("kotlin", received.single().jsonObject["q"]?.jsonPrimitive?.content)
        assertEquals("result", finished.message.tool("call-1").outputText())
        assertEquals(listOf("answer"), finished.message.texts())
        // 第二步发给模型的是带工具结果的同一条助手消息，工具声明来自 AgentRequest
        val second = provider.requests[1]
        assertEquals(finished.message.id, second.messages.last().id)
        assertTrue(second.messages.last().tool("call-1").isExecuted)
        assertEquals(listOf("search"), second.params.tools.map { it.name })
        // 第二步新生成的 part 从工具调用之后开始
        assertEquals(listOf(0, 1), hooks.newPartsFrom)
    }

    @Test
    fun `only a missing owner maps to legacy local ownership`() = runTest {
        val legacy = json.decodeFromString<UIMessagePart.Tool>(
            """{"toolCallId":"legacy","toolName":"write","input":"{}","approvalState":{"type":"approved"}}""",
        )
        assertEquals(ToolExecutionOwner.RIKKAHUB_LOCAL, legacy.owner)
        assertTrue(legacy.canResumeExecution)
        var executions = 0
        val local = tool("write", needsApproval = true) { executions++; ok() }
        provider.stream { text("done"); finish() }
        val reply = runToEnd(request(messages = listOf(assistant(legacy)), tools = listOf(local))).finished().message
        assertEquals(1, executions)
        assertTrue(reply.tool("legacy").isExecuted)

        for (value in listOf("\"FUTURE_AGENT\"", "null", "false", "{}")) {
            val unknown = json.decodeFromString<UIMessagePart.Tool>(
                """{"toolCallId":"unknown","toolName":"write","input":"{}","owner":$value}""",
            )
            assertEquals(ToolExecutionOwner.UNKNOWN, unknown.owner)
            assertFalse(unknown.canResumeExecution)
            assertEquals(unknown, json.decodeFromString<UIMessagePart.Tool>(json.encodeToString(unknown)))
        }
    }

    @Test
    fun `same-name nonlocal tools never touch the local policy or executor after dispatch resume or retry`() = runTest {
        var lookups = 0
        var executions = 0
        val local = tool("write") { executions++; ok() }.copy(needsApproval = { lookups++; true })
        val mirrored = listOf("ACP_REMOTE_AGENT", "FUTURE_AGENT", "ACP_CLIENT_BRIDGE", "SUBAGENT").map { owner ->
            json.decodeFromString<UIMessagePart.Tool>(
                """{"toolCallId":"$owner","toolName":"write","input":"{}","owner":"$owner"}""",
            )
        }
        provider.result(assistant(*mirrored.toTypedArray()))
        val fresh = runToEnd(request(tools = listOf(local), stream = false)).finished()
        assertEquals(AgentFinishReason.Completed, fresh.reason)
        assertEquals(mirrored.map { it.owner }, fresh.message.getTools().map { it.owner })
        assertTrue(fresh.message.getTools().none { it.isPending || it.isExecuted })
        assertEquals(0, executions)

        val interrupted = fresh.message.copy(
            parts = listOf(notice("checkpoint")) + fresh.message.getTools().mapIndexed { index, call ->
                call.copy(
                    approvalState = if (index % 2 == 0) ToolApprovalState.Pending else ToolApprovalState.Approved,
                    outcomeUnknown = index % 2 == 0,
                )
            },
            committedPartCount = mirrored.size + 1,
            stopReason = AssistantStopReason.ERROR,
        )
        val resume = checkNotNull(interrupted.prepareForResume())
        assertEquals(interrupted.getTools(), resume.getTools())
        assertEquals(AssistantStopReason.RUNNING, resume.stopReason)
        provider.stream { text("draft"); throw IOException("retry") }
        provider.stream { text("done"); finish() }
        val retried = runToEnd(request(
            messages = listOf(UIMessage.user("hi"), resume),
            tools = listOf(local),
            retry = RetryPolicy(maxRetries = 1),
        ))
        assertEquals(1, retried.filterIsInstance<AgentEvent.Retrying>().size)
        assertEquals(resume.getTools(), retried.finished().message.getTools())
        assertTrue(provider.requests.takeLast(2).all { req -> req.messages.none { it.getTools().isNotEmpty() } })
        assertEquals(0, lookups)
        assertEquals(0, executions)
    }

    @Serializable
    private data class Lookup(@SerialName("item_id") val id: String, val limit: Int = 2)

    @Test
    fun `typed calls validate before approval and coexist with raw calls on resume`() = runTest {
        val approved = mutableListOf<Lookup>()
        val executed = mutableListOf<Lookup>()
        val lookup = typedTool(
            name = "lookup",
            description = "test",
            serializer = Lookup.serializer(),
            fields = mapOf("item_id" to ToolField("ID"), "limit" to ToolField("Count", 1..5)),
            approvalPolicy = { args ->
                approved += args
                ApprovalGate.Requirement.Confirm
            },
        ) { args ->
            executed += args
            ok()
        }
        var rawCalls = 0
        val tools = listOf(lookup, tool("raw") { rawCalls++; ok() })
        provider.stream {
            toolCall("bad", "lookup", """{"item_id":"private","limit":99}""")
            toolCall("good", "lookup", """{"item_id":"abc","extra":42}""")
            toolCall("raw", "raw")
            finish()
        }
        val waiting = runToEnd(request(tools = tools)).finished()
        waiting.assertWaitingFor("good")
        val error = waiting.message.tool("bad").outputText()
        assertTrue(error.contains("limit must be in 1..5"))
        assertFalse(error.contains("private"))
        assertEquals(listOf(Lookup("abc")), approved)
        assertTrue(executed.isEmpty())
        assertEquals(0, rawCalls)

        provider.stream { text("done"); finish() }
        val resumed = waiting.message.withApproval("good", ToolApprovalState.Approved)
        val done = runToEnd(request(messages = listOf(resumed), tools = tools)).finished()
        assertEquals(AgentFinishReason.Completed, done.reason)
        assertEquals(listOf(Lookup("abc"), Lookup("abc")), approved)
        assertEquals(listOf(Lookup("abc")), executed)
        assertEquals(1, rawCalls)
    }

    @Test
    fun `a tool needing approval holds back the whole batch`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("write", needsApproval = true) {
                executed += "write"
                ok()
            },
            tool("read") {
                executed += "read"
                ok()
            },
        )
        provider.stream {
            toolCall("call-1", "write")
            toolCall("call-2", "read")
            finish()
        }

        val finished = runToEnd(request(tools = tools)).finished()

        finished.assertWaitingFor("call-1")
        assertEquals(ToolApprovalState.Pending, finished.message.tool("call-1").approvalState)
        assertEquals(ToolApprovalState.Auto, finished.message.tool("call-2").approvalState)
        assertTrue(executed.isEmpty())
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `resuming after approval runs every remaining tool in call order`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("write", needsApproval = true) {
                executed += "write"
                ok()
            },
            tool("read") {
                executed += "read"
                ok()
            },
        )
        val user = UIMessage.user("hi")
        provider.stream {
            toolCall("call-1", "write")
            toolCall("call-2", "read")
            finish()
        }
        val waiting = runToEnd(request(messages = listOf(user), tools = tools)).finished().message

        provider.stream {
            text("done")
            finish()
        }
        val approved = waiting.withApproval("call-1", ToolApprovalState.Approved)
        val finished = runToEnd(request(messages = listOf(user, approved), tools = tools)).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("write", "read"), executed)
        assertEquals(waiting.id, finished.message.id)
        assertTrue(provider.requests[1].messages.last().getTools().all { it.isExecuted })
    }

    @Test
    fun `resuming re-checks approval for tools that have not been decided`() = runTest {
        var executed = false
        val tools = listOf(tool("shell", needsApproval = true) {
            executed = true
            ok()
        })
        val message = assistant(UIMessagePart.Tool("call-1", "shell", "{}"))

        val finished = runToEnd(request(messages = listOf(UIMessage.user("hi"), message), tools = tools)).finished()

        finished.assertWaitingFor("call-1")
        assertFalse(executed)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `denied and answered tools get outputs without executing`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("ask_user", needsApproval = true) {
                executed += "ask_user"
                ok()
            },
            tool("delete", needsApproval = true) {
                executed += "delete"
                ok()
            },
        )
        val message = assistant(
            UIMessagePart.Tool("call-1", "ask_user", "{}", approvalState = ToolApprovalState.Answered("blue")),
            UIMessagePart.Tool("call-2", "delete", "{}", approvalState = ToolApprovalState.Denied("too risky")),
        )
        provider.stream {
            text("ok")
            finish()
        }

        val finished = runToEnd(request(messages = listOf(UIMessage.user("hi"), message), tools = tools)).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals("blue", finished.message.tool("call-1").outputText())
        assertTrue(finished.message.tool("call-2").outputText().contains("too risky"))
        assertTrue(executed.isEmpty())
        // 没有真正运行的工具不计时
        assertNull(finished.message.tool("call-1").startedAt)
        assertNull(finished.message.tool("call-2").startedAt)
    }

    @Test
    fun `delegates checkpoint two in flight and stop cannot replay a paid call`() = runTest {
        val runs = mutableListOf<DelegatedRun>()
        var durable: UIMessage? = null
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) { durable = message }
        }
        val gates = List(3) { CompletableDeferred<Unit>() }
        val delegate = tool("delegate") {
            val run = checkNotNull(currentCoroutineContext()[DelegatedRun])
            val saved = checkNotNull(durable)
            assertEquals(saved.id, run.parentId)
            assertTrue(saved.getTools().single { it.delegation?.runId == run.runId }.outcomeUnknown)
            runs += run
            gates[runs.lastIndex].await()
            ok()
        }.copy(delegation = DelegationPolicy("scope", 3))
        val tools = listOf(delegate)
        provider.stream { repeat(4) { toolCall("$it", "delegate") }; finish() }
        val waiting = runToEnd(request(tools = tools)).finished()
        waiting.assertWaitingFor("0", "1", "2")
        assertTrue(waiting.message.tool("3").outputText().contains("budget exhausted"))
        val ready = (0..2).fold(waiting.message) { msg, i -> msg.withApproval("$i", ToolApprovalState.Approved) }
        val job = launch { runToEnd(request(messages = listOf(ready), tools = tools), storage) }
        testScheduler.runCurrent()
        assertEquals(2, runs.size)
        gates[1].complete(Unit)
        testScheduler.runCurrent()
        assertEquals(3, runs.map { it.runId }.distinct().size)
        job.cancelAndJoin()
        val stopped = checkNotNull(durable).copy(stopReason = AssistantStopReason.CANCELLED)
        val restored = json.decodeFromString<UIMessage>(json.encodeToString(stopped)).prepareForResume()!!
        assertTrue(restored.tool("1").isExecuted)
        assertTrue(restored.tool("0").isPending && restored.tool("2").isPending)
        provider.stream { text("done"); finish() }
        val result = runToEnd(request(messages = listOf(restored), tools = tools)).finished().message
        assertEquals(3, runs.size)
        assertTrue(result.tool("0").outcomeUnknown)
        assertTrue(result.tool("0").outputText().contains("budget exhausted"))
    }

    @Test
    fun `delegation denies stale approval and never starts before durable checkpoint`() = runTest {
        var calls = 0
        val tool = tool("delegate") { calls++; ok() }.copy(delegation = DelegationPolicy("old", 4))
        provider.stream { toolCall("d", "delegate"); finish() }
        val waiting = runToEnd(request(tools = listOf(tool))).finished().message
        val approved = waiting.withApproval("d", ToolApprovalState.Approved)
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) {
                if (message.tool("d").outcomeUnknown) throw IOException("barrier")
            }
        }
        val failure = runCatching { runToEnd(request(listOf(approved), listOf(tool)), storage) }.exceptionOrNull()
        assertEquals("barrier", failure?.message)
        provider.stream { text("done"); finish() }
        val changed = tool.copy(delegation = DelegationPolicy("new", 4))
        val denied = runToEnd(request(listOf(approved), listOf(changed))).finished().message.tool("d")
        assertTrue(denied.outputText().contains("scope changed"))
        assertEquals(0, calls)
        val modified = approved.copy(parts = listOf(approved.tool("d").copy(input = """{"task":"changed"}""")))
        provider.stream { text("done"); finish() }
        val altered = runToEnd(request(listOf(modified), listOf(tool))).finished().message.tool("d")
        assertTrue(altered.outputText().contains("scope changed"))
        assertEquals(0, calls)
        assertFalse(json.encodeToString(UIMessagePart.Tool("id", "normal", "{}")).contains("delegation"))
    }

    private fun read(name: String, execute: suspend () -> List<UIMessagePart>) =
        Tool(name, name, isReadOnly = true, parallelRead = { true }) { execute() }

    @Test
    fun `bounded reads refill in completion order but preserve part order and drain before writing`() = runTest {
        val saved = mutableListOf<UIMessage>()
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) { saved += message }
        }
        val gates = List(5) { CompletableDeferred<Unit>() }
        val started = mutableListOf<Int>()
        val reads = gates.indices.map { n ->
            read("read$n") {
                started += n
                gates[n].await()
                if (n == 2) error("read failed")
                listOf(UIMessagePart.Text("result$n"))
            }
        }
        var writeBarrier: UIMessage? = null
        val write = tool("write") { writeBarrier = saved.last(); ok() }.copy(parallelRead = { true })
        provider.stream {
            repeat(4) { toolCall("$it", "read$it") }
            toolCall("w", "write")
            toolCall("4", "read4")
            finish()
        }
        provider.stream { text("done"); finish() }
        val job = launch { runToEnd(request(tools = reads + write), storage) }
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 2), started)
        gates[2].complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf(0, 1, 2, 3), started)
        assertTrue(saved.last().tool("2").outputText().contains("read failed"))
        assertFalse(saved.last().tool("0").isExecuted)
        gates[3].complete(Unit)
        gates[1].complete(Unit)
        testScheduler.runCurrent()
        assertNull(writeBarrier)
        gates[0].complete(Unit)
        testScheduler.runCurrent()
        val barrier = checkNotNull(writeBarrier)
        assertTrue(barrier.tool("w").outcomeUnknown)
        assertTrue(barrier.getTools().take(4).all { it.isExecuted })
        assertNull(barrier.tool("4").startedAt)
        assertTrue(saved.last().tool("w").isExecuted)
        gates[4].complete(Unit)
        job.join()
        val result = provider.requests.last().messages.last()
        assertEquals(listOf("0", "1", "2", "3", "w", "4"), result.getTools().map { it.toolCallId })
        assertEquals("result0", result.tool("0").outputText())
        assertEquals("result3", result.tool("3").outputText())
    }

    @Test
    fun `stop cancels active reads and resume skips the out of order durable result`() = runTest {
        var slowCalls = 0
        var fastCalls = 0
        var cancelled = false
        val tools = listOf(
            read("slow") {
                if (++slowCalls == 1) try { awaitCancellation() } finally { cancelled = true }
                ok()
            },
            read("fast") { fastCalls++; ok() },
        )
        var durable: UIMessage? = null
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) { durable = message }
        }
        provider.stream { toolCall("a", "slow"); toolCall("b", "fast"); finish() }
        val job = launch { runToEnd(request(tools = tools), storage) }
        testScheduler.runCurrent()
        job.cancelAndJoin()
        assertTrue(cancelled)
        val interrupted = checkNotNull(durable).copy(stopReason = AssistantStopReason.CANCELLED)
        assertFalse(interrupted.tool("a").isExecuted)
        assertTrue(interrupted.tool("b").isExecuted)
        provider.stream { text("done"); finish() }
        val resume = checkNotNull(interrupted.prepareForResume())
        val done = runToEnd(request(messages = listOf(resume), tools = tools)).finished()
        assertEquals(AgentFinishReason.Completed, done.reason)
        assertEquals(2, slowCalls)
        assertEquals(1, fastCalls)
    }

    @Test
    fun `failed read checkpoint cancels siblings and prevents the next write`() = runTest {
        var cancelled = false
        var writes = 0
        val tools = listOf(
            read("slow") { try { awaitCancellation() } finally { cancelled = true } },
            read("fast") { ok() },
            tool("write") { writes++; ok() },
        )
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) {
                if (message.tool("b").isExecuted) throw IOException("checkpoint")
            }
        }
        provider.stream { toolCall("a", "slow"); toolCall("b", "fast"); toolCall("w", "write"); finish() }
        val failure = runCatching { runToEnd(request(tools = tools), storage) }.exceptionOrNull()
        assertEquals("checkpoint", failure?.message)
        assertTrue(cancelled)
        assertEquals(0, writes)
    }

    @Test
    fun `restored approval cannot dispatch a replacement with the same name`() = runTest {
        var calls = 0
        val write = tool("write", true) { calls++; ok() }.copy(executionScope = "original")
        provider.stream { toolCall("w", "write"); finish() }
        val waiting = runToEnd(request(tools = listOf(write))).finished().message
        assertEquals("original", waiting.tool("w").executionScope)
        val approved = waiting.withApproval("w", ToolApprovalState.Approved)
        provider.stream { usage(25, 2); finish() }
        val destination = ProviderSetting.OpenAI(name = "empty response channel")
        val result = runToEnd(request(messages = listOf(approved), tools = listOf(write.copy(executionScope = "other")))
            .copy(providerSetting = destination)).finished()
        assertEquals(destination.id, result.message.lastRequestSource?.providerId)
        assertEquals(25, result.message.lastRequestUsage()?.promptTokens)
        assertTrue(result.message.tool("w").approvalState is ToolApprovalState.Denied)
        assertEquals(waiting.executionSegments, result.message.executionSegments) // empty response from a different target
        assertEquals(0, calls)
    }

    @Test
    fun `pending approval holds parallel reads and failed write barrier never dispatches`() = runTest {
        var reads = 0
        var writes = 0
        val tools = listOf(read("read") { reads++; ok() }, tool("write", true) { writes++; ok() })
        provider.stream { toolCall("a", "read"); toolCall("b", "read"); toolCall("w", "write"); finish() }
        val waiting = runToEnd(request(tools = tools)).finished()
        waiting.assertWaitingFor("w")
        assertEquals(0, reads)
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) {
                if (message.tool("w").outcomeUnknown) throw IOException("write barrier")
            }
        }
        val approved = waiting.message.withApproval("w", ToolApprovalState.Approved)
        val failure = runCatching {
            runToEnd(request(messages = listOf(approved), tools = tools), storage)
        }.exceptionOrNull()
        assertEquals("write barrier", failure?.message)
        assertEquals(2, reads)
        assertEquals(0, writes)
    }

    @Test
    fun `stopping during tool execution keeps results of tools that already ran`() = runTest {
        val secondStarted = CompletableDeferred<Unit>()
        val tools = listOf(
            tool("first") { listOf(UIMessagePart.Text("first done")) },
            tool("second") {
                secondStarted.complete(Unit)
                awaitCancellation()
            },
        )
        provider.stream {
            toolCall("call-1", "first")
            toolCall("call-2", "second")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch { runAgent(request(tools = tools), hooks).toList(events) }
        secondStarted.await()
        job.cancelAndJoin()

        val last = (events.last() as AgentEvent.MessageUpdated).message
        assertEquals("first done", last.tool("call-1").outputText())
        assertNotNull(last.tool("call-1").startedAt)
        assertNotNull(last.tool("call-1").finishedAt)
        assertFalse(last.tool("call-2").isExecuted)
        // 开始执行时就写入了 startedAt，界面能实时计时
        assertNotNull(last.tool("call-2").startedAt)
        assertNull(last.tool("call-2").finishedAt)
    }

    @Test
    fun `tool failures are reported to the model and the run continues`() = runTest {
        val tools = listOf(tool("broken") { throw IllegalStateException("disk full") })
        provider.stream {
            toolCall("call-1", "broken")
            finish()
        }
        provider.stream {
            text("sorry")
            finish()
        }

        val finished = runToEnd(request(tools = tools)).finished()

        val output = finished.message.tool("call-1").outputText()
        assertTrue(output.contains("IllegalStateException"))
        assertTrue(output.contains("disk full"))
        assertEquals(AgentFinishReason.Completed, finished.reason)
    }

    @Test
    fun `malformed arguments reject the entire batch before dispatch`() = runTest {
        var executed = false
        val tools = listOf(tool("search") {
            executed = true
            ok()
        })
        provider.stream {
            toolCall("call-1", "search", "{bad")
            toolCall("call-2", "missing")
            finish()
        }
        provider.stream {
            text("ok")
            finish()
        }

        val error = runCatching { runToEnd(request(tools = tools)) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("Invalid tool arguments JSON for search"))
        assertFalse(executed)
    }

    @Test
    fun `a tool returning nothing still counts as executed and does not run again`() = runTest {
        var runs = 0
        val tools = listOf(tool("silent") {
            runs++
            emptyList()
        })
        provider.stream {
            toolCall("call-1", "silent")
            finish()
        }
        provider.stream {
            toolCall("call-2", "silent")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = tools)).finished().message

        assertEquals(2, runs)
        assertTrue(message.getTools().all { it.isExecuted })
    }

    @Test
    fun `pausing after tools ends the run before the next request and a rerun continues`() = runTest {
        val pausing = object : AgentHooks by hooks {
            val asked = mutableListOf<UIMessage>()

            override suspend fun shouldPause(message: UIMessage): Boolean {
                asked += message
                return true
            }
        }
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }

        val paused = runToEnd(request(tools = listOf(tool("search"))), pausing).finished()

        assertEquals(AgentFinishReason.Paused, paused.reason)
        assertTrue(paused.message.tool("call-1").isExecuted)
        assertEquals(1, provider.requests.size)
        assertTrue(pausing.asked.single().tool("call-1").isExecuted)

        // 接着这条消息再运行：工具已经执行完，不会还没请求模型就再次暂停
        provider.stream {
            text("done")
            finish()
        }
        val finished = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), paused.message), tools = listOf(tool("search"))),
            pausing,
        ).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("done"), finished.message.texts())
        assertEquals(1, pausing.asked.size)
    }

    @Test
    fun `step limit ends the run after the last request's tools are executed`() = runTest {
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }

        val finished = runToEnd(request(tools = listOf(tool("search")), maxSteps = 1)).finished()

        assertEquals(AgentFinishReason.StepLimitReached, finished.reason)
        assertTrue(finished.message.tool("call-1").isExecuted)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `finishStep only has to process the parts produced by the current step`() = runTest {
        provider.stream {
            text("checking")
            toolCall("call-1", "search")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), suffixHooks).finished().message

        assertEquals(listOf("checking!", "done!"), message.texts())
        // 下一步发给模型的是处理后的内容
        assertEquals(listOf("checking!"), provider.requests[1].messages.last().texts())
    }

    @Test
    fun `preview output is only emitted and never merged back into the step`() = runTest {
        val previewHooks = object : AgentHooks by hooks {
            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) = message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Text) part.copy(text = part.text.uppercase()) else part
                }
            )
        }
        provider.stream {
            emit(StreamChunk.TextStart("text"))
            emit(StreamChunk.TextDelta("text", "hel"))
            emit(StreamChunk.TextDelta("text", "lo"))
            emit(StreamChunk.TextEnd("text"))
            finish()
        }

        val events = runToEnd(hooks = previewHooks)

        val previews = events.filterIsInstance<AgentEvent.MessageUpdated>().dropLast(1).map { it.message.texts() }
        assertTrue(listOf("HEL") in previews)
        assertTrue(listOf("HELLO") in previews)
        // 这一步结束时拿到的是原始内容，预览时的改动不会混进去
        assertEquals(listOf("hello"), events.finished().message.texts())
    }

    @Test
    fun `signed parts survive tool barriers and the next step in one reply`() = runTest {
        val saved = mutableListOf<UIMessage>()
        val storage = object : AgentHooks by hooks {
            override suspend fun onCheckpoint(message: UIMessage) {
                saved += message
            }
        }
        val origin = buildJsonObject { put("signature_origin", "fixture") }
        val signature = buildJsonObject { put("thoughtSignature", "signed-1") }
        val encrypted = buildJsonObject { put("encrypted_content", "sealed-2") }
        provider.stream {
            emit(StreamChunk.ReasoningStart("r", metadata = origin))
            emit(StreamChunk.ReasoningDelta("r", "first"))
            emit(StreamChunk.ReasoningEnd("r", metadata = signature))
            toolCall("call", "write")
            text("trailing")
            finish()
        }
        provider.stream {
            // A provider can reuse a stream-local block ID in the next request.
            emit(StreamChunk.ReasoningStart("r"))
            emit(StreamChunk.ReasoningDelta("r", "second"))
            emit(StreamChunk.ReasoningEnd("r", metadata = encrypted))
            text("answer")
            finish()
        }
        val atDispatch = mutableListOf<UIMessage>()
        val write = tool("write") { atDispatch += saved.last(); ok() }
        val final = runToEnd(request(tools = listOf(write)), storage).finished().message

        assertEquals(listOf(false, true, false, false), saved.map { it.tool("call").outcomeUnknown })
        assertEquals(listOf(false, false, true, true), saved.map { it.tool("call").isExecuted })
        assertEquals(listOf(saved[1]), atDispatch)
        assertEquals(listOf(3, 3, 3, 5), saved.map { it.committedPartCount })
        assertEquals(saved[2], provider.requests[1].messages.last())
        assertEquals(saved.last(), final)
        saved.forEach { message ->
            assertEquals(final.id, message.id)
            assertEquals(1, message.tool("call").stepIndex)
            assertEquals(1, message.tool("call").followingPartCount)
            val first = message.parts.first() as UIMessagePart.Reasoning
            assertEquals("signed-1", first.metadata?.get("thoughtSignature")?.jsonPrimitive?.content)
            assertEquals("fixture", first.metadata?.get("signature_origin")?.jsonPrimitive?.content)
        }
        assertEquals(encrypted, final.parts[3].metadata)
        assertEquals(listOf("trailing", "answer"), final.texts())
    }

    @Test
    fun `missing final usage never reuses the tool step as the window`() = runTest {
        for (stream in listOf(true, false)) {
            if (stream) {
                provider.stream { toolCall("a", "search"); usage(60, 4); usage(60, 4); finish() }
                provider.stream { text("done"); finish() }
            } else {
                provider.result(assistant(UIMessagePart.Tool("a", "search", "{}")), TokenUsage(60, 4, totalTokens = 64))
                provider.result(UIMessage.assistant("done"))
            }
            val message = runToEnd(request(tools = listOf(tool("search")), stream = stream)).finished().message
            assertEquals(2, message.stepCount)
            assertEquals(64, message.usage?.totalTokens)
            assertEquals(true, message.usage?.partial)
            assertNull(message.lastUsage)
            assertNull(message.contextTokens())
        }
    }

    @Test
    fun `usage accumulates across steps while context tokens follow the last request`() = runTest {
        provider.stream {
            toolCall("call-1", "search")
            usage(100, 10)
            finish()
        }
        provider.stream {
            text("answer")
            usage(150, 20)
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search")))).finished().message

        assertEquals(250, message.usage?.promptTokens)
        assertEquals(30, message.usage?.completionTokens)
        assertEquals(TokenUsage(promptTokens = 150, completionTokens = 20, totalTokens = 170), message.lastUsage)
        assertEquals(2, message.stepCount)
        assertNotNull(message.generationTimeMs)
    }

    @Test
    fun `explicit input rejection reprojects once without rerunning a committed tool or draining notices`() = runTest {
        var writes = 0
        var drains = 0
        var recoveries = 0
        val rejected = json.parseToJsonElement("""{"error":{"code":"context_length_exceeded","message":"too large"}}""").parseErrorDetail()
        val recovering = object : AgentHooks by hooks {
            override suspend fun pendingParts(): List<UIMessagePart> { drains++; return emptyList() }
            override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest): StepRequest {
                recoveries++
                assertEquals("ok", messages.last().tool("call").outputText())
                return rejected.copy(messages = messages.drop(1), windowKey = "changed")
            }
        }
        provider.stream { toolCall("call", "write"); finish() }
        provider.stream { throw rejected }
        provider.stream { text("done"); finish() }
        val result = runToEnd(request(listOf(UIMessage.user("old"), UIMessage.user("current")),
            tools = listOf(tool("write") { writes++; ok() }), retry = RetryPolicy.NETWORK), recovering).finished().message
        assertEquals(1, writes)
        assertEquals(1, recoveries)
        assertEquals(2, drains)
        assertEquals(2, result.stepCount)
        assertEquals("changed", result.windowKey)
        assertEquals("current", provider.requests.last().messages.first().toText())
    }

    @Test
    fun `raw HTTP errors require a matching status before input recovery`() {
        fun rejected(status: Int) = HttpException("prompt is too long", rawHttpStatus = status).isInputRejection()
        assertTrue(rejected(400))
        assertTrue(rejected(422))
        assertFalse(rejected(502))
    }

    @Test
    fun `nonstreaming input recovery retains the tool table and never retries a failed recovery`() = runTest {
        val rejected = HttpException("Failed to get response: 400 {\"code\":\"context_length_exceeded\"}", rawHttpStatus = 400)
        var attempts = 0
        val table = listOf(tool("read") { ok() })
        val failing = object : Provider<ProviderSetting> by provider {
            override suspend fun generateText(
                providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams,
            ): TextGenerationResult {
                assertTrue(params.tools === table)
                if (++attempts == 1) throw rejected
                assertEquals(1, messages.size)
                throw IOException("offline")
            }
        }
        val recovering = object : AgentHooks by hooks {
            override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest) =
                rejected.copy(messages = messages.takeLast(1))
        }
        val input = request(listOf(UIMessage.user("old"), UIMessage.user("current")), tools = table,
            stream = false, retry = RetryPolicy.NETWORK).copy(provider = failing)
        assertTrue(runCatching { runToEnd(input, recovering) }.exceptionOrNull() is IOException)
        assertEquals(2, attempts)
    }

    @Test
    fun `no input recovery after a chunk or unrelated error and no unchanged or second retry`() = runTest {
        var calls = 0
        val recovering = object : AgentHooks by hooks {
            override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest): StepRequest {
                calls++
                return if (calls == 1) rejected else rejected.copy(messages = messages.drop(1))
            }
        }
        val limit = HttpException("prompt is too long: 12345 tokens")
        val other = HttpException("rate limit exceeded")
        suspend fun attempt(error: Exception) {
            assertEquals(error, runCatching { runToEnd(request(listOf(UIMessage.user("old"), UIMessage.user("q"))), recovering) }.exceptionOrNull())
        }
        provider.stream { text("partial"); throw limit }
        attempt(limit)
        provider.stream { throw other }
        attempt(other)
        assertEquals(0, calls)
        provider.stream { throw limit }
        attempt(limit)
        assertEquals(3, provider.requests.size)
        provider.stream { throw limit }
        provider.stream { throw limit }
        attempt(limit)
        assertEquals(2, calls)
        assertEquals(5, provider.requests.size)
    }

    @Test
    fun `stream retry starts the step over and keeps the message id`() = runTest {
        provider.stream {
            text("partial")
            throw IOException("connection reset")
        }
        provider.stream {
            text("full")
            finish()
        }

        val events = runToEnd(request(retry = RetryPolicy.NETWORK))

        val retrying = events.filterIsInstance<AgentEvent.Retrying>().single()
        assertEquals(1, retrying.attempt.retry)
        assertEquals(3, retrying.attempt.maxRetries)
        val finished = events.finished()
        assertEquals(listOf("full"), finished.message.texts())
        val updates = events.filterIsInstance<AgentEvent.MessageUpdated>()
        assertTrue(updates.dropLast(1).all { it.message.executionSegments.isEmpty() })
        assertEquals(1, finished.message.executionSegments.single().endExclusive)
        assertEquals(setOf(finished.message.id), events.messageIds())
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `failures in the collector are not retried as network errors`() = runTest {
        provider.stream {
            text("hello")
            finish()
        }

        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NETWORK), hooks).collect { event ->
                if (event is AgentEvent.MessageUpdated) throw IOException("ui failed")
            }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("ui failed", error?.message)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `errors other than network failures are not retried`() = runTest {
        provider.stream { throw IllegalArgumentException("bad request") }

        val error = runCatching { runToEnd(request(retry = RetryPolicy.NETWORK)) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `repeated resumes keep a run together but replacing its endpoint starts a fresh nonstream suffix`() = runTest {
        val a = ProviderSetting.OpenAI(name = "A")
        val batch = request(tools = listOf(tool("lookup")), maxSteps = 1).copy(providerSetting = a)
        provider.stream { toolCall("reused", "lookup"); text("first"); finish() }
        val once = checkNotNull(runToEnd(batch).finished().message.prepareForResume())
        provider.stream { toolCall("reused", "lookup"); text("second"); finish() }
        val twice = checkNotNull(runToEnd(batch.copy(messages = batch.messages + once, providerSetting = a.copy(name = "renamed")))
            .finished().message.prepareForResume())
        assertEquals(listOf(2, 4), twice.resumePoints.map { it.throughParts })
        assertEquals("A", twice.executionSegments.single().source.providerName)
        assertEquals(listOf(1, 2), twice.getTools().map { it.stepIndex })
        assertTrue(twice.getTools().all { it.isExecuted })
        val b = a.copy(baseUrl = "https://replacement.example")
        provider.result(UIMessage.assistant("third"))
        val done = runToEnd(batch.copy(providerSetting = b, messages = batch.messages + twice, stream = false)).finished().message
        assertEquals(listOf("first", "second", "third"), done.texts())
        assertEquals(listOf(0, 4), done.executionSegments.map { it.start })
        assertEquals(twice.parts, done.parts.take(4))
        assertFalse(checkNotNull(done.executionSourceAt(3)).sameTarget(checkNotNull(done.lastRequestSource)))
    }

    @Test
    fun `a continuation reports the last request separately and never calibrates the original input`() = runTest {
        val measured = object : AgentHooks by hooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                hooks.prepareStep(messages).copy(windowKey = "initial", estimatedInput = 10)
        }
        provider.stream {
            text("result")
            usage(30, 8)
            emit(StreamChunk.Finish("stop", continuation = ContinuationUsage(TokenUsage(20, 6))))
        }
        val done = runToEnd(hooks = measured).finished().message
        assertEquals(30, done.usage?.promptTokens)
        assertEquals(20, done.lastRequestUsage()?.promptTokens)
        assertEquals(model.id, done.lastRequestSource?.modelId)
        assertNull(done.windowKey)
        assertNull(done.estimatedInput)
    }

    @Test
    fun `non-streaming steps merge into the same message`() = runTest {
        provider.result(
            assistant(UIMessagePart.Text("let me search"), UIMessagePart.Tool("call-1", "search", "{}")),
            usage = TokenUsage(promptTokens = 10, completionTokens = 2),
        )
        provider.result(
            UIMessage.assistant("answer"),
            usage = TokenUsage(promptTokens = 20, completionTokens = 3),
        )

        val events = runToEnd(request(tools = listOf(tool("search")), stream = false))

        val finished = events.finished()
        val message = finished.message
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertTrue(message.tool("call-1").isExecuted)
        assertEquals(listOf("let me search", "answer"), message.texts())
        assertEquals(30, message.usage?.promptTokens)
        assertEquals(TokenUsage(promptTokens = 20, completionTokens = 3), message.lastUsage)
        assertEquals(setOf(message.id), events.messageIds())
    }

    @Test
    fun `non-streaming text after a step that ended with text is still transformed`() = runTest {
        provider.result(assistant(UIMessagePart.Tool("call-1", "search", "{}"), UIMessagePart.Text("before")))
        provider.result(UIMessage.assistant("after"))

        val message = runToEnd(request(tools = listOf(tool("search")), stream = false), suffixHooks)
            .finished().message

        assertEquals(listOf("before!", "after!"), message.texts())
    }

    @Test
    fun `pending parts start a new turn and go out with the first request`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("a")))
        provider.stream {
            text("seen")
            finish()
        }

        val events = runToEnd(hooks = noticeHooks)

        val message = events.finished().message
        assertEquals(notice("a"), message.parts.first())
        assertEquals(listOf("seen"), message.texts())
        assertEquals(model.id, message.modelId)
        assertEquals(notice("a"), provider.requests.single().messages.last().parts.single())
        // 追加的 part 不算这一步生成的
        assertEquals(listOf(1), hooks.newPartsFrom)
        assertEquals(setOf(message.id), events.messageIds())
    }

    @Test
    fun `pending parts are appended after executed tools`() = runTest {
        val noticeHooks = PendingHooks(hooks, emptyList(), listOf(notice("a")))
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), noticeHooks).finished().message

        assertEquals(
            listOf(UIMessagePart.Tool::class, UIMessagePart.Notice::class, UIMessagePart.Text::class),
            message.parts.map { it::class },
        )
        assertEquals(notice("a"), provider.requests[1].messages.last().parts.last())
    }

    @Test
    fun `a message ending with a notice is answered as a new turn`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("b")))
        provider.stream {
            text("handled")
            finish()
        }

        val message = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), assistant(notice("a")))),
            noticeHooks,
        ).finished().message

        assertEquals(listOf(notice("a"), notice("b")), message.parts.take(2))
        assertEquals(listOf("handled"), message.texts())
        assertEquals(model.id, message.modelId)
    }

    @Test
    fun `continuing a reply does not ask for pending parts`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("a")))
        provider.stream {
            text(" more", id = "more")
            finish()
        }

        val message = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), assistant(UIMessagePart.Text("partial")))),
            noticeHooks,
        ).finished().message

        assertEquals(0, noticeHooks.calls)
        assertTrue(message.parts.none { it is UIMessagePart.Notice })
    }
}

/** 按调用顺序依次返回预设的响应，并记录每次请求 */
private class FakeProvider : Provider<ProviderSetting> {
    data class Request(val messages: List<UIMessage>, val params: TextGenerationParams)

    val requests = mutableListOf<Request>()
    private val streams = ArrayDeque<suspend FlowCollector<StreamChunk>.() -> Unit>()
    private val results = ArrayDeque<TextGenerationResult>()

    fun stream(block: suspend FlowCollector<StreamChunk>.() -> Unit) {
        streams += block
    }

    fun result(message: UIMessage, usage: TokenUsage? = null) {
        results += TextGenerationResult(id = "result", model = "test-model", message = message, usage = usage)
    }

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        requests += Request(messages, params)
        return results.removeFirst()
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        requests += Request(messages, params)
        val block = streams.removeFirst()
        return flow { block() }
    }
}

private class RecordingHooks(private val model: Model) : AgentHooks {
    val prepared = mutableListOf<List<UIMessage>>()
    val newPartsFrom = mutableListOf<Int>()

    override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
        prepared += messages
        return StepRequest(messages, TextGenerationParams(model = model))
    }

    override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage {
        this.newPartsFrom += newPartsFrom
        return message
    }
}

/** 依次返回预设的 pending parts，用完后返回空 */
private class PendingHooks(
    delegate: AgentHooks,
    vararg batches: List<UIMessagePart>,
) : AgentHooks by delegate {
    private val batches = ArrayDeque(batches.toList())
    var calls = 0

    override suspend fun pendingParts(): List<UIMessagePart> {
        calls++
        return batches.removeFirstOrNull().orEmpty()
    }
}

private fun notice(name: String) = UIMessagePart.Notice(title = name, text = "<notice>$name</notice>")

private suspend fun FlowCollector<StreamChunk>.text(text: String, id: String = "text") {
    emit(StreamChunk.TextStart(id))
    emit(StreamChunk.TextDelta(id, text))
    emit(StreamChunk.TextEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.toolCall(id: String, name: String, input: String = "{}") {
    emit(StreamChunk.ToolCallStart(id, name))
    emit(StreamChunk.ToolCallDelta(id, inputDelta = input))
    emit(StreamChunk.ToolCallEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.usage(prompt: Int, completion: Int) {
    emit(StreamChunk.Usage(TokenUsage(promptTokens = prompt, completionTokens = completion)))
}

private suspend fun FlowCollector<StreamChunk>.finish() {
    emit(StreamChunk.Finish(finishReason = "stop"))
}

private fun tool(
    name: String,
    needsApproval: Boolean = false,
    execute: suspend (JsonElement) -> List<UIMessagePart> = { ok() },
) = Tool(name = name, description = name, needsApproval = { needsApproval }, execute = execute)

private fun ok() = listOf(UIMessagePart.Text("ok"))

private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

private fun AgentEvent.Finished.assertWaitingFor(vararg protocolIds: String) {
    val ids = protocolIds.map { checkNotNull(message.tool(it).interactionId) }.toSet()
    assertEquals(protocolIds.size, ids.size)
    assertEquals(AgentFinishReason.AwaitingApproval(ids), reason)
}

private fun UIMessage.tool(id: String) = getTools().single { it.toolCallId == id }

private fun UIMessage.texts() = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

private fun UIMessage.withApproval(id: String, state: ToolApprovalState) = copy(
    parts = parts.map { part ->
        if (part is UIMessagePart.Tool && part.toolCallId == id) part.copy(approvalState = state) else part
    }
)

private fun UIMessagePart.Tool.outputText() =
    output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

private fun List<AgentEvent>.finished() = last() as AgentEvent.Finished

private fun List<AgentEvent>.messageIds() =
    filterIsInstance<AgentEvent.MessageUpdated>().map { it.message.id }.toSet()
