package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.dialogueMessages
import me.rerere.rikkahub.data.ai.transformers.applyHistoryTrim
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.service.ConversationRevision
import me.rerere.rikkahub.service.ConversationStreamState
import me.rerere.rikkahub.web.routes.commitSince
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
    fun `server search does not erase the last eight local steps or permit splitting opaque chains`() = runTest {
        val calls = (1..10).map { tool(it, id = "call$it") }
        val server = UIMessagePart.ServerTool("search", "search", status = me.rerere.ai.ui.ServerToolStatus.COMPLETED)
        fun mixed(middle: List<UIMessagePart>): ContextHistory {
            val parts = calls.take(4) + middle + calls.drop(4)
            return ContextHistory(listOf(UIMessage.user("task"), UIMessage.assistant("").copy(
                parts = parts, committedPartCount = parts.size)), state)
        }
        val history = mixed(listOf(server))
        fun recent(h: ContextHistory) = h.facts.recent.map { it.step }
        assertEquals((3..10).toList(), recent(history))
        assertEquals(recent(mixed(emptyList())), recent(history))
        assertEquals(listOf(0, 1), history.trimPreview(null).steps.map { it.partIndex })
        assertEquals(listOf(1, 2), ContextPlanner.completedPrefixes(history).map { it.throughParts })
        val sent = history.manualTrim(null, 0).sent().last()
        assertEquals(server, sent.parts[4])
        assertEquals(calls.drop(2), sent.getTools().drop(2))
        assertNotEquals(calls.first().output, sent.getTools().first().output)
        val locked = mixed(listOf(UIMessagePart.Reasoning("signed"), server))
        assertEquals(recent(history), recent(locked))
        assertTrue(locked.trimPreview(null).steps.isEmpty())
        assertTrue(ContextPlanner.completedPrefixes(locked).isEmpty())
    }

    @Test
    fun `preview manual trim and automatic preparation select the same canonical parallel batch`() = runTest {
        val question = UIMessage.user("compare the results")
        val reply = UIMessage.assistant("").copy(
            parts = listOf(tool(1), tool(1), UIMessagePart.Text("progress"), tool(2), tool(2, 1)),
            committedPartCount = 5,
        )
        val h = ContextHistory(listOf(question, reply), state.copy(policy = policy.copy(
            triggerTokens = 3000, keepRecentAgentSteps = 1,
        )))
        val visible = h.trimPreview(null).steps
        assertEquals(listOf(0, 1), visible.map { it.partIndex })
        assertTrue(h.trimPreview(null, keep = 1).steps.isEmpty())
        assertSame(h, h.manualTrim(null, keep = 1))
        val trim = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, null)
        assertFalse(trim.requiresModel)
        assertTrue(trim.estimatedNetTokens > 0)
        assertEquals(listOf(MaintenanceDecision.TRIM, MaintenanceDecision.TRIM, MaintenanceDecision.CURRENT,
            MaintenanceDecision.RECENT_BATCH, MaintenanceDecision.RECENT_BATCH),
            trim.decisions.filterKeys { it.messageId == reply.id }.values.toList())
        for (origin in MaintenanceOrigin.entries) {
            val same = h.planMaintenance(origin, MaintenanceIntent.TRIM_ONLY, null)
            assertEquals(visible, same.targets)
            assertEquals(trim.decisions, same.decisions)
            assertFalse(same.requiresModel)
        }
        val manual = h.manualTrim(null, 0)
        assertTrue(manual.state.trimmed.all { it.manual })
        suspend fun prepare(sizeBefore: Int, source: ContextHistory = h) =
            ContextManager(null) { _, _ -> throw AssertionError("trim needs no model") }
                .prepare(source, { throw it }) { projection ->
                    val size = if (projection.messages.last() == reply) sizeBefore else 1100
                    PreparedModelRequest(StepRequest(projection.render(), params),
                        RequestBudget(size, 10000, 0, Long.MAX_VALUE, reportedBase = size))
                }
        for (size in listOf(2999, 3000)) {
            val within = prepare(size)
            assertTrue(within.state.trimmed.isEmpty())
            assertEquals(size, within.budget.inputTokens)
        }
        val pinned = h.change(reply, ContextAction.PIN_TOOL, 0)
        assertTrue(prepare(3001, pinned).state.trimmed.isEmpty())
        val auto = prepare(3001)
        assertEquals(1100, auto.budget.inputTokens)
        assertEquals(manual.state.trimmed.map { it.copy(manual = false) }.toSet(), auto.state.trimmed)
        assertEquals(visible.map { it.partIndex }, auto.state.trimmed.map { it.partIndex })
        assertTrue(h.state.trimmed.isEmpty())
        assertEquals(listOf(question, reply), h.active)
    }

    @Test
    fun `explicit handoff cuts a single committed reply without spending a call on preview or on keep`() = runTest {
        val question = UIMessage.user("keep the question")
        val tools = listOf(tool(1), tool(1).copy(followingPartCount = 1), UIMessagePart.Text("signature"), tool(2), tool(2))
        val reply = UIMessage.assistant("").copy(parts = tools, committedPartCount = tools.size)
        val h = ContextHistory(listOf(question, reply), state.copy(policy = policy.copy(keepRecentAgentSteps = 1)))
        var calls = 0
        val manager = ContextManager(null) { projection, instructions ->
            calls++
            assertTrue(instructions.contains("focus on edits"))
            assertEquals(question, projection.messages.first())
            assertEquals(tools.take(3), projection.messages.last().parts)
            "edits summarized"
        }
        val preview = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null, instructions = "focus on edits")
        assertTrue(preview.requiresModel)
        assertEquals(listOf(0, 1, 2), preview.handoff?.slices?.single()?.parts)
        assertTrue(runCatching { manager.compact(h, 1, "focus on edits") }.isFailure)
        assertEquals(0, calls)
        val compacted = manager.compact(h, 0, "focus on edits", MaintenanceOrigin.DEBUG)
        assertEquals(1, calls)
        assertEquals(preview.handoff?.slices, compacted.checkpoint?.replaced)
        assertEquals(question, compacted.active.first())
        assertEquals(tools.drop(3), compacted.active.last().parts)
        assertEquals(false, compacted.checkpoint?.automatic)
        assertEquals(1, compacted.state.records.single().batches)
        assertNull(h.checkpoint)

        // The two step-2 calls now appear at positions 0 and 1, but their canonical indices stay 3 and 4.
        val continued = reply.copy(parts = tools + tool(3), committedPartCount = tools.size + 1)
        val resumed = ContextHistory(listOf(question, continued), compacted.state)
        assertEquals(listOf(3, 4), resumed.trimPreview(null).steps.map { it.partIndex })
        val trimmed = resumed.manualTrim(null, 0)
        assertEquals(listOf(3, 4), trimmed.state.trimmed.map { it.partIndex })
        val reviewed = trimmed.trimPreview(null).steps
        assertTrue(reviewed.all { it.trimmed })
        assertEquals(listOf(3, 4), reviewed.map { it.partIndex })
        assertEquals(continued, trimmed.original.last())
    }

    @Test
    fun `a decision or pending sibling locks the batch and malformed boundaries never cut the live reply`() = runTest {
        val q = UIMessage.user("current")
        val first = tool(1)
        val pending = tool(2).copy(approvalState = ToolApprovalState.Pending, output = emptyList())
        for (parts in listOf(
            listOf(first, first.copy(approvalState = ToolApprovalState.Denied("stop")), tool(2)),
            listOf(first, tool(2), pending),
            listOf(first.copy(followingPartCount = 1), tool(2)),
            listOf(first, tool(2), tool(1)),
            listOf(first.copy(stepIndex = null), tool(2).copy(stepIndex = null)),
        )) {
            val reply = UIMessage.assistant("").copy(parts = parts, committedPartCount = parts.size)
            val h = ContextHistory(listOf(q, reply), state.copy(policy = policy.copy(keepRecentAgentSteps = 1)))
            assertSame(h, h.manualTrim(null, 0))
            assertFalse(h.planMaintenance(MaintenanceOrigin.DEBUG, MaintenanceIntent.HANDOFF, null).requiresModel)
        }
    }

    @Test
    fun `confirmation binds original versions policy branch and model window even when message ids do not change`() {
        val q = UIMessage.user("same")
        val h = ContextHistory(listOf(q), state)
        val version = h.maintenanceVersion(params.model, null)
        h.requireConfirmed(version, params.model, null)
        fun stale(changed: ContextHistory, model: Model = params.model) {
            val error = runCatching { changed.requireConfirmed(version, model, null) }.exceptionOrNull()
            assertEquals("STALE_MAINTENANCE", (error as ContextStateException).errorCode)
        }
        stale(ContextHistory(listOf(q.copy(parts = listOf(UIMessagePart.Text("edit")))), state))
        stale(ContextHistory(listOf(q.copy(id = Uuid.random())), state))
        stale(ContextHistory(h.original, state.copy(policy = policy.copy(keepRecentAgentSteps = 1))))
        stale(h, params.model.copy(contextLength = 4096))
    }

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
        assertEquals(listOf("plan-1", "next"), reboot.sent().filterNot { it.isSynthetic }.map { it.bodyText })
        assertEquals(id, reboot.statuses.getValue(messages[2].id).firstId)
        assertEquals(id, reboot.statuses.getValue(messages[2].id).handoffId)
        assertNull(reboot.statuses.getValue(messages[1].id).handoffId)
        assertTrue(reboot.state.descendants(id).isEmpty())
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
        val h = ContextHistory(listOf(UIMessage.user("test".repeat(250)), reply, UIMessage.user("ok")),
            state.copy(policy = policy.copy(keepRecentAgentSteps = 1)))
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
    fun `next stays on the same reply through approval and disappears after completion or branch change`() = runTest {
        val old = UIMessage.assistant("").copy(parts = listOf(tool(1), tool(2)))
        val h = ContextHistory(listOf(UIMessage.user("q"), old), state).compacted(2, "old")
            .change(old, ContextAction.NEXT, 1)
        val question = UIMessage.user("continue")
        val reply = UIMessage.assistant("").copy(parts = listOf(tool(1)), stopReason = AssistantStopReason.RUNNING)
        val first = ContextHistory(h.original + question + reply, h.state)
        val bound = first.afterAnswerStep(h.liveRetain.toSet())
        assertEquals(reply.id, bound.retain.single().replyId)
        val reloaded = readContext(JsonInstant.encodeToString(bound), emptyList())
        val approval = ContextHistory(h.original + question + reply.copy(stopReason = AssistantStopReason.AWAITING_APPROVAL), reloaded)
        assertTrue(approval.units(old.id)[1].temporary)
        assertFalse(approval.units(old.id)[1].pinned)
        val step = ContextHistory(h.original + question + reply.copy(parts = reply.parts + tool(2)), reloaded)
        assertEquals(listOf(old.parts[1]), step.active.first().parts)
        assertEquals(reloaded, step.afterAnswerStep(step.liveRetain.toSet()))
        assertTrue(ContextHistory(h.original + question + UIMessage.assistant("other"), reloaded).liveRetain.isEmpty())
        assertTrue(ContextHistory(step.original + UIMessage.user("new turn"), reloaded).liveRetain.isEmpty())
        val done = ContextHistory(h.original + question + reply.copy(stopReason = AssistantStopReason.COMPLETED), reloaded)
        assertTrue(done.afterAnswerStep(step.liveRetain.toSet()).retain.isEmpty())
    }

    @Test
    fun `64K and 8 includes tiny batches and stops without extra handoff`() = runTest {
        val tools = (1..21).map { tool(it, if (it == 21) 4 else 13000) }
        val reply = UIMessage.assistant("").copy(parts = tools)
        val h = ContextHistory(listOf(UIMessage.user("go"), reply), state)
        val manager = ContextManager(null) { _, _ -> error("no handoff") }
        val window = ProtectionWindow(h, RequestBudget(64_000, 64_000, 0, Long.MAX_VALUE))
        assertTrue(window.target in 50_000 until 64_000)
        assertTrue(window.recentBudget > 0)
        val result = manager.prepare(h, { throw it }) { source ->
            val step = StepRequest(applyHistoryTrim(source.render()), params).measure(null)
            step.copy(budget = step.budget.copy(reportedBase = 63_000))
        }
        val record = requireNotNull(result.record)
        assertEquals(window.target, record.target)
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
            PreparedModelRequest(StepRequest(it.render(), params), RequestBudget(if (it.checkpoint == null) 66_000 else 42_000, 120_000, 0, Long.MAX_VALUE, reportedBase = 65_000))
        }
        assertEquals(1, calls)
        assertEquals(messages.takeLast(3), result.request.messages.takeLast(3))
        val pinned = h.change(messages.first(), ContextAction.PIN_BODY)
        val tooSmall = params.copy(model = Model(contextLength = 8192))
        val advisory = manager.prepare(pinned, { throw it }) { StepRequest(it.render(), tooSmall).measure(null) }
        assertTrue(!advisory.budget.fits && advisory.budget.canSendChat)
        assertEquals(messages.map { it.id to it.bodyText }, advisory.request.messages.map { it.id to it.bodyText })
        assertEquals(pinned.state, advisory.state)
        val channel = tooSmall.copy(model = tooSmall.model.copy(providerContextLength = 8192))
        val failure = runCatching {
            manager.prepare(pinned, { throw it }) { StepRequest(it.render(), channel).measure(null) }
        }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (failure as? ContextStateException)?.errorCode)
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
    fun `excluded message remains in the transcript but never enters model projection or history reads`() = runTest {
        val excluded = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Text("private excluded body"), tool(1, size = 16, id = "excluded-tool"),
        ))
        val messages = listOf(UIMessage.user("keep before"), excluded, UIMessage.user("keep after"))
        val source = ContextHistory(messages, state)
        val omitted = source.change(excluded, ContextAction.EXCLUDE)
        assertTrue(omitted.statuses.getValue(excluded.id).excluded)
        assertEquals(listOf(messages.first().id, messages.last().id), omitted.active.map { it.id })
        assertFalse(omitted.sent().any { it.id == excluded.id || it.toText().contains("private excluded body") })
        assertEquals(messages, omitted.original)

        val dir = Files.createTempDirectory("ctx-excluded").toFile()
        try {
            val reader = ConversationHistoryReader(
                toolOutputStore = ToolOutputStore.inDirectory(dir),
                conversationId = Uuid.random(),
                currentMessages = { omitted.state.modelHistory(messages) },
            )
            assertTrue(reader.search("private excluded body").hits.isEmpty())
            assertTrue(runCatching { reader.read(historyRef(excluded.id, "excluded-tool", 1)) }.isFailure)
        } finally {
            dir.deleteRecursively()
        }

        val conversation = Conversation.ofId(Uuid.random(), messages = messages.map { it.toMessageNode() })
            .copy(contextState = omitted.state)
        assertEquals(listOf(messages.first(), messages.last()), conversation.dialogueMessages())
        val rebooted = ContextHistory(messages, Json.decodeFromString<ConversationContext>(Json.encodeToString(omitted.state)))
        assertFalse(rebooted.active.any { it.id == excluded.id })
        val included = rebooted.change(excluded, ContextAction.INCLUDE)
        assertTrue(included.active.any { it.id == excluded.id })
        assertFalse(included.statuses.getValue(excluded.id).excluded)
    }

    @Test
    fun `excluding handoff evidence invalidates its descendants without deleting source messages`() = runTest {
        val before = UIMessage.user("retain first")
        val target = UIMessage.assistant("incorrect report must not leak")
        val after = UIMessage.user("continue")
        val parent = ContextCheckpoint(parentId = null,
            covered = listOf(before, target).map { CoveredMessage(it.id, 1) }, handoff = "handoff includes incorrect report")
        val rolling = ContextCheckpoint(parentId = parent.id, covered = listOf(CoveredMessage(after.id, 1)),
            handoff = "child depends on parent")
        val child = ContextHistory(listOf(before, target, after, UIMessage.assistant("follow-up")),
            state.copy(checkpoints = listOf(parent, rolling)))
        assertEquals(2, child.statuses.getValue(target.id).exclusionHandoffs)

        val excluded = child.change(target, ContextAction.EXCLUDE)
        val resolved = ContextHistory(excluded.original, excluded.state)
        assertTrue(resolved.checkpoints.isEmpty())
        assertFalse(resolved.sent().any { it.bodyText.contains("handoff includes") || it.bodyText.contains("incorrect report") })
        assertEquals(listOf(before.id, after.id, child.original.last().id), resolved.active.map { it.id })
        assertTrue(excluded.state.excludedMessages.contains(target.id))

        val included = resolved.change(target, ContextAction.INCLUDE)
        assertTrue(included.active.any { it.id == target.id })
        assertTrue(included.checkpoints.isEmpty())
    }

    @Test
    fun `reincluding a skipped message restores it without invalidating independent evidence`() = runTest {
        val before = UIMessage.user("before")
        val hidden = UIMessage.assistant("skipped output")
        val after = UIMessage.user("after")
        val latest = UIMessage.user("latest")
        val hiddenState = state.copy(excludedMessages = setOf(hidden.id))
        val compacted = ContextHistory(listOf(before, hidden, after, latest), hiddenState)
            .compacted(3, "before and after only")
        assertFalse(compacted.checkpoint!!.slices().any { it.messageId == hidden.id })

        val included = ContextHistory(compacted.original, compacted.state).change(hidden, ContextAction.INCLUDE)
        assertEquals(compacted.checkpoint, included.checkpoints.single())
        assertTrue(included.active.any { it.id == hidden.id })
        assertTrue(included.active.any { it.id == latest.id })
    }

    @Test
    fun `excluded tools do not consume recent batch protection or enter trim candidates`() = runTest {
        val old = UIMessage.assistant("").copy(parts = listOf(tool(1, 6000, "old")))
        val active = UIMessage.assistant("").copy(parts = listOf(tool(2, 6000, "active")))
        val messages = listOf(UIMessage.user("old request"), old, UIMessage.user("next request"), active, UIMessage.user("go"))
        val source = ContextHistory(messages, state).change(old, ContextAction.EXCLUDE)
        val window = ProtectionWindow(source, RequestBudget(64_000, 120_000, 0, Long.MAX_VALUE))
        assertEquals(setOf(BatchKey(active.id, 2, -1)), window.batches)
        assertEquals(listOf(active.id), source.trimCandidates(null).map { it.messageId }.distinct())
        assertFalse(source.handoffPlan(window)?.slices.orEmpty().any { it.messageId == old.id })
    }

    @Test
    fun `rejoin and regenerating a branch never put an excluded message into recalled history`() = runTest {
        val first = UIMessage.user("first")
        val hidden = UIMessage.assistant("excluded secret")
        val final = UIMessage.user("final")
        val reply = UIMessage.assistant("reply")
        val messages = listOf(first, hidden, final, reply)
        val chat = Conversation.ofId(Uuid.random(), messages = messages.map { it.toMessageNode() })
            .copy(contextState = state.copy(excludedMessages = setOf(hidden.id)))
        assertEquals(listOf(first, final, reply), ContextHistory.recall(chat, null, null))
        assertEquals(listOf(first, final), ContextHistory.recall(chat, chat.messageNodes.last().id, null))
        assertEquals(listOf(first, final, reply), ContextHistory.recall(chat, chat.messageNodes.last().id, reply.id))

        val protected = ContextHistory(messages, state).change(hidden, ContextAction.PIN_BODY)
        val unpinned = protected.change(hidden, ContextAction.UNPIN_BODY)
        val retained = unpinned.change(hidden, ContextAction.NEXT)
        val excluded = retained.change(hidden, ContextAction.EXCLUDE)
        assertFalse(excluded.statuses.getValue(hidden.id).protected)
        assertFalse(excluded.statuses.getValue(hidden.id).temporary)
        assertTrue(excluded.state.pins.none { it.messageId == hidden.id })
        assertTrue(excluded.liveRetain.none { it.source.messageId == hidden.id })
        assertTrue(excluded.change(hidden, ContextAction.INCLUDE).active.any { it.id == hidden.id })
        val pinnedExcluded = protected.change(hidden, ContextAction.EXCLUDE)
        assertTrue(pinnedExcluded.state.pins.none { it.messageId == hidden.id })
    }

    @Test
    fun `handoff keeps canonical cursor when an excluded message is skipped`() = runTest {
        val first = UIMessage.user("first"); val firstReply = UIMessage.assistant("first reply")
        val hidden = UIMessage.assistant("excluded user-visible output")
        val second = UIMessage.user("second"); val secondReply = UIMessage.assistant("second reply")
        val current = UIMessage.user("current request")
        val history = ContextHistory(listOf(first, firstReply, hidden, second, secondReply, current), state)
            .change(hidden, ContextAction.EXCLUDE)
        val plan = requireNotNull(history.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null).handoff)
        assertEquals(5, plan.count)
        assertFalse(plan.projection.messages.any { it.id == hidden.id })
        val compacted = history.compacted(plan.count, "only retained evidence", plan.batch, plan.slices)
        val rebooted = ContextHistory(compacted.original, compacted.state)
        assertEquals(1, rebooted.checkpoints.size)
        assertTrue(rebooted.active.any { it.id == current.id })
        assertFalse(rebooted.active.any { it.id == hidden.id })
        assertTrue(rebooted.statuses.getValue(hidden.id).excluded)
    }

    @Test
    fun `legacy context json decodes without explicit exclusion field`() = runTest {
        val legacy = """{"policy":{"enabled":true,"triggerTokens":64000,"keepRecentAgentSteps":8}}"""
        val restored = Json.decodeFromString<ConversationContext>(legacy)
        assertTrue(restored.excludedMessages.isEmpty())
    }

    @Test
    fun `large unsigned input may fold only after the turn and still has a readable ref`() = runTest {
        val large = tool(1, 2).copy(input = """{"path":"out.txt","text":"${"x".repeat(6000)}"}""")
        val reply = UIMessage.assistant("").copy(parts = listOf(large))
        val h = ContextHistory(listOf(UIMessage.user("write"), reply), state)
        assertTrue(h.trimCandidates(null).isEmpty())
        val recent = UIMessage.assistant("").copy(parts = listOf(tool(1, 2)))
        val old = ContextHistory(h.original + UIMessage.user("next") + recent,
            state.copy(policy = policy.copy(keepRecentAgentSteps = 1))).manualTrim(null, 0)
        assertTrue(old.state.trimmed.single().foldCall)
        assertTrue(old.sent()[1].parts.single() is UIMessagePart.Text)
        assertTrue(old.sent()[1].bodyText.contains(historyRef(reply.id, large)))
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
            PreparedModelRequest(StepRequest(it.render(), params), RequestBudget(66000, limit, 0, Long.MAX_VALUE, reportedBase = 65_000))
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
        val chat = Conversation.ofId(Uuid.random(), messages = h.original.map { it.toMessageNode() })
            .copy(contextState = h.state.copy(excludedMessages = setOf(last.id)))
        val fork = requireNotNull(chat.fork(last.id, emptySet()) { it.replace("old", "copy") })
        val clone = ContextHistory(fork)
        assertEquals(h.checkpoint!!.id, clone.checkpoint?.id)
        assertTrue(clone.statuses.getValue(last.id).excluded)
        val dto = JsonInstant.decodeFromString<ConversationDto>(JsonInstant.encodeToString(fork.toDto()))
        assertEquals(1, dto.handoffs.size)
        assertEquals(2, dto.messages.count { it.contextStatus?.handoffId != null })
        assertEquals(clone.statuses.values.toList(), dto.messages.map { it.contextStatus })
        val edited = fork.copy(contextState = fork.contextState.revise(clone.checkpoint!!.id, "changed"))
        val next = ConversationStreamState(ConversationRevision(0, 1L, edited), null, false, false, false)
        assertNull(next.commitSince(ConversationRevision(0, 0L, fork), keepPreview = false))
        assertEquals("changed", edited.toDto().handoffs.single().handoff)
        val pin = clone.change(reply, ContextAction.PIN_BODY)
        assertTrue((pin.active.first().parts.single() as UIMessagePart.Text).isVerbatim)
        assertNull((reply.parts.first() as UIMessagePart.Text).metadata)
    }
}
