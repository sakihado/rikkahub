package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import kotlin.uuid.Uuid
import kotlin.time.Clock
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.tools.workspaceTextPage
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveContextTest {
    private val state = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))
    private val provider = ProviderSetting.OpenAI()
    private val large = Model(modelId = "large", contextLength = 128_000, abilities = listOf(ModelAbility.TOOL))
    private val local = ContextManager(provider, meter = AppRequestMeter) { _, _ -> throw AssertionError("unexpected paid handoff") }

    private fun pages(duplicate: Boolean, count: Int = 4, task: String = "通读并比较每一页"): ContextHistory {
        val book = (1..count + 1).joinToString("\n") { "%02d:".format(it) + "书".repeat(1600) }
        val parts = (1..count).map { step ->
            val line = if (duplicate) 1 else step
            val page = workspaceTextPage("/workspace/book.txt", book, line, 1)
            UIMessagePart.Tool("p$step", "workspace_read_file", "{}", listOf(UIMessagePart.Text(page)), stepIndex = step,
                materialSource = "book-root")
        }
        return ContextHistory(listOf(UIMessage.user(task), UIMessage.assistant("").copy(
            parts = parts, committedPartCount = parts.size,
        )), state)
    }

    private suspend fun prepare(
        history: ContextHistory,
        model: Model = large,
        manager: ContextManager = local,
        previous: InputObservation? = null,
        rejected: Boolean = false,
    ) = manager.prepare(history, { throw it }, previous, rejected) { projection ->
        StepRequest(projection.render().requestHistory(), TextGenerationParams(model)).measure(provider, trackPrefix = true, meter = AppRequestMeter)
    }

    private suspend fun observed(history: ContextHistory, model: Model = large): InputObservation {
        val step = StepRequest(ContextProjection(history).render().requestHistory(), TextGenerationParams(model))
            .measure(provider, trackPrefix = true, meter = AppRequestMeter)
        return checkNotNull(step.budget.observation(TokenUsage(step.budget.inputTokens, 1)))
    }

    @get:org.junit.Rule val directory = org.junit.rules.TemporaryFolder()

    @Test
    fun `a real 64 character lookup is not a request to restore a folded log`() = runTest {
        val log = UIMessagePart.Tool("log", "workspace_shell", "{}",
            listOf(UIMessagePart.Text("line".repeat(2900))), stepIndex = 1)
        val old = UIMessage.assistant("").copy(parts = listOf(log), committedPartCount = 1)
        val messages = listOf(UIMessage.user("inspect"), old, UIMessage.user("check one line"))
        val source = ContextHistory(messages, state)
        val folded = source.trimmed(source.trimCandidates(null))
        assertEquals(1, folded.state.trimmed.size)
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(directory.root), Uuid.random()) { folded.modelBranch }
        val ref = historyRef(old.id, log)
        val page = reader.read(ref, limit = 64)
        assertTrue(page.hasMore && page.content.length == 64)
        val read = UIMessagePart.Tool("check", "conversation_history", "{}", listOf(UIMessagePart.Text(
            """{"action":"read","ref":"$ref","content":${JsonInstant.encodeToString(page.content)}}""")),
            stepIndex = 2, executionScope = "scope", finishedAt = Clock.System.now())
        val history = ContextHistory(messages + UIMessage.assistant("").copy(parts = listOf(read), committedPartCount = 1), folded.state)
        val baseline = prepare(history.copy(state = folded.state.copy(policy = state.policy.copy(enabled = false))))
        for (previous in listOf(null, observed(history))) {
            val result = prepare(history, previous = previous)
            assertEquals(baseline.budget.inputTokens, result.budget.inputTokens)
            assertEquals(baseline.request.messages, result.request.messages)
            assertEquals(folded.state.trimmed, result.state.trimmed)
            assertNull(prepare(history.copy(state = result.state)).record)
        }
    }

    @Test fun `a higher target releases ordinary references sooner but never comparison evidence or an explicit hold`() = runTest {
        suspend fun run(percent: Int, task: String = "continue", keep: Int = 0): PreparedContext {
            val raw = pages(false, 3, task)
            val policy = state.policy.copy(triggerTokens = 4000, targetPercent = percent, keepRecentAgentSteps = keep, allowHandoff = false)
            val reopened = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(state.copy(policy = policy)))
            val h = raw.copy(state = reopened)
            return prepare(h, previous = observed(h))
        }
        assertTrue(run(75).state.trimmed.isEmpty())
        val high = run(95)
        assertEquals(1, high.state.trimmed.size)
        assertTrue(high.budget.inputTokens < run(75).budget.inputTokens)
        assertTrue(run(95, "通读并比较每一页").state.trimmed.isEmpty())
        assertTrue(run(95, keep = 3).state.trimmed.isEmpty())

        // Real contiguous pages stay active outside the recent window while a mixed-in unrelated read exits.
        val multi = pages(false, 4, "通读并比较每一页")
        val reply = multi.original.last()
        val unrelated = UIMessagePart.Tool(
            "u0", "workspace_read_file", """{"path":"/workspace/unrelated.log","offset":1}""",
            listOf(UIMessagePart.Text(workspaceTextPage("/workspace/unrelated.log", "noise:" + "杂".repeat(1600), 1, 1))),
            stepIndex = 0,
        )
        val mixed = ContextHistory(
            listOf(multi.original.first(), reply.copy(parts = listOf(unrelated) + reply.parts, committedPartCount = 5)),
            state.copy(policy = state.policy.copy(triggerTokens = 4000, targetPercent = 95, keepRecentAgentSteps = 1, allowHandoff = false)),
        )
        val trimmed = prepare(mixed, previous = observed(mixed))
        assertEquals(listOf("u0"), trimmed.state.trimmed.map { it.toolCallId })
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(directory.root), Uuid.random()) { mixed.modelBranch }
        assertTrue(reader.read(historyRef(reply.id, unrelated)).content.contains("noise:"))
    }

    @Test
    fun `same size book stays intact above preference while redundant pages shrink far below it`() = runTest {
        val book = pages(false)
        val preferred = state.copy(policy = state.policy.copy(triggerTokens = 2000))
        val active = prepare(ContextHistory(book.original, preferred))
        assertTrue(active.budget.inputTokens > 2000)
        assertNull(active.record)
        assertEquals(book.original, active.request.messages)
        val history = pages(true).copy(state = preferred)
        val result = prepare(history)
        assertEquals(active.budget.inputTokens, result.record?.before)
        assertEquals("preference", result.record?.reason)
        assertEquals(3, result.state.trimmed.size)
        assertTrue(result.budget.inputTokens < active.budget.inputTokens)
        assertEquals(history.original.last().parts.last(), result.request.messages.last().parts.last())
        val next = prepare(ContextHistory(history.original, result.state))
        assertNull(next.record)
        assertEquals(result.request.messages, next.request.messages)
        val off = ContextHistory(history.original, state.copy(policy = state.policy.copy(enabled = false)))
        assertEquals(history.original, prepare(off, rejected = true).request.messages)
        assertTrue(off.manualTrim(provider, 0, meter = AppRequestMeter).state.trimmed.isNotEmpty())
    }

    @Test
    fun `ordinary results remain intact even with a trusted report and a short append`() = runTest {
        val source = pages(false, 9, task = "continue")
        assertNull(prepare(source).record) // ordinary is not known to be redundant
        val result = prepare(source, previous = observed(source))
        assertNull(result.record)
        assertTrue(result.state.trimmed.isEmpty())
        val appended = source.original.last().let {
            it.copy(parts = it.parts + UIMessagePart.Text("small addition"), committedPartCount = it.parts.size + 1)
        }
        val next = prepare(ContextHistory(source.original.dropLast(1) + appended, result.state))
        assertNull(next.record)
        assertEquals(result.request.messages.last().parts, next.request.messages.last().parts.dropLast(1))
    }

    @Test
    fun `spare capacity alone cannot justify rewriting a duplicate or mixed shell evidence`() = runTest {
        val pages = pages(false, 12, "不需要通读所有实现")
        val reply = pages.original.last()
        val first = reply.getTools().first()
        val parts = reply.parts + first.copy(toolName = "workspace_shell", toolCallId = "rules", stepIndex = 13,
            output = listOf(UIMessagePart.Text("delivery rules\n" + "文".repeat(30000)))) +
            first.copy(toolCallId = "copy", stepIndex = 14) + (15..23).map {
                first.copy(toolCallId = "tiny$it", stepIndex = it, output = listOf(UIMessagePart.Text("ok")))
            }
        val history = ContextHistory(pages.original.dropLast(1) + reply.copy(parts = parts, committedPartCount = parts.size),
            state.copy(policy = state.policy.copy(triggerTokens = 272000, keepRecentAgentSteps = 8)))
        val model = large.copy(contextLength = 1000000)
        assertEquals(MaterialUse.ORDINARY, InformationPolicy.AGENT.assess(history.facts.fact(history.units(reply.id)[1]).signals))
        val result = prepare(history, model, previous = observed(history, model))
        assertTrue(result.state.trimmed.isEmpty())
        assertTrue(result.request.messages.last().parts.contains(parts[12]))
    }

    @Test
    fun `a single small redundant page cannot qualify for cleanup from calibration drift alone`() = runTest {
        val source = pages(true, 2)
        val reply = source.original.last()
        val smaller = reply.copy(parts = reply.getTools().map { tool ->
            val content = (tool.output.single() as UIMessagePart.Text).text.replace("书".repeat(1600), "书".repeat(350))
            tool.copy(output = listOf(UIMessagePart.Text(content)))
        })
        val h = ContextHistory(source.original.dropLast(1) + smaller, state)
        val raw = prepare(h)
        val anchor = raw.budget.observation(TokenUsage(raw.budget.inputTokens + 5000, 20))
        assertNull(prepare(h, previous = anchor).record)
    }

    @Test
    fun `neither a hit nor a miss is a rewrite opportunity but hard pressure still wins`() = runTest {
        val source = pages(true, 2)
        val padded = ContextHistory(listOf(UIMessage.user("序".repeat(15_000)), UIMessage.assistant("ok")) + source.original, state)
        val off = ContextHistory(padded.original, state.copy(policy = state.policy.copy(enabled = false)))
        val first = prepare(off).budget
        val hit = TokenUsage(first.inputTokens, 10, cachedTokens = first.inputTokens - 500)
        val once = first.observation(hit)!!
        assertFalse(once.trend.warm)
        val warm = prepare(off, previous = once).budget.observation(hit)!!
        assertTrue(warm.trend.warm)
        val append = prepare(padded, previous = warm)
        assertNull(append.record)
        assertEquals(padded.original, append.request.messages)
        val miss = append.budget.observation(hit.copy(cachedTokens = 0))!!
        assertNull(prepare(padded, previous = miss).record)
        val strict = state.copy(policy = state.policy.copy(strictInputTokens = hit.promptTokens - 200))
        val forced = prepare(ContextHistory(padded.original, strict), previous = warm)
        assertTrue(forced.budget.fits && forced.state.trimmed.isNotEmpty())
        assertFalse(prepare(off, large.copy(modelId = "changed"), previous = warm).budget.trend.warm)
    }

    @Test fun `an ignored low bill requires an actual reduction before dispatch and cannot verify a soft handoff`() = runTest {
        val pages = pages(true, 3)
        val messages = listOf(UIMessage.user("序".repeat(245_700)), UIMessage.assistant("ok")) + pages.original
        val model = large.copy(contextLength = 1_000_000, contextLengthExplicit = true)
        val off = state.policy.copy(enabled = false)
        val raw = prepare(ContextHistory(messages, state.copy(policy = off)), model).budget
        val previous = raw.observation(TokenUsage(4000, 1, 3900))
        val limit = 250_000
        assertTrue(raw.inputTokens > limit)
        val policy = state.policy.copy(strictInputTokens = limit, allowHandoff = false)
        val allowed = prepare(ContextHistory(messages, state.copy(policy = policy)), model, previous = previous)
        assertEquals(4000, allowed.baseline.ignoredInput)
        assertTrue(allowed.budget.localTokens <= limit && allowed.state.trimmed.isNotEmpty())
        allowed.budget.requireDispatch(AppRequestMeter.files, limit)
        val soft = state.policy.copy(triggerTokens = 100_000, allowHandoff = true)
        val deferred = prepare(ContextHistory(messages, state.copy(policy = soft)), model, previous = previous)
        assertNull(deferred.baseline.reportedBase)
        assertTrue(deferred.state.checkpoints.isEmpty())
    }

    @Test
    fun `a lost correction is not a saving and cannot clear a strict budget on its own`() = runTest {
        val history = pages(true, 2).copy(state = state.copy(policy = state.policy.copy(triggerTokens = 2000)))
        val off = ContextHistory(history.original, state.copy(policy = state.policy.copy(enabled = false)))
        val raw = prepare(off).budget
        val reported = raw.inputTokens + 3000
        val previous = checkNotNull(raw.observation(TokenUsage(reported, 1)))
        val localResult = prepare(history)
        val saved = raw.inputTokens - localResult.budget.inputTokens
        val corrected = prepare(history, previous = previous)
        val record = checkNotNull(corrected.record)
        assertEquals(saved, record.before - record.after)
        assertEquals(record.after, record.afterTrim)
        val limited = ContextHistory(history.original, state.copy(policy = state.policy.copy(
            strictInputTokens = localResult.budget.inputTokens + 1,
        )))
        val failure = runCatching { prepare(limited, previous = previous) }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (failure as? ContextStateException)?.errorCode)
    }

    @Test
    fun `small model can borrow active pages and large model restores only automatic choices`() = runTest {
        val book = pages(false)
        val full = prepare(book)
        val small = prepare(book, large.copy(modelId = "small", providerInputLimit = 2800))
        assertTrue(small.budget.fits && small.state.trimmed.isNotEmpty())
        assertEquals(book.original.last().parts.last(), small.request.messages.last().parts.last())
        val saved = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(small.state))
        val medium = prepare(ContextHistory(book.original, saved), large.copy(modelId = "medium", providerInputLimit = 6100))
        assertTrue(medium.budget.fits)
        assertTrue(medium.state.trimmed.size in 1 until saved.trimmed.size)
        val stable = prepare(ContextHistory(book.original, medium.state), large.copy(modelId = "medium", providerInputLimit = 6100))
        assertEquals(medium.state.trimmed, stable.state.trimmed)
        val back = prepare(ContextHistory(book.original, medium.state))
        assertEquals(full.request.messages, back.request.messages)
        assertEquals("restored", back.record?.result)
        assertTrue(back.state.trimmed.isEmpty())
        val manual = saved.copy(trimmed = saved.trimmed.mapTo(mutableSetOf()) { it.copy(manual = true) })
        assertEquals(small.request.messages, prepare(ContextHistory(book.original, manual)).request.messages)
        val excluded = saved.copy(excludedMessages = setOf(book.original.last().id))
        assertEquals(listOf(book.original.first()), prepare(ContextHistory(book.original, excluded)).request.messages)
    }

    @Test fun `under preference activation can exchange ordinary logs but never take a protected or manual item`() = runTest {
        fun log(id: String, n: Int, size: Int) = UIMessagePart.Tool(id, "workspace_shell", "{}",
            listOf(UIMessagePart.Text(id.repeat(size))), stepIndex = n)
        val old = log("a", 1, 32_000)
        val wanted = log("b", 2, 16_000)
        val tail = log("c", 3, 100)
        val row = UIMessage.assistant("").copy(parts = listOf(old, wanted, tail), committedPartCount = 3)
        val raw = ContextHistory(listOf(UIMessage.user("inspect"), row), state.copy(policy = state.policy.copy(
            triggerTokens = 10_000, allowHandoff = false)))
        val folded = raw.trimmed(raw.trimCandidates(null).filter { it.toolCallId == "b" })
        val untouched = prepare(folded)
        assertTrue(untouched.budget.inputTokens in 7000..9999)
        assertEquals(folded.state.trimmed, untouched.state.trimmed)
        val change = WorkChange(raw.ids, 3, checkNotNull(raw.workSources.version(3)), WorkPatch(activate = historyRef(row.id, wanted)))
        val active = folded.copy(state = folded.state.copy(work = listOf(change)))
        val result = prepare(active)
        assertEquals(listOf("a"), result.state.trimmed.map { it.toolCallId })
        assertTrue(result.budget.inputTokens < 10_000)
        assertTrue(wanted in result.request.messages.flatMap { it.getTools() })
        assertEquals(result.state.trimmed, prepare(active.copy(state = result.state)).state.trimmed)
        val pinned = active.applyCommand(ContextCommand(row.id, active.statusFor(row.id)!!.version, ContextAction.PIN_TOOL, 0), null)
        assertEquals(folded.state.trimmed, prepare(pinned).state.trimmed)
        val manual = active.copy(state = active.state.copy(trimmed = setOf(active.state.trimmed.single().copy(manual = true))))
        assertEquals(manual.state.trimmed, prepare(manual).state.trimmed)
        val held = active.copy(state = active.state.copy(policy = active.state.policy.copy(keepRecentAgentSteps = 8)))
        assertEquals(held.state.trimmed, prepare(held).state.trimmed)
        val strict = active.copy(state = active.state.copy(policy = active.state.policy.copy(strictInputTokens = 9_000)))
        assertEquals(result.state.trimmed, prepare(strict).state.trimmed)

        // The predicted swap fits, the complete measured projection does not. An
        // unrelated request-body increase must not publish the intermediate eviction.
        var checked = false
        val declined = local.prepare(active, { throw it }) { projection ->
            val messages = projection.render().requestHistory()
            val next = StepRequest(messages, TextGenerationParams(large)).measure(provider, trackPrefix = true, meter = AppRequestMeter)
            if (wanted in messages.flatMap { it.getTools() } && old !in messages.flatMap { it.getTools() }) {
                checked = true
                next.copy(budget = next.budget.copy(bodyLimit = 1))
            } else next
        }
        assertTrue(checked)
        assertNull(declined.record)
        assertEquals(folded.state.trimmed, declined.state.trimmed)
    }

    @Test
    fun `automatic stage can expand and be reused while a revised or manual card stays applied`() = runTest {
        val book = UIMessage.user("evidence".repeat(5000))
        val messages = listOf(book, UIMessage.assistant("noted"), UIMessage.user("next"))
        val raw = ContextHistory(messages, state)
        val change = WorkChange(raw.ids.take(2), 1, checkNotNull(raw.workSources.version(1, 2)), WorkPatch(activate = book.bodyRef()))
        val active = ContextHistory(messages, state.copy(work = listOf(change)))
        val compacted = active.compacted(2, "stage A", automatic = true)
        val stage = compacted.stages.single()
        val full = prepare(compacted)
        assertTrue(book in full.request.messages)
        assertFalse(full.request.messages.any { "stage A" in it.toText() })
        val expanded = ContextHistory(messages, full.state)
        assertEquals(stage.handoff, expanded.stage(stage.stageRef).handoff)
        val reduced = prepare(expanded, Model(modelId = "small", providerInputLimit = 2400))
        assertEquals("reused", reduced.record?.result)
        assertEquals(stage, reduced.state.checkpoints.single())
        assertTrue(reduced.request.messages.any { "stage A" in it.toText() })
        val revised = ContextHistory(messages, full.state.revise(stage.id, "user correction"))
        assertFalse(book in prepare(revised).request.messages)
        assertTrue(prepare(revised).request.messages.any { "user correction" in it.toText() })
        assertFalse(book in prepare(active.compacted(2, "manual")).request.messages)
        val other = ContextHistory(messages.drop(1), full.state)
        assertTrue(other.stages.isEmpty())
        assertFalse(prepare(other).request.messages.any { "stage A" in it.toText() })
    }

    @Test
    fun `a closed phase below capacity needs a real cost advantage before calling a model`() = runTest {
        var calls = 0
        val manager = ContextManager(provider, meter = AppRequestMeter) { projection, _ ->
            calls++
            assertEquals(2, projection.messages.size)
            "former phase"
        }
        suspend fun plan(size: Int, ended: Boolean): PreparedContext {
            val raw = ContextHistory(listOf(UIMessage.user("start"), UIMessage.assistant("答".repeat(size)),
                UIMessage.user("continue")), state)
            val change = WorkChange(raw.ids.take(2), 1, checkNotNull(raw.workSources.version(1, 2)), WorkPatch(endPhase = ended))
            val h = ContextHistory(raw.original, state.copy(work = listOf(change)))
            assertNull(prepare(h).record) // do not pay for phase closure on an unverified local estimate
            return prepare(h, manager = manager, previous = observed(h))
        }
        assertNull(plan(600, true).record)
        assertNull(plan(22_000, false).record)
        val result = plan(22_000, true)
        assertEquals(1, calls)
        assertEquals("closed_phase", result.record?.reason)
        assertTrue(result.state.checkpoints.single().reversible)
        assertEquals("continue", result.request.messages.last().toText())
    }

    @Test
    fun `tiny closed phase cannot starve a later large turn under pressure`() = runTest {
        val small = listOf(UIMessage.user("hello"), UIMessage.assistant("ready"))
        val largeTurn = listOf(UIMessage.user("next task"), UIMessage.assistant("证".repeat(14_000)))
        val recent = listOf(UIMessage.user("later"), UIMessage.assistant("近".repeat(6000)), UIMessage.user("continue"))
        val raw = ContextHistory(small + largeTurn + recent, state)
        val change = WorkChange(raw.ids.take(2), 1, checkNotNull(raw.workSources.version(1, 2)), WorkPatch(endPhase = true))
        val source = ContextHistory(raw.original, state.copy(work = listOf(change), policy = state.policy.copy(triggerTokens = 8000)))
        var calls = 0
        val manager = ContextManager(provider, meter = AppRequestMeter) { projection, _ ->
            calls++
            assertEquals(largeTurn, projection.messages)
            "next task complete"
        }
        for (cap in listOf(128_000, 16_000)) {
            val model = large.copy(providerInputLimit = cap)
            val result = prepare(source, model, manager, previous = observed(source, model))
            assertEquals("handoff", result.record?.result)
            assertEquals(small + recent, ContextHistory(source.original, result.state).active)
        }
        // An unverified estimate still enforces hard limits, including the summary's own capacity.
        val blocked = runCatching { prepare(source, large.copy(providerInputLimit = 13_000), manager) }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (blocked as? ContextStateException)?.errorCode)
        assertEquals(2, calls)
        val manual = source.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, provider, meter = AppRequestMeter)
        assertEquals(small, manual.handoff?.projection?.messages)
    }

    @Test
    fun `forecast alone never authorizes a summary or waives cost`() = runTest {
        val source = ContextHistory(listOf(UIMessage.user("old"), UIMessage.assistant("文".repeat(6800)),
            UIMessage.user("recent"), UIMessage.assistant("答".repeat(35000)), UIMessage.user("next")), state)
        val estimate = RequestBudget(70000, 100000, 0, Long.MAX_VALUE, trend = InputTrend(growth = 33000))
        for (origin in listOf(MaintenanceOrigin.AUTOMATIC, MaintenanceOrigin.USER, MaintenanceOrigin.DEBUG)) {
            val options = if (origin == MaintenanceOrigin.AUTOMATIC) null else MaintenanceOptions()
            val events = mutableListOf<ResearchEvent>()
            val research = if (origin == MaintenanceOrigin.AUTOMATIC) {
                ContextResearch({ true }, { events += it }, { error("lost observation") })
            } else null
            val plan = source.planMaintenance(origin, MaintenanceIntent.SMART, provider, budget = estimate,
                options = options, meter = AppRequestMeter, research = research)
            if (research != null) {
                val choice = events.filterIsInstance<ResearchEvent.Choice>().single()
                assertEquals(SelectionOutcome.DEFERRED, choice.outcome)
                assertEquals(ResearchCode.UNVERIFIED_INPUT, choice.deferred)
                assertNull(choice.releasable)
            }
            assertEquals("unverified_input", plan.deferred)
            assertNull(plan.handoff)
            val anchored = source.planMaintenance(origin, MaintenanceIntent.SMART, provider,
                budget = estimate.copy(reportedBase = 68000), options = options, meter = AppRequestMeter)
            assertNull(anchored.handoff)
        }
    }

    @Test
    fun `a soft preference must cover summary cost and cannot spend a lost calibration after trimming`() = runTest {
        val preferred = state.copy(policy = state.policy.copy(triggerTokens = 9000))
        fun old(size: Int) = listOf(UIMessage.user("start"), UIMessage.assistant("文".repeat(size)))
        val small = ContextHistory(old(9000) + old(5000) + UIMessage.user("next"), preferred)
        val paid = small.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, provider, meter = AppRequestMeter)
        assertTrue(paid.requiresModel && paid.estimatedNetTokens > 0)
        assertNull(prepare(small, previous = observed(small)).record)
        val recent = pages(true, count = 2)
        val h = ContextHistory(old(30_000) + old(5000) + recent.original, preferred)
        val result = prepare(h, previous = observed(h))
        assertEquals("trimmed", result.record?.result)
        assertNull(result.budget.reportedBase)
        assertEquals("live_usage", result.record?.inputBasis)
        assertTrue(result.budget.inputTokens > preferred.policy.triggerTokens)
        assertTrue(result.state.checkpoints.isEmpty())
    }

    @Test
    fun `rejection reuses the regular local plan even when reported capacity looked ample`() = runTest {
        val source = pages(false, task = "continue")
        val initial = prepare(source)
        assertNull(initial.record)
        val smaller = prepare(source, rejected = true)
        assertEquals("rejected", smaller.record?.reason)
        assertTrue(smaller.budget.inputTokens < initial.budget.inputTokens)
        assertEquals(source.original.last().parts.last(), smaller.request.messages.last().parts.last())
    }
}
