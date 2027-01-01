package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.service.DiagnosticDispatch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.encodedOriginal
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.context.OriginalRef
import me.rerere.rikkahub.data.ai.context.original
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.rikkahub.data.model.CallDecision
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.HistoryOriginal
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.NoticeSource
import me.rerere.rikkahub.data.model.ReportSource
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.appendOriginals
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.InboxTurn
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.asHistoryInput
import me.rerere.rikkahub.service.collaborationHistory
import me.rerere.rikkahub.service.attachmentUrls
import me.rerere.rikkahub.service.diffRemovedReferences
import me.rerere.rikkahub.service.requiresBoundMetadata
import me.rerere.rikkahub.service.toolArchiveIds
import me.rerere.rikkahub.service.turnAccess
import me.rerere.rikkahub.service.unreferencedQueuedAttachmentUrls
import me.rerere.rikkahub.ui.pages.debug.debugTextNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.SQLException
import kotlin.uuid.Uuid

class OriginalHistoryTest {
    private val source = ExecutionSource(Uuid.random(), ModelSnapshot("model", "A"), Uuid.random(), "provider", "chat", "snapshot")
    private val run = Uuid.random()
    private val question = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("核对日志")))
    private val answerNode = Uuid.random()
    private val answer = HistoryCandidate.answer(question.id)
    private val initial = Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(question))
    private val reserved = initial.addCandidate(answerNode, answer)
    private val Conversation.answers get() = messageNodes.last().candidates!!
    private val Conversation.items get() = answers.single { it.id == answer.id }.originals
    private fun Conversation.append(vararg items: HistoryOriginal) = appendOriginals(answerNode, answer.id, *items)
    private fun call(name: String) = ResponseBlock.Call("repeated", name, """{"path":"/workspace/log"}""", false)
    private fun result(call: ResponseBlock.Call, text: String) =
        LocalResult(call.id, LocalResult.Outcome.SUCCESS, listOf(UIMessagePart.Text(text)))

    private fun isolated(test: suspend HistoryDatabase.() -> Unit) = runTest {
        HistoryDatabase().use { it.create(); it.test() }
    }

    @Test fun `identical runtime openings retain route constraints but no permissions after reopen`() = isolated {
        val legacy = HistoryInput(InputOrigin.Runtime, listOf(UIMessagePart.Notice("exit", "same result")))
        val node = Uuid.random()
        val openings = listOf(legacy, legacy.copy(id = Uuid.random(), noticeSource = NoticeSource.COLLABORATION),
            legacy.copy(id = Uuid.random(), noticeSource = NoticeSource.INBOX))
        val chat = openings.fold(Conversation.ofId(Uuid.random())) { current, input ->
            current.addCandidate(node, HistoryCandidate.input(input))
        }
        val oldBytes = legacy.encodedOriginal()
        assertFalse("\"noticeSource\"" in oldBytes)
        repo.insertConversation(chat)
        val loaded = reopen(chat.id)
        val first = loaded.original(OriginalRef(loaded.id, legacy.id, legacy.id, legacy.version()))
        assertEquals(oldBytes, checkNotNull(first).encodedOriginal())
        assertEquals(openings, loaded.answers.map { it.originals.single() })
        for ((index, input) in openings.withIndex()) {
            val branch = loaded.copy(messageNodes = listOf(loaded.messageNodes.single().copy(selectIndex = index)))
            assertEquals(input.noticeSource != NoticeSource.INBOX, branch.requiresBoundMetadata())
            assertFalse(branch.turnAccess(grantAtStart = Uuid.random()).canDirect)
            assertFalse(ContextHistory(branch).byId.getValue(input.id).personalInput)
            assertTrue(branch.collaborationHistory().localInputs.isEmpty())
        }
        // The visible opening is ordinary. A retained answer still cites its original question.
        assertFalse(loaded.requiresBoundMetadata())
        val retained = loaded.addCandidate(answerNode, HistoryCandidate.answer(openings[1].id))
        assertTrue(retained.requiresBoundMetadata())
    }

    @Test fun `legacy reports remain readable but neither old edits nor copied fields prove receipt`() = isolated {
        val sender = initial.id
        val receiver = Uuid.random()
        val order = InputOrigin.Assignment(Uuid.random(), sender, answer.id, run, "branch", Uuid.random(), receiver)
        val result = ReportSource(order.call, Uuid.random(), Uuid.random(), Uuid.random(), AssistantStopReason.COMPLETED)
        val report = HistoryInput(InputOrigin.Report(order, result), question.parts)
        val old = report.encodedOriginal()
        assertFalse("\"receipt\"" in old)
        val copy = report.copy(id = Uuid.random())
        val node = Uuid.random()
        val legacy = initial.addCandidate(node, HistoryCandidate.input(report)).addCandidate(node, HistoryCandidate.input(copy))
        repo.insertConversation(legacy)
        val loaded = reopen(sender)
        assertEquals(legacy.messageNodes, loaded.messageNodes)
        assertEquals(old, loaded.messageNodes.last().candidates!!.first().originals.single().encodedOriginal())
        assertTrue(repo.reportReceipts(setOf(order)).isEmpty())
        assertTrue(loaded.collaborationHistory().reports.isEmpty())
        assertTrue(loaded.collaborationHistory().localInputs.isEmpty())
        val last = loaded.messageNodes.last()
        for ((index, row) in listOf(report, copy).withIndex()) {
            val branch = loaded.copy(messageNodes = loaded.messageNodes.dropLast(1) + last.copy(selectIndex = index))
            assertFalse(ContextHistory(branch).byId.getValue(row.id).personalInput)
            assertTrue(branch.collaborationHistory().reports.isEmpty())
        }

        val genuine = report.copy(origin = InputOrigin.Report(order, result, report.id))
        val copied = genuine.copy(id = Uuid.random())
        assertEquals(genuine.origin, genuine.receiptIn(sender))
        assertNull(copied.receiptIn(sender))
        assertNull(genuine.receiptIn(Uuid.random()))
        val workerCopy = HistoryInput(order, question.parts)
        assertNull(workerCopy.receiptIn(receiver))
        val worker = Conversation.ofId(receiver).addCandidate(Uuid.random(), HistoryCandidate.input(workerCopy))
        repo.insertConversation(worker)
        assertTrue(reopen(receiver).collaborationHistory().received.isEmpty())
        assertTrue(repo.assignmentReceipts(setOf(order.call)).isEmpty())
    }

    @Test fun debugSamplesPersistAsAuthoredMaterialNotPersonalInputOrModelUsage() = isolated {
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(
            debugTextNode(MessageRole.USER, "sample question"), debugTextNode(MessageRole.ASSISTANT, "sample answer"),
        ))
        repo.insertConversation(chat)
        val saved = reopen(chat.id)
        assertEquals(chat.messageNodes, saved.messageNodes)
        assertTrue(saved.messageNodes.all { it.candidates!!.single().authored != null })
        assertNull(saved.messageNodes.first().candidates!!.single().inputOrigin)
        assertNull(saved.currentMessages.last().usage)
    }

    @Test fun `inbox input declaration and archived receipt flush through one session and reopen independently`() = runTest {
        HistoryDatabase().use { db ->
            db.create()
            val draft = Conversation.ofId(Uuid.random())
            val session = ConversationSession(draft.id, draft, backgroundScope, db.store, {})
            session.initialize(load = { db.repo.getConversationById(draft.id) }, create = { draft })
            session.inbox.enqueue(question.parts)
            val queued = (session.inbox.takeNext() as InboxTurn.Message).message
            val input = queued.asHistoryInput()
            assertEquals(InputOrigin.User, input.origin)
            session.update { it.addCandidate(Uuid.random(), HistoryCandidate.input(input)) }
            session.flush()
            val step = ModelStep(run, source)
            val read = call("read")
            val declaration = ModelResponse(step.id, listOf(read))
            val candidate = HistoryCandidate.answer(input.id).append(step, declaration)
            session.update { it.addCandidate(answerNode, candidate) }
            session.flush()
            assertEquals(candidate, db.repo.getConversationById(draft.id)!!.answers.single())
            val archive = db.archives.write(draft.id, "original result")
            val receipt = LocalResult(read.id, LocalResult.Outcome.SUCCESS,
                listOf(UIMessagePart.Text("preview", metadata = archive.metadata)))
            session.update { it.appendOriginals(answerNode, candidate.id, receipt) }
            session.flush()
            val reopened = db.reopen(draft.id)
            assertEquals(queued.id, reopened.messageNodes.first().selectedId)
            assertEquals(candidate.append(receipt), reopened.answers.single())
            assertEquals(setOf(archive.archiveId), reopened.toolArchiveIds())
            assertTrue(db.repo.hasArchiveReference(draft.id, archive.archiveId))
            assertFalse(db.repo.hasArchiveReference(Uuid.random(), archive.archiveId))
            assertEquals("original result", db.archives.read(draft.id, archive.archiveId))
        }
    }

    @Test fun `same channel and same provider IDs preserve A then BC versus AB then C and reverse results`() = isolated {
        val calls = listOf(call("A"), call("B"), call("C"))
        val signed = ResponseBlock.Content(UIMessagePart.Text("", JsonObject(mapOf("signature" to JsonPrimitive("sig")))))
        for (split in 1..2) {
            var saved = repo.insertConversation(initial.copy(id = Uuid.random(), messageNodes = initial.messageNodes.map { it.copy(id = Uuid.random()) }))
            val nodeId = Uuid.random()
            suspend fun save(next: Conversation) {
                saved = repo.commitConversation(saved, next).conversation
            }
            save(saved.addCandidate(nodeId, answer))
            for (batch in listOf(calls.take(split), calls.drop(split))) {
                val step = ModelStep(run, source)
                val response = ModelResponse(step.id, batch + signed, protocolId = "response-$split-${batch.first().name}")
                save(saved.appendOriginals(nodeId, answer.id, step, response))
                for (declared in batch.reversed()) {
                    save(saved.appendOriginals(nodeId, answer.id, result(declared, "version ${declared.name}")))
                }
            }
            val empty = ModelStep(run, source)
            val usage = TokenUsage(423, 0, 128, 423)
            save(saved.appendOriginals(nodeId, answer.id, empty, ModelResponse(empty.id, emptyList(), usage)))
            val loaded = reopen(saved.id)
            assertEquals(saved.messageNodes, loaded.messageNodes)
            val responses = loaded.items.filterIsInstance<ModelResponse>()
            assertEquals(listOf(calls.take(split), calls.drop(split), emptyList()),
                responses.map { it.blocks.filterIsInstance<ResponseBlock.Call>() })
            assertEquals(listOf(signed, signed), responses.take(2).map { it.blocks.last() })
            assertEquals(usage, responses.last().usage)
            assertEquals(usage, loaded.currentMessages.last().lastUsage)
            assertEquals(source, loaded.currentMessages.last().emptyRequestSource)
            assertEquals(listOf("version A", "version B", "version C"), loaded.currentMessages.last().getTools().map {
                (it.output.single() as UIMessagePart.Text).text
            })
            val results = loaded.items.filterIsInstance<LocalResult>()
            assertEquals((calls.take(split).reversed() + calls.drop(split).reversed()).map { it.id }, results.map { it.callId })
            val ref = OriginalRef(loaded.id, answer.id, results[0].id, results[0].version(), 0)
            assertEquals(results[0], loaded.original(ref))
            assertNull(loaded.original(ref.copy(version = results[1].version())))
            assertNull(loaded.original(ref.copy(block = 1)))
        }
    }

    @Test fun `opening input origins supplements and first inclusion stay scoped to the candidate and fork`() = isolated {
        val delegated = QueuedMessage(parts = question.parts, diagnostic = DiagnosticDispatch("debug-request")).asHistoryInput()
        assertEquals(InputOrigin.Delegated("debug-request"), delegated.origin)
        val notice = HistoryInput(InputOrigin.Runtime, listOf(UIMessagePart.Notice("完成", "任务结束")))
        val input = Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(delegated))
            .addCandidate(Uuid.random(), HistoryCandidate.input(notice))
            .addCandidate(Uuid.random(), HistoryCandidate.input(question))
        val first = ModelStep(run, source)
        val call = call("read")
        val response = ModelResponse(first.id, listOf(call))
        val before = repo.insertConversation(input.addCandidate(answerNode, answer).append(first, response, result(call, "log")))
        val url = "file:///fixture/report.txt"
        val supplement = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("只看 Android 16"), UIMessagePart.Document(url, "log")))
        val again = supplement.copy(id = Uuid.random())
        val next = ModelStep(run, source, listOf(supplement.id, again.id))
        val second = ModelResponse(next.id, listOf(ResponseBlock.Content(UIMessagePart.Text("结论"))))
        val current = before.append(supplement, again, next, second).addCandidate(answerNode, HistoryCandidate.answer(question.id))
        repo.commitConversation(before, current)
        val read = reopen(current.id)
        assertEquals(current.messageNodes, read.messageNodes)
        assertEquals(listOf(delegated, notice, question), read.messageNodes.take(3).map { it.candidates!!.single().originals.single() })
        assertEquals(1, read.messageNodes.last().selectIndex)
        assertTrue(read.answers.last().originals.isEmpty())
        assertEquals(question.id, read.answers.first().questionId)
        assertEquals(listOf(response, supplement, again, next, second), read.items.filterNot { it == first || it is LocalResult })
        assertEquals(listOf(emptyList(), listOf(supplement.id, again.id)), read.items.filterIsInstance<ModelStep>().map { it.supplements })
        assertTrue(repo.hasFileReference(url))
        assertEquals(setOf(url), read.attachmentUrls())
        val queued = QueuedMessage(parts = supplement.parts)
        assertTrue(unreferencedQueuedAttachmentUrls(queued, listOf(read), emptyList()).isEmpty())
        val selected = read.messageNodes.last().copy(candidates = read.answers.takeLast(1), selectIndex = 0)
        val removed = read.copy(messageNodes = read.messageNodes.dropLast(1) + selected)
        assertEquals(setOf(url), diffRemovedReferences(read, removed).attachmentUrls)
        val fork = read.copy(id = Uuid.random(), messageNodes = read.messageNodes.map { it.copy(id = Uuid.random()) })
        repo.insertConversation(fork)
        val ref = OriginalRef(read.id, answer.id, response.id, response.version(), block = 0)
        val copy = reopen(fork.id)
        assertNull(copy.original(ref))
        assertEquals(response, copy.original(ref.copy(conversationId = fork.id)))
        assertEquals(response, repo.getConversationById(read.id)!!.original(ref))
        assertNull(read.original(ref.copy(candidateId = read.answers.last().id)))
        repo.commitConversation(read, removed)
        assertNull(reopen(read.id).original(ref))
        assertTrue(repo.hasFileReference(url)) // The independent fork still owns its copy.
        assertEquals(response, repo.getConversationById(fork.id)!!.original(ref.copy(conversationId = fork.id)))
    }

    @Test fun `an answer before any tool output leaves the sibling pending and the declaration unmodified`() = isolated {
        val step = ModelStep(run, source)
        val questions = """{"questions":[{"id":"which","question":"选哪个？","options":["A","B"],"selection_type":"single"}]}"""
        val ask = ResponseBlock.Call("dup", "ask_user", questions, true)
        val write = ResponseBlock.Call("dup", "write", "{}", true)
        val response = ModelResponse(step.id, listOf(ask, write))
        val pending = repo.insertConversation(reserved.append(step, response))
        val decision = CallDecision(ask.id, ToolApprovalState.Answered("""{"which":"B"}"""))
        encoded.clear()
        repo.commitConversation(pending, pending.append(decision))
        assertEquals(listOf(decision.id), encoded)
        val read = reopen(pending.id)
        assertEquals(listOf(step, response, decision), read.items)
        val facts = read.answers.single().calls
        assertEquals(questions, facts.getValue(ask.id).declaration.arguments)
        assertEquals(decision, facts.getValue(ask.id).decision)
        assertEquals(listOf(write.id), facts.values.filter { it.isPending }.map { it.declaration.id })
        assertTrue(facts.values.all { it.responseId == response.id && it.result == null })
        val cards = read.currentMessages.last().getTools()
        assertEquals(questions, cards.first().input)
        assertEquals(decision.decision, cards.first().approvalState)
        assertEquals(ToolApprovalState.Pending, cards.last().approvalState)
        assertTrue(cards.all { it.output.isEmpty() && !it.needsLocalHandling })
        assertFalse(read.items.any { it is LocalResult })
    }

    @Test fun `a path and protocol ID reused on a later read never replace the first original`() = isolated {
        val first = ModelStep(run, source)
        val second = ModelStep(run, source)
        val a = call("read")
        val b = a.copy(id = Uuid.random())
        val old = result(a, "version 1")
        val latest = result(b, "version 2")
        val snapshot = repo.insertConversation(reserved.append(first, ModelResponse(first.id, listOf(a)), old))
        val ref = OriginalRef(snapshot.id, answer.id, old.id, old.version(), 0)
        repo.commitConversation(snapshot, snapshot.append(second, ModelResponse(second.id, listOf(b)), latest))
        val loaded = reopen(snapshot.id)
        assertEquals(old, loaded.original(ref))
        assertNull(loaded.original(ref.copy(originalId = latest.id)))
        assertEquals(latest, loaded.answers.single().calls.getValue(b.id).result)
        val damaged = question.copy(id = Uuid.random(), parts = listOf(UIMessagePart.Text("a\uD83D")))
        val another = Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(damaged))
        repo.insertConversation(another)
        val badRef = OriginalRef(another.id, damaged.id, damaged.id, damaged.version(), 0)
        val stored = reopen(another.id).original(badRef) as HistoryInput
        assertEquals(listOf(UIMessagePart.Text("a�")), stored.parts)
    }

    @Test fun `tail commit only encodes and inserts the new step and response, never rewrites siblings or prior results`() = isolated {
        fun history(steps: Int) = buildList<HistoryOriginal> {
            repeat(steps) { i ->
                val step = ModelStep(run, source)
                val call = call("read")
                add(step)
                add(ModelResponse(step.id, listOf(call)))
                add(result(call, "$i:" + "x".repeat(2048)))
            }
        }
        val sequence = history(420)
        val sibling = HistoryCandidate.answer(question.id).copy(originals = history(25))
        val chat = initial.addCandidate(answerNode, sibling).addCandidate(answerNode, answer.copy(originals = sequence))
        repo.insertConversation(chat)
        val loaded = reopen(chat.id)
        val first = sequence[1]
        val ref = OriginalRef(chat.id, answer.id, first.id, first.version(), 0)
        fun rows() = connection.rows(
            "SELECT rowid, conversation_id, candidate_id, position, id, version, hex(payload) FROM history_original ORDER BY rowid"
        )
        val before = rows()
        assertEquals(1336, before.size)
        sql("CREATE TEMP TABLE audit(action TEXT, target TEXT)")
        for (table in listOf("message_node", "history_candidate", "history_original", "ConversationEntity")) {
            for (op in listOf("INSERT", "UPDATE", "DELETE")) {
                val row = if (op == "DELETE") "OLD" else "NEW"
                sql("CREATE TEMP TRIGGER watch_${table}_$op AFTER $op ON $table BEGIN INSERT INTO audit VALUES('$table:$op', $row.id); END")
            }
        }
        encoded.clear()
        val step = ModelStep(run, source)
        val response = ModelResponse(step.id, listOf(ResponseBlock.Content(UIMessagePart.Text("done"))))
        val commit = repo.commitConversation(loaded, loaded.append(step, response))
        assertEquals(setOf(answerNode), commit.committedNodeIds)
        assertEquals(listOf(step.id, response.id), encoded)
        assertEquals(listOf(
            listOf("ConversationEntity:UPDATE", chat.id.toString()), listOf("history_candidate:UPDATE", answer.id.toString()),
            listOf("history_original:INSERT", step.id.toString()), listOf("history_original:INSERT", response.id.toString()),
        ), connection.rows("SELECT * FROM audit"))
        val read = reopen(chat.id)
        val after = rows()
        assertEquals(before.size + 2, after.size)
        assertTrue("Existing original bytes changed", before == after.take(before.size))
        assertEquals(first, read.original(ref))
        assertEquals(commit.conversation.messageNodes, read.messageNodes)
        assertEquals("done", read.preview)
        assertTrue(connection.rows("PRAGMA foreign_key_check").isEmpty())
    }

    @Test fun `failed insert rolls back header and original count and a short read is not success`() = isolated {
        val saved = repo.insertConversation(reserved)
        val step = ModelStep(run, source)
        val response = ModelResponse(step.id, emptyList())
        val next = saved.append(step, response).copy(title = "new")
        sql("CREATE TEMP TRIGGER fail_insert BEFORE INSERT ON history_original WHEN NEW.position=1 BEGIN SELECT RAISE(ABORT,'injected original failure'); END")
        val failure = runCatching { repo.commitConversation(saved, next) }.exceptionOrNull()
        // The Android proxy wraps checked exceptions thrown by JDBC.
        val sqlFailure = generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
        assertTrue(failure.toString(), sqlFailure?.message?.contains("injected original failure") == true)
        val restored = reopen(saved.id)
        assertEquals(saved.title, restored.title)
        assertEquals(saved.messageNodes, restored.messageNodes)
        repo.commitConversation(restored, next)
        assertTrue(runCatching { repo.commitConversation(restored, restored.append(step)) }.isFailure)
        assertEquals(next.title, reopen(saved.id).title)
        sql("DELETE FROM history_original WHERE position=1")
        assertTrue(runCatching { repo.getConversationById(saved.id) }.isFailure)
        assertTrue(runCatching { repo.hasCompleteReadableNodes(saved.id) }.isFailure)
    }

    @Test fun `changing node IDs cannot rewrite confirmed user input decisions or question ownership`() = runTest {
        HistoryDatabase().use { db ->
            db.create()
            val other = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("另一提问")))
            val step = ModelStep(run, source)
            val ask = ResponseBlock.Call("ask", "ask_user", "{}", true)
            val response = ModelResponse(step.id, listOf(ask))
            val choice = CallDecision(ask.id, ToolApprovalState.Answered("K"))
            val reply = answer.append(step, response, choice)
            val review = question.copy(parts = listOf(UIMessagePart.Text("Review only")))
            val saved = db.repo.insertConversation(
                Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(review))
                    .addCandidate(Uuid.random(), HistoryCandidate.input(other))
                    .addCandidate(answerNode, reply)
            )
            val session = ConversationSession(saved.id, saved, backgroundScope, db.store, {})
            session.initialize(load = { db.repo.getConversationById(saved.id) })
            val confirmed = session.revisions.value
            val nodes = confirmed.conversation.messageNodes
            suspend fun reject(index: Int, replacement: HistoryCandidate) {
                val changed = nodes.toMutableList()
                changed[index] = MessageNode(id = Uuid.random(), candidates = listOf(replacement))
                session.update { it.copy(title = "not saved", messageNodes = changed) }
                val failure = runCatching { session.flush() }.exceptionOrNull()
                assertTrue(failure.toString(), failure is IllegalArgumentException)
                assertSame(confirmed, session.revisions.value)
                assertNull(session.lastFlushedAt)
                assertEquals(confirmed.conversation, db.repo.getConversationById(saved.id))
            }
            reject(0, HistoryCandidate.input(review.copy(parts = listOf(UIMessagePart.Text("Apply changes")))))
            reject(nodes.lastIndex, answer.append(step, response, choice.copy(decision = ToolApprovalState.Answered("L"))))
            reject(nodes.lastIndex, reply.copy(questionId = other.id))
            // A corrected edit can still append against the same acknowledged baseline.
            val receipt = result(ask, "K")
            session.update { confirmed.conversation.append(receipt) }
            session.flush()
            assertEquals(1L, session.revisions.value.commitSeq)
            assertEquals(saved.append(receipt).messageNodes, db.reopen(saved.id).messageNodes)
        }
    }

    @Test fun `removing an owner does not free its original IDs for a different candidate in the same commit`() = isolated {
        val step = ModelStep(run, source)
        val read = call("read")
        val response = ModelResponse(step.id, listOf(read))
        val receipt = result(read, "original")
        val saved = repo.insertConversation(reserved.append(step, response, receipt))
        val fresh = ModelStep(run, source)
        val nextCall = call("read")
        val nextResponse = ModelResponse(fresh.id, listOf(nextCall))
        val nextResult = result(nextCall, "different")
        val replacement = HistoryCandidate.answer(question.id)
        fun replace(response: ModelResponse, result: LocalResult) = initial.addCandidate(
            Uuid.random(), replacement.append(fresh, response, result),
        )
        for (bad in listOf(
            replace(nextResponse.copy(id = response.id), nextResult),
            replace(nextResponse, nextResult.copy(id = receipt.id)),
        )) {
            assertTrue(runCatching { repo.commitConversation(saved, bad) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(saved.messageNodes, reopen(saved.id).messageNodes)
        val valid = replace(nextResponse, nextResult)
        repo.commitConversation(saved, valid)
        assertEquals(valid.messageNodes, reopen(saved.id).messageNodes)
    }

    @Test fun `a stale selection cannot overwrite a newer candidate directory`() = isolated {
        val ab = repo.insertConversation(reserved.addCandidate(answerNode, HistoryCandidate.answer(question.id)))
        fun Conversation.select(index: Int) = copy(
            messageNodes = messageNodes.dropLast(1) + messageNodes.last().copy(selectIndex = index),
        )
        // Keep B selected so a check of just the selection or node count would not detect C.
        val abc = ab.addCandidate(answerNode, HistoryCandidate.answer(question.id)).select(1).copy(title = "latest")
        repo.commitConversation(ab, abc)
        val failure = runCatching { repo.commitConversation(ab, ab.select(0)) }.exceptionOrNull()
        assertTrue(failure.toString(), failure is IllegalStateException)
        val latest = reopen(ab.id)
        assertEquals(abc.title, latest.title)
        assertEquals(abc.messageNodes, latest.messageNodes)
        encoded.clear()
        val selected = latest.select(0)
        repo.commitConversation(latest, selected)
        assertTrue(encoded.isEmpty())
        assertEquals(selected.messageNodes, reopen(ab.id).messageNodes)

        // No directory change, but a new tail must not disappear via a stale whole-node cascade.
        val newer = selected.append(ModelStep(run, source))
        repo.commitConversation(selected, newer)
        val staleDelete = runCatching { repo.commitConversation(selected, initial) }.exceptionOrNull()
        assertTrue(staleDelete.toString(), staleDelete is IllegalStateException)
        assertEquals(newer.messageNodes, reopen(ab.id).messageNodes)
    }

    @Test fun `the selected format cannot silently store the other representation`() = isolated {
        val legacy = initial.copy(messageNodes = listOf(MessageNode.of(UIMessage.user("old"))))
        assertTrue(runCatching { repo.insertConversation(legacy) }.isFailure)
        assertNull(repo.getConversationById(legacy.id))
        assertTrue(runCatching { planNodeWrites(null, legacy) }.isFailure)
        val saved = repo.insertConversation(reserved)
        val changed = question.copy(parts = listOf(UIMessagePart.Text("replacement")))
        val first = saved.messageNodes.first().copy(candidates = listOf(HistoryCandidate.input(changed)))
        val invalid = saved.copy(messageNodes = listOf(first, saved.messageNodes.last()))
        assertTrue(runCatching { repo.commitConversation(saved, invalid) }.isFailure)
        assertEquals(saved.messageNodes, reopen(saved.id).messageNodes)
    }
}
