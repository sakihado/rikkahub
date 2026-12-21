package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.transformers.applyHistoryTrim
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.routes.singleNodeDiffOrNull
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import kotlin.uuid.Uuid

class ContextV2Test {
    private val policy = ConversationContextPolicy(triggerTokens = 64_000, keepRecentAgentSteps = 8)
    private val state = ConversationContext(policy = policy)
    private val params = TextGenerationParams(model = Model(contextLength = 128_000), maxTokens = 4096)
    private fun tool(step: Int, size: Int = 4096, id: String = "same") = UIMessagePart.Tool(
        toolCallId = id, toolName = "workspace_shell", input = "{}", stepIndex = step,
        output = listOf(UIMessagePart.Text("""{"exitCode":$step,"stdout":"${"a".repeat(size)}"}""")),
    )
    private fun ContextHistory.command(message: UIMessage, action: ContextAction, index: Int = -1,
        text: String = "", trim: Boolean = false) = ContextCommand(message.id, statuses.getValue(message.id).version,
        action, index, text, trim)
    private suspend fun ContextHistory.change(message: UIMessage, action: ContextAction, index: Int = -1,
        text: String = "", trim: Boolean = false) = applyCommand(command(message, action, index, text, trim), null)
    private fun ContextHistory.sent() = applyHistoryTrim(ContextProjection(this).render())

    @Test
    fun `100 markers refer to one payload and protected originals reenter without the middle`() = runTest {
        val messages = List(100) { if (it % 2 == 0) UIMessage.user("q-$it") else UIMessage.assistant("plan-$it") }
        var calls = 0
        val manager = ContextManager(null) { source, _ ->
            calls++
            assertEquals(100, source.messages.size)
            "only handoff"
        }
        val history = manager.compact(ContextHistory(messages + UIMessage.user("latest"), state), 1, "")
        assertEquals(1, calls)
        val id = history.checkpoint!!.id
        assertEquals(100, history.statuses.values.count { it.handoffId == id })
        assertEquals(1, history.sent().count { it.bodyText.contains("only handoff") })
        val pinned = history.change(messages[1], ContextAction.PIN_BODY)
        val second = ContextHistory(pinned.original + UIMessage.assistant("reply") + UIMessage.user("next"), pinned.state)
            .compacted(2, "new handoff")
        val reboot = ContextHistory(second.original, Json.decodeFromString<ConversationContext>(Json.encodeToString(second.state)))
        assertEquals(listOf("plan-1", "next"), reboot.sent().drop(1).map { it.bodyText })
        assertEquals(id, reboot.statuses.getValue(messages[2].id).firstId)
        assertEquals(second.checkpoint!!.id, reboot.statuses.getValue(messages[2].id).handoffId)
        assertNull(reboot.statuses.getValue(messages[1].id).handoffId)
        assertEquals(1, reboot.state.descendants(id).size)
        assertEquals(1, reboot.change(messages[1], ContextAction.UNPIN_BODY).active.size)
    }

    @Test
    fun `same id and length with edited parts cannot reuse derived material or stale commands`() = runTest {
        val a = UIMessage.user("one")
        val b = UIMessage.assistant("abc")
        val h = ContextHistory(listOf(a, b, UIMessage.user("go")), state)
            .change(b, ContextAction.SUMMARY, text = "brief").compacted(2, "old")
        val edited = b.copy(parts = listOf(UIMessagePart.Text("xyz")))
        val next = ContextHistory(listOf(a, edited, h.original.last()), h.state)
        assertNull(next.checkpoint)
        assertNull(next.statuses.getValue(edited.id).summary)
        assertEquals("xyz", next.active[1].bodyText)
        assertTrue(runCatching { next.applyCommand(h.command(b, ContextAction.RESTORE), null) }.isFailure)
    }

