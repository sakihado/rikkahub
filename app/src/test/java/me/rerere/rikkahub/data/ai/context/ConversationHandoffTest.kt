package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.resolve
import me.rerere.rikkahub.data.ai.ModelChoice
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.hasSideEffectTool
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.subagent.DelegateTask
import me.rerere.rikkahub.data.ai.subagent.Evidence
import me.rerere.rikkahub.data.ai.subagent.SubagentResult
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.ai.transformers.applyHistoryTrim
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.BodySummary
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ConversationHandoffTest {
    @get:Rule val temp = TemporaryFolder()

    private fun conversation(vararg messages: UIMessage) = Conversation.ofId(
        Uuid.random(), messages = messages.map { it.toMessageNode() },
    )

    private fun JsonObject.records() = getValue("records").jsonArray.map { it.jsonObject }

    @Test
    fun `only selected history through regenerated reply is eligible even with exclusions and checkpoints`() {
        val old = UIMessage.user("previous question")
        val other = UIMessage.assistant("discarded alternative")
        val selected = UIMessage.assistant("active reply")
        val later = UIMessage.user("future turn")
        val node = MessageNode(messages = listOf(other, selected), selectIndex = 1)
        val source = conversation(old, selected, later).copy(messageNodes = listOf(old.toMessageNode(), node, later.toMessageNode()))
        val history = ContextHistory(source).compacted(2, "prior decision")
        val chat = source.copy(contextState = history.state)
        val during = chat.conversationHandoff(node.id, other.id).toString()
        assertTrue(during.contains("previous question"))
        for (private in listOf("future turn", "active reply", "discarded alternative", "prior decision")) {
            assertFalse(during.contains(private))
        }
        val after = chat.conversationHandoff(node.id, selected.id).toString()
        assertTrue(after.contains("prior decision"))
        assertFalse(after.contains("previous question") || after.contains("future turn"))
        assertTrue(chat.conversationHandoff(Uuid.random()).records().isEmpty())
        val excluded = chat.copy(contextState = history.state.copy(excludedMessages = setOf(selected.id)))
        val filtered = excluded.conversationHandoff().toString()
        assertFalse(filtered.contains("active reply") || filtered.contains("prior decision"))
        assertTrue(filtered.contains("future turn"))
        val fork = checkNotNull(chat.fork(selected.id, emptySet()) { error("no file expected") })
        assertEquals(after, fork.conversationHandoff().toString())
        assertEquals(history.state, chat.contextState)
        assertEquals(3, chat.messageNodes.size)
    }

    @Test
    fun `existing body summaries replace original text without revealing other channels`() = runTest {
        val summarized = UIMessage.assistant("private original")
        val mixed = UIMessage.assistant("").copy(
            parts = listOf(
                UIMessagePart.Reasoning("private thought"), UIMessagePart.Document("content://private", "docs/plan.md"),
                UIMessagePart.Text("settled"), UIMessagePart.Text("private preview"),
            ), committedPartCount = 3, stopReason = AssistantStopReason.RUNNING,
        )
        val chat = conversation(
            UIMessage.system("private system"), UIMessage.user("private injected").copy(isSynthetic = true), summarized, mixed,
        ).copy(
            contextState = ConversationContext(summaries = listOf(BodySummary(summarized.bodySource(), "brief"))),
            workspaceCwd = "/workspace/dir",
        )
        val handoff = chat.conversationHandoff()
        val snapshot = handoff.toString()
        assertFalse(snapshot.contains("private") || snapshot.contains("/workspace/dir"))
        val ref = handoff.records().single { it["text"] == JsonPrimitive("settled") }.getValue("ref") as JsonPrimitive
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), chat.id) { chat.currentMessages }
        assertEquals("settled", reader.read(ref.content).content)
        assertTrue(reader.search("private preview").hits.isEmpty())
        for (expected in listOf("brief", "settled", "plan.md")) assertTrue(snapshot.contains(expected))
        val layout = WorkspaceLayout("/workspace", listOf("/workspace"))
        assertTrue(chat.conversationHandoff(workspaceLayout = layout).toString().contains("/workspace/dir"))
        assertEquals(4, mixed.parts.size)
    }

    @Test
    fun `facts preserve uncertainty and original refs without commands outputs or false success`() {
        val call = UIMessagePart.Tool("dup", "workspace_shell", "private arguments", listOf(
            UIMessagePart.Text("""{"exitCode":7,"stdout":"private stdout"}"""),
        ))
        val reply = UIMessage.assistant("").copy(parts = listOf(
            call, call.copy(outcomeUnknown = true), call.copy(approvalState = ToolApprovalState.Denied("private refusal")),
            call.copy(owner = ToolExecutionOwner.SUBAGENT), call.copy(approvalState = ToolApprovalState.Pending, output = emptyList()),
            call.copy(toolName = "conversation_history"),
        ))
        val snapshot = conversation(reply).conversationHandoff()
        val facts = snapshot.records().associateBy { it.getValue("state") }
        assertEquals(5, facts.size)
        assertEquals(JsonPrimitive("exitCode=7"), facts.getValue(JsonPrimitive("RETURNED"))["reported"])
        assertEquals(JsonPrimitive(historyRef(reply.id, reply.parts[1])), facts.getValue(JsonPrimitive("UNKNOWN"))["ref"])
        for (state in listOf("UNKNOWN", "DENIED", "MIRROR", "PENDING")) {
            assertNull(facts.getValue(JsonPrimitive(state))["reported"])
        }
        assertFalse(snapshot.toString().contains("private"))
    }

    @Test
    fun `validated child result survives transfer but trimmed output only supplies a receipt`() {
        val parent = Uuid.random()
        val run = Uuid.random()
        val result = SubagentResult(run, parent, "explore", "model", "completed", "child finding", null,
            listOf(Evidence("/workspace/Main.kt", 12)), 2, 1, null, 100)
        val call = UIMessagePart.Tool(
            "child", "delegate_task", Json.encodeToString(DelegateTask("explore", "private task")),
            output = listOf(UIMessagePart.Text(Json.encodeToString(result))), approvalState = ToolApprovalState.Approved,
            delegation = DelegationStamp("binding", 1, run),
        )
        val message = UIMessage.assistant("").copy(id = parent, parts = listOf(call))
        val chat = conversation(message)
        val snapshot = chat.conversationHandoff().toString()
        assertTrue(snapshot.contains("child finding") && snapshot.contains("/workspace/Main.kt"))
        assertFalse(snapshot.contains("private task"))
        assertTrue(call.hasSideEffectTool())
        val state = ConversationContext(trimmed = setOf(TrimmedOutput(parent, "child", 0, 1024)))
        val trimmed = chat.copy(contextState = state).conversationHandoff().toString()
        assertTrue(trimmed.contains("COMPLETED") && trimmed.contains(run.toString()))
        assertFalse(trimmed.contains("child finding") || trimmed.contains("Main.kt"))
        val sent = applyHistoryTrim(ContextHistory(chat.currentMessages, state).active).single()
        val marker = (sent.getTools().single().output.single() as UIMessagePart.Text).text
        assertTrue(marker.contains(historyRef(parent, call)))
        assertFalse(marker.contains("child finding"))
        val forged = conversation(message.copy(id = Uuid.random())).conversationHandoff().toString()
        assertTrue(forged.contains("UNAVAILABLE") && !forged.contains("child finding"))
    }

    @Test
    fun `escaping and large histories respect the serialized budget and prioritize unknown operations`() {
        val history = List(80) { UIMessage.user("$it" + "\u0001\"\\🍀".repeat(400)) }
        val unknown = UIMessagePart.Tool("id", "workspace_write_file", "{}", outcomeUnknown = true)
        val chat = conversation(*history.toTypedArray(), UIMessage.assistant("").copy(parts = listOf(unknown)))
        for (limit in listOf(512, 1024, 4096, 12_000)) {
            val handoff = chat.conversationHandoff(maxChars = limit)
            assertEquals(JsonPrimitive(true), handoff["truncated"])
            assertTrue(handoff.toString().length <= limit)
            assertEquals(handoff, Json.parseToJsonElement(handoff.toString()))
            assertEquals(JsonPrimitive("UNKNOWN"), handoff.records().first()["state"])
            assertTrue(handoff.records().size <= 40)
        }
    }

    @Test
    fun `a previous exclusion invalidates dependent summaries even when now visible`() {
        val old = UIMessage.user("initially hidden")
        val other = UIMessage.assistant("now hidden")
        val chat = conversation(old, other, UIMessage.user("visible"))
        val state = ContextHistory(chat).compacted(1, "derived from hidden")
            .state.copy(excludedMessages = setOf(other.id))
        val live = chat.copy(contextState = state)
        val snapshot = live.conversationHandoff(excludedAtStart = setOf(old.id))
        assertEquals(JsonPrimitive("visible"), snapshot.records().single()["text"])
        assertFalse(snapshot.toString().contains("hidden"))
        assertEquals(1, live.contextState.checkpoints.size)
        assertTrue(live.conversationHandoff().toString().contains("derived from hidden"))
    }

    @Test
    fun `small budgets retain a prefix of long escaped goals and checkpoints`() {
        val body = "important " + "\u0001🍀".repeat(2000)
        val chat = conversation(UIMessage.user(body))
        val compacted = chat.copy(contextState = ContextHistory(chat).compacted(1, body).state)
        for (source in listOf(chat, compacted)) {
            val snapshot = source.conversationHandoff(maxChars = 512)
            assertTrue(snapshot.toString().length <= 512)
            assertTrue(snapshot.records().single().getValue("text").toString().contains("important"))
            assertEquals(JsonPrimitive(true), snapshot["truncated"])
        }
    }

    @Test
    fun `history handoff is lazy read only and uses the latest eligible conversation`() = runTest {
        var chat = conversation(UIMessage.user("initial"))
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), chat.id) { error("no archive access") }
        var requests = 0
        val tool = createConversationHistoryTool(reader) { requests++; chat.conversationHandoff() }
        assertTrue(tool.isReadOnly)
        assertTrue((tool.parameters() as InputSchema.Obj).properties.toString().contains("handoff"))
        assertEquals(0, requests)
        chat = chat.copy(messageNodes = listOf(UIMessage.user("new goal").toMessageNode()))
        val input = JsonObject(mapOf("action" to JsonPrimitive("handoff")))
        val result = (tool.execute(input).single() as UIMessagePart.Text).text
        assertEquals(chat.conversationHandoff().toString(), result)
        assertTrue(result.contains("new goal"))
        assertEquals(1, requests)
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { createConversationHistoryTool(reader).execute(input) }.isFailure)
    }

    @Test
    fun `local target follows conversation snapshot and provider overwrite but explicit ids never fall back`() {
        val original = Model("assistant")
        val override = ProviderSetting.Claude(apiKey = "not-for-logs")
        val model = Model("selected", providerOverwrite = override)
        val assistant = Assistant(chatModelId = original.id)
        val settings = Settings(assistants = listOf(assistant), providers = listOf(ProviderSetting.OpenAI(models = listOf(original, model))))
        val chat = conversation().copy(assistantId = assistant.id, config = ConversationConfig(chatModelId = model.id, builtInSearch = true))
        val resolved = checkNotNull(settings.localTarget(chat, stream = false))
        assertEquals(model.id, resolved.model.id)
        assertEquals(override.id, resolved.setting.id)
        assertFalse(resolved.stream || resolved.toString().contains("not-for-logs"))
        assertFalse(BuiltInTools.Search in resolved.model.tools)
        assertNull(settings.localTarget(chat.copy(config = ConversationConfig(chatModelId = Uuid.random())), true)?.model?.id)
        assertNull(settings.resolve(ModelChoice(Uuid.random())))
        val external = chat.copy(config = ConversationConfig(acp = AcpConfig()))
        assertNull(settings.localTarget(external, true))
        assertTrue(runCatching { external.conversationHandoff() }.isFailure)
    }

    @Test
    fun `v2 original-row subagent receipt resolves by candidate id in handoff and rejects mismatched parent id`() {
        val q1 = me.rerere.rikkahub.data.model.HistoryCandidate.input(
            me.rerere.rikkahub.data.model.HistoryInput(
                me.rerere.rikkahub.data.model.InputOrigin.User,
                listOf(UIMessagePart.Text("user goal")),
            )
        )
        val delegated = me.rerere.rikkahub.data.model.HistoryCandidate.input(
            me.rerere.rikkahub.data.model.HistoryInput(
                me.rerere.rikkahub.data.model.InputOrigin.Delegated("diag-1"),
                listOf(UIMessagePart.Text("delegated check")),
            )
        )
        val answerBase = me.rerere.rikkahub.data.model.HistoryCandidate.answer(q1.id)
        val runId = Uuid.random()
        val convId = Uuid.random()
        val source = ProviderSetting.OpenAI(name = "A").executionSource(Model(modelId = "m", displayName = "M"))
        val start = me.rerere.rikkahub.data.model.ExecutionStart(convId, source, 1, "bk")
        val step = me.rerere.rikkahub.data.model.ModelStep(start.id, source)
        val call = me.rerere.rikkahub.data.model.ResponseBlock.Call(
            protocolId = "p1",
            name = "delegate_task",
            arguments = Json.encodeToString(DelegateTask("explore", "private prompt")),
            requiresDecision = true,
            delegation = DelegationStamp("binding", 0),
        )
        val attempt = me.rerere.rikkahub.data.model.ModelAttempt(step.id)
        val response = me.rerere.rikkahub.data.model.ModelResponse(step.id, listOf(call), attemptId = attempt.id)
        val validReceipt = SubagentResult(
            runId = runId,
            parentId = answerBase.id,
            profile = "explore",
            model = "child",
            status = "completed",
            summary = "verified v2 subagent finding",
            reason = null,
            sources = listOf(Evidence("/workspace/Core.kt", 42)),
            steps = 2,
            toolCalls = 1,
            usage = null,
            elapsedMs = 80,
        )
        val answer = answerBase.append(
            start,
            step,
            attempt,
            response,
            me.rerere.rikkahub.data.model.CallDecision(call.id, ToolApprovalState.Approved),
            me.rerere.rikkahub.data.model.CallDispatch(start.id, call.id, delegateRun = runId),
            me.rerere.rikkahub.data.model.LocalResult(
                call.id,
                me.rerere.rikkahub.data.model.LocalResult.Outcome.SUCCESS,
                listOf(UIMessagePart.Text(Json.encodeToString(validReceipt))),
            ),
        )
        // Original row ID is ModelResponse.id != HistoryCandidate.id!
        assertTrue(answer.originalRows().single().id != answer.id)
        val v2Chat = Conversation.ofId(
            convId,
            messages = listOf(
                MessageNode(candidates = listOf(q1)),
                MessageNode(candidates = listOf(answer)),
                MessageNode(candidates = listOf(delegated)),
            ),
        )
        val handoff = v2Chat.conversationHandoff()
        val snapshot = handoff.toString()
        assertTrue("v2 original-row handoff must report COMPLETED and summary", snapshot.contains("COMPLETED") && snapshot.contains("verified v2 subagent finding"))
        assertTrue(snapshot.contains("/workspace/Core.kt"))
        assertFalse(snapshot.contains("private prompt"))
        // Handoff keeps personal user input as primary question and labels delegated origin explicitly.
        val questionRecord = handoff.records().first()
        assertEquals(JsonPrimitive("message"), questionRecord["kind"])
        assertEquals(JsonPrimitive(q1.id.toString()), questionRecord["message"])
        assertEquals(JsonPrimitive("user goal"), questionRecord["text"])
        assertEquals(JsonPrimitive("user"), questionRecord["origin"])
        val delegatedRecord = handoff.records().first { it["text"] == JsonPrimitive("delegated check") }
        assertEquals(JsonPrimitive("delegated"), delegatedRecord["origin"])

        // Forged parentId (even matching ModelResponse.id instead of candidate.id) must fail closed as UNAVAILABLE.
        val forgedReceipt = validReceipt.copy(parentId = response.id)
        val forgedAnswer = answerBase.append(
            start,
            step,
            attempt,
            response,
            me.rerere.rikkahub.data.model.CallDecision(call.id, ToolApprovalState.Approved),
            me.rerere.rikkahub.data.model.CallDispatch(start.id, call.id, delegateRun = runId),
            me.rerere.rikkahub.data.model.LocalResult(
                call.id,
                me.rerere.rikkahub.data.model.LocalResult.Outcome.SUCCESS,
                listOf(UIMessagePart.Text(Json.encodeToString(forgedReceipt))),
            ),
        )
        val forgedHandoff = Conversation.ofId(
            convId,
            messages = listOf(MessageNode(candidates = listOf(q1)), MessageNode(candidates = listOf(forgedAnswer))),
        ).conversationHandoff().toString()
        assertTrue(forgedHandoff.contains("UNAVAILABLE"))
        assertFalse(forgedHandoff.contains("verified v2 subagent finding"))
    }
}
