package me.rerere.rikkahub.data.ai.context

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
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.AttachmentSize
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
        val trimmed = ContextHistory(base, access).command(response.id, ContextAction.TRIM, 0)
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
        val second = step(input)
        val later = input.copy(id = Uuid.random(), parts = text("outside-cut"))
        val third = step(later)
        val cut = ModelResponse(second.id, listOf(two))
        val saved = repo.insertConversation(chat.append(first, ModelResponse(first.id, listOf(one)), result(one, "before-input"),
            input, second, cut, result(two, "after-input"), later, third, ModelResponse(third.id, listOf(three)),
            result(three, "recent-result")).copy(contextState = ConversationContext(
            policy = ConversationContextPolicy(keepRecentAgentSteps = 1))))
        val history = ContextHistory(saved)
        var calls = 0
        val manager = ContextManager(a, manualModel = model, meter = AppRequestMeter) { projection, _ ->
            calls++
            val source = projection.render()
            assertEquals(listOf("opening-task", "before-input", "android-constraint", "after-input"), source.map {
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
        assertTrue(listOf("opening-task", "android-constraint", "outside-cut", "recent-result", "derived-from-android").all { it in body })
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
}