    @Test
    fun `mixed message keeps decisions and original body independently of result trimming`() = runTest {
        val answer = tool(2).copy(approvalState = ToolApprovalState.Answered("never remove"))
        val denial = tool(3).copy(approvalState = ToolApprovalState.Denied("do not repeat"))
        val reply = UIMessage.assistant("body").copy(parts = listOf(tool(1), answer, denial, UIMessagePart.Text("plan")))
        val h = ContextHistory(listOf(UIMessage.user("test"), reply, UIMessage.user("ok")), state)
            .change(reply, ContextAction.PIN_BODY).manualTrim(null, 0)
        val status = h.statuses.getValue(reply.id)
        assertTrue(status.bodyPinned)
        assertEquals(listOf("REFERENCE", "ORIGINAL", "ORIGINAL"), status.tools.map { it.representation })
        val sent = h.sent()[1]
        assertEquals("plan", sent.bodyText)
        assertEquals(answer, sent.parts[1])
        assertEquals(denial, sent.parts[2])
        assertTrue((sent.getTools()[0].output.first() as UIMessagePart.Text).text.contains("exitCode=1"))
        assertTrue(runCatching { h.change(reply, ContextAction.SUMMARY, text = "bad") }.isFailure)
        val covered = ContextManager(null) { _, _ -> "handoff" }.compact(h, 1, "")
        val mixed = covered.statuses.getValue(reply.id)
        assertTrue(mixed.coveredCount in 1 until mixed.total)
        assertEquals(listOf(answer, denial), covered.active.first().getTools())
        assertEquals("plan", covered.active.first().bodyText)
    }

    @Test
    fun `manual summary uses just original target and undo does not revert later tool changes`() = runTest {
        val report = UIMessage.assistant("").copy(parts = listOf(tool(1), tool(2), UIMessagePart.Text("report")))
        val h = ContextHistory(listOf(UIMessage.user("neighbor"), report, UIMessage.user("next")), state)
        val combined = h.change(report, ContextAction.SUMMARY, text = "short", trim = true)
        val (source, _) = combined.summarySource(combined.command(report, ContextAction.PREVIEW))
        assertTrue(source.single().bodyText.endsWith("report"))
        assertTrue(source.single().getTools().isEmpty())
        assertEquals(2, combined.state.trimmed.size)
        assertTrue(combined.active[1].bodyText.endsWith("short"))
        assertEquals(MessageRole.ASSISTANT, combined.active[1].role)
        val restored = combined.change(report, ContextAction.PIN_TOOL, 0).change(report, ContextAction.RESTORE)
        assertEquals(1, restored.state.trimmed.size)
        assertEquals(0, restored.state.trimmed.single().partIndex)
        assertEquals("report", restored.active[1].bodyText)
        assertEquals(h.original, restored.original)
        assertEquals(h.original.first(), restored.active.first())
    }

    @Test
    fun `covered tool restored only for the matching prefix and not consumed by preparation`() = runTest {
        val reply = UIMessage.assistant("").copy(parts = listOf(tool(1), tool(2)))
        val h = ContextHistory(listOf(UIMessage.user("q"), reply, UIMessage.user("latest")), state)
            .compacted(2, "old").change(reply, ContextAction.NEXT, 1)
        assertEquals(listOf(reply.parts[1]), h.active.first().parts)
        val prepared = ContextManager(null) { _, _ -> error("not called") }.prepare(h, { throw it }) {
            StepRequest(it.render(), params).measure(null)
        }
        assertEquals(1, prepared.state.retain.size)
        assertEquals(listOf(reply.parts[1]), prepared.request.messages[1].parts)
        val alternate = ContextHistory(h.original.take(2) + UIMessage.user("other"), prepared.state)
        assertTrue(alternate.liveRetain.isEmpty())
        assertEquals(1, alternate.active.size)
        assertTrue(h.change(reply, ContextAction.CANCEL_NEXT, 1).liveRetain.isEmpty())
    }

