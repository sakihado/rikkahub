package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UserOrigin
import me.rerere.ai.ui.ReplayQuestion
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.rikkahub.service.hiddenFromDebug
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.ui.pages.chat.TimelineProjection
import me.rerere.rikkahub.ui.pages.chat.TimelineProjectionConfig
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.web.dto.toDto
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.RequestFiles
import me.rerere.rikkahub.service.manualPlan
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Assert.*
import org.junit.Test

class OriginalContextTest {
    private val model = ContextBaselineWorkloads.defaultModel()
    private val params = TextGenerationParams(model)
    private val a = ContextBaselineWorkloads.defaultResponsesProvider()
    private val google = ProviderSetting.Google(apiKey = "google-fixture")
    private val run = Uuid.random()
    private val question = HistoryInput(InputOrigin.User, text("opening-task"))
    private val input = HistoryInput(InputOrigin.User, text("android-constraint"))
    private val node = Uuid.random()
    private val answer = HistoryCandidate.answer(question.id)
    private val chat = Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(question))
        .addCandidate(node, answer)
    private fun text(value: String) = listOf(UIMessagePart.Text(value))
    private fun call(id: String = "repeated", name: String = "workspace_read_file") =
        ResponseBlock.Call(id, name, """{"path":"/workspace/log"}""", false)
    private fun result(call: ResponseBlock.Call, value: String) = LocalResult(call.id, LocalResult.Outcome.SUCCESS, text(value))
    private fun step(vararg extra: HistoryInput, route: ProviderSetting = a) =
        ModelStep(run, route.executionSource(model), extra.map { it.id })
    private fun Conversation.append(vararg items: HistoryOriginal) = appendOriginals(node, answer.id, *items)
    private fun isolated(block: suspend HistoryDatabase.() -> Unit) = runTest {
        HistoryDatabase().use { it.create(); it.block() }
    }

    private suspend fun ContextHistory.command(id: Uuid, action: ContextAction, index: Int = -1, value: String = "") =
        applyCommand(ContextCommand(id, statusFor(id)!!.version, action, index, value), a, params, AppRequestMeter)

    private suspend fun wire(history: ContextHistory, route: ProviderSetting = a): String {
        val request = StepRequest(ContextProjection(history).render().requestHistory().expandNotices(), params)
        val measured = request.measure(route, meter = AppRequestMeter)
        val body = ContextBaselineWorkloads.captureWireBody(route, measured.step)
        assertEquals(body, ContextBaselineWorkloads.captureWireBody(route, request))
        return body
    }

    @Test fun `preset USER material is neither delegated nor personal in the active context and Web`() {
        val role = Assistant(presetMessages = listOf(UIMessage.user("sample instruction")))
        val preset = Settings(assistants = listOf(role), assistantId = role.id)
            .newConversation(Uuid.random(), role.id, null)
        val id = preset.messageNodes.single().selectedId
        val view = ContextHistory(preset)
        assertFalse(checkNotNull(view.statusFor(id)).delegated)
        assertFalse(view.byId.getValue(id).personalInput)
        val status = checkNotNull(preset.toDto().messages.single().contextStatus)
        assertFalse(status.delegated)
        assertEquals(UserOrigin.AUTHORED, status.origin)
        assertTrue(preset.conversationHandoff().toString().contains("\"origin\":\"authored\""))
        val edited = preset.editMessage(id, text("revised"))
        assertEquals(UserOrigin.AUTHORED, ContextHistory(edited).branch.single().userOrigin)
        val delegated = preset.editMessage(id, text("diagnostic replacement"), delegatedBy = "private-request")
        assertEquals(UserOrigin.DELEGATED, ContextHistory(delegated).branch.single().userOrigin)
        assertFalse(delegated.conversationHandoff().toString().contains("private-request"))
    }

    @Test fun `answer operations resolve local rows irrespective of paragraph layout or reused tool id`() = isolated {
        val start = ExecutionStart(chat.id, a.executionSource(model), 1, "first")
        val resume = ExecutionStart(chat.id, google.executionSource(model), 1, "next")
        val left = call()
        val right = call()
        val one = step().copy(executionId = start.id)
        val two = step(input, route = google).copy(executionId = resume.id)
        val attempt = ModelAttempt(one.id)
        val retry = ModelAttempt(two.id)
        val first = ModelResponse(one.id, listOf(ResponseBlock.Content(text("Intro\n\nDetails").single()), left), attemptId = attempt.id)
        val second = ModelResponse(two.id, listOf(right, ResponseBlock.Content(text("Final").single())), attemptId = retry.id)
        val saved = repo.insertConversation(chat.append(start, one, attempt, first, result(left, "alpha"),
            ExecutionEnd(start.id, AssistantStopReason.CANCELLED), resume, input, two, retry, second, result(right, "beta"),
            ExecutionEnd(resume.id, AssistantStopReason.COMPLETED)))
        val loaded = reopen(saved.id)
        val history = ContextHistory(loaded)
        val card = loaded.messageNodes.last()
        val text = card.currentMessage.toText()
        assertTrue(text.indexOf("Details") < text.indexOf("用户补充") && text.indexOf("android-constraint") < text.indexOf("Final"))
        assertEquals(text, card.buildFavoritePreview())
        val status = checkNotNull(history.statusFor(answer.id))
        val web = loaded.toDto().messages.last()
        assertEquals(status, web.contextStatus)
        assertEquals(listOf(2, 3), web.messages.single().supplementIndices)
        assertEquals(listOf(1, 4), status.tools.map { it.index })
        val projections = listOf(false, true).map { split ->
            val timeline = TimelineProjection.project(ConversationDisplay(loaded, null), history, MarkdownDocumentCache(),
                TimelineProjectionConfig(splitAssistantParagraphs = split, selectedMessages = setOf(answer.id)))
            assertTrue(timeline.items.isNotEmpty())
            timeline.items.forEach {
                assertEquals(answer.id, it.messageId)
                assertEquals(text, timeline.message(it).toText())
                assertEquals(2, timeline.message(it).executionSegments.size)
                assertTrue(timeline.matchesCommitted(card.currentMessage))
            }
            timeline.items.size
        }
        assertNotEquals(projections.first(), projections.last())
        val marked = history.command(answer.id, ContextAction.PIN_TOOL, 4)
        assertEquals(second.id, marked.state.pins.single().messageId)
        assertEquals(0, marked.state.pins.single().index)
        assertEquals(first.id to 1, history.locate(answer.id, 1))
        val excluded = marked.command(answer.id, ContextAction.EXCLUDE)
        assertTrue(excluded.state.pins.isEmpty())
        assertTrue(excluded.modelBranch.none { it.answerOrInput == answer.id })
        assertFalse("android-constraint" in wire(excluded))
        assertTrue("android-constraint" in wire(excluded.command(answer.id, ContextAction.INCLUDE)))
        assertTrue(loaded.copy(contextState = history.command(input.id, ContextAction.EXCLUDE).state).hiddenFromDebug(answer.id))
        val stale = ContextCommand(answer.id, status.version, ContextAction.PIN_TOOL, 4)
        val edited = loaded.editMessage(answer.id, text("revised"))
        assertNull(edited.fork(answer.id, emptySet()) { it })
        assertNull(edited.deleteMessage(answer.id))
        assertTrue(runCatching { ContextHistory(edited).resolve(stale) }.isFailure)
        val back = edited.selectBranch(node, 0)
        assertTrue(runCatching { ContextHistory(back).resolve(stale) }.isFailure)
        assertEquals(saved.messageNodes.last().selectedCandidate, back.messageNodes.last().selectedCandidate)
        val translated = edited.withTranslation(edited.messageNodes.last().selectedId, "translation")
        repo.commitConversation(loaded, translated)
        val persisted = reopen(chat.id)
        assertEquals("translation", persisted.currentMessages.last().translation)
        assertEquals("revised", ContextHistory(persisted).modelBranch.last().toText())
        assertTrue(persisted.messageNodes.last().selectedCandidate!!.calls.isEmpty())
        val removed = checkNotNull(persisted.deleteMessage(question.id))
        repo.commitConversation(persisted, removed)
        assertTrue(reopen(chat.id).messageNodes.single().candidates!!.all { it.questionRemoved })
    }

    @Test fun `parallel pairs before notices and supplements and signed empty tail after them follow their own sources`() = isolated {
        val left = call("left-call")
        val right = call("right-call")
        val read = call("final-call")
        val first = step()
        val notice = HistoryInput(InputOrigin.Runtime, listOf(UIMessagePart.Notice("job", "runtime-finished")))
        val other = input.copy(id = Uuid.random(), parts = text("later-constraint"))
        val second = step(input, other, route = google)
        val third = step()
        val thought = UIMessagePart.Reasoning("private-text", metadata = OpenAIReasoningMetadata("rs_1", "sealed-a").toMetadata())
        val signature = GoogleThoughtMetadata("signed-empty", "google:${google.id}:generativelanguage.googleapis.com",
            signatureOnly = true).toMetadata()
        val search = ContextBaselineWorkloads.responsesServerSearch("srv-1", "private-query", "search-out")
        val mirror = UIMessagePart.Tool("mirror", "external_write", "{}", text("external-material"))
        val saved = repo.insertConversation(chat.append(first, ModelResponse(first.id, listOf(
            ResponseBlock.Content(thought), ResponseBlock.Content(search), left, right,
        )), result(right, "right-result"), result(left, "left-result"), notice, input, other, second,
            ModelResponse(second.id, listOf(read, ResponseBlock.Content(UIMessagePart.Text("", metadata = signature)))),
            result(read, "final-result"), third, ModelResponse(third.id, listOf(
                ResponseBlock.External(mirror), ResponseBlock.Content(UIMessagePart.Text("final-conclusion")),
            ))))
        val reopened = reopen(saved.id)
        val history = ContextHistory(reopened)
        assertEquals(question.id, history.modelBranch[history.modelBranch.questionStart].id)
        assertEquals(other.id, history.modelBranch.last { it.personalInput }.id)
        val facts = history.facts
        assertEquals(question.id, facts.question)
        assertEquals(other.id, facts.personal)
        assertEquals(setOf(question.id, input.id, other.id), facts.inputs)
        val calls = history.units.filter { (it.part as? UIMessagePart.Tool)?.isLocallyOwned == true }
        val before = facts.fact(calls.first())
        assertEquals(before.batch, facts.fact(calls[1]).batch)
        assertEquals(question.id to ReplayQuestion(question.id).group, before.anchor)
        val extended = ReplayQuestion.input(other.id, ReplayQuestion.input(input.id, ReplayQuestion(question.id)))
        assertEquals(other.id to extended.group, facts.fact(calls.last()).anchor)
        val hidden = history.command(other.id, ContextAction.EXCLUDE).facts
        assertEquals(input.id, hidden.personal)
        assertFalse(other.id in hidden.inputs)
        assertEquals(other.id to extended.group, hidden.anchor(calls.last()))
        assertEquals(3, history.modelBranch.flatMap { it.getTools() }.count { it.isLocallyOwned })
        for (route in listOf(a, google, a.copy(apiKey = "foreign"), ContextBaselineWorkloads.defaultClaudeProvider(), google, a)) {
            val body = wire(history, route)
            val order = listOf("opening-task", "left-result", "right-result", "runtime-finished", "android-constraint",
                "later-constraint", "final-result", "final-conclusion").map { body.indexOf(it) }
            assertTrue("${route.name}: $order", order.first() >= 0 && order.zipWithNext().all { it.first < it.second })
            assertFalse("external_write" in body || "private-text" in body)
            assertEquals(route == a, "sealed-a" in body)
            assertEquals(route == a, "private-query" in body)
            assertEquals(route == google, "signed-empty" in body)
        }
        val switched = reopened.editMessage(answer.id, text("replacement"))
        assertEquals(switched, switched.withGoogleThoughtSignaturesIgnored(answer.id, true))
        val ignore = reopened.withGoogleThoughtSignaturesIgnored(answer.id, true)
        assertEquals(reopened.messageNodes, ignore.messageNodes)
        assertFalse("signed-empty" in wire(ContextHistory(ignore), google))
        assertTrue("signed-empty" in wire(ContextHistory(ignore.withGoogleThoughtSignaturesIgnored(answer.id, false)), google))
        for (id in listOf(input.id, question.id)) {
            val missing = wire(history.command(id, ContextAction.EXCLUDE), google)
            assertFalse("signed-empty" in missing)
            assertTrue("final-result" in missing)
        }
        val withoutNotice = wire(history.command(notice.id, ContextAction.EXCLUDE), google)
        assertTrue("signed-empty" in withoutNotice && "runtime-finished" !in withoutNotice)
        val excluded = history.command(other.id, ContextAction.EXCLUDE)
        val redacted = wire(excluded, google)
        assertFalse("later-constraint" in redacted || "signed-empty" in redacted)
        assertTrue("android-constraint" in redacted)
    }

    private fun settled(step: ModelStep, response: ModelResponse): Array<HistoryOriginal> {
        val start = ExecutionStart(chat.id, step.source, 1, "fixture", id = step.executionId)
        val attempt = ModelAttempt(step.id)
        return arrayOf(start, step, attempt, response.copy(attemptId = attempt.id),
            ExecutionEnd(start.id, AssistantStopReason.COMPLETED))
    }

    @Test fun closedAnswerKeepsSupplementWhenOpeningHasAnExactCopy() = isolated {
        val wording = "只读调查，保留原始日志，所有修改都必须另行确认。".repeat(12)
        val opening = question.copy(parts = text(wording))
        val restriction = input.copy(parts = text("只查 Android 16"))
        val before = step()
        val after = step(restriction)
        val done = step()
        val one = call("older")
        val two = call("newer")
        val first = ModelResponse(before.id, listOf(one))
        val second = ModelResponse(after.id, listOf(two))
        val end = ModelResponse(done.id, listOf(ResponseBlock.Content(UIMessagePart.Text("调查结果".repeat(600)))))
        val firstAttempt = ModelAttempt(before.id)
        val secondAttempt = ModelAttempt(after.id)
        val lastAttempt = ModelAttempt(done.id)
        val raw = Conversation.ofId(chat.id).addCandidate(Uuid.random(), HistoryCandidate.input(opening))
            .addCandidate(node, answer).append(ExecutionStart(chat.id, before.source, 1, "fixture", id = run),
                before, firstAttempt, first.copy(attemptId = firstAttempt.id), result(one, "first"),
                restriction, after, secondAttempt, second.copy(attemptId = secondAttempt.id), result(two, "second"),
                done, lastAttempt, end.copy(attemptId = lastAttempt.id), ExecutionEnd(run, AssistantStopReason.COMPLETED))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("continue"))))
        val h = ContextHistory(raw)
        val ref = h.branch.first().bodyRef()
        val length = h.ids.indexOf(end.id) + 1
        val version = checkNotNull(h.workSources.version(1, length))
        val decision = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE, null, wording, "调查", ref, null)
        val work = listOf(WorkPatch(decision = decision), WorkPatch(endPhase = true)).map {
            WorkChange(h.ids.take(length), 1, version, it)
        }
        val closed = h.copy(state = h.state.copy(work = work))
        val exact = closed.decisionCopies.getValue(opening.id)
        val withCopy = closed.copy(state = closed.state.copy(decisionReferences = setOf(exact)))
        val manager = ContextManager(a, manualModel = model, meter = AppRequestMeter) { projection, _ ->
            assertTrue(projection.messages.any { it.id == restriction.id && it.toText() == "只查 Android 16" })
            assertFalse(projection.messages.any { it.id == opening.id })
            "investigation complete"
        }
        val next = manager.compact(withCopy, 1, "", range = HandoffRange.Messages(opening.id, end.id))
        val stage = next.stages.single()
        assertTrue(stage.evidence.orEmpty().any { it.messageId == restriction.id })
        assertFalse(stage.replaced.orEmpty().any { it.messageId == restriction.id || it.messageId == opening.id })
        val outgoing = wire(next)
        assertTrue("User decision $ref" in outgoing && wording in outgoing && "只查 Android 16" in outgoing)
        assertTrue("not retroactively" in outgoing && "investigation complete" in outgoing)
        val hidden = next.command(restriction.id, ContextAction.EXCLUDE)
        assertFalse("只查 Android 16" in wire(hidden) || "investigation complete" in wire(hidden))
    }

    @Test fun excludingPinnedOpeningRetiresHandoffUsingOnlyItsSupplementAndAnswer() = isolated {
        val before = step()
        val after = step(input)
        val tool = call()
        val end = ModelResponse(after.id, listOf(ResponseBlock.Content(UIMessagePart.Text("findings".repeat(500)))))
        val first = ModelAttempt(before.id)
        val second = ModelAttempt(after.id)
        val raw = chat.append(ExecutionStart(chat.id, before.source, 1, "fixture", id = run),
            before, first, ModelResponse(before.id, listOf(tool), attemptId = first.id), result(tool, "observed"),
            input, after, second, end.copy(attemptId = second.id), ExecutionEnd(run, AssistantStopReason.COMPLETED))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("continue"))))
        val pinned = ContextHistory(raw).command(question.id, ContextAction.PIN_BODY)
        val manager = ContextManager(a, manualModel = model, meter = AppRequestMeter) { projection, _ ->
            assertFalse(projection.messages.any { it.id == question.id })
            assertTrue(projection.messages.any { it.id == input.id })
            "derived-from-supplement"
        }
        val next = manager.compact(pinned, 1, "", range = HandoffRange.Messages(question.id, end.id))
        val evidence = next.stages.single().evidence.orEmpty().map { it.messageId }
        assertTrue(input.id in evidence && question.id !in evidence)
        assertTrue("derived-from-supplement" in wire(next))
        val saved = repo.insertConversation(raw.copy(contextState = next.state))
        val history = ContextHistory(saved)
        val excluded = history.command(question.id, ContextAction.EXCLUDE)
        val hidden = wire(excluded)
        assertFalse("derived-from-supplement" in hidden || "android-constraint" in hidden)
        repo.commitConversation(saved, saved.copy(contextState = excluded.state))
        val restored = ContextHistory(reopen(saved.id)).command(question.id, ContextAction.INCLUDE)
        val visible = wire(restored)
        assertTrue("opening-task" in visible && "android-constraint" in visible)
        assertFalse("derived-from-supplement" in visible)
        assertTrue("findings" in visible)
        assertEquals(setOf(question.id), excluded.state.excludedMessages)
        assertEquals(1, history.statusFor(question.id)!!.exclusionHandoffs)
        assertTrue(excluded.state.checkpoints.isEmpty())

        // Even a temporarily deselected answer must not revive its stale summary on return.
        val alternative = saved.addCandidate(node, HistoryCandidate.answer(question.id))
        val switched = ContextHistory(alternative)
        assertTrue(switched.stages.isEmpty())
        assertEquals(1, switched.statusFor(question.id)!!.exclusionHandoffs)
        val back = switched.command(question.id, ContextAction.EXCLUDE).command(question.id, ContextAction.INCLUDE)
        val original = ContextHistory(alternative.copy(contextState = back.state).selectBranch(node, 0))
        assertTrue(original.stages.isEmpty())
        assertTrue("android-constraint" in wire(original))

        // Sharing the answer is not itself a dependency on the supplement.
        val independent = pinned.compacted(0, "answer only", slices = listOf(CoveredSlice(end.id, listOf(0))))
        assertEquals(0, independent.statusFor(question.id)!!.exclusionHandoffs)
        assertEquals(independent.stages, independent.command(question.id, ContextAction.EXCLUDE).stages)
    }

    @Test fun exactDecisionAcrossReopen() = isolated {
        val terms = "仅内部测试采用本地缓存；生产禁用，除非用户另行批准。拒绝上传，因为会包含私有资料。" +
            (1..12).joinToString("；") { "项目 $it 保留原始日志且不得自动清理" }
        val opening = question.copy(parts = text(terms))
        val first = step()
        val middle = HistoryInput(InputOrigin.User, text("another investigation"))
        val second = step().copy(executionId = Uuid.random())
        fun complete(step: ModelStep, value: String) = settled(step,
            ModelResponse(step.id, text(value).map { ResponseBlock.Content(it) }))
        val source = Conversation.ofId(chat.id).addCandidate(Uuid.random(), HistoryCandidate.input(opening))
            .addCandidate(node, answer.append(*complete(first, "acknowledged")))
            .addCandidate(Uuid.random(), HistoryCandidate.input(middle))
            .addCandidate(Uuid.random(), HistoryCandidate.answer(middle.id).append(*complete(second, "近".repeat(5000))))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("continue"))))
        val raw = ContextHistory(source)
        val ref = raw.branch.first().bodyRef()
        fun change(patch: WorkPatch) = WorkChange(raw.ids.take(2), 1, checkNotNull(raw.workSources.version(1, 2)), patch)
        val decision = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE, null, terms, "测试", ref, null)
        val closed = change(WorkPatch(endPhase = true))
        val live = source.copy(contextState = ConversationContext(policy = ConversationContextPolicy(
            triggerTokens = 1000, allowHandoff = false), work = listOf(change(WorkPatch(decision = decision)), closed)))
        val saved = repo.insertConversation(live)
        val events = mutableListOf<ResearchEvent>()
        val research = ContextResearch({ true }, { events += it }, { error("lost research") })
        suspend fun prepare(h: ContextHistory) = ContextManager(a, meter = AppRequestMeter) { _, _ ->
            error("reuse must be local")
        }.prepare(h, { throw it }, research = research) {
            StepRequest(it.render().requestHistory().expandNotices(), params).measure(a, trackPrefix = true, meter = AppRequestMeter)
        }
        val prepared = prepare(ContextHistory(saved))
        assertEquals("reused", prepared.record?.result)
        assertTrue(prepared.state.checkpoints.isEmpty())
        val entry = prepared.state.decisionReferences.single()
        assertEquals(opening.id, entry.source.messageId)
        assertEquals(raw.ids[1], entry.anchor)
        assertTrue(events.filterIsInstance<ResearchEvent.DecisionCopy>().single().applied)
        repo.commitConversation(saved, saved.copy(contextState = prepared.state))
        val reopened = reopen(saved.id)
        val h = ContextHistory(reopened)
        val wire = wire(h)
        assertEquals(1, wire.split(terms).size - 1)
        assertTrue("User decision $ref" in wire && "Task decision" in wire)
        assertTrue(h.statusFor(opening.id)!!.canRestore)
        val reader = ConversationHistoryReader(archives, saved.id) { h.modelBranch }
        assertTrue(terms in reader.read(ref).content)
        val restored = h.command(opening.id, ContextAction.RESTORE)
        assertTrue(restored.state.decisionReferences.isEmpty())
        assertEquals(terms, restored.active.first().toText())
        val pinned = h.command(opening.id, ContextAction.PIN_BODY)
        assertEquals(terms, pinned.active.first().toText())
        for (replacement in listOf("对，是 B", terms.substringBefore("除非"), terms.replace("私有资料", "超时"))) {
            val altered = h.copy(state = h.state.copy(work = listOf(change(WorkPatch(decision = decision.copy(text = replacement))), closed)))
            assertEquals(terms, prepare(altered).request.messages.first { it.id == opening.id }.toText())
            assertFalse(events.filterIsInstance<ResearchEvent.DecisionCopy>().last().applied)
        }
        val hidden = h.command(opening.id, ContextAction.EXCLUDE)
        assertFalse(terms in wire(hidden) || ref in wire(hidden))
        assertEquals(terms, h.command(entry.anchor, ContextAction.EXCLUDE).active.first().toText())
        val edited = ContextHistory(reopened.editMessage(opening.id, text("changed exception")))
        assertFalse(ref in wire(edited) || terms in wire(edited))
        val other = h.copy(original = h.branch.toMutableList().apply { set(1, UIMessage.assistant("alternative")) })
        assertEquals(terms, other.active.first().toText())
        assertFalse(terms in events.toString())
    }

    @Test fun releaseWithSummarizedQuestionUsesOnlyVisibleSearchEvidence() = isolated {
        fun search(id: String, query: String, result: String) = ResponseBlock.Content(
            ContextBaselineWorkloads.responsesServerSearch(id, query, result))
        val first = step()
        val short = ModelResponse(first.id, listOf(search("srv-first", "private-" + "x".repeat(1500), "brief")))
        val second = step().copy(executionId = Uuid.random())
        val long = ModelResponse(second.id, listOf(search("srv-second", "public", "evidence-" + "y".repeat(5000))))
        val middle = HistoryInput(InputOrigin.User, text("second question"))
        val tail = HistoryInput(InputOrigin.User, text("next"))
        val saved = repo.insertConversation(chat.append(*settled(first, short))
            .addCandidate(Uuid.random(), HistoryCandidate.input(middle))
            .addCandidate(Uuid.random(), HistoryCandidate.answer(middle.id).append(*settled(second, long)))
            .addCandidate(Uuid.random(), HistoryCandidate.input(tail)))
        val original = ContextHistory(reopen(saved.id))
        val replaced = original.command(question.id, ContextAction.SUMMARY, value = "summary")
        suspend fun checkPlan(view: ContextHistory, label: String, route: ProviderSetting = a, native: Boolean = false) {
            val wire = wire(view, route)
            assertEquals(native, "private-" in wire)
            assertTrue("brief" in wire && "evidence-" in wire)
            val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
                goal = MaintenanceGoal.RELEASE, tokens = 300)
            val plan = view.planMaintenance(MaintenanceOrigin.USER, options.intent, route, model = model,
                options = options, params = params, meter = AppRequestMeter)
            val preview = plan.preview(model, null)
            val result = ContextManager(route, manualModel = model, manualParams = params, meter = AppRequestMeter) { _, _ ->
                error("trim must never pay for a summary")
            }.applyManual(plan, System.nanoTime())
            val record = result.state.records.single()
            val after = wire(result, route)
            val chosen = plan.targets.map { it.toolCallId }
            val estimate = plan.stats.steps.firstOrNull { it.messageId == short.id }?.savedTokens ?: 0L
            println("$label estimate=$estimate selected=$chosen before=${record.before} after=${record.after} " +
                "net=${preview.estimatedNetTokens} shortfall=${preview.shortfall}")
            assertEquals(ContextProjection(view).historyTokens(route, params, AppRequestMeter), record.before)
            assertEquals(ContextProjection(result).historyTokens(route, params, AppRequestMeter), record.after)
            assertEquals(preview.estimatedNetTokens, (record.before - record.after).toLong())
            assertEquals(preview.shortfall, record.shortfall)
            assertFalse(preview.requiresModel || "private-" in after)
            assertEquals(label, native, estimate >= 300)
            assertEquals(label, 0L, preview.shortfall)
            assertTrue(label, preview.estimatedNetTokens >= 300)
            assertEquals(label, native, "evidence-" in after)
            assertEquals(label, listOf(if (native) "srv-first" else "srv-second"), chosen)
        }
        checkPlan(original, "original", native = true)
        checkPlan(replaced.command(short.id, ContextAction.PIN_TOOL, 0), "protected")
        checkPlan(original, "foreign", a.copy(apiKey = "foreign"))
        checkPlan(replaced, "summary")
        checkPlan(replaced.command(question.id, ContextAction.RESTORE), "restored", native = true)
        checkPlan(replaced.command(question.id, ContextAction.PIN_BODY), "original pinned", native = true)
        val covered = original.compacted(1, "historical task")
        checkPlan(covered, "fully covered question")
        val hidden = original.command(question.id, ContextAction.EXCLUDE)
        checkPlan(hidden, "excluded")
        checkPlan(hidden.command(question.id, ContextAction.INCLUDE), "included", native = true)
    }

    @Test fun releaseMeasuresProjectedSearchButKeepsItsOriginalSlot() = isolated {
        val opening = question.copy(parts = text("opening") + text("detail"))
        val start = step()
        val search = ContextBaselineWorkloads.responsesServerSearch("srv", "private-" + "x".repeat(36000), "brief")
        val response = ModelResponse(start.id, (text("first") + text("next") + search).map { ResponseBlock.Content(it) })
        val source = Conversation.ofId(chat.id).addCandidate(Uuid.random(), HistoryCandidate.input(opening))
            .addCandidate(node, answer.append(*settled(start, response)))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("next"))))
        val h = ContextHistory(reopen(repo.insertConversation(source).id))
        val stats = h.trimStats(a, params = params, meter = AppRequestMeter)
        assertTrue(stats.steps.single().savedTokens > 8900)
        assertEquals(2, stats.steps.single().partIndex)
        val collapsed = h.command(response.id, ContextAction.SUMMARY, value = "response summary")
        val partial = h.compacted(1, "earlier detail", slices = listOf(CoveredSlice(question.id, listOf(1))))
        for (history in listOf(partial, collapsed, h.command(question.id, ContextAction.SUMMARY, value = "question summary"))) {
            val actual = wire(history)
            val candidate = history.trimStats(a, params = params, meter = AppRequestMeter)
            println("large search wire=${actual.length} active=${candidate.activeBytes} candidates=${candidate.steps.map { it.savedTokens }}")
            assertTrue("brief" in actual && "private-" !in actual)
            assertTrue(candidate.steps.isEmpty() && candidate.activeBytes < 512)
        }
        // Price a slice containing only the assistant row, using the question *outside* the slice.
        for (history in listOf(h, partial, collapsed)) {
            val plan = history.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, a,
                model = model, range = HandoffRange.Messages(response.id, response.id), params = params, meter = AppRequestMeter)
            val handoff = checkNotNull(plan.handoff)
            assertEquals(response.id, handoff.slices.single().messageId)
            assertEquals(history === h, handoff.estimatedTokens > 8900)
        }
        val reference = h.command(response.id, ContextAction.TRIM, 2).state.trimmed.single()
        assertEquals(response.id, reference.messageId)
        assertEquals(2, reference.partIndex)
        assertEquals(h.byId.getValue(response.id).blockVersion(2), reference.version)
    }

    @Test fun legacySummaryIdentityDoesNotProveItsContent() = isolated {
        val summary = BodySummary(ContextHistory(chat).byId.getValue(question.id).bodySource(), "summary-A")
        val oldGroup = ReplayQuestion.input(question.id, view = fingerprint("0:false:${summary.id}")).group
        val sent = step(route = google)
        val signature = GoogleThoughtMetadata("old-signature", "google:${google.id}:generativelanguage.googleapis.com").toMetadata()
        val response = ModelResponse(sent.id, listOf(ResponseBlock.Content(UIMessagePart.Text("old answer", metadata = signature))),
            replayInput = question.id, replayGroup = oldGroup)
        val saved = repo.insertConversation(chat.append(sent, response).copy(contextState =
            ConversationContext(summaries = listOf(summary))))
        val h = ContextHistory(reopen(saved.id))
        for (view in listOf(h, h.command(question.id, ContextAction.SUMMARY, value = "summary-B"),
            h.command(question.id, ContextAction.RESTORE))) {
            val actual = wire(view, google)
            assertTrue("old answer" in actual && "old-signature" !in actual)
            assertEquals(oldGroup, view.byId.getValue(response.id).originalSite?.replayGroup)
        }
    }

    @Test fun releaseRespectsTheVisibleSupplementGroupAndMixedReplayBoundary() = isolated {
        val other = input.copy(id = Uuid.random(), parts = text("also check logs"))
        val first = step(input, other)
        val search = ContextBaselineWorkloads.responsesServerSearch("srv", "private-" + "x".repeat(36000), "brief")
        val response = ModelResponse(first.id, listOf(ResponseBlock.Content(search)))
        val start = ExecutionStart(chat.id, first.source, 1, "fixture", id = first.executionId)
        val attempt = ModelAttempt(first.id)
        val after = step(route = google).copy(executionId = Uuid.random())
        val signature = GoogleThoughtMetadata("partial-group", "google:${google.id}:generativelanguage.googleapis.com").toMetadata()
        // This later response saw the opening and only the second supplement.
        val partial = ModelResponse(after.id, listOf(ResponseBlock.Content(UIMessagePart.Text("later answer", metadata = signature))),
            replayInput = other.id, replayGroup = ReplayQuestion.input(other.id, ReplayQuestion(question.id)).group)
        val saved = repo.insertConversation(chat.append(start, input, other, first, attempt,
            response.copy(attemptId = attempt.id), ExecutionEnd(start.id, AssistantStopReason.COMPLETED), *settled(after, partial))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("next")))))
        val h = ContextHistory(reopen(saved.id))
        val hidden = h.command(input.id, ContextAction.EXCLUDE)
        val summary = hidden.command(other.id, ContextAction.SUMMARY, value = "logs")
        for (view in listOf(h, hidden, summary, hidden.command(input.id, ContextAction.INCLUDE))) {
            val body = wire(view)
            assertEquals(!view.excluded(input.id), "private-" in body)
            assertTrue("brief" in body)
            val googleBody = wire(view, google)
            assertTrue("later answer" in googleBody)
            assertEquals(view === hidden, "partial-group" in googleBody)
            // The existing mixed-transcript rule still protects a server item among supplements.
            val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
                goal = MaintenanceGoal.RELEASE, tokens = 300)
            val plan = view.planMaintenance(MaintenanceOrigin.USER, options.intent, a, model = model,
                options = options, params = params, meter = AppRequestMeter)
            assertTrue(plan.targets.isEmpty() && plan.stats.steps.isEmpty())
            assertEquals(plan.window.before, plan.afterTrim)
        }
    }

    @Test fun delegatedQuestionIsAProtocolInputButNeverAPersonalDecision() = isolated {
        val prompt = HistoryInput(InputOrigin.Delegated("task"), text("delegated prompt"))
        val reply = HistoryCandidate.answer(prompt.id)
        val sent = step(route = google)
        val signature = GoogleThoughtMetadata("delegated-signature", "google:${google.id}:generativelanguage.googleapis.com",
            signatureOnly = true).toMetadata()
        val response = ModelResponse(sent.id, listOf(ResponseBlock.Content(UIMessagePart.Text("", metadata = signature)),
            ResponseBlock.Content(UIMessagePart.Text("public result"))), replayInput = prompt.id)
        val copy = Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(prompt))
            .addCandidate(node, reply.append(sent, response))
        val h = ContextHistory(reopen(repo.insertConversation(copy).id))
        assertFalse(h.modelBranch.any { it.personalInput })
        assertTrue("delegated-signature" in wire(h, google))
        val hidden = wire(h.command(prompt.id, ContextAction.EXCLUDE), google)
        assertTrue("public result" in hidden && "delegated-signature" !in hidden && "delegated prompt" !in hidden)
    }

    @Test fun forkRebindsOnlyMatchingWorkUnderTheSameGrantEvenOnAnInactiveCandidate() = isolated {
        val file = UIMessagePart.Document("file:///original.txt", "log.txt")
        val query = call(name = "conversation_read")
        val first = step()
        val start = ExecutionStart(chat.id, first.source, 1, "opening", id = first.executionId)
        val sent = ModelAttempt(first.id)
        val source = chat.append(start, first, sent, ModelResponse(first.id, listOf(query), attemptId = sent.id),
            CallDispatch(start.id, query.id), result(query, "scoped result"), ExecutionEnd(start.id, AssistantStopReason.COMPLETED))
        val next = HistoryInput(InputOrigin.User, text("new decision") + file)
        val current = HistoryCandidate.answer(next.id)
        val end = step()
        val reply = ModelResponse(end.id, listOf(ResponseBlock.Content(UIMessagePart.Text("confirmed"))))
        val chatWithFile = source.addCandidate(Uuid.random(), HistoryCandidate.input(next))
            .addCandidate(Uuid.random(), current.append(end, reply))
        val grant = DataAccess(historyScope = source.assistantId)
        val denied = DataAccess()
        for (access in listOf(grant, denied)) {
            val state = chatWithFile.contextState
            val h = ContextHistory(chatWithFile, access)
            fun work(patch: WorkPatch) = WorkChange(h.ids, 1, checkNotNull(h.workSources.version(1)), patch)
            val ref = h.byId.getValue(next.id).bodyRef()
            val work = listOf(work(WorkPatch(endPhase = true)), work(WorkPatch(confirmed = "new note", source = ref, activate = ref)))
            val alt = source.messageNodes.last().id
            val switched = chatWithFile.copy(contextState = state.copy(work = work))
                .addCandidate(alt, HistoryCandidate.answer(question.id))
            val copy = switched.fork(current.id, emptySet(), access) { "file:///forked.txt" }!!
            val saved = reopen(repo.insertConversation(copy).id)
            val copiedNode = saved.messageNodes[1].id
            val selected = saved.selectBranch(copiedNode, 0)
            val allowed = ContextHistory(selected, access)
            assertTrue("forked.txt" in allowed.byId.getValue(next.id).parts.toString())
            assertEquals("new note", allowed.work.task.confirmed)
            assertEquals(setOf(ref), allowed.work.active)
            assertEquals(setOf(reply.id), allowed.work.boundaries)
            val other = if (access == denied) grant else denied
            val excluded = allowed.command(answer.id, ContextAction.EXCLUDE)
            val invalidFork = switched.fork(current.id, emptySet(), other) { "file:///other.txt" }!!
            for (invalid in listOf(ContextHistory(saved, access), ContextHistory(selected, other), excluded,
                ContextHistory(invalidFork.selectBranch(invalidFork.messageNodes[1].id, 0), access))) {
                assertNull(invalid.work.task.confirmed)
                assertTrue(invalid.work.active.isEmpty())
                assertTrue(invalid.work.boundaries.isEmpty())
            }
        }
    }

    @Test fun lookupCopiesNeverBecomeTrimOrReplayReferences() = isolated {
        val original = input.copy(parts = text("archived-source" + "x".repeat(9000)))
        val first = step(original)
        val source = repo.insertConversation(chat.append(original, first, ModelResponse(first.id, listOf(
            ResponseBlock.Content(UIMessagePart.Text("response"))))))
        val ref = ContextHistory(source).byId.getValue(original.id).bodyRef()
        val reader = ConversationHistoryReader(archives, source.id) { ContextHistory(source).modelBranch }
        val args = """{"action":"read","ref":"$ref"}"""
        val page = createConversationHistoryTool(reader).execute(JsonInstant.parseToJsonElement(args))
        assertEquals(8000, reader.read(ref).content.length)
        val lookup = call(name = "conversation_history").copy(arguments = args)
        val second = step()
        val response = ModelResponse(second.id, listOf(lookup))
        val third = step()
        repo.commitConversation(source, source.append(second, response, LocalResult(lookup.id, LocalResult.Outcome.SUCCESS, page),
            third, ModelResponse(third.id, listOf(ResponseBlock.Content(UIMessagePart.Text("conclusion"))))))
        val loaded = reopen(source.id)
        val fork = repo.insertConversation(loaded.fork(answer.id, emptySet()) { error("not a file") }!!)
        for (conversation in listOf(loaded, reopen(fork.id))) {
            val h = ContextHistory(conversation)
            val receipt = h.byId.getValue(response.id)
            val alias = receipt.historyRef(0)
            val result = runCatching { h.command(response.id, ContextAction.TRIM, 0) }
            assertEquals("NO_TRIMMABLE_TOOLS", (result.exceptionOrNull() as? ContextArgumentException)?.errorCode)
            val status = h.statusFor(response.id)!!.tools.single()
            assertFalse(status.canTrim)
            assertTrue(status.ref.isEmpty())
            assertTrue(runCatching { h.command(response.id, ContextAction.TRIM) }.exceptionOrNull() is ContextArgumentException)
            val auto = h.planMaintenance(MaintenanceOrigin.AUTOMATIC, MaintenanceIntent.TRIM_ONLY, a,
                model = model, params = params, meter = AppRequestMeter)
            assertTrue(auto.targets.isEmpty())
            assertTrue(h.trimStats(a, params = params, meter = AppRequestMeter).steps.none { it.messageId == response.id })
            assertTrue(h.manualTrim(a, 0, meter = AppRequestMeter).state.trimmed.isEmpty())
            var view = h
            val recall = ConversationHistoryReader(archives, conversation.id) { view.modelBranch }
            assertTrue(runCatching { recall.read(alias) }.isFailure)
            assertTrue("archived-source" in recall.read(ref).content)
            for (fold in listOf(false, true)) {
                val stale = TrimmedOutput(response.id, lookup.protocolId, 0, 8000, receipt.blockVersion(0), foldCall = fold)
                view = h.copy(state = h.state.copy(trimmed = setOf(stale)))
                assertFalse(view.units(response.id).single().representation == Representation.REFERENCE)
                val body = wire(view)
                assertTrue(ref in body && alias !in body)
                view = view.command(original.id, ContextAction.EXCLUDE)
                assertTrue(runCatching { recall.read(ref) }.isFailure)
                val hidden = wire(view)
                assertFalse("archived-source" in hidden || alias in hidden || ref in hidden)
            }
        }
    }

    @Test fun `manual marker resolves an archived version across append reopen and fork but not removal or revoked access`() = isolated {
        val old = call(name = "conversation_read")
        val newer = call(name = "conversation_read")
        val first = step()
        val second = step(input)
        val archived = archives.write(chat.id, "old-version\n" + "x".repeat(32000))
        val receipt = LocalResult(old.id, LocalResult.Outcome.SUCCESS,
            listOf(UIMessagePart.Text("archive-preview".repeat(200), metadata = archived.metadata)))
        val response = ModelResponse(first.id, listOf(old))
        val base = repo.insertConversation(chat.append(first, response, receipt, input, second,
            ModelResponse(second.id, listOf(newer)), result(newer, "new-version")))
        val access = DataAccess(historyScope = chat.assistantId)
        val granted = ContextHistory(base, access)
        val preview = granted.facts.fact(granted.units(response.id).first())
        assertEquals(Presentation.PREVIEW, preview.presentation)
        assertTrue(preview.recoverable && preview.carriesResult)
        val denied = ContextHistory(base, DataAccess())
        val withheld = denied.facts.fact(denied.units(response.id).first())
        assertEquals(Presentation.WITHHELD, withheld.presentation)
        assertFalse(withheld.carriesArguments || withheld.carriesResult || withheld.recoverable)
        assertFalse("archive-preview" in wire(denied))
        val owner = ContextHistory(base)
        val command = ContextCommand(response.id, owner.statusFor(response.id)!!.version, ContextAction.TRIM, 0)
        assertTrue(runCatching { owner.applyCommand(command, a, params, AppRequestMeter, trimAccess = DataAccess()) }
            .exceptionOrNull() is ContextArgumentException)
        val trimmed = granted.command(response.id, ContextAction.TRIM, 0)
        val ref = Regex("t:[0-9a-f]{20}").find(wire(trimmed))!!.value
        val again = step()
        val lookup = call(name = "conversation_history")
        val page = """{"action":"read","ref":"$ref","content":"old-version"}"""
        repo.commitConversation(base, base.copy(contextState = trimmed.state).append(again,
            ModelResponse(again.id, listOf(lookup)), result(lookup, page)))
        val loaded = reopen(base.id)
        var view = ContextHistory(loaded, access)
        val reader = ConversationHistoryReader(archives, loaded.id) { view.modelBranch }
        assertTrue("old-version" in reader.read(ref).content)
        assertTrue("old-version" in wire(view))
        assertEquals(2, reader.search("", tool = "conversation_read").hits.map { it.ref }.distinct().size)
        val fork = loaded.fork(answer.id, emptySet()) { error("no files") }!!
        archives.copyReferenced(loaded.id, fork.id, setOf(archived.archiveId))
        val copy = repo.insertConversation(fork)
        val copyView = ContextHistory(copy, access)
        val copiedReader = ConversationHistoryReader(archives, copy.id) { copyView.modelBranch }
        assertTrue(ref in wire(copyView))
        for (limited in listOf(view.command(response.id, ContextAction.EXCLUDE), ContextHistory(loaded, DataAccess()),
                ContextHistory(loaded.copy(contextState = trimmed.state.copy(excludedMessages = setOf(answer.id)))))) {
            view = limited
            assertTrue(runCatching { reader.read(ref) }.isFailure)
            assertTrue(reader.search("old-version").hits.isEmpty())
            assertFalse("old-version" in wire(view))
        }
        archives.deleteConversation(loaded.id)
        assertTrue("old-version" in copiedReader.read(ref).content)
    }

    @Test fun `batch stage covers complete responses only and binds read only opening and adopted inputs`() = isolated {
        val one = call()
        val two = call()
        val three = call()
        val first = step()
        val input = this@OriginalContextTest.input.copy(parts = text("只查 Android 16"))
        val second = step(input)
        val later = input.copy(id = Uuid.random(), parts = text("outside-cut"))
        val third = step(later)
        val cut = ModelResponse(second.id, listOf(two))
        val saved = repo.insertConversation(chat.append(first, ModelResponse(first.id, listOf(one)), result(one, "before-input".repeat(120)),
            input, second, cut, result(two, "after-input"), later, third, ModelResponse(third.id, listOf(three)),
            result(three, "recent-result")).copy(contextState = ConversationContext(
            policy = ConversationContextPolicy(keepRecentAgentSteps = 1))))
        val history = ContextHistory(saved)
        var calls = 0
        val manager = ContextManager(a, manualModel = model, meter = AppRequestMeter) { projection, _ ->
            calls++
            val source = projection.render()
            assertEquals(listOf("opening-task", "before-input".repeat(120), "只查 Android 16", "after-input"), source.map {
                it.getTools().singleOrNull()?.let { tool -> (tool.output.single() as UIMessagePart.Text).text } ?: it.toText()
            })
            "derived-from-android"
        }
        val result = manager.compact(history, 0, "", range = HandoffRange.Batches(cut.id, 1))
        assertEquals(1, calls)
        val stage = result.stages.single()
        assertEquals(2, stage.replaced!!.size)
        assertEquals(4, stage.evidence!!.size)
        repo.commitConversation(saved, saved.copy(contextState = result.state))
        val read = reopen(saved.id)
        val reopened = ContextHistory(read)
        assertEquals(stage, reopened.stages.single())
        val body = wire(reopened)
        assertTrue("not retroactively" in body && "; after t:" in body && "; before t:" in body)
        assertTrue(listOf("opening-task", "只查 Android 16", "outside-cut", "recent-result", "derived-from-android").all { it in body })
        assertFalse("before-input" in body || "after-input" in body)
        val fork = read.fork(answer.id, emptySet()) { it }!!
        assertEquals(stage, ContextHistory(fork).stages.single())
        val exclude = reopened.command(input.id, ContextAction.EXCLUDE)
        assertTrue(exclude.stages.isEmpty())
        assertFalse("derived-from-android" in wire(exclude))
        val next = reopened.command(cut.id, ContextAction.NEXT, 0)
        val bound = next.afterAnswerStep(next.liveRetain.toSet())
        assertEquals(answer.id, bound.retain.single().replyId)
        val fourth = step()
        val appended = read.append(fourth, ModelResponse(fourth.id, listOf(ResponseBlock.Content(UIMessagePart.Text("appended")))))
            .copy(contextState = bound)
        repo.commitConversation(read, appended)
        val again = reopen(saved.id)
        val continued = ContextHistory(again)
        assertEquals(stage, continued.stages.single())
        assertTrue("after-input" in wire(continued))
        assertFalse("before-input" in wire(continued))
        assertTrue(ContextHistory(again.fork(answer.id, emptySet()) { it }!!).liveRetain.isEmpty())
        val another = again.addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("new question"))))
        assertFalse("after-input" in wire(ContextHistory(another)))
        val reselected = again.addCandidate(node, HistoryCandidate.answer(question.id))
        assertTrue(ContextHistory(reselected).liveRetain.isEmpty())
        assertTrue(ContextHistory(reselected).stages.isEmpty())
        assertFalse("android-constraint" in wire(ContextHistory(reselected)))
    }

    @Test fun `supplement summaries omissions and pins remain local to the input even when copied files change URLs`() = isolated {
        val supplement = input.copy(parts = input.parts + UIMessagePart.Document("file:///original.txt", "log.txt"))
        val step = step(supplement)
        val baseline = repo.insertConversation(chat.append(supplement, step, ModelResponse(step.id,
            listOf(ResponseBlock.Content(UIMessagePart.Text("done"))))))
        val h = ContextHistory(baseline)
        val marked = h.command(input.id, ContextAction.SUMMARY, value = "only-summary")
            .command(input.id, ContextAction.PIN_BODY)
            .omitting(listOf(AttachmentSize(input.id, 1, 1, "log.txt", 400, false)))
        repo.commitConversation(baseline, baseline.copy(contextState = marked.state))
        val saved = reopen(baseline.id)
        val copy = saved.fork(answer.id, emptySet()) { "file:///copied.txt" }!!
        for (version in listOf(copy, saved)) {
            val history = ContextHistory(version)
            val row = history.byId.getValue(input.id)
            assertEquals(marked.state.pins, version.contextState.pins)
            assertTrue(history.statusFor(row.id)!!.bodyPinned)
            assertTrue(row.parts.last().isOmitted())
            assertFalse(history.original.single { it.id == input.id }.parts.last().isOmitted())
            assertEquals(h.byId.getValue(input.id).bodyRef(), row.bodyRef())
            val summary = history.command(row.id, ContextAction.UNPIN_BODY)
            assertTrue("only-summary" in wire(summary))
            assertFalse("only-summary" in wire(summary.command(row.id, ContextAction.EXCLUDE)))
        }
    }

    @Test fun `whole original and card retain parallel trims even when only the inputs are large`() = parallelCommands(false)
    @Test fun `long receipts also have independent single tool candidates`() = parallelCommands(true)

    private fun parallelCommands(long: Boolean) = isolated {
        run {
            val first = step()
            val second = step()
            val left = call("l", "workspace_shell").copy(arguments = """{"command":"left-${"a".repeat(8000)}"}""")
            val right = call("r", "workspace_shell").copy(arguments = """{"command":"right-${"b".repeat(8000)}"}""")
            val response = ModelResponse(first.id, listOf(left, right))
            val latest = call("tail")
            val body = if (long) "receipt-".repeat(1000) else "ok"
            val newChat = chat.copy(id = Uuid.random())
            val start = ExecutionStart(newChat.id, first.source, 1, "fixture", id = first.executionId)
            val sent = ModelAttempt(first.id)
            val next = ModelAttempt(second.id)
            val base = repo.insertConversation(newChat.append(start, first, sent,
                response.copy(attemptId = sent.id), CallDispatch(start.id, left.id), CallDispatch(start.id, right.id),
                result(right, body), result(left, body), second, next,
                ModelResponse(second.id, listOf(latest), attemptId = next.id), CallDispatch(start.id, latest.id),
                result(latest, "latest-output"), ExecutionEnd(start.id, AssistantStopReason.COMPLETED)))
            val h = ContextHistory(reopen(base.id).copy(contextState = ConversationContext(
                policy = ConversationContextPolicy(keepRecentAgentSteps = 1))))
            for (id in listOf(response.id, answer.id)) {
                val row = checkNotNull(h.statusFor(id))
                val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.MESSAGE,
                    messageId = id, goal = MaintenanceGoal.MAX)
                for (origin in listOf(MaintenanceOrigin.USER, MaintenanceOrigin.DEBUG)) {
                    val plan = h.planMaintenance(origin, options.intent, a, model = model, options = options,
                        params = params, meter = AppRequestMeter)
                    assertEquals(listOf(0, 1), plan.targets.map { it.partIndex })
                    assertTrue(plan.targets.all { it.foldCall && it.messageId == response.id })
                }
                assertEquals(long, row.allows(ContextAction.TRIM, 0))
                val single = runCatching { h.command(id, ContextAction.TRIM, 0) }
                if (long) assertEquals(0, single.getOrThrow().state.trimmed.single().partIndex)
                else assertTrue(single.exceptionOrNull() is ContextArgumentException)
                val trimmed = h.command(id, ContextAction.TRIM)
                assertTrue(row.allows(ContextAction.TRIM))
                assertEquals(2, trimmed.state.trimmed.count { it.foldCall })
                assertEquals(2, row.trimCount)
                assertTrue(ContextAction.TRIM in row.actions)
                assertEquals(long, ContextAction.TRIM in row.toolActions.getValue(0))
                val other = a.copy(apiKey = "other")
                val equivalent = h.applyCommand(ContextCommand(id, row.version, ContextAction.TRIM), other, params, AppRequestMeter)
                assertEquals(trimmed.state.trimmed, equivalent.state.trimmed)
                assertFalse("a".repeat(1000) in wire(equivalent, other))
                val sent = wire(trimmed)
                assertFalse("a".repeat(1000) in sent || "b".repeat(1000) in sent)
                assertTrue("latest-output" in sent)
                val pinned = h.command(id, ContextAction.PIN_TOOL, 0)
                assertFalse(pinned.statusFor(id)!!.allows(ContextAction.TRIM))
                assertTrue(runCatching { pinned.applyCommand(ContextCommand(id, row.version, ContextAction.TRIM), null) }.isFailure)
            }
        }
    }

    @Test fun `target projection distinguishes native server arguments from downgraded evidence`() = isolated {
        val first = step()
        val search = ContextBaselineWorkloads.responsesServerSearch("srv", "private-search-" + "x".repeat(1500), "seen-".repeat(4000))
        val response = ModelResponse(first.id, listOf(ResponseBlock.Content(search)))
        val h = ContextHistory(chat.append(*settled(first, response)).addCandidate(Uuid.random(),
            HistoryCandidate.input(HistoryInput(InputOrigin.User, text("next")))))
        val facts = listOf(a, a.copy(apiKey = "different")).map { route ->
            val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
            val plan = h.planMaintenance(MaintenanceOrigin.USER, options.intent, route, model = model,
                options = options, params = params, meter = AppRequestMeter)
            val sent = wire(h, route)
            assertEquals(route == a, "web_search_call" in sent)
            assertEquals(route == a, "private-search-" in sent)
            assertTrue("seen-" in sent)
            assertFalse("seen-" in wire(plan.candidate, route))
            plan.selection.local.changes.single().from
        }
        assertEquals(facts[0].source, facts[1].source)
        assertEquals(facts[0].signals, facts[1].signals)
        assertTrue(facts[0].carriesArguments)
        assertFalse(facts[1].carriesArguments)
        assertTrue(facts[1].evidenceOnly && facts[1].carriesResult)
        assertFalse(facts[0].presentation == facts[1].presentation)
    }


    @Test fun `the investigation session receipt does not carry stored note arguments`() = runTest {
        val sample = ContextBaselineWorkloads.readOnlyInvestigationInterruptedFixture(withWorkingNotes = true)
        val h = ContextHistory(sample.conversation)
        val original = h.units.single { (it.part as? UIMessagePart.Tool)?.toolName == "session_state" }
        val input = (original.part as UIMessagePart.Tool).input
        assertTrue(input.length > 200)
        val sent = ContextProjection(h).render().requestHistory().expandNotices()
        val compiled = StepRequest(sent, TextGenerationParams(sample.modelA)).measure(sample.providerA, meter = AppRequestMeter).step
        assertEquals("{}", compiled.messages.flatMap { it.getTools() }.single { it.toolName == "session_state" }.input)
        val wire = ContextBaselineWorkloads.captureWireBody(sample.providerA, compiled)
        assertTrue("session_state" in wire)
        val probe = object : ResourcePolicy {
            override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
                val fact = offers.materials.single { it.source.messageId == original.messageId && it.source.index == original.index }
                assertFalse(fact.carriesArguments)
                assertFalse(fact.carriesResult)
                assertEquals(Presentation.RECEIPT, fact.presentation)
                return Selection(offers.original)
            }
        }
        val checked = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, sample.providerA,
            model = sample.modelA, params = compiled.params, meter = AppRequestMeter, policy = probe)
        assertSame(h, checked.candidate)
        assertFalse(h.facts.fact(original).carriesArguments)
    }


    @Test fun `v2 file recovery follows file evidence and grants invalidate an otherwise identical approval`() = isolated {
        val path = "file:///synthetic/image.png"
        val image = UIMessagePart.Image(path)
        val opening = question.copy(parts = question.parts + image)
        val first = step()
        val reply = ModelResponse(first.id, listOf(ResponseBlock.Content(UIMessagePart.Text("read"))))
        val entry = Conversation.ofId(chat.id).addCandidate(Uuid.random(), HistoryCandidate.input(opening))
            .addCandidate(node, answer).append(*settled(first, reply))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("next"))))
        val source = reopen(repo.insertConversation(entry).id)
        val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX, includeAttachments = true)
        for (exists in listOf(false, true)) {
            val files = object : RequestFiles by RequestFiles.NONE {
                override fun isRegularFile(url: String) = exists && url == path
                override fun length(url: String) = 8192L
                override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean) = 10924L
            }
            val meter = RequestMeter.create(AppRequestMeter::replayTarget, files)
            val history = ContextHistory(source, DataAccess())
            val plan = history.planMaintenance(MaintenanceOrigin.USER, options.intent, a, model = model,
                options = options, params = params, meter = meter)
            assertEquals(exists, plan.attachments.isNotEmpty())
            if (exists) {
                val change = plan.selection.local.changes.single()
                assertTrue(change.from.recoverable)
                assertEquals(Presentation.OMITTED, change.to)
                assertEquals(opening.id, change.from.source.messageId)
                assertFalse(path in wire(plan.candidate))
                assertEquals(image, history.branch.first().parts.last())
            }
            val granted = source.manualPlan(null, options, MaintenanceOrigin.USER,
                access = DataAccess(historyScope = source.assistantId), meter = meter).second
            val revoked = source.manualPlan(null, options, MaintenanceOrigin.DEBUG, access = DataAccess(), meter = meter).second
            assertNotEquals(granted.version, revoked.version)
            assertTrue(runCatching { revoked.requireApproval(options, granted.version, false) }.isFailure)
        }
    }

    @Test fun `empty responses do not separate folded text from signed Claude thinking`() = runTest {
        checkClaudeBoundary(emptyList())
    }

    @Test fun `unsigned reasoning does not separate folded text from signed Claude thinking`() = runTest {
        checkClaudeBoundary(listOf(ResponseBlock.Content(UIMessagePart.Reasoning("invisible reasoning"))))
    }

    @Test fun `a filtered mirror does not separate folded text from signed Claude thinking`() = runTest {
        val mirror = UIMessagePart.Tool("mirror", "read", "{}", output = text("external only"))
        checkClaudeBoundary(listOf(ResponseBlock.External(mirror)))
    }

    @Test fun `a covered tool result cannot separate folded text from signed Claude thinking`() = runTest {
        checkClaudeBoundary(listOf(call("cc2")))
    }

    private suspend fun checkClaudeBoundary(gap: List<ResponseBlock>) {
        val claude = ContextBaselineWorkloads.defaultClaudeProvider()
        val one = call("cc1", "workspace_shell").copy(arguments = """{"command":"bash check.sh","script":"${"large-script-".repeat(120)}"}""")
        val three = call("cc3")
        val first = step(route = claude)
        val middle = step(route = claude)
        val last = step(route = claude)
        val r1 = ModelResponse(first.id, listOf(one))
        val r2 = ModelResponse(middle.id, gap)
        val signed = UIMessagePart.Reasoning("signed thought", metadata = ClaudeReasoningMetadata(signature = "sig-cc3").toMetadata())
        val r3 = ModelResponse(last.id, listOf(ResponseBlock.Content(signed), three))
        val prefix = chat.append(first, r1, result(one, "large-output-".repeat(400)), middle, r2)
        val separator = gap.singleOrNull() as? ResponseBlock.Call
        val source = if (separator == null) prefix else prefix.append(result(separator, "visible separator"))
        val base = ContextHistory(source.append(last, r3, result(three, "last result")).copy(contextState =
            ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))))
        val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
        suspend fun ContextHistory.trim() = planMaintenance(MaintenanceOrigin.USER, options.intent, claude,
            model = model, options = options, params = params, meter = AppRequestMeter).candidate
        fun ContextHistory.cover() = compacted(1, "middle handoff", offset = 2)
        val before = if (separator == null) base else base.cover()
        val trimmed = before.trim()
        val body = wire(trimmed, claude)
        val messages = JsonInstant.parseToJsonElement(body).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }
        val at = messages.indexOfFirst { "sig-cc3" in it.toString() }
        assertTrue(at >= 2)
        val use = messages[at - 2].getValue("content").jsonArray.single().jsonObject
        assertEquals("tool_use", use.getValue("type").jsonPrimitive.content)
        assertEquals("cc1", use.getValue("id").jsonPrimitive.content)
        assertEquals(JsonInstant.parseToJsonElement(one.arguments), use.getValue("input"))
        val result = messages[at - 1]
        assertEquals("user", result.getValue("role").jsonPrimitive.content)
        val block = result.getValue("content").jsonArray.single().jsonObject
        assertEquals("tool_result", block.getValue("type").jsonPrimitive.content)
        assertEquals("cc1", block.getValue("tool_use_id").jsonPrimitive.content)
        assertTrue("ref=t:" in block.toString())
        val content = messages[at].getValue("content").jsonArray
        assertEquals("thinking", content.first().jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("sig-cc3", content.first().jsonObject.getValue("signature").jsonPrimitive.content)
        assertEquals("cc3", content.last().jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse("invisible reasoning" in body || "external only" in body || "large-output-" in body)
        assertTrue(body.toByteArray().size < wire(before, claude).toByteArray().size)
        if (separator != null) {
            val folded = base.trim()
            val normal = wire(folded, claude)
            assertTrue("bash check.sh" in normal && "large-script-" !in normal && "visible separator" in normal)
            val covered = folded.cover()
            val fallback = wire(covered, claude)
            assertTrue("large-script-" in fallback && "large-output-" !in fallback && "sig-cc3" in fallback)
            assertEquals("PROTOCOL", covered.statusFor(r1.id)!!.tools.single().fallback)
            val visible = covered.command(r2.id, ContextAction.NEXT, 0)
            val once = wire(visible, claude)
            assertTrue("visible separator" in once && "sig-cc3" in once && "large-script-" !in once)
        }
    }

    @Test fun `Claude evidence carries only result text actually emitted by this slot`() = runTest {
        val claude = ContextBaselineWorkloads.defaultClaudeProvider()
        val query = "synthetic-private-query"
        val sealed = "synthetic-sealed-result"
        val title = "readable-search-title"
        val observed = mutableListOf<Boolean>()
        for (case in listOf("empty", "opaque", "readable", "duplicate")) {
            val args = buildJsonObject { put("query", query) }
            val output = buildJsonArray {
                if (case != "empty") add(buildJsonObject {
                    put("type", "web_search_result")
                    put("encrypted_content", sealed)
                    if (case != "opaque") put("title", title)
                })
            }
            val server = UIMessagePart.ServerTool("hosted", "web_search", input = args, output = output,
                status = ServerToolStatus.COMPLETED, metadata = ServerToolMetadata(ServerToolProtocol.ANTHROPIC_MESSAGES,
                    call = buildJsonObject {
                        put("type", "server_tool_use"); put("id", "hosted"); put("name", "web_search"); put("input", args)
                    }, result = buildJsonObject {
                        put("type", "web_search_tool_result"); put("tool_use_id", "hosted"); put("content", output)
                    }).toMetadata())
            val step = step(route = claude)
            val response = ModelResponse(step.id, listOf(ResponseBlock.Content(server),
                ResponseBlock.Content(UIMessagePart.Text(if (case == "duplicate") title else "answer"))))
            val snapshot = ContextHistory(chat.append(*settled(step, response)).addCandidate(Uuid.random(),
                HistoryCandidate.input(HistoryInput(InputOrigin.User, text("continue")))))
            for (route in listOf(claude, a)) {
                val native = route == claude
                val body = wire(snapshot, route)
                assertEquals(native, "web_search_tool_result" in body)
                assertEquals(native, query in body)
                assertEquals(native && case != "empty", sealed in body)
                if (!native) {
                    assertTrue("Historical server tool evidence" in body)
                    assertEquals(if (case == "readable" || case == "duplicate") 1 else 0, Regex(title).findAll(body).count())
                }
                val inspect = object : ResourcePolicy {
                    override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
                        val fact = offers.materials.single { it.source.messageId == response.id && it.source.index == 0 }
                        assertEquals(!native, fact.evidenceOnly)
                        assertEquals(native, fact.carriesArguments)
                        if (native) assertTrue(fact.carriesResult) else observed += fact.carriesResult
                        return Selection(offers.original)
                    }
                }
                snapshot.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, route,
                    model = model, params = params, meter = AppRequestMeter, policy = inspect)
            }
        }
        assertEquals(listOf(false, false, true, false), observed)
    }

    @Test fun `index scopes end at adopted supplements and lookup copies lose access with their originals`() = isolated {
        val grant = DataAccess(historyScope = chat.assistantId)
        val archive = archives.write(chat.id, "only-in-archive-" + "x".repeat(40000))
        val preview = UIMessagePart.Text("private-preview-".repeat(100), archive.metadata)
        val responseIds = mutableListOf<Uuid>()
        var source = chat.copy(contextState = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1)))
        for (i in 1..4) {
            val read = call(name = "conversation_read").copy(arguments = """{"conversation_id":"same-object"}""")
            val batch = if (i == 3) step(input) else step()
            val response = ModelResponse(batch.id, listOf(read))
            responseIds.add(response.id)
            val receipt = if (i == 1) LocalResult(read.id, LocalResult.Outcome.SUCCESS, listOf(preview))
                else result(read, """{"total":1,"messages":[{"text":"version-$i-${"x".repeat(800)}"}]}""")
            source = if (i == 3) source.append(input, batch, response, receipt) else source.append(batch, response, receipt)
        }
        val tail = step()
        val last = call("last")
        val saved = repo.insertConversation(source.append(tail, ModelResponse(tail.id, listOf(last)), result(last, "last-visible")))
        val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX, compactReads = true)
        val initial = ContextHistory(saved, grant)
        val plan = initial.planMaintenance(MaintenanceOrigin.USER, options.intent, a, model = model,
            options = options, params = params, meter = AppRequestMeter)
        val indexed = ContextManager(a, meter = AppRequestMeter) { _, _ -> error("paid") }.applyManual(plan, System.nanoTime())
        assertEquals(4, plan.targets.count { it.compact })
        assertTrue(saved.contextState.trimmed.isEmpty())
        repo.commitConversation(saved, saved.copy(contextState = indexed.state))
        val reopened = reopen(saved.id)
        var view = ContextHistory(reopened, grant)
        val body = wire(view)
        val groups = Regex("g:[a-f0-9]{20}").findAll(body).map { it.value }.toList()
        assertEquals(2, groups.distinct().size)
        val supplement = body.indexOf("android-constraint")
        assertTrue(body.indexOf(groups.first()) < supplement && supplement < body.indexOf(groups.last()))
        assertTrue("last-visible" in body && "private-preview" !in body && "version-" !in body)
        assertTrue(view.checkpoints.isEmpty())
        val other = a.copy(apiKey = "other")
        assertTrue(groups.all { it in wire(view, other) })
        assertEquals(body, wire(view))
        fun tool(id: Uuid) = createConversationHistoryTool(ConversationHistoryReader(archives, id) { view.modelBranch }, { view })
        val lookup = tool(saved.id)
        fun search(group: String, offset: Int) = buildJsonObject {
            put("action", "search"); put("stage", group); put("limit", 1); put("offset", offset)
        }
        fun parse(parts: List<UIMessagePart>) = JsonInstant.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject
        val page = parse(lookup.execute(search(groups.first(), 0)))
        assertTrue("version-2" in page.toString() && "version-3" !in page.toString())
        assertTrue("version-4" in parse(lookup.execute(search(groups.last(), 0))).toString())
        val args = search(groups.first(), page.getValue("next_offset").jsonPrimitive.int)
        val hits = lookup.execute(args)
        val hit = parse(hits).getValue("results").jsonArray.single().jsonObject
        fun read(field: String) = buildJsonObject { put("action", "read"); put("ref", hit.getValue(field)) }
        val original = lookup.execute(read("ref"))
        assertTrue("same-object" in original.toString() && "only-in-archive" in original.toString())
        assertTrue(parse(lookup.execute(read("output_ref"))).getValue("content").jsonPrimitive.content.startsWith("only-in-archive"))
        val searchCall = call("search", "conversation_history").copy(arguments = args.toString())
        val readCall = call("read", "conversation_history").copy(arguments = read("ref").toString())
        val again = step()
        repo.commitConversation(reopened, reopened.append(again, ModelResponse(again.id, listOf(searchCall, readCall)),
            LocalResult(searchCall.id, LocalResult.Outcome.SUCCESS, hits), LocalResult(readCall.id, LocalResult.Outcome.SUCCESS, original)))
        val loaded = reopen(saved.id)
        val active = ContextHistory(loaded, grant)
        assertTrue("only-in-archive" in wire(active))
        val fork = repo.insertConversation(loaded.fork(answer.id, emptySet()) { error("not a file") }!!)
        archives.copyReferenced(saved.id, fork.id, setOf(archive.archiveId))
        val excluded = active.command(responseIds.first(), ContextAction.EXCLUDE)
        val alternate = loaded.addCandidate(node, HistoryCandidate.answer(question.id))
        for (limited in listOf(excluded, ContextHistory(alternate, grant), ContextHistory(loaded, DataAccess()))) {
            view = limited
            assertTrue(runCatching { lookup.execute(args) }.isFailure)
            assertTrue(runCatching { lookup.execute(read("ref")) }.isFailure)
            assertTrue(runCatching { lookup.execute(read("output_ref")) }.isFailure)
            val sent = wire(view)
            assertFalse(groups.first() in sent || "only-in-archive" in sent || "private-preview" in sent)
        }
        archives.deleteConversation(saved.id)
        view = ContextHistory(reopen(fork.id), grant)
        assertEquals(hits, tool(fork.id).execute(args))
        assertEquals(original, tool(fork.id).execute(read("ref")))
        assertEquals(0, loaded.messageNodes.last().selectedCandidate!!.originals.count { it is CallDispatch })
    }

    @Test fun `a retired unexecuted original cannot fence off later questions while unresolved evidence stays put`() = isolated {
        val blocked = call(name = "workspace_shell").copy(requiresDecision = true, arguments = """{"command":"prior-publish"}""")
        val first = step()
        val start = ExecutionStart(chat.id, first.source, 1, "fixture", id = first.executionId)
        val sent = ModelAttempt(first.id)
        val response = ModelResponse(first.id, listOf(blocked), attemptId = sent.id)
        val waiting = chat.append(start, first, sent, response, ExecutionEnd(run, AssistantStopReason.AWAITING_APPROVAL))
        val pending = ContextHistory(waiting)
        assertTrue(pending.units(response.id).single().hard)
        assertEquals(0, ContextPlanner.compactableCount(pending.modelBranch, 0))
        val old = waiting.append(RetiredCall(blocked.id))
        val alternative = HistoryCandidate.answer(question.id)
        val later = HistoryInput(InputOrigin.User, text("later-independent"))
        val work = step().copy(executionId = Uuid.random())
        val long = ModelResponse(work.id, listOf(ResponseBlock.Content(UIMessagePart.Text("finished-log".repeat(5000)))))
        val saved = repo.insertConversation(old.addCandidate(node, alternative)
            .addCandidate(Uuid.random(), HistoryCandidate.input(later))
            .addCandidate(Uuid.random(), HistoryCandidate.answer(later.id).append(*settled(work, long)))
            .addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("next-question")))))
        val selected = reopen(saved.id).selectBranch(node, 0)
        val h = ContextHistory(selected)
        assertEquals(AssistantStopReason.AWAITING_APPROVAL, h.byId.getValue(response.id).stopReason)
        assertTrue(h.units(response.id).single().hard)
        assertTrue("NOT_EXECUTED" in wire(h))
        val manager = ContextManager(a, manualModel = model, meter = AppRequestMeter) { projection, _ ->
            val material = projection.render().requestHistory().toString()
            assertTrue("later-independent" in material && "finished-log" in material)
            assertFalse("prior-publish" in material || "next-question" in material)
            "later completed"
        }
        val result = manager.compact(h, 1, "", range = HandoffRange.Messages(later.id, long.id))
        val final = wire(result)
        assertTrue("NOT_EXECUTED" in final && "prior-publish" in final && "next-question" in final)
        assertTrue("later completed" in final && "finished-log" !in final)
        val ambiguous = chat.append(start, first, sent,
            response.copy(blocks = listOf(blocked.copy(requiresDecision = false))), CallDispatch(run, blocked.id),
            ExecutionEnd(run, AssistantStopReason.ERROR))
        val unknown = ContextHistory(ambiguous)
        assertTrue(unknown.units(response.id).single().hard)
        assertTrue("UNKNOWN" in wire(unknown))
        assertTrue(unknown.trimCandidates(null).isEmpty())
    }

    @Test fun `mixed response trims local output without cutting the prefix or changing server replay`() = isolated {
        val search = ContextBaselineWorkloads.responsesServerSearch("hosted", "server-query", "server-result")
        val local = call("local", "workspace_shell").copy(arguments = """{"command":"inspect"}""")
        val sibling = call("sibling")
        val last = call("latest")
        val sent = step()
        val tail = step()
        val long = "local-output-".repeat(1500)
        val parent = ExecutionStart(chat.id, sent.source, 1, "fixture", id = run)
        val firstAttempt = ModelAttempt(sent.id)
        val nextAttempt = ModelAttempt(tail.id)
        val server = ResponseBlock.Content(search)
        val response = ModelResponse(sent.id, listOf(server, local), attemptId = firstAttempt.id)
        fun build(blocks: List<ResponseBlock>, outcome: LocalResult.Outcome) = chat.append(parent, sent, firstAttempt,
            response.copy(blocks = blocks), LocalResult(local.id, outcome, text(long)),
            *if (sibling in blocks) arrayOf(result(sibling, "other-output")) else emptyArray(),
            tail, nextAttempt, ModelResponse(tail.id, listOf(last), attemptId = nextAttempt.id),
            result(last, "latest-output"), ExecutionEnd(run, AssistantStopReason.COMPLETED))
            .copy(contextState = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1)))
        val base = ContextHistory(build(listOf(server, local), LocalResult.Outcome.SUCCESS))
        assertTrue(ContextPlanner.completedPrefixes(base).isEmpty())
        val manual = base.command(response.id, ContextAction.TRIM, 1)
        assertFalse(manual.state.trimmed.single().foldCall)
        for (target in listOf(a, a.copy(apiKey = "foreign"), a)) {
            val prior = wire(base, target)
            val after = wire(manual, target)
            assertTrue("local-output" in prior && "local-output" !in after && "server-result" in after)
            assertEquals(target == a, "server-query" in after)
            val order = listOf("server-result", "inspect", "ref=t:", "latest-output").map { after.indexOf(it) }
            assertTrue(order.zipWithNext().all { it.first < it.second })
            assertTrue(after.toByteArray().size < prior.toByteArray().size - 15000)
        }
        val forced = base.copy(state = base.state.copy(policy = base.state.policy.copy(strictInputTokens = 1000)))
        val actual = ContextManager(a, meter = AppRequestMeter) { _, _ -> error("no handoff") }.prepare(forced, { throw it }) {
            StepRequest(it.render().requestHistory(), params).measure(a, meter = AppRequestMeter)
        }
        assertEquals(wire(manual), ContextBaselineWorkloads.captureWireBody(a, actual.request))
        assertTrue(actual.budget.canSendChat)
        val opaque = ResponseBlock.Content(UIMessagePart.Reasoning("private", metadata = OpenAIReasoningMetadata("rs_a", "sealed").toMetadata()))
        for (unsafe in listOf(build(listOf(opaque, server, local), LocalResult.Outcome.SUCCESS),
                build(listOf(local, server, sibling), LocalResult.Outcome.SUCCESS),
                build(listOf(local), LocalResult.Outcome.FAILED))) {
            val guarded = ContextHistory(unsafe)
            assertTrue(guarded.trimCandidates(a, AppRequestMeter).isEmpty())
            assertFalse(guarded.statusFor(response.id)!!.allows(ContextAction.TRIM))
            assertTrue("local-output" in wire(guarded))
        }
    }

    @Test fun reviewMixedLocator() = isolated {
        val control = call("controller", "session_state")
        val one = call("before")
        val two = call("after")
        val first = step()
        val second = step(input)
        val third = step()
        val before = ModelResponse(first.id, listOf(control, one))
        val after = ModelResponse(second.id, listOf(two))
        val tail = call("tail")
        val saved = repo.insertConversation(chat.append(first, before, result(control, "accepted"), result(one, "prior investigation".repeat(200)),
            input, second, after, result(two, "subsequent investigation"), third, ModelResponse(third.id, listOf(tail)),
            result(tail, "current")).copy(contextState = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))))
        val result = ContextManager(a, manualModel = model, meter = AppRequestMeter) { _, _ -> "finished" }
            .compact(ContextHistory(saved), 0, "", range = HandoffRange.Batches(after.id, 1))
        repo.commitConversation(saved, saved.copy(contextState = result.state))
        val h = ContextHistory(reopen(saved.id))
        val body = wire(h)
        val reader = ConversationHistoryReader(archives, saved.id) { h.modelBranch }
        for ((side, row, index) in listOf(Triple("after", before.id, 1), Triple("before", after.id, 0))) {
            val ref = Regex("; $side (t:[a-f0-9]+)").find(body)!!.groupValues[1]
            val read = reader.read(ref)
            assertEquals(row, read.source.messageId)
            assertEquals(index, read.source.partIndex)
            assertEquals(h.byId.getValue(row).historyRef(index), ref)
            assertTrue((if (side == "after") "prior investigation" else "subsequent investigation") in read.content)
        }
    }


    @Test fun onlyControlBeforeConsecutiveSupplements() = isolated {
        val control = call("controller", "session_state")
        val one = call("after")
        val more = input.copy(id = Uuid.random(), parts = text("from here only"))
        val first = step()
        val second = step(input, more)
        val third = step()
        val before = ModelResponse(first.id, listOf(control))
        val after = ModelResponse(second.id, listOf(one))
        val tail = call("tail")
        val saved = repo.insertConversation(chat.append(first, before, result(control, "accepted"), input, more,
            second, after, result(one, "post-supplement investigation".repeat(120)), third,
            ModelResponse(third.id, listOf(tail)), result(tail, "current")).copy(contextState =
            ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))))
        val result = ContextManager(a, manualModel = model, meter = AppRequestMeter) { _, _ -> "finished" }
            .compact(ContextHistory(saved), 0, "", range = HandoffRange.Batches(after.id, 1))
        val body = wire(result)
        assertTrue("android-constraint" in body && "from here only" in body)
        assertFalse("; after t:" in body)
        val reader = ConversationHistoryReader(archives, saved.id) { result.modelBranch }
        val refs = Regex("; before (t:[a-f0-9]+)").findAll(body).map { it.groupValues[1] }.toList()
        assertEquals(2, refs.size)
        for (ref in refs) {
            assertEquals(result.byId.getValue(after.id).historyRef(0), ref)
            assertTrue("post-supplement investigation" in reader.read(ref).content)
        }
    }

}
