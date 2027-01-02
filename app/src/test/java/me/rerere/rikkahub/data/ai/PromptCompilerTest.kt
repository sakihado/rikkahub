package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.VisualBookMode
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.editAgreement
import me.rerere.rikkahub.data.ai.context.forChat
import me.rerere.rikkahub.data.ai.context.historyTokens
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.context.observation
import me.rerere.rikkahub.data.ai.transformers.WorkspaceEnvironmentSnapshot
import me.rerere.rikkahub.data.ai.transformers.WorkspaceInstruction
import me.rerere.rikkahub.data.ai.transformers.WorkspaceShellEnvironment
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.CoveredMessage
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.replyTargetOf
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class PromptCompilerTest {
    @get:Rule val root = TemporaryFolder()
    private val model = Model(modelId = "test", abilities = listOf(ModelAbility.TOOL), requestSizeLimitMb = 8)
    private val setting = ProviderSetting.OpenAI(visualBookMode = VisualBookMode.IMAGE)
    private val params = TextGenerationParams(model, tools = listOf(
        Tool("tool", "fixture", systemPrompt = { _, _ -> "guide {{user}}" }) { error("not called") },
    ))
    private val raw = "```\n{{user}} {% if %} keep\r\n```"
    private val signature = buildJsonObject { put("thoughtSignature", raw) }
    private val workspace = WorkspaceEnvironmentSnapshot(
        "local", WorkspaceType.LOCAL, "Box", WorkspaceLayout("/workspace", listOf("/workspace")), "project", true,
        WorkspaceShellEnvironment("/bin/bash", "Ubuntu"), instructions = listOf(WorkspaceInstruction("AGENTS.md", raw)),
    )
    private var reads = 0
    private var renders = 0
    private var ocr = 0
    private var encodes = 0
    private val compiler = PromptCompiler("resolved", "memory {{user}}", null, TurnAttachments(
        ProviderCapabilities.resolve(setting, model),
        render = { doc, _, _, _ ->
            renders++
            if (doc.fileName == "book.txt") listOf(UIMessagePart.Text("visual"), UIMessagePart.Image("data:image/png;base64,AQID"))
            else null
        },
        ocr = { ocr++; raw },
        read = { _, file -> reads++; file.readText() },
        mediaRevision = AppRequestMeter.files::mediaRevision,
    ))
    private fun document(name: String) = UIMessagePart.Document(root.newFile(name).apply { writeText(raw) }.toURI().toString(), name)

    @Test
    fun `real streaming dispatch receives the exact measured request, zero omitted IO and one active read`() = runTest {
        val omitted = AttachmentBudgetMetadata(omitted = true).toMetadata()
        val doc = document("sample.txt")
        val image = UIMessagePart.Image("file:///omitted.png", metadata = omitted)
        val hidden = document("hidden.txt").copy(metadata = omitted)
        val evidence = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("mirror", "remote", "{}", owner = ToolExecutionOwner.ACP_REMOTE_AGENT),
            UIMessagePart.Tool("call", "tool", "{}", output = listOf(image, hidden)),
        ))
        val input = UIMessage.user("").copy(parts = listOf(doc, hidden, image, UIMessagePart.Text(raw)))
        val history = listOf(evidence, input)
        val before = JsonInstant.encodeToString(history)
        lateinit var measured: StepRequest
        var calls = 0
        val provider = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                error("stream required")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                flowOf(StreamChunk.TextStart("a"), StreamChunk.TextDelta("a", raw), StreamChunk.Finish("stop")).also {
                    calls++
                    assertSame(measured.messages, messages)
                    assertSame(measured.params, params)
                    fun encode(parts: List<UIMessagePart>) {
                        for (part in parts) when (part) {
                            is UIMessagePart.Image -> {
                                encodes++
                                part.encodeBase64().getOrThrow()
                            }
                            is UIMessagePart.Tool -> encode(part.output)
                            else -> Unit
                        }
                    }
                    messages.forEach { encode(it.parts) }
                    assertEquals(listOf("call"), messages.flatMap { it.getTools() }.map { it.toolCallId })
                    assertEquals(listOf(doc), messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Document>())
                    assertTrue(messages.last().toText().contains(raw))
                }
        }
        val hooks = ChatStepHooks(GeneratedMediaSaver { error("no image") }, { emptyList() }) { messages, _ ->
            val projection = ContextProjection(ContextHistory(messages, ConversationContext()))
            val project = compiler.preparation(setting, params, null, AppRequestMeter)
            val first = project(projection)
            val second = project(projection)
            assertEquals(first, second)
            second.budget.requireFits()
            measured = second.step
            measured
        }
        val event = runAgent(AgentRequest(provider, setting, history, tools = params.tools), hooks).last() as AgentEvent.Finished
        assertEquals(raw, event.message.toText())
        assertEquals(1, calls)
        assertEquals(1, reads)
        assertEquals(1, renders)
        assertEquals(0, ocr)
        assertEquals(0, encodes)
        assertEquals(before, JsonInstant.encodeToString(history))
    }

    @Test
    fun `shared tool instructions appear once and an append leaves the existing prefix intact`() {
        val first = UIMessage.user("one")
        fun assemble(history: List<UIMessage>) = assembleChatInput(
            "rules", "profile", listOf("tool group", "", "tool group", "other"), null, history,
        )
        val prefix = assemble(listOf(first))
        assertEquals("rules\nprofile\ntool group\nother", prefix.first().toText())
        assertEquals(prefix, assemble(listOf(first, UIMessage.assistant("two"))).dropLast(1))
    }

    @Test
    fun `working note is stable request only data and never splits a tool batch or displaces prefill`() = runTest {
        val user = UIMessage.user("question")
        val signed = UIMessagePart.Tool("a", "tool", "{}", output = listOf(UIMessagePart.Text("done")), metadata = signature)
        val reply = UIMessage.assistant("").copy(parts = listOf(signed, signed.copy(toolCallId = "b")))
        val source = ContextHistory(listOf(user, reply), ConversationContext())
        val state = source.editAgreement("rule {{user}}", true, source.branchVersion)
        suspend fun compile(messages: List<UIMessage>) = compiler.compile(
            ContextProjection(ContextHistory(messages, state)), params, null,
        ).messages
        val first = compile(source.original)
        assertEquals(reply, first[first.lastIndex - 1])
        assertTrue(first.last().isSynthetic && first.last().toText().contains("rule {{user}}"))
        assertEquals(first, compile(source.original + UIMessage.user("new instruction")).dropLast(1))
        val prefill = reply.copy(parts = reply.parts + UIMessagePart.Text("continue here"))
        val continuation = compile(listOf(user, prefill))
        assertEquals(prefill, continuation.last())
        assertTrue(continuation[continuation.lastIndex - 1].toText().contains("not a new request"))
        assertFalse(JsonInstant.encodeToString(source.original).contains("rule"))
    }

    @Test
    fun `stable system book handoff signed tool batch notice and live state without mutation`() = runTest {
        val doc = document("book.txt")
        val covered = UIMessage.user("covered")
        val user = UIMessage.user("").copy(parts = listOf(doc, doc, UIMessagePart.Text(raw)))
        val tool = UIMessagePart.Tool("c", "tool", "{}", output = listOf(UIMessagePart.Text(raw)), metadata = signature)
        val chain = listOf(UIMessagePart.Reasoning(raw, metadata = signature), tool)
        val reply = UIMessage.assistant("").copy(parts = chain + UIMessagePart.Notice("job", "done {{user}}"))
        val state = ConversationContext(checkpoints = listOf(ContextCheckpoint(
            parentId = null, covered = listOf(CoveredMessage(covered.id, 1)), handoff = "summary {{user}}",
        )))
        val projection = ContextProjection(ContextHistory(listOf(covered, user, reply), state))
        val first = compiler.compile(projection, params, workspace)
        assertEquals(first, compiler.compile(projection, params, workspace))
        val changed = compiler.compile(projection, params, workspace.copy(cwd = "new"))
        assertEquals(first.messages.dropLast(1), changed.messages.dropLast(1))
        val messages = first.messages
        val budget = first.measure(setting, trackPrefix = true, meter = AppRequestMeter).budget
        val costs = budget.costs!!
        assertTrue(costs.promptsAndMemory > 0 && costs.body > 0 && costs.summaries > 0)
        assertTrue(costs.toolDefinitions > 0 && costs.toolInput > 0 && costs.toolOutput > 0)
        assertTrue(costs.attachments > 0 && costs.mediaMargin > 0)
        assertEquals(costs.total, budget.inputTokens.toLong())
        assertEquals(123, budget.observation(TokenUsage(123, 3))?.reported)
        assertEquals(8, messages.size)
        assertEquals(MessageRole.SYSTEM, messages[0].role)
        assertTrue(messages[0].toText().startsWith("resolved\nmemory {{user}}\nguide {{user}}\n\n<workspace>"))
        assertFalse(messages[0].toText().contains("project"))
        assertTrue(messages[1].isSynthetic && messages[1].role == MessageRole.USER)
        assertTrue(messages[1].toText().contains(raw))
        assertEquals(1, messages.count { it.toText().contains("<workspace_instructions>") })
        assertEquals("visual", messages[2].toText())
        assertTrue(messages[3].toText().endsWith("summary {{user}}"))
        assertEquals(raw, messages[4].toText())
        assertEquals(chain, messages[5].parts)
        assertEquals("done {{user}}", messages[6].toText())
        assertFalse(messages.last().toText().contains(raw))
        assertTrue(messages.last().toText().contains("`project`"))
        assertTrue(changed.messages.last().toText().contains("`new`"))
        assertEquals(0, reads)
        assertEquals(1, renders)
        assertSame(doc, user.parts.first())
    }

    @Test
    fun `continuation stays last and regeneration cannot read replaced reply future or excluded evidence`() = runTest {
        val excluded = UIMessage.user("").copy(parts = listOf(document("excluded.txt")))
        val user = UIMessage.user(raw)
        val old = UIMessage.assistant("abandoned")
        val future = UIMessage.user("").copy(parts = listOf(document("future.txt")))
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = listOf(excluded, user, old, future).map { it.toMessageNode() },
            contextState = ConversationContext(excludedMessages = setOf(excluded.id)))
        val target = replyTargetOf(chat, chat.messageNodes[2].id)
        val history = ContextHistory(target.history, chat.contextState)
        val request = compiler.compile(ContextProjection(history), params, null)
        assertEquals(listOf(user), request.messages.drop(1))
        assertEquals(0, reads + renders)
        val signed = old.copy(parts = listOf(UIMessagePart.Reasoning(raw, metadata = signature), UIMessagePart.Text(raw)))
        val continued = compiler.compile(ContextProjection(null, listOf(user, signed)), params, workspace)
        assertSame(signed, continued.messages.last())
        assertTrue(continued.messages[continued.messages.lastIndex - 1].toText().contains("workspace_state"))
    }

    @Test
    fun `replacement, eviction, parser failure and cancellation do not populate stale cache entries`() = runTest {
        val file = root.newFile("data.txt").apply { writeText("one") }
        val doc = UIMessagePart.Document(file.toURI().toString(), file.name)
        val source = UIMessage.user("").copy(parts = listOf(doc))
        val reader = TurnAttachments(ProviderCapabilities.resolve(null, model), { _, _, _, _ -> null }, { error("no OCR") }, mediaRevision = AppRequestMeter.files::mediaRevision) { _, f ->
            when (++reads) {
                1 -> throw IOException("bad file")
                2 -> throw CancellationException("cancelled")
                else -> f.readText()
            }
        }
        suspend fun text() = reader.project(listOf(source)).history.single().toText()
        assertTrue(text().contains("[ERROR"))
        assertTrue(runCatching { text() }.exceptionOrNull() is CancellationException)
        assertTrue(text().contains("one"))
        assertTrue(text().contains("one"))
        assertEquals(3, reads)
        file.writeText("replaced")
        assertTrue(text().contains("replaced"))
        assertEquals(4, reads)
        file.writeText("new text")
        assertTrue(file.setLastModified(file.lastModified() + 5000))
        assertTrue(text().contains("new text"))
        assertEquals(5, reads)
        reader.project(listOf(source.copy(parts = List(65) { document("$it.txt") })))
        assertTrue(text().contains("new text"))
        assertEquals(71, reads)
    }

    @Test
    fun `failed OCR retries, successful OCR is turn local and native PDF skips extraction`() = runTest {
        val image = UIMessagePart.Image(root.newFile("img.png").apply { writeText("image") }.toURI().toString())
        val pdf = document("native.pdf").copy(mime = "application/pdf")
        val original = UIMessage.user("").copy(parts = listOf(pdf, image))
        val caps = ProviderCapabilities.resolve(ProviderSetting.Google(useNativeFileUpload = true), model)
        fun newTurn() = TurnAttachments(caps, { _, _, _, _ -> error("no book") }, {
            if (++ocr == 1) throw IOException("read failed")
            raw
        }, read = { _, _ -> error("no text extraction") }, mediaRevision = AppRequestMeter.files::mediaRevision)
        val turn = newTurn()
        suspend fun project(reader: TurnAttachments) = reader.project(listOf(original)).history.single()
        assertTrue(project(turn).toText().contains("OCR failed"))
        repeat(2) {
            val output = project(turn)
            assertSame(pdf, output.parts.first())
            assertEquals(raw, output.toText())
        }
        assertEquals(2, ocr)
        assertEquals(raw, project(newTurn()).toText())
        assertEquals(3, ocr)
        assertSame(image, original.parts.last())
    }

    @Test
    fun `failed OCR is stable for alternatives and unseen candidate images never start paid work`() = runTest {
        val image = UIMessagePart.Image(root.newFile("ocr.png").toURI().toString())
        val other = image.copy(url = root.newFile("alternative.png").toURI().toString())
        val message = UIMessage.user("inspect")
        fun input(part: UIMessagePart.Image) = ContextProjection(null, listOf(message.copy(parts = message.parts + part)))
        val reader = TurnAttachments(ProviderCapabilities.resolve(setting, model), { _, _, _, _ -> error("book") }, {
            if (++ocr == 1) throw IOException("no result")
            raw
        }, mediaRevision = AppRequestMeter.files::mediaRevision)
        val source = PromptCompiler("", null, null, reader)
        val project = source.preparation(setting, params, null, AppRequestMeter)
        val first = project(input(image))
        assertTrue(first.step.messages.last().toText().contains("OCR failed"))
        assertEquals(first, project(input(image)))
        assertTrue(runCatching { project(input(other)) }.exceptionOrNull() is UnmeasuredAttachment)
        assertEquals(1, ocr)
        val next = source.preparation(setting, params, null, AppRequestMeter)
        assertTrue(next(input(image)).step.messages.last().toText().contains(raw))
        assertEquals(2, ocr)
    }

    private fun UIMessage.sourced(route: ProviderSetting) = copy(
        executionSegments = listOf(ExecutionSegment(0, parts.size, route.executionSource(model), noUserAnchor = true)),
    )

    @Test
    fun `measure only replayed reasoning without rewriting the signed step`() = runTest {
        val thought = UIMessagePart.Reasoning("hidden".repeat(5000),
            metadata = OpenAIReasoningMetadata("rs_1", "sealed!!").toMetadata())
        val message = UIMessage.assistant("").copy(parts = listOf(thought, thought, UIMessagePart.Text("done")))
        val route = setting.copy(useResponseApi = true)
        val step = StepRequest(listOf(message.sourced(route)), params)
        val responses = step.measure(route, meter = AppRequestMeter)
        val disabled = step.measure(setting.copy(includeHistoryReasoning = false), meter = AppRequestMeter)
        assertEquals(1L, responses.budget.costs!!.body)
        assertEquals(1L, disabled.budget.costs!!.body)
        assertEquals(8L, responses.budget.bodyBytes - disabled.budget.bodyBytes)
        assertEquals(1L, step.measure(setting, meter = AppRequestMeter).budget.costs!!.body)
        val chat = message.copy(parts = listOf(thought.copy(metadata = null), UIMessagePart.Text("done"))).sourced(setting)
        assertEquals(7501L, StepRequest(listOf(chat), params).measure(setting, meter = AppRequestMeter).budget.costs!!.body)
        assertSame(step.messages.single(), responses.step.messages.single())
        assertSame(thought, responses.step.messages.single().parts.first())
    }

    @Test
    fun `opaque replay contributes bytes but not text tokens in previews and compiled requests`() = runTest {
        val sealed = "e".repeat(1_100_000)
        val google = ProviderSetting.Google(useInteractionsApi = false,
            crossChannelThoughtPolicy = me.rerere.ai.provider.GoogleCrossChannelThoughtPolicy.PASSTHROUGH)
        val cases = listOf(
            setting.copy(useResponseApi = true) to OpenAIReasoningMetadata("r", sealed).toMetadata(),
            ProviderSetting.Claude() to ClaudeReasoningMetadata(signature = sealed).toMetadata(),
            ProviderSetting.Claude() to ClaudeReasoningMetadata(redactedData = sealed).toMetadata(),
            google to GoogleThoughtMetadata(sealed).toMetadata(),
            google.copy(useInteractionsApi = true) to GoogleInteractionsMetadata(sealed).toMetadata(),
        )
        for ((route, metadata) in cases) {
            val message = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Reasoning("", metadata = metadata),
                UIMessagePart.Text("done"))).sourced(route)
            val step = StepRequest(listOf(message), params.copy(model = model.copy(requestSizeLimitMb = 1)))
            val measured = step.measure(route, meter = AppRequestMeter)
            assertEquals(1L, measured.budget.costs!!.body)
            assertEquals(7, ContextProjection(null, listOf(message)).historyTokens(route, params, AppRequestMeter))
            assertTrue(measured.budget.bodyBytes >= sealed.length)
            assertFalse(measured.budget.fits)
            assertSame(message, measured.step.messages.single())
        }
    }

    @Test
    fun `transport counts only replayed Google tool and text signatures and does not rewrite them`() = runTest {
        val google = ProviderSetting.Google(useInteractionsApi = false,
            crossChannelThoughtPolicy = me.rerere.ai.provider.GoogleCrossChannelThoughtPolicy.PASSTHROUGH)
        val signature = "x".repeat(600_000)
        val meta = GoogleThoughtMetadata(signature).toMetadata()
        val call = UIMessagePart.Tool("x", "tool", "{}", listOf(UIMessagePart.Text("done")), metadata = meta)
        val message = UIMessage.assistant("").copy(parts = listOf(call, UIMessagePart.Text("", meta))).sourced(google)
        suspend fun measure(source: UIMessage, route: ProviderSetting.Google) = StepRequest(listOf(source),
            params.copy(model = model.copy(requestSizeLimitMb = 1))).measure(route, meter = AppRequestMeter)
        val sent = measure(message, google)
        val ignored = measure(message.copy(ignoreGoogleThoughtSignatures = true), google)
        assertSame(message, sent.step.messages.single())
        assertFalse(sent.budget.fits)
        assertTrue(ignored.budget.fits)
        assertEquals(1_200_000L - "skip_thought_signature_validator".length, sent.budget.bodyBytes - ignored.budget.bodyBytes)
        val interactions = google.copy(useInteractionsApi = true)
        val other = message.copy(parts = listOf(call.copy(metadata = GoogleInteractionsMetadata(signature).toMetadata()))).sourced(interactions)
        // Each protocol sends a different tool declaration. Isolate signature growth within each route.
        val unsigned = other.copy(parts = listOf(call.copy(metadata = null)))
        suspend fun signatureBytes(route: ProviderSetting.Google) =
            measure(other, route).budget.bodyBytes - measure(unsigned, route).budget.bodyBytes
        assertEquals(600_000L, signatureBytes(interactions))
        assertEquals(0L, signatureBytes(google))
    }

    @Test
    fun `empty visible history still produces a repeatable synthetic request`() = runTest {
        val empty = ContextProjection(null, emptyList())
        val noCwd = workspace.copy(cwd = null)
        val first = compiler.compile(empty, params, noCwd)
        assertEquals(first, compiler.compile(empty, params, noCwd))
        assertTrue(first.messages.all { it.isSynthetic })
        assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER), first.messages.map { it.role })
    }

    @Test
    fun `unchanged workspace tail can move past new tool results without losing the usage anchor`() = runTest {
        val q = UIMessage.user("task")
        val call = UIMessagePart.Tool("c", "tool", "{}", output = listOf(UIMessagePart.Text("done")))
        val reply = UIMessage.assistant("").copy(parts = listOf(call))
        suspend fun budget(messages: List<UIMessage>, env: WorkspaceEnvironmentSnapshot = workspace) =
            compiler.compile(ContextProjection(null, messages), params, env).measure(setting, trackPrefix = true, meter = AppRequestMeter).budget
        val before = budget(listOf(q))
        val base = checkNotNull(before.observation(TokenUsage(1300, 4, cachedTokens = 1100)))
        val after = budget(listOf(q, reply))
        val calibrated = after.forChat(null, base)
        assertEquals(1300, calibrated.reportedBase)
        assertEquals(1300 + after.inputTokens - before.inputTokens, calibrated.inputTokens)
        val hit = checkNotNull(calibrated.observation(TokenUsage(1400, 4, cachedTokens = 1100)))
        val more = reply.copy(parts = reply.parts + call.copy(toolCallId = "d"))
        assertTrue(budget(listOf(q, more)).forChat(null, hit).trend.warm)
        assertEquals(null, budget(listOf(q, more), workspace.copy(cwd = "other")).forChat(null, hit).reportedBase)
        val edit = q.copy(parts = listOf(UIMessagePart.Text("changed")))
        assertEquals(null, budget(listOf(edit, more)).forChat(null, hit).reportedBase)
    }

    @Test
    fun `compare compiled input not history identity and do not count the parsed document twice`() = runTest {
        val doc = document("text.txt")
        val input = UIMessage.user("q").copy(parts = listOf(doc, UIMessagePart.Text("q")))
        val projection = ContextProjection(null, listOf(input))
        val compiled = compiler.compile(projection, params, null)
        val budget = compiled.measure(setting, trackPrefix = true, meter = AppRequestMeter).budget
        val withoutFile = compiled.copy(messages = compiled.messages.map { m -> m.copy(parts = m.parts - doc) })
        assertEquals(withoutFile.measure(setting, trackPrefix = true, meter = AppRequestMeter).budget.prefix, budget.prefix)
        assertEquals(withoutFile.measure(setting, meter = AppRequestMeter).budget.bodyBytes, budget.bodyBytes)
        assertEquals(withoutFile.measure(setting, meter = AppRequestMeter).budget.inputTokens, budget.inputTokens)
        val costs = checkNotNull(budget.costs)
        assertTrue(costs.attachments > 0 && costs.mediaMargin == 0L)
        val base = budget.observation(TokenUsage(910, 4))!!
        val appended = projection.copy(messages = listOf(input, UIMessage.assistant("four"), UIMessage.user("more")))
        suspend fun compare(step: StepRequest, route: ProviderSetting = setting) =
            step.measure(route, trackPrefix = true, meter = AppRequestMeter).budget.forChat(null, base)
        val next = compiler.compile(appended, params, null)
        assertEquals(924, compare(next).inputTokens)
        assertEquals(null, compare(next, setting.copy(useResponseApi = true)).reportedBase)
        val newTools = params.copy(tools = params.tools.map { it.copy(description = "changed") })
        assertEquals(null, compare(compiler.compile(appended, newTools, null)).reportedBase)
        val newMemory = PromptCompiler("resolved", "new memory", null, TurnAttachments(
            ProviderCapabilities.resolve(setting, model), { _, _, _, _ -> null }, { error("no OCR") },
            read = { _, file -> file.readText() },
            mediaRevision = AppRequestMeter.files::mediaRevision,
        ))
        assertEquals(null, compare(newMemory.compile(appended, params, null)).reportedBase)
        java.io.File(java.net.URI(doc.url)).appendText("updated")
        assertEquals(null, compare(compiler.compile(appended, params, null)).reportedBase)
    }
}