    @Test
    fun `64K and 8 includes tiny batches and stops without extra handoff`() = runTest {
        val tools = (1..21).map { tool(it, if (it == 21) 4 else 13000) }
        val reply = UIMessage.assistant("").copy(parts = tools)
        val h = ContextHistory(listOf(UIMessage.user("go"), reply), state)
        val manager = ContextManager(null) { _, _ -> error("no handoff") }
        val result = manager.prepare(h, { throw it }) { source ->
            StepRequest(applyHistoryTrim(source.render()), params).measure(null)
        }
        val record = requireNotNull(result.record)
        assertEquals(48_000, record.target)
        assertEquals(8, record.batches)
        assertTrue(record.before >= 64_000)
        assertTrue(record.after <= record.target)
        assertTrue(result.state.trimmed.size in 1 until 13)
        assertTrue(result.state.trimmed.all { it.partIndex < 13 })
        assertTrue(result.state.checkpoints.isEmpty())
    }

    @Test
    fun `recent design and OK survive auto handoff and a hard limit never silently drops a pin`() = runTest {
        val messages = listOf(UIMessage.user("x".repeat(100000)), UIMessage.assistant("old"),
            UIMessage.user("design"), UIMessage.assistant("important plan"), UIMessage.user("OK，实施"))
        val h = ContextHistory(messages, state)
        var calls = 0
        val manager = ContextManager(null) { source, _ ->
            calls++
            assertEquals(messages.take(2), source.messages)
            "older"
        }
        val result = manager.prepare(h, { throw it }) {
            PreparedModelRequest(StepRequest(it.render(), params), RequestBudget(if (it.checkpoint == null) 66_000 else 42_000, 120_000, 0, Long.MAX_VALUE))
        }
        assertEquals(1, calls)
        assertEquals(messages.takeLast(3), result.request.messages.takeLast(3))
        val pinned = h.change(messages.first(), ContextAction.PIN_BODY)
        val tooSmall = params.copy(model = Model(contextLength = 8192))
        assertTrue(runCatching {
            ContextManager(null) { _, _ -> "not enough" }.prepare(pinned, { throw it }) { StepRequest(it.render(), tooSmall).measure(null) }
        }.isFailure)
        assertTrue(pinned.state.checkpoints.isEmpty())
    }

    @Test
    fun `legacy JSON binds to canonical versions and duplicate tool references read original positions`() = runTest {
        val reply = UIMessage.assistant("").copy(parts = listOf(tool(1), tool(2)))
        val messages = listOf(UIMessage.user("q"), reply, UIMessage.user("go"))
        val old = state.copy(checkpoints = listOf(ContextCheckpoint(parentId = null,
            covered = listOf(CoveredMessage(messages.first().id, 1)), handoff = "old")),
            trimmed = setOf(TrimmedOutput(reply.id, "same", 1, 4000)))
        val converted = readContext(JsonInstant.encodeToString(old), messages.map { it.toMessageNode() })
        val h = ContextHistory(messages, converted)
        assertNotNull(h.checkpoint!!.replaced)
        assertEquals(policy, converted.policy)
        val ref = partRefForTest(h, reply)
        val dir = Files.createTempDirectory("ctx").toFile()
        try {
            val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(dir), Uuid.random()) { messages }
            assertTrue(reader.read(ref).content.contains("\"exitCode\":2"))
        } finally { dir.deleteRecursively() }
        assertTrue((h.sent()[1].getTools()[1].output.first() as UIMessagePart.Text).text.contains(ref))
    }

    private fun partRefForTest(h: ContextHistory, message: UIMessage) = h.statuses.getValue(message.id).tools[1].ref

    @Test
    fun `large unsigned input may fold only after the turn and still has a readable ref`() = runTest {
        val large = tool(1, 2).copy(input = """{"path":"out.txt","text":"${"x".repeat(6000)}"}""")
        val reply = UIMessage.assistant("").copy(parts = listOf(large))
        val h = ContextHistory(listOf(UIMessage.user("write"), reply), state)
        assertTrue(h.trimCandidates(null).isEmpty())
        val old = ContextHistory(h.original + UIMessage.user("next"), state).manualTrim(null, 0)
        assertTrue(old.state.trimmed.single().foldCall)
        assertTrue(old.sent()[1].parts.single() is UIMessagePart.Text)
        assertTrue(old.sent()[1].bodyText.contains("history://message/"))
        assertEquals(large, old.original[1].parts.single())
    }

    @Test
    fun `no gain on identical source does not request another summary and disabled automation respects hard limit`() = runTest {
        val messages = listOf(UIMessage.user("x".repeat(90000)), UIMessage.assistant("a"), UIMessage.user("plan"),
            UIMessage.assistant("proposal"), UIMessage.user("yes"))
        val h = ContextHistory(messages, state)
        var requests = 0
        val manager = ContextManager(null) { _, _ -> requests++; "no gain" }
        suspend fun attempt(source: ContextHistory, limit: Int = 120000) = manager.prepare(source, { throw it }) {
            PreparedModelRequest(StepRequest(it.render(), params), RequestBudget(66000, limit, 0, Long.MAX_VALUE))
        }
        val first = attempt(h)
        assertTrue(first.state.checkpoints.isEmpty())
        val recorded = state.withRecord(first.record!!)
        assertFalse(JsonInstant.encodeToString(recorded.records).contains("attemptedSource"))
        val reboot = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(recorded))
        val second = attempt(ContextHistory(messages, reboot))
        assertEquals("same_source", second.record?.result)
        assertEquals(1, requests)
        assertTrue(runCatching { attempt(ContextHistory(messages, state.copy(policy = policy.copy(enabled = false))), 5000) }.isFailure)
        assertEquals(1, requests)
    }

    @Test
    fun `one partial signed historical replay is evidence not a live call and does not expose reasoning`() = runTest {
        val first = tool(1).copy(metadata = kotlinx.serialization.json.buildJsonObject {
            put("signature", kotlinx.serialization.json.JsonPrimitive("secret-signature"))
        })
        val reply = UIMessage.assistant("").copy(parts = listOf(first, tool(2), UIMessagePart.Text("original")))
        val h = ContextHistory(listOf(UIMessage.user("q"), reply, UIMessage.user("next")), state)
            .compacted(2, "old").change(reply, ContextAction.PIN_TOOL, 0)
        val evidence = h.sent()[1]
        assertTrue(evidence.getTools().isEmpty())
        assertTrue(evidence.bodyText.contains("exitCode=1"))
        assertFalse(evidence.bodyText.contains("secret-signature"))
        assertFalse(evidence.bodyText.contains("original"))
    }

    @Test
    fun `web snapshot carries one handoff and matches the canonical status index after a fork`() = runTest {
        val user = UIMessage.user("original").copy(parts = listOf(UIMessagePart.Text("original"),
            UIMessagePart.Image("file:///old/image.png")))
        val reply = UIMessage.assistant("plan")
        val last = UIMessage.user("continue")
        val h = ContextHistory(listOf(user, reply, last), state).compacted(2, "one shared handoff")
        val chat = Conversation.ofId(Uuid.random(), messages = h.original.map { it.toMessageNode() }).copy(contextState = h.state)
        val fork = requireNotNull(chat.fork(last.id, emptySet()) { it.replace("old", "copy") })
        val clone = ContextHistory(fork)
        assertEquals(h.checkpoint!!.id, clone.checkpoint?.id)
        val dto = JsonInstant.decodeFromString<ConversationDto>(JsonInstant.encodeToString(fork.toDto()))
        assertEquals(1, dto.handoffs.size)
        assertEquals(2, dto.messages.count { it.contextStatus?.handoffId != null })
        assertEquals(clone.statuses.values.toList(), dto.messages.map { it.contextStatus })
        val edited = dto.copy(handoffs = dto.handoffs.map { it.copy(handoff = "changed") })
        assertNull(dto.singleNodeDiffOrNull(edited))
        val pin = clone.change(reply, ContextAction.PIN_BODY)
        assertTrue((pin.active.first().parts.single() as UIMessagePart.Text).isVerbatim)
        assertNull((reply.parts.first() as UIMessagePart.Text).metadata)
    }
}
