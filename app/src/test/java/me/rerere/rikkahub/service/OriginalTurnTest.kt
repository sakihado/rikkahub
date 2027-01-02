package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.usageStorage
import me.rerere.rikkahub.data.ai.prefixKey
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.generateCompression
import me.rerere.rikkahub.data.ai.requireHandoff
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.InputReport
import me.rerere.rikkahub.data.ai.context.inputReport
import me.rerere.rikkahub.data.ai.context.RequestRates
import me.rerere.rikkahub.data.ai.context.planMaintenance
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.boundToWorkspace
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.rikkahub.data.ai.context.originalWorkload
import me.rerere.rikkahub.data.ai.context.requireApproval
import me.rerere.rikkahub.data.ai.context.AgentCompaction
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.context.MaintenanceScope
import me.rerere.rikkahub.data.ai.context.MaintenanceGoal
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.compressionContext
import me.rerere.rikkahub.data.ai.compressionInputs
import me.rerere.rikkahub.data.ai.compressionSummaryOrNull
import me.rerere.rikkahub.data.ai.dispatchCompression
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.data.model.bindConfig
import java.nio.file.Files
import me.rerere.ai.provider.Modality
import me.rerere.rikkahub.data.ai.context.omitting
import me.rerere.ai.util.AttachmentSize
import me.rerere.rikkahub.ui.pages.chat.TimelineProjection
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.ai.context.displayCard
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.routes.commitSince
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.PROGRESS_HINT
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads
import me.rerere.rikkahub.data.ai.context.applyCommand
import me.rerere.rikkahub.data.ai.context.summarySource
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.requestHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepInput
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.ApprovalGate
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.context.usageSummary
import me.rerere.rikkahub.data.ai.context.maintenanceFollowUp
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.ai.ChatStepHooks
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.GeneratedMediaSaver
import me.rerere.rikkahub.data.ai.PromptCompiler
import me.rerere.rikkahub.data.ai.TurnAttachments
import me.rerere.rikkahub.data.ai.chatParams
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.forStep
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.ai.FakeUsageRecordDAO
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.ai.canResumeOriginal
import me.rerere.rikkahub.data.ai.tools.local.buildAskUserTool
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.SessionStateTool
import me.rerere.rikkahub.data.ai.tools.createEditFileTool
import me.rerere.rikkahub.data.ai.tools.createReadFileTool
import me.rerere.rikkahub.data.ai.tools.createWriteFileTool
import me.rerere.rikkahub.data.ai.context.ACTIVE_LIMIT
import me.rerere.workspace.WorkspaceLayout
import me.rerere.rikkahub.data.ai.tools.REQUEST_COMPACTION
import me.rerere.rikkahub.data.ai.tools.boundTo
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ResearchCode
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.ResearchRow
import me.rerere.rikkahub.data.ai.context.WorkUse
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import kotlinx.coroutines.CoroutineStart
import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.ai.startOriginalTurn
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.uuid.Uuid

/** Only the provider, tool capability and fault points are doubles. Every receipt and reopen uses file SQLite. */
class OriginalTurnTest {
    private val a = ProviderSetting.OpenAI(name = "A", apiKey = "never-persist-this")
    private val b = ProviderSetting.Claude(name = "B")
    private val model = Model(modelId = "investigator", abilities = listOf(ModelAbility.TOOL))
    private var engine = TurnEngine()
    private var callbacks: TurnCallbacks = NoOpTurnCallbacks
    private var onComplete: suspend (Conversation) -> Unit = {}
    private var terminalWrite: () -> Unit = {}
    private val ledger = FakeUsageRecordDAO()
    private val log = UIMessagePart.Document("file:///test/log.txt", "log.txt")
    private val writeCall = UIMessagePart.Tool("same", "write", "{}")
    private val ask = UIMessagePart.Tool("question", "ask_user",
        """{"questions":[{"id":"q","question":"platform?","options":["Android","Linux"]}]}""")
    private val approve = ToolApprovalState.Approved
    private val answered = ToolApprovalState.Answered("Android")
    private val requests = mutableListOf<List<UIMessage>>()
    private val Conversation.answer get() = checkNotNull(replyNode?.selectedCandidate)
    private lateinit var sessions: ConversationSessionManager
    private lateinit var live: ConversationSession
    private lateinit var database: HistoryDatabase
    private lateinit var scope: CoroutineScope
    private val chat get() = live.committed.value
    private val target get() = checkNotNull(chat.supplementTarget())
    private suspend fun ConversationSession.commitSupplement(
        target: SupplementTarget, parts: List<UIMessagePart>?, previous: PendingSupplement? = null,
    ) = commitSupplement(ConversationAction.Supplement(target, parts, previous))
    private var fault: suspend (Conversation) -> Unit = {}
    private var pause = false
    private var after: suspend (Conversation) -> Boolean = { true }
    private var beforeRequest: suspend (StepInput) -> Unit = {}
    private var validate: suspend () -> Unit = {}
    private var retry: RetryPolicy = RetryPolicy.NONE
    private var limit = 10
    private var stream: (suspend FlowCollector<StreamChunk>.() -> Unit)? = null
    private var send: suspend (Int) -> List<UIMessagePart> = { text("done") }
    private var durable: suspend (DurableStep) -> Unit = {}
    private var tools = emptyList<Tool>()
    private var writes = 0
    private var reads = 0
    private fun text(value: String) = listOf(UIMessagePart.Text(value))
    private fun write(approval: Boolean = false) = Tool("write", "write", needsApproval = { approval }) {
        writes++
        emptyList()
    }

    private var report: (Int) -> TokenUsage? = { TokenUsage(20, 2) }
    private var transport: Provider<ProviderSetting>? = null
    private val provider = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
            requests += messages
            val parts = send(requests.size)
            return TextGenerationResult("resp-${requests.size}", model.modelId, UIMessage.assistant("").copy(parts = parts),
                usage = report(requests.size))
        }
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
            requests += messages
            checkNotNull(stream).invoke(this)
        }
    }

    private suspend fun open(value: Conversation? = null) {
        val initial = value ?: Conversation.ofId(Uuid.random())
        val base = database.store
        val store = object : ConversationStore by base {
            override suspend fun write(request: ConversationWrite): Conversation {
                if (request.reason == ConversationWriteReason.TERMINAL) terminalWrite()
                fault(request.current)
                return base.write(request)
            }
            override suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences) = after(current)
        }
        sessions = ConversationSessionManager(scope, store, { initial }, { _, _ -> })
        live = sessions.getOrCreate(initial.id)
        live.initialize(load = { value }, create = { initial })
        live.tryUpdate { it.recoverInterruptedTurn().takeIf { recovered -> recovered !== it } }?.let { live.flush() }
    }

    private suspend fun reopen(): HistoryCandidate {
        val read = database.reopen(chat.id)
        open(read)
        return chat.answer
    }

    private suspend fun submit(question: String) {
        live.inbox.enqueue(text(question))
        live.commitQueuedMessage((live.inbox.takeNext() as InboxTurn.Message).message)
    }

    private suspend fun turn(
        setting: ProviderSetting = a, resume: Boolean = false, claim: ReplyClaim? = null, regenerate: Uuid? = null,
        streaming: Boolean = transport != null || stream != null, diagnostic: Boolean = false,
    ): TurnOutcome = engine.runTurn(live, Uuid.random().toString(), regenerate,
        breakpoint = if (resume) chat.replyNode!!.currentMessage else null, claim = claim, callbacks = callbacks,
    ) {
        val recorded = usageStorage(ledger, scope).wrap(transport ?: provider, UsageTag(UsageSource.CHAT, conversationId = chat.id))
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = error("Aggregate execution")
            override suspend fun prepareStep(input: StepInput, rejected: StepRequest?): StepRequest {
                beforeRequest(input)
                val context = if (rejected != null) emptyList() else listOf(UIMessage.system("optional"))
                val history = if (input.history.any { it.originalSite?.imported == true }) {
                    ContextProjection(ContextHistory(input.history, chat.contextState)).render()
                } else input.history
                return StepRequest(context + input.project(history), TextGenerationParams(model))
            }
            override suspend fun pendingParts() = live.inbox.takeNotices()
            override suspend fun shouldPause(message: UIMessage) = pause
        }
        PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { messages ->
            AgentRequest(recorded, setting, messages, tools, stream = streaming, maxSteps = limit,
                retry = retry, checkBinding = { validate() }) to hooks
        }, resumeTarget = ResumeTarget(setting.executionSource(model), tools), onDurableStep = { durable(it) },
            diagnostic = diagnostic, onCompleted = onComplete)
    }

    private fun scenario(question: String = "investigate", block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) = runTest {
        scope = backgroundScope
        HistoryDatabase().use {
            database = it
            it.create()
            open()
            submit(question)
            block()
        }
    }

    private fun completed(result: TurnOutcome) {
        if (result is TurnOutcome.Failed) throw result.error
        assertEquals(TurnOutcome.Completed, result)
    }

    @Test fun migratedDesignCompilesAnActualFirstRequestWithoutOmittedOrDerivedMaterial() = runTest {
        scope = backgroundScope
        HistoryDatabase().use { db ->
            database = db
            db.migrateFrozen("""UPDATE message_node SET messages = json_set(messages, '$[0].parts[1].metadata',
                json('{"omitted":true,"omitted_bytes":345}')) WHERE id = '1478b0b3-b608-4f6d-94ac-1d707da619e2'""")
            val imported = db.reopen(Uuid.parse("a32405f8-c819-4b0b-9a1c-1139d8f482c1"))
            open(imported)
            val config = checkNotNull(chat.config)
            val selected = model.copy(id = checkNotNull(config.modelId))
            val settings = bindSettings(selected).copy(providers = listOf(
                a.copy(id = checkNotNull(config.initialProviderId), models = listOf(selected)),
            ))
            assertEquals(345L, chat.contextState.omitted.single().bytes)
            submit("next question")
            val budget = preparedTurn(settings, checkNotNull(config.role).systemPrompt).single()
            assertFalse(budget.restored)
            val first = requests.single()
            val text = first.joinToString { it.toText() }
            for (word in listOf("只读调查", "请保留这项约定", "只保留原文", "选中正文", "保留哪个", "next question")) {
                assertTrue(text, word in text)
            }
            for (word in listOf("这段必须排除", "备选正文", "后台完成", "前缀", "/workspace/design")) assertFalse(text, word in text)
            assertTrue(first.flatMap { it.parts }.none { it is UIMessagePart.Tool || it is UIMessagePart.Document })
            assertEquals(1, reopen().originals.filterIsInstance<ModelResponse>().size)
            assertEquals(imported.contextState.omitted, chat.contextState.omitted)
        }
    }

    @Test fun importedAnswerRegeneratesAgainstSelectedEditWithoutReplayingOldCalls() = runTest {
        scope = backgroundScope
        HistoryDatabase().use { db ->
            database = db
            db.migrateFrozen()
            open(db.reopen(Uuid.parse("605d4b22-142b-471d-bb4e-0f50d0f2d25c")))
            val old = chat.answer
            val question = chat.messageNodes.first().selectedId
            val scopeBefore = checkNotNull(chat.regenerateScope(old.id))
            live.update { it.editMessage(question, text("revised question")) }
            live.flush()
            val edited = chat.messageNodes.first().currentMessage
            assertTrue(ContextHistory(chat).byId.getValue(edited.id).personalInput)
            assertNotEquals(scopeBefore, chat.regenerateScope(old.id))
            completed(turn(regenerate = chat.replyNode!!.id))
            val answer = reopen()
            assertEquals(edited.id, answer.questionId)
            assertEquals(old, chat.replyNode!!.candidates!!.first())
            assertEquals("revised question", requests.single().last().toText())
            assertTrue(requests.single().none { it.getTools().isNotEmpty() })
            assertEquals(0, writes)
            assertNull(chat.deleteMessage(edited.id)!!.regenerateScope(answer.id))
        }
    }

    @Test fun editingMigratedDelegationNeverPromotesItToPersonalEvidence() = runTest {
        HistoryDatabase().use { db ->
            db.migrateFrozen("""UPDATE message_node SET messages = json_set(messages, '$[0].parts[0].metadata',
                json('{"source":"debug_send"}')) WHERE id = '8387bd6a-f421-4774-bdef-18c48f9f77a4'""")
            val chat = db.reopen(Uuid.parse("605d4b22-142b-471d-bb4e-0f50d0f2d25c"))
            val edited = chat.editMessage(chat.messageNodes.first().selectedId, text("changed"))
            db.repo.commitConversation(chat, edited)
            val saved = db.reopen(chat.id)
            val input = saved.messageNodes.first().selectedCandidate!!
            assertEquals(InputOrigin.Delegated(null), input.inputOrigin)
            assertFalse(ContextHistory(saved).byId.getValue(input.id).personalInput)
            assertTrue(ContextHistory(saved).statusFor(input.id)!!.delegated)
        }
    }

    @Test fun importedAnswersCannotServeAsOpeningInputs() = runTest {
        HistoryDatabase().use { db ->
            db.migrateFrozen()
            val chat = db.reopen(Uuid.parse("605d4b22-142b-471d-bb4e-0f50d0f2d25c"))
            val invalid = chat.addCandidate(Uuid.random(), HistoryCandidate.answer(chat.answer.id))
            assertThrows(IllegalArgumentException::class.java) { invalid.messageNodes.validateHistory() }
        }
    }

    @Test fun importedApprovalsNeverRunAndNewSupplementSurvivesRestartAndFork() = runTest {
        scope = backgroundScope
        HistoryDatabase().use {
            database = it
            it.migrateFrozen()
            val imported = it.reopen(Uuid.parse("605d4b22-142b-471d-bb4e-0f50d0f2d25c"))
            open(imported)
            assertFalse(chat.isAwaitingToolApproval)
            assertFalse(chat.answer.canResumeOriginal())
            assertTrue(chat.answer.calls.isEmpty())
            assertTrue(chat.currentMessages.last().getTools().any { tool -> tool.outcomeUnknown })
            assertTrue(requests.isEmpty())
            submit("continue investigation")
            tools = listOf(write(), Tool("workspace_write_file", "old") { error("legacy dispatch") },
                Tool("workspace_edit_file", "old") { error("legacy dispatch") })
            pause = true
            send = {
                live.commitSupplement(target, text("new limit"))!!
                listOf(writeCall)
            }
            assertEquals(TurnOutcome.Paused, turn())
            val first = requests.single()
            assertTrue(first.any { message -> "继续吗" in message.toText() && "否" in message.toText() })
            assertTrue(first.all { message -> message.getTools().isEmpty() })
            assertEquals(1, writes)
            val paused = reopen()
            assertTrue(paused.canResumeOriginal())
            assertEquals(1, requests.size)
            send = { text("done") }
            completed(turn(resume = true))
            val done = reopen()
            assertEquals(1, writes)
            assertEquals("new limit", requests.last().last().toText())
            assertEquals(paused.id, done.id)
            assertEquals(InputOrigin.User, done.originals.filterIsInstance<HistoryInput>().single().origin)
            val fork = checkNotNull(chat.fork(done.id, emptySet()) { url -> url })
            database.repo.insertConversation(fork)
            val copied = database.reopen(fork.id)
            assertEquals(done, copied.answer)
            assertEquals(imported.messageNodes.map { node -> node.candidates }, copied.messageNodes.take(2).map { node -> node.candidates })
        }
    }

    @Test fun `investigation with reversed parallel results retry and handover`() = investigation(true)
    @Test fun `same investigation without supplements makes exactly the same calls`() = investigation(false)

    @Test fun `supplement is attached once to its own answer across regeneration selection and reopen`() = scenario {
        tools = listOf(write())
        send = { number -> when (number) {
            1 -> {
                val current = target
                val first = checkNotNull(live.commitSupplement(current, text("edit")))
                assertEquals(SupplementState.WAITING, chat.supplements().single().state)
                val changed = checkNotNull(live.commitSupplement(current, text("limit"), first))
                assertNull(live.commitSupplement(current, null, first))
                assertEquals(changed, chat.supplements().single().editable)
                listOf(writeCall)
            }
            2 -> text("original answer")
            3 -> text("different answer")
            else -> text("afterwards")
        } }
        completed(turn())
        val first = reopen()
        assertTrue(chat.supplements().isEmpty())
        val node = checkNotNull(chat.replyNode)
        assertTrue("用户补充" in node.currentMessage.toText())
        assertTrue("limit" in node.currentMessage.toText())
        assertEquals(1, requests[1].count { it.toText() == "limit" })
        completed(turn(regenerate = node.id))
        assertFalse(requests[2].any { it.toText() == "limit" })
        assertFalse("limit" in chat.replyNode!!.currentMessage.toText())
        assertEquals(first, chat.replyNode!!.candidates!!.first())
        live.update { it.selectBranch(node.id, 0) }
        live.flush()
        assertEquals(first.id, reopen().id)
        assertTrue("limit" in chat.replyNode!!.currentMessage.toText())
        submit("next")
        completed(turn())
        assertEquals(1, requests.last().count { it.toText() == "limit" })
        assertFalse(requests.last().any { "用户补充" in it.toText() || "different answer" in it.toText() })
    }

    private fun investigation(supplement: Boolean) = scenario {
        val secondDone = CompletableDeferred<Unit>()
        val read = Tool("read", "read", isReadOnly = true, parallelRead = { true }) {
            if (++reads == 1) {
                secondDone.await()
                text("first")
            } else {
                if (supplement) {
                    live.commitSupplement(target, text("Android 16"))!!
                    live.commitSupplement(target, text("trace") + log)!!
                    assertTrue(database.repo.hasFileReference(log.url))
                    live.inbox.enqueue(text("report"))
                }
                text("second")
            }
        }
        tools = listOf(read, write())
        retry = RetryPolicy(1, Duration.ZERO)
        durable = {
            val stored = database.repo.getConversationById(chat.id)!!.answer
            if (stored.originals.filterIsInstance<LocalResult>().size == 1) {
                assertNull(stored.calls.values.first().result)
                assertEquals(text("second"), stored.calls.values.last().result!!.output)
                secondDone.complete(Unit)
            }
            if (stored.calls.values.last().declaration.name == "write" && stored.calls.values.last().result != null) {
                throw CancellationException("stopped after receipt")
            }
        }
        send = { number -> when (number) {
            1 -> listOf(writeCall.copy(toolName = "read"), writeCall.copy(toolName = "read"))
            2 -> {
                if (supplement) live.commitSupplement(target, text("too late"))!!
                throw IOException("lost request response")
            }
            3 -> listOf(writeCall)
            4 -> text("conclusion")
            else -> error("extra request")
        } }
        assertTrue(runCatching { turn() }.exceptionOrNull() is CancellationException)
        if (supplement) assertEquals(text("report"), live.inbox.state.value.messages.single().parts)
        val saved = reopen()
        assertEquals(AssistantStopReason.CANCELLED, saved.settlement!!.reason)
        assertEquals(if (supplement) listOf(text("too late")) else emptyList<Any>(), saved.returnedInputs.map { it.parts })
        for (input in requests.drop(1)) {
            assertEquals(listOf(text("first"), text("second")), input.flatMap { it.getTools() }.map { it.output })
            assertEquals(if (supplement) listOf("Android 16", "trace") else emptyList(), input.drop(3).map { it.toText() })
        }
        durable = {}
        completed(turn(b, resume = true))
        runCurrent()
        val final = reopen()
        val facts = final.originals
        val attempts = facts.filterIsInstance<ModelAttempt>()
        val responses = facts.filterIsInstance<ModelResponse>()
        val steps = facts.filterIsInstance<ModelStep>()
        assertEquals(4, requests.size)
        assertEquals(4, attempts.size)
        assertEquals(attempts[1].stepId, attempts[2].stepId)
        assertEquals(attempts[1].id, facts.filterIsInstance<AttemptFailure>().single().attemptId)
        assertEquals(listOf("resp-1", "resp-3", "resp-4"), responses.map { it.protocolId })
        assertEquals(listOf(2, 1, 0), responses.map { it.blocks.count { block -> block is ResponseBlock.Call } })
        assertEquals(listOf(a.id, a.id, b.id), steps.map { it.source.providerId })
        assertEquals(2, steps.distinctBy { it.executionId }.size)
        assertEquals(steps.map { it.id }, responses.map { it.stepId })
        assertEquals(attempts.filterIndexed { i, _ -> i != 1 }.map { it.usageRecordId }, ledger.records.map { it.id })
        assertEquals(3, facts.filterIsInstance<LocalResult>().size)
        assertEquals(listOf(text("second"), text("first"), emptyList()), facts.filterIsInstance<LocalResult>().map { it.output })
        assertEquals(3, final.calls.size)
        assertEquals(1, writes)
        assertEquals(2, reads)
        assertEquals(saved.id, final.id)
        val web = chat.toDto().messages.last()
        assertEquals(final.id, web.contextStatus!!.messageId)
        assertEquals(3, web.contextStatus!!.tools.size)
        assertFalse(JsonInstant.encodeToString(web).contains(a.apiKey))
        val extras = facts.filterIsInstance<HistoryInput>()
        assertEquals(if (supplement) 2 else 0, extras.size)
        assertEquals(extras.map { it.id }, steps[1].supplements)
        if (supplement) {
            assertTrue(log.url in chat.attachmentUrls())
            assertEquals(listOf("optional", "investigate", "", "Android 16", "trace", ""), requests.last().map { it.toText() })
        }
        assertFalse(facts.toString().contains(a.apiKey))
    }

    @Test fun `first stream stop is settled text and not a response or recovery point`() = interrupted(true)
    @Test fun `first stream reset is settled text with failure attribution`() = interrupted(false)

    private fun interrupted(stop: Boolean) = scenario {
        stream = {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", "second point"))
            delay(10)
            if (stop) awaitCancellation() else throw IOException("reset")
        }
        if (stop) {
            val worker = launch { turn() }
            runCurrent()
            assertEquals("second point", live.preview.value!!.message.toText())
            assertFalse(ContextHistory(chat).active.any { it.toText() == "second point" })
            assertTrue(database.repo.getConversationById(chat.id)!!.answer.originals.none { it is ModelResponse })
            worker.cancelAndJoin()
        } else assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        val reason = if (stop) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR
        assertEquals(reason, saved.settlement!!.reason)
        assertEquals("second point", saved.settlement!!.interruptedText)
        assertEquals(a.id, saved.execution!!.source.providerId)
        assertEquals(stop, saved.originals.filterIsInstance<AttemptFailure>().single().cancelled)
        assertTrue(saved.originals.none { it is ModelResponse })
        assertFalse(saved.canResumeOriginal())
        assertFalse(chat.currentMessages.last().canContinueFromBreakpoint())
        assertTrue(turn(resume = true) is TurnOutcome.Failed)
        assertEquals(1, requests.size)
        stream = null
        live.inbox.resume() // The failed explicit continue paused dispatch; a new turn is a separate action.
        submit("explain the unfinished answer")
        completed(turn())
        val reader = ConversationHistoryReader(database.archives, chat.id) { ContextHistory(chat).modelBranch }
        val hit = reader.search("second point").hits.single()
        assertEquals(saved.settlement!!.id, hit.source.messageId)
        assertEquals("second point", reader.read(hit.ref).content)
        suspend fun posted() = ContextBaselineWorkloads.captureWireBody(a,
            StepRequest(requests.last(), TextGenerationParams(model)))
        assertTrue("second point" in posted())
        val history = ContextHistory(chat)
        val row = checkNotNull(history.statusFor(hit.source.messageId))
        val excluded = history.applyCommand(ContextCommand(row.messageId, row.version, ContextAction.EXCLUDE), null)
        live.commitContext(history, excluded.state, requireIdle = true)
        reopen()
        submit("one more question")
        completed(turn())
        assertFalse("second point" in posted())
        assertTrue(runCatching { reader.read(hit.ref) }.isFailure)
    }

    @Test fun `stream retry replaces failed preview and records usage against each attempt`() = scenario {
        retry = RetryPolicy(1, Duration.ZERO)
        stream = {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", if (requests.size == 1) "discard" else "keep"))
            emit(StreamChunk.Usage(TokenUsage(42, requests.size)))
            delay(2)
            if (requests.size == 1) throw IOException("reset")
            emit(StreamChunk.Finish("stop", "id"))
        }
        completed(turn())
        runCurrent()
        assertNull(live.generationFailure.value)
        val saved = reopen()
        assertFalse(saved.originals.toString().contains("discard"))
        assertEquals("keep", chat.currentMessages.last().toText())
        assertEquals("id", saved.originals.filterIsInstance<ModelResponse>().single().protocolId)
        assertEquals(saved.originals.filterIsInstance<ModelAttempt>().map { it.usageRecordId }, ledger.records.map { it.id })
    }

    @Test fun `gateway rejection before first byte is not an input retry or fake reply`() = scenario {
        stream = { throw HttpException("private body", "context_length_exceeded", 502) }
        retry = RetryPolicy.NETWORK
        assertTrue(turn() is TurnOutcome.Failed)
        assertTrue(live.generationFailure.value is TurnFailure)
        val saved = reopen()
        val failed = saved.originals.filterIsInstance<AttemptFailure>().single()
        assertEquals(502, failed.httpStatus)
        assertEquals("context_length_exceeded", failed.serviceCode)
        assertFalse(saved.originals.toString().contains("private body"))
        assertTrue(saved.originals.none { it is ModelResponse })
        assertNull(saved.settlement!!.interruptedText)
        assertTrue(chat.currentMessages.last().parts.isEmpty())
        val timeline = TimelineProjection.project(ConversationDisplay(chat, null), ContextHistory(chat), MarkdownDocumentCache())
        assertTrue(timeline.items.none { it.messageId == saved.id })
        assertTrue(chat.toDto().messages.last().messages.single().attemptOnly)
        assertEquals(1, requests.size)
    }

    @Test fun `later reset never dispatches parseable partial call or saves a second preview`() = scenario {
        tools = listOf(write())
        stream = {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", if (requests.size == 1) "confirmed" else "discard"))
            emit(StreamChunk.ToolCallStart("p", "write"))
            emit(StreamChunk.ToolCallDelta("p", inputDelta = "{}"))
            emit(StreamChunk.ToolCallEnd("p"))
            if (requests.size == 1) emit(StreamChunk.Finish("tool_calls")) else {
                delay(10)
                throw IOException("connection lost")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(1, writes)
        assertEquals(LocalResult.Outcome.SUCCESS, saved.calls.values.single().result!!.outcome)
        assertEquals("confirmed", chat.currentMessages.last().toText())
        assertFalse(saved.originals.toString().contains("discard"))
        assertTrue(saved.canResumeOriginal())
        stream = null
        completed(turn(b, resume = true))
        val wire = ContextBaselineWorkloads.captureWireBody(b, StepRequest(requests.last(), TextGenerationParams(model)))
        assertTrue("confirmed" in wire && "discard" !in wire)
        assertEquals(1, writes)
        val reader = ConversationHistoryReader(database.archives, chat.id) { ContextHistory(chat).modelBranch }
        assertTrue(reader.search("discard").hits.isEmpty())
    }

    @Test fun missingConfirmationSourceIsDistinctFromAStaleRefAndCanBeCorrected() = scenario("use blue") {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        fun note(id: String, input: String) = UIMessagePart.Tool(id, SESSION_STATE, input)
        send = { n -> when (n) {
            1 -> listOf(
                note("missing", """{"action":"update","confirmed":"use blue","progress":"private-draft"}"""),
                note("blank", """{"action":"update","confirmed":"use blue","source":"  "}"""),
                note("stale", """{"action":"update","confirmed":"use blue","source":"stale-ref"}"""),
            )
            2 -> listOf(note("correct", """{"action":"update","confirmed":"use blue","source":"last_user"}"""))
            3 -> listOf(note("clear", """{"action":"update","confirmed":""}"""))
            else -> text("ok")
        } }
        preparedTurn(settings, notes = true)
        val receipts = requests[1].flatMap { it.getTools() }
        assertEquals(listOf("missing", "blank", "stale"), receipts.map { it.toolCallId })
        for (receipt in receipts.take(2)) {
            val hint = receipt.output.toString()
            assertTrue(hint, "Missing source" in hint && "last_user" in hint && "omit confirmed" in hint)
            assertFalse("search conversation_history" in hint)
        }
        assertTrue("search conversation_history" in receipts.last().output.toString())
        assertFalse("private-draft" in receipts.toString())
        reopen()
        val history = ContextHistory(chat)
        assertEquals(listOf("use blue", ""), history.state.work.map { it.patch.confirmed })
        assertEquals(history.branch.first().bodyRef(), history.state.work.first().patch.source)
        assertNull(history.work.task.source)
        assertNull(history.work.task.progress)
    }

    @Test fun sessionValidationReturnsSafeHints() = scenario {
        val notes = SessionStateTool()
        tools = listOf(notes.definition("note") { ContextHistory(chat) to live.replyMessageId.value }.boundTo("note") { true })
        fun activate(ref: String) = writeCall.copy(toolName = SESSION_STATE, input = """{"action":"activate","ref":"$ref"}""")
        send = { if (it == 1) listOf(activate("private-draft"), activate(List(ACTIVE_LIMIT + 1) { "x" }.joinToString(",")))
            else text("corrected") }
        completed(turn())
        val calls = reopen().calls.values
        assertEquals(2, requests.size)
        assertEquals(2, calls.size)
        assertTrue(calls.all { !it.unknown && it.result?.outcome == LocalResult.Outcome.FAILED })
        assertFalse(notes.awaitingResult)
        assertTrue(chat.contextState.work.isEmpty())
        val receipts = ContextHistory(chat).active.flatMap { it.getTools() }
        assertTrue("search conversation_history" in receipts.first().output.toString())
        assertTrue("limit $ACTIVE_LIMIT" in receipts.last().output.toString())
        assertFalse("private-draft" in receipts.toString())
        assertFalse("Exception" in calls.map { it.result }.toString())
    }

    private val layout = WorkspaceLayout("/workspace", listOf("/workspace"), readOnlyRoots = listOf("/upload"))
    private val editCall = writeCall.copy(toolName = "workspace_edit_file",
        input = """{"path":"/workspace/a","old_text":"before","new_text":"after"}""")

    @Test fun workspaceValidationFailsBeforeWriting() = scenario {
        tools = listOf(
            createEditFileTool(layout, { false }, { "private file contents" }) { _, _ -> error("must not write") },
            createWriteFileTool(layout, { false }) { _, _, _ -> error("must not write") },
            createReadFileTool(layout, { false }, { error("must not read") }, { error("must not load image") }),
        )
        send = { if (it == 1) listOf(
            editCall,
            writeCall.copy(toolName = "workspace_write_file", input = """{"path":"/workspace/a"}"""),
            writeCall.copy(toolName = "workspace_write_file", input = """{"path":"/upload/a","text":"x"}"""),
            writeCall.copy(toolName = "workspace_read_file", input = """{"path":"/workspace/a","limit":0}"""),
        ) else text("fix arguments") }
        completed(turn())
        val calls = reopen().calls.values.toList()
        assertEquals(2, requests.size)
        assertEquals(4, calls.size)
        assertNull(calls[2].dispatch)
        val hints = listOf("old_text was not found", "text is required", "read-only", "limit must be a positive integer")
        val sent = requests.last().flatMap { it.getTools() }
        for ((i, call) in calls.withIndex()) {
            val result = checkNotNull(call.result)
            assertEquals(LocalResult.Outcome.FAILED, result.outcome)
            assertEquals(result.output, sent[i].output)
            val receipt = (result.output.single() as UIMessagePart.Text).text
            assertTrue(receipt.startsWith("{\"error\":") && hints[i] in receipt)
            assertFalse("private" in receipt || "Exception" in receipt || "\\n" in receipt)
        }
    }

    @Test fun lostEditReceiptAfterFileChangeStaysUnknown() = scenario {
        val file = java.nio.file.Files.createTempFile("history", ".txt").toFile()
        try {
            file.writeText("before")
            tools = listOf(createEditFileTool(layout, { false }, { file.readText() }) { _, updated ->
                file.writeText(updated)
                writes++
                throw IllegalArgumentException("invalid backend receipt")
            })
            send = { if (it == 1) listOf(editCall) else text("check file") }
            assertTrue(turn() is TurnOutcome.Failed)
            assertEquals("after", file.readText())
            assertTrue(reopen().calls.values.single().unknown)
            completed(turn(resume = true))
            val call = reopen().calls.values.single()
            assertTrue(call.unknown && call.retired)
            assertNull(call.result)
            assertEquals(1, writes)
        } finally {
            file.delete()
        }
    }

    @Test fun `failed write fence dispatches nothing and is not an unknown receipt`() = scenario {
        tools = listOf(write())
        send = { listOf(writeCall) }
        database.sql("""CREATE TEMP TRIGGER fail_write BEFORE INSERT ON history_original
            WHEN instr(NEW.payload, '"dispatch"') > 0 BEGIN SELECT RAISE(ABORT, 'write fence'); END""")
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(0, writes)
        assertNull(saved.calls.values.single().dispatch)
        assertEquals(1, requests.size)
    }

    @Test fun `lost write receipt stays unknown across restart and explicit resume never retries it`() = scenario {
        tools = listOf(write().copy(execute = { writes++; throw IOException("reply lost") }))
        send = { if (it == 1) listOf(writeCall) else text("check outcome") }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        val call = saved.calls.values.single()
        assertTrue(call.unknown)
        assertNull(call.result)
        assertEquals(1, writes)
        tools = listOf(write())
        completed(turn(resume = true))
        assertTrue(reopen().calls.values.single().unknown)
        assertEquals(1, writes)
    }

    @Test fun `result acknowledged before derived index failure is never dispatched again`() = scenario {
        tools = listOf(write())
        send = { if (it == 1) listOf(writeCall) else text("done") }
        var failed = false
        after = { failed = true; false }
        completed(turn())
        assertTrue(failed)
        val saved = reopen()
        assertEquals(LocalResult.Outcome.SUCCESS, saved.calls.values.single().result!!.outcome)
        assertTrue(turn(resume = true) is TurnOutcome.Failed)
        assertEquals(1, writes)
        assertEquals(2, requests.size)
    }

    @Test fun `one durable result survives failing observers and releases the next personal input`() = scenario {
        val outcomes = mutableListOf<TurnOutcome>()
        val reports = mutableListOf<TurnOutcome>()
        val auxiliary = mutableListOf<String>()
        engine = TurnEngine { _, _, outcome -> reports += outcome; error("report") }
        callbacks = object : TurnCallbacks {
            override fun onAuxiliaryFailure(turnId: String, operation: String, error: Exception) { auxiliary += operation }
            override fun onOutcome(turnId: String, outcome: TurnOutcome, generatedReplyId: Uuid?) {
                outcomes += outcome
                error("diagnostic")
            }
            override suspend fun onGenerationSaved(turnId: String, finished: Conversation, senderName: String) {
                error("notification")
            }
        }
        onComplete = { error("postprocessing") }
        live.inbox.enqueue(text("next"))
        val primary = turn()
        completed(primary)
        assertEquals(listOf(primary), reports)
        assertEquals(reports, outcomes)
        assertEquals(setOf("notification", "report", "outcome", "follow_up"), auxiliary.toSet())
        assertEquals(4, auxiliary.size)
        assertFalse(live.inbox.state.value.paused)
        assertNull(live.generationFailure.value)
        val next = checkNotNull(live.startInbox({ message ->
            backgroundScope.launch(start = CoroutineStart.LAZY) {
                live.commitQueuedMessage(message)
                completed(turn())
            }
        }, { error("not a notice") }))
        next.join()
        assertEquals(2, requests.size)
        assertEquals("next", requests.last().last().toText())
        assertEquals(listOf(primary, primary), outcomes)
        assertEquals(outcomes, reports)
        assertEquals(listOf("investigate", "done", "next", "done"), database.reopen(chat.id).currentMessages.map { it.toText() })
    }

    @Test fun `failed terminal barrier cannot notify success or advance the next input`() = scenario {
        val outcomes = mutableListOf<TurnOutcome>()
        val reports = mutableListOf<TurnOutcome>()
        engine = TurnEngine { _, _, outcome -> reports += outcome }
        callbacks = object : TurnCallbacks {
            override fun onOutcome(turnId: String, outcome: TurnOutcome, generatedReplyId: Uuid?) { outcomes += outcome }
            override suspend fun onGenerationSaved(turnId: String, finished: Conversation, senderName: String) {
                throw AssertionError("unconfirmed generation")
            }
        }
        onComplete = { throw AssertionError("unconfirmed completion") }
        terminalWrite = { throw IOException("terminal") }
        live.inbox.enqueue(text("held"))
        val failed = turn() as TurnOutcome.Failed
        assertEquals("terminal", failed.error.message)
        assertFalse(failed.generationSaved)
        assertEquals(listOf(failed), reports)
        assertEquals(reports, outcomes)
        assertTrue(live.inbox.state.value.paused)
        assertNull(live.startInbox({ error("taken") }, { error("notice") }))
        assertEquals(text("held"), live.inbox.state.value.messages.single().parts)
        assertEquals(1, requests.size)
    }

    @Test fun responseWriteFailureRollsBack() = failedResponse(false)
    @Test fun persistentResponseWriteFailureRollsBack() = failedResponse(true)

    private fun failedResponse(persistent: Boolean) = scenario {
        tools = listOf(write())
        send = { listOf(writeCall) }
        var failures = 0
        fault = { value ->
            if (value.replyNode?.selectedCandidate?.originals?.any { it is ModelResponse } == true) {
                failures++
                if (!persistent) fault = {}
                throw IOException("cannot save response")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val memory = chat.answer
        assertEquals(1, failures)
        assertEquals(0, writes)
        assertEquals(1, requests.size)
        assertTrue(memory.originals.none { it is ModelResponse })
        val failure = memory.originals.filterIsInstance<AttemptFailure>().single()
        assertEquals(AttemptFailure.Progress.OUTPUT_RECEIVED, failure.progress)
        assertEquals(memory.originals.filterIsInstance<ModelAttempt>().single().id, failure.attemptId)
        assertEquals(AssistantStopReason.ERROR, memory.settlement!!.reason)
        assertEquals(memory, live.revisions.value.conversation.answer)
        assertEquals(memory, reopen())
    }

    @Test fun cancellationAfterSqlAckKeepsResponse() = scenario {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fault = { value ->
            if (value.replyNode?.selectedCandidate?.originals?.lastOrNull() is ModelResponse) {
                entered.complete(Unit)
                release.await()
            }
        }
        val worker = launch { turn() }
        entered.await()
        worker.cancel()
        release.complete(Unit)
        worker.join()
        val memory = chat.answer
        assertEquals(1, memory.originals.filterIsInstance<ModelResponse>().size)
        assertTrue(memory.originals.none { it is AttemptFailure })
        assertEquals(AssistantStopReason.CANCELLED, memory.settlement!!.reason)
        assertEquals(memory, reopen())
    }

    @Test fun fullOutageLeavesOnlyTheDurableAttemptForRecovery() = scenario {
        tools = listOf(write())
        send = { listOf(writeCall) }
        val rejected = mutableListOf<HistoryCandidate>()
        fault = { value ->
            val current = value.replyNode?.selectedCandidate
            if (current != null && (rejected.isNotEmpty() || current.originals.last() is ModelResponse)) {
                rejected += current
                throw IOException("disk offline")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val baseline = live.revisions.value.conversation.answer
        val durable = baseline.originals.last() as ModelAttempt
        assertEquals(baseline, database.repo.getConversationById(chat.id)!!.answer)
        assertEquals(0, writes)
        assertEquals(1, requests.size)
        assertTrue(rejected.first().originals.last() is ModelResponse)
        val failure = rejected[1].originals.last() as AttemptFailure
        assertEquals(durable.id, failure.attemptId)
        assertEquals(AttemptFailure.Progress.OUTPUT_RECEIVED, failure.progress)
        assertTrue(rejected.drop(1).all { candidate -> candidate.originals.none { it is ModelResponse } })
        val memory = chat.answer
        assertEquals(baseline.originals, memory.originals.dropLast(1))
        fault = {}
        val recovered = reopen()
        assertEquals(memory.originals.dropLast(1), recovered.originals.dropLast(1))
        assertEquals(AssistantStopReason.ERROR, recovered.settlement!!.reason)
        assertEquals(InputDelivery.UNKNOWN, recovered.delivery(recovered.originals.filterIsInstance<ModelStep>().single()))
        assertFalse(recovered.canResumeOriginal())
    }

    @Test fun failedBeginRestoresInboxBeforeRecordingFailure() = scenario {
        tools = listOf(write())
        send = {
            live.commitSupplement(target, text("keep") + log)!!
            listOf(writeCall)
        }
        beforeRequest = { input -> if (input.selected.isNotEmpty()) {
            fault = { value ->
                if (value.answer.originals.last() is ModelAttempt) {
                    fault = {}
                    throw IOException("input commit failed")
                }
            }
        } }
        assertTrue(turn() is TurnOutcome.Failed)
        val memory = chat.answer
        assertEquals(1, requests.size)
        assertTrue(memory.originals.none { it is HistoryInput })
        assertTrue(memory.originals.filterIsInstance<ModelStep>().last().supplements.isEmpty())
        assertEquals(text("keep") + log, memory.pending.single().input.parts)
        assertTrue(memory.pending.single().returned)
        assertEquals(AttemptFailure.Progress.NOT_SENT, memory.originals.filterIsInstance<AttemptFailure>().single().progress)
        assertEquals(memory, reopen())
    }

    @Test fun uncommittedLocalResultCannotCloseDispatch() = scenario {
        tools = listOf(write())
        send = { if (it == 1) listOf(writeCall) else text("inspect") }
        fault = { value ->
            if (value.replyNode?.selectedCandidate?.originals?.lastOrNull() is LocalResult) {
                fault = {}
                throw IOException("lost result")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        assertTrue(chat.answer.calls.values.single().unknown)
        assertEquals(chat.answer, reopen())
        completed(turn(resume = true))
        assertTrue(reopen().calls.values.single().unknown)
        assertEquals(1, writes)
    }

    @Test fun stepWaitsForFailedInboxEditBeforeSelectingInputs() = scenario {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val selected = mutableListOf<String>()
        tools = listOf(write())
        send = { if (it == 1) {
            live.commitSupplement(target, text("original"))!!
            listOf(writeCall)
        } else text("done") }
        beforeRequest = { input -> selected += input.selected.map { (it.input.parts.single() as UIMessagePart.Text).text } }
        durable = {
            if (chat.answer.originals.last() is LocalResult) {
                val original = chat.answer.pending.single()
                fault = {
                    fault = {}
                    entered.complete(Unit)
                    release.await()
                    throw IOException("edit not saved")
                }
                launch {
                    val result = runCatching { live.commitSupplement(target, text("unconfirmed"), original) }
                    assertTrue(result.exceptionOrNull() is IOException)
                }
                entered.await()
            }
        }
        val worker = async { turn() }
        entered.await()
        runCurrent()
        assertTrue(selected.isEmpty())
        release.complete(Unit)
        completed(worker.await())
        assertEquals(listOf("original"), selected)
        assertEquals("original", requests.last().last().toText())
        assertEquals(text("original"), reopen().originals.filterIsInstance<HistoryInput>().single().parts)
    }

    @Test fun failedInboxChangesNeverReachNextRequest() = scenario {
        tools = listOf(write(true))
        send = { if (it == 1) listOf(writeCall) else text("done") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val kept = live.commitSupplement(target, text("keep") + log)!!
        val saved = chat.answer
        fault = {
            live.update { current -> current.copy(title = "concurrent edit") }
            throw IOException("disk full")
        }
        for ((parts, previous) in listOf(text("extra") to null, text("changed") to kept, null to kept)) {
            assertTrue(runCatching { live.commitSupplement(target, parts, previous) }.exceptionOrNull() is IOException)
            assertEquals("concurrent edit", chat.title)
            assertEquals(saved, chat.answer)
            assertEquals(saved, database.repo.getConversationById(chat.id)!!.answer)
        }
        fault = {}
        live.flush()
        assertEquals(saved, reopen())
        assertTrue(database.repo.hasFileReference(log.url))
        val card = chat.pendingToolCalls.single()
        assertTrue(engine.resolveToolApproval(live, card.approvalId, approve) { completed(turn(claim = it)) })
        assertEquals(kept.input.parts, requests.last().last().parts)
        assertEquals(listOf(kept.input), reopen().originals.filterIsInstance<HistoryInput>())
    }

    @Test fun `diagnostic provenance restricts the exact answer through approval reopen and early regeneration`() = scenario("same") {
        assertTrue(chat.turnAccess().canDirect)
        tools = listOf(write(approval = true))
        send = { if (it == 1) listOf(writeCall) else text("done") }
        // Regenerating a personal question on behalf of a diagnostic must not rewrite its author.
        assertTrue(turn(diagnostic = true) is TurnOutcome.AwaitingApproval)
        reopen()
        assertFalse(chat.turnAccess(claim = live.claimReply()).canDirect)
        assertEquals(InputOrigin.User, chat.turnAccess().origin)
        assertTrue(engine.resolveToolApproval(live, chat.pendingToolCalls.single().approvalId, approve) {
            completed(turn(claim = it))
        })
        reopen()
        assertFalse(chat.turnAccess().canDirect)
        val sent = QueuedMessage(parts = text("same"), diagnostic = DiagnosticDispatch("receipt"))
        live.commitQueuedMessage(sent)
        assertFalse(chat.turnAccess().canDirect)
        assertFalse(ContextHistory(chat).byId.getValue(sent.id).personalInput)
        completed(turn())
        reopen()
        val delegatedReply = chat.replyNode!!.id
        submit("same")
        assertTrue(chat.turnAccess().canDirect)
        assertFalse(chat.turnAccess(regenerate = delegatedReply).canDirect)
        assertFalse(chat.turnAccess(diagnostic = DiagnosticDispatch("other")).canDirect)
        assertTrue(runCatching { PendingSupplement(sent.asHistoryInput(), Uuid.random()) }.isFailure)
    }

    @Test fun `a failed single approval cannot ride a metadata flush or supplement after reopen`() = scenario {
        tools = listOf(write(true))
        send = { if (it == 1) listOf(writeCall) else text("done") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val card = chat.pendingToolCalls.single().approvalId
        val kept = checkNotNull(live.commitSupplement(target, text("original") + log))
        val before = chat.answer
        fault = {
            live.update { it.copy(title = "edited during SQL") }
            throw IOException("denied")
        }
        for (state in listOf(approve, ToolApprovalState.Denied())) {
            val error = runCatching { engine.resolveToolApproval(live, card, state) { error("unconfirmed") } }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(before, chat.answer)
            assertEquals(before, database.repo.getConversationById(chat.id)!!.answer)
        }
        fault = {}
        live.flush()
        val persisted = database.repo.getConversationById(chat.id)!!
        assertEquals("edited during SQL", persisted.title)
        assertEquals(before, persisted.answer)
        val edited = checkNotNull(live.commitSupplement(target, text("updated") + log, kept))
        val waiting = reopen()
        assertEquals(before.originals, waiting.originals)
        assertEquals(listOf(edited), waiting.pending)
        assertEquals(card, chat.pendingToolCalls.single().approvalId)
        assertEquals(0, writes)
        assertEquals(1, requests.size)
        assertTrue(engine.resolveToolApproval(live, card, approve) { completed(turn(claim = it)) })
        assertEquals(1, writes)
        assertEquals(2, requests.size)
        assertEquals(edited.input.parts, requests.last().last().parts)
    }

    @Test fun `an answer behind a failing writer cannot be adopted by the queued decision`() = scenario {
        tools = listOf(buildAskUserTool(), write(true))
        send = { if (it == 1) listOf(ask, writeCall) else text("ok") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val (question, write) = chat.pendingToolCalls
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fault = {
            fault = {}
            started.complete(Unit)
            release.await()
            throw IOException("answer refused")
        }
        val first = async { runCatching {
            engine.resolveToolApproval(live, question.approvalId, answered) { error("question was not saved") }
        } }
        started.await()
        val second = async { engine.resolveToolApproval(live, write.approvalId, approve) { error("still pending") } }
        val ordinary = async { live.flush() }
        runCurrent()
        assertFalse(second.isCompleted)
        assertFalse(ordinary.isCompleted)
        release.complete(Unit)
        assertTrue(first.await().exceptionOrNull() is IOException)
        assertTrue(second.await())
        ordinary.await()
        val waiting = reopen()
        assertNull(waiting.calls.values.first().decision)
        assertEquals(approve, waiting.calls.values.last().approval)
        assertEquals(0, writes)
        assertEquals(1, requests.size)
        assertTrue(engine.resolveToolApproval(live, question.approvalId, ToolApprovalState.Answered("Linux")) {
            completed(turn(claim = it))
        })
        assertEquals(text("Linux"), reopen().calls.values.first().result!!.output)
        assertEquals(1, writes)
        assertEquals(2, requests.size)
    }

    @Test fun `approval rollback follows the old candidate without moving branch selection`() = scenario {
        completed(turn())
        val first = chat.answer
        val node = chat.replyNode!!.id
        tools = listOf(write(true))
        send = { listOf(writeCall) }
        assertTrue(turn(regenerate = node) is TurnOutcome.AwaitingApproval)
        val card = chat.pendingToolCalls.single().approvalId
        val before = chat.answer
        fault = {
            live.update { it.selectBranch(node, 0) }
            throw IOException("branch moved")
        }
        val failure = runCatching { engine.resolveToolApproval(live, card, approve) { error("detached") } }
        assertTrue(failure.exceptionOrNull() is IOException)
        fault = {}
        live.flush()
        assertEquals(first, reopen())
        live.update { it.selectBranch(node, 1) }
        assertEquals(before, chat.answer)
        assertEquals(card, chat.pendingToolCalls.single().approvalId)
        assertEquals(0, writes)
        assertEquals(2, requests.size)
    }

    @Test fun `cancelling during acknowledged SQL never revokes a decision or dispatches on cancellation`() = scenario {
        tools = listOf(write(true))
        send = { listOf(writeCall) }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val card = chat.pendingToolCalls.single().approvalId
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fault = { entered.complete(Unit); release.await() }
        val worker = launch { engine.resolveToolApproval(live, card, approve) { error("stopped") } }
        entered.await()
        worker.cancel()
        release.complete(Unit)
        worker.join()
        assertTrue(worker.isCancelled)
        fault = {}
        assertEquals(approve, chat.answer.calls.values.single().approval)
        assertEquals(approve, reopen().calls.values.single().approval)
        assertFalse(engine.resolveToolApproval(live, card, approve) { error("duplicate") })
        assertEquals(0, writes)
        assertEquals(1, requests.size)
    }

    @Test fun `approval waits for all siblings and transfers supplements only to the exact successor`() = scenario {
        tools = listOf(buildAskUserTool(), write(approval = true))
        send = { if (it == 1) listOf(ask, writeCall) else text("ok") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val waiting = target
        val (question, write) = chat.pendingToolCalls
        live.commitSupplement(waiting, text("after batch") + log)!!
        val displayed = ContextHistory(chat).displayCard(chat.replyNode!!.currentMessage)
        assertEquals(setOf(question.approvalId, write.approvalId), displayed.getTools().filter { it.isPending }.map { it.approvalId }.toSet())
        assertTrue(engine.resolveToolApproval(live, question.approvalId, answered) { error("too early") })
        val restored = reopen()
        assertEquals(write.approvalId, chat.pendingToolCalls.single().approvalId)
        assertEquals(answered, restored.calls.values.first().approval)
        assertEquals(ask.input, restored.calls.values.first().declaration.arguments)
        assertTrue(restored.calls.values.all { it.result == null })
        assertFalse(engine.resolveToolApproval(live, question.approvalId, answered) { error("late") })
        assertTrue(engine.resolveToolApproval(live, write.approvalId, approve) { claim -> completed(turn(claim = claim)) })
        val final = reopen()
        assertEquals(1, writes)
        assertEquals(2, requests.size)
        assertEquals("after batch", requests.last().last().toText())
        assertEquals(text("Android"), final.calls.values.first().result!!.output)
        assertEquals(2, final.originals.filterIsInstance<ExecutionStart>().size)
        assertTrue(final.pending.isEmpty())
        assertNull(live.commitSupplement(waiting, text("late")))
    }

    @Test fun `handover preserves an answer but closes its sibling and cannot rebind A after B`() = scenario {
        tools = listOf(buildAskUserTool(), write(approval = true))
        send = { when (it) {
            1 -> listOf(ask, writeCall)
            2 -> listOf(writeCall)
            else -> text("handover")
        } }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val old = target
        live.commitSupplement(old, text("for A"))!!
        val (question, write) = chat.pendingToolCalls
        assertTrue(engine.resolveToolApproval(live, question.approvalId, answered) { error("sibling still pending") })
        val initial = reopen()
        val branch = chat.fork(initial.id, emptySet()) { it }!!
        assertFalse(branch.isAwaitingToolApproval)
        assertNull(branch.withToolApproval(write.approvalId, approve))
        assertEquals(ReplyContinuation.HANDOVER, chat.continuation(b.executionSource(model)))
        assertTrue(turn(b, resume = true) is TurnOutcome.AwaitingApproval)
        val middle = reopen()
        val second = chat.pendingToolCalls.single()
        assertNotEquals(write.approvalId, second.approvalId)
        assertNull(live.commitSupplement(old, text("late")))
        assertFalse(engine.resolveToolApproval(live, write.approvalId, approve) { error("late") })
        assertEquals(answered, middle.calls.values.first().approval)
        assertEquals(text("for A"), middle.returnedInputs.single().parts)
        assertTrue(middle.calls.values.take(2).all { it.retired && it.result == null })
        completed(turn(a, resume = true))
        val final = reopen()
        assertEquals(initial.id, final.id)
        assertTrue(final.calls.values.all { it.retired })
        assertEquals(0, writes)
        assertFalse(requests.drop(1).flatten().any { it.toText() == "for A" })
    }

    @Test fun coordinatorChecksApprovalDestinationUnderLock() = scenario {
        val other = model.copy(id = Uuid.random(), modelId = "other")
        val assistant = Assistant(id = chat.assistantId, chatModelId = model.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id,
            providers = listOf(a.copy(models = listOf(model)), b.copy(models = listOf(other))))
        live.update { it.bindConfig(settings) }
        tools = listOf(write(true))
        send = { listOf(writeCall) }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val waiting = target
        suspend fun receive(value: String?, previous: PendingSupplement? = null) = ConversationTurnCoordinator.supplement(
            sessions, { check(Thread.holdsLock(live)); SettingsCatalog(settings) }, ConversationAction.Supplement(waiting, value?.let(::text), previous),
        )
        val kept = checkNotNull(receive("for A"))
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fault = { writing.complete(Unit); release.await() }
        live.update { it.copy(title = "flush") }
        val saving = async { live.flush() }
        writing.await()
        val add = async { receive("stale") }
        runCurrent()
        live.update { it.copy(config = it.config!!.copy(chatModelId = other.id)) }
        release.complete(Unit)
        saving.await()
        assertNull(add.await())
        assertNull(receive("extra"))
        assertNull(receive("changed", kept))
        assertEquals(listOf(kept), chat.answer.pending)
        assertEquals(kept, receive(null, kept))
        assertTrue(reopen().pending.isEmpty())
        assertTrue(chat.isAwaitingToolApproval)
        assertEquals(1, requests.size)
    }

    @Test fun continuationDistinguishesExclusionFromLostOwnership() = scenario {
        tools = listOf(write(true))
        send = { listOf(writeCall) }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val answer = reopen()
        val source = a.executionSource(model)
        assertEquals(ReplyContinuation.APPROVAL, chat.continuation(source))
        for (id in listOf(answer.id, answer.questionId!!)) {
            val excluded = chat.copy(contextState = chat.contextState.copy(excludedMessages = setOf(id)))
            assertEquals(ReplyContinuation.EXCLUDED, excluded.continuation(source))
        }
        val fork = chat.fork(answer.id, emptySet()) { it }!!
        assertEquals(ReplyContinuation.NONE, fork.continuation(source))
        val changed = chat.addCandidate(chat.messageNodes.first().id, HistoryCandidate.input(HistoryInput(InputOrigin.User, text("changed"))))
        assertEquals(ReplyContinuation.NONE, changed.continuation(source))
    }

    @Test fun pauseResumesEarlyCandidateAfterReopen() = scenario {
        completed(turn())
        val node = chat.replyNode!!.id
        submit("suffix")
        completed(turn())
        val tail = chat.answer
        tools = listOf(write())
        pause = true
        send = {
            live.commitSupplement(target, text("after pause"))!!
            listOf(writeCall)
        }
        assertEquals(TurnOutcome.Paused, turn(regenerate = node))
        val id = chat.answer.id
        val paused = reopen()
        assertEquals(id, chat.contextState.regeneratingReplyId)
        assertEquals(id, paused.id)
        assertTrue(paused.canResumeOriginal())
        assertEquals(ReplyContinuation.CONTINUE, chat.continuation(a.executionSource(model)))
        send = { text("resumed") }
        completed(turn(resume = true))
        assertEquals(tail, reopen())
        assertNull(chat.contextState.regeneratingReplyId)
        assertEquals("after pause", requests.last().last().toText())
        assertFalse(requests.last().any { it.toText() == "suffix" })
        assertEquals(1, writes)
        assertEquals(4, requests.size)
    }

    @Test fun forkDoesNotCopyUnsentSupplementOrItsAttachment() = scenario {
        tools = listOf(write())
        send = {
            live.commitSupplement(target, text("for source") + log)!!
            listOf(writeCall)
        }
        beforeRequest = { if (it.selected.isNotEmpty()) validate = { error("revoked") } }
        assertTrue(turn() is TurnOutcome.Failed)
        val source = reopen()
        assertTrue(source.pending.isEmpty())
        assertEquals(text("for source") + log, source.returnedInputs.single().parts)
        val branch = chat.fork(source.id, emptySet()) { error("must not copy unsent file") }!!
        assertTrue(branch.answer.returnedInputs.isEmpty())
        assertTrue(branch.answer.originals.filterIsInstance<ModelStep>().last().supplements.isEmpty())
        assertEquals(source.calls, branch.answer.calls)
        assertEquals(source, reopen())
    }

    @Test fun `regenerate early node approve after reopen without consuming later messages or old inputs`() = scenario {
        tools = listOf(write(approval = true))
        send = { when (it) {
            1 -> { live.commitSupplement(target, text("old only")); text("original") }
            2 -> text("later")
            3 -> listOf(writeCall)
            else -> text("replacement")
        } }
        completed(turn())
        val old = chat.answer
        val node = chat.replyNode!!.id
        submit("suffix")
        completed(turn())
        val tail = chat.answer
        assertTrue(turn(regenerate = node) is TurnOutcome.AwaitingApproval)
        val proposal = reopen()
        val card = chat.pendingToolCalls.single()
        live.commitSupplement(target, text("early only"))!!
        assertTrue(engine.resolveToolApproval(live, card.approvalId, approve) { completed(turn(claim = it)) })
        assertEquals(tail, reopen())
        val candidates = chat.messageNodes[1].candidates!!
        assertEquals(old, candidates.first())
        assertEquals(proposal.id, candidates.last().id)
        assertEquals(1, writes)
        assertEquals("early only", requests.last().last().toText())
        assertFalse(requests.drop(2).flatten().any { it.toText() in listOf("old only", "later", "suffix") })
        assertFalse(engine.resolveToolApproval(live, card.approvalId, approve) { error("late approval") })
    }

    @Test fun `revoked capability is rejected instead of consuming an old approval`() = scenario {
        tools = listOf(write(true).copy(executionScope = "original"))
        send = { if (it == 1) listOf(writeCall) else text("denied") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val card = chat.pendingToolCalls.single()
        tools = listOf(write(true).copy(executionScope = "different"))
        engine.resolveToolApproval(live, card.approvalId, approve) { completed(turn(claim = it)) }
        val call = reopen().calls.values.single()
        assertEquals(approve, call.approval)
        assertEquals(LocalResult.Outcome.DENIED, call.result!!.outcome)
        assertNull(call.dispatch)
        assertEquals(0, writes)
    }

    @Test fun `limit leaves unsent supplements retrievable without starting a new model step`() = scenario {
        tools = listOf(write())
        limit = 1
        send = { live.commitSupplement(target, text("missed") + log)!!; listOf(writeCall) }
        assertEquals(TurnOutcome.StepLimitReached, turn())
        assertEquals(text("missed") + log, reopen().returnedInputs.single().parts)
        assertEquals(1, requests.size)
        assertTrue(database.repo.hasFileReference(log.url))
    }

    @Test fun `revoked target and failed context flush do not publish a pin in memory or on reopen`() = scenario {
        completed(turn())
        val history = ContextHistory(chat)
        val before = chat.contextState
        val item = checkNotNull(history.statusFor(history.branch.first().id))
        val pin = history.applyCommand(ContextCommand(item.messageId, item.version, ContextAction.PIN_BODY), null)
        assertTrue(pin.state.pins.isNotEmpty())
        var writes = 0
        fault = { writes++; throw IOException("context flush") }
        val rejected = runCatching {
            live.commitContext(history, pin.state, requireIdle = true) { error("revoked") }
        }
        assertEquals("revoked", rejected.exceptionOrNull()?.message)
        assertEquals(0, writes)
        assertEquals(before, chat.contextState)
        val failed = runCatching { live.commitContext(history, pin.state, requireIdle = true) }
        assertTrue(failed.isFailure)
        assertTrue(writes > 0)
        assertEquals(before, chat.contextState)
        fault = {}
        reopen()
        assertEquals(before, chat.contextState)
    }

    @Test fun `supplement stays with A while ordinary queue binds B only on dequeue`() = scenario {
        val second = model.copy(id = Uuid.random(), modelId = "second")
        val settings = bindSettings().copy(providers = listOf(a.copy(models = listOf(model)), b.copy(models = listOf(second))))
        live.update { it.bindConfig(settings) }
        tools = listOf(write())
        val routes = mutableListOf<Uuid>()
        lateinit var first: SupplementTarget
        suspend fun supplement(value: String) = ConversationTurnCoordinator.supplement(
            sessions, { SettingsCatalog(settings) }, ConversationAction.Supplement(first, text(value)),
        )
        send = { n -> when (n) {
            1 -> {
                first = target
                live.inbox.enqueue(text("ordinary for next"))
                live.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(second.id)) }
                assertNotNull(supplement("only for A"))
                listOf(writeCall)
            }
            2 -> text("A complete")
            3 -> {
                assertNull(supplement("late from old page"))
                text("B complete")
            }
            else -> error("Unexpected dispatch")
        } }
        preparedTurn(settings) { step, _, _ -> routes += step.params.model.id }
        assertEquals(listOf(model.id, model.id), routes)
        assertEquals(1, requests[1].count { it.toText() == "only for A" })
        assertTrue(requests.flatten().none { it.toText() == "ordinary for next" })
        live.commitQueuedMessage((live.inbox.takeNext() as InboxTurn.Message).message)
        preparedTurn(settings) { step, _, _ -> routes += step.params.model.id }
        assertEquals(listOf(model.id, model.id, second.id), routes)
        assertEquals(1, requests[2].count { it.toText() == "ordinary for next" })
        assertNull(live.inbox.takeNext())
        assertTrue(reopen().pending.isEmpty())
    }

    @Test fun `last response returns inputs no extra request and queued messages remain independent`() = scenario {
        send = {
            val first = live.commitSupplement(target, text("pending"))!!
            live.commitSupplement(target, text("edit") + log, first)!!
            assertNull(live.commitSupplement(target, null, first))
            live.inbox.enqueue(text("ordinary"))
            val facts = ContextHistory(chat).facts
            assertEquals(setOf(facts.question), facts.inputs)
            assertEquals(facts.question, facts.personal)
            text("done")
        }
        completed(turn())
        assertEquals(text("ordinary"), live.inbox.state.value.messages.single().parts)
        val saved = reopen()
        assertEquals(text("edit") + log, saved.returnedInputs.single().parts)
        assertTrue(saved.originals.filterIsInstance<HistoryInput>().isEmpty())
        assertEquals(1, requests.size)
    }

    @Test fun `withdrawal while preparing defeats a frozen snapshot`() = unsent("withdraw")
    @Test fun `recall during preparation defeats a frozen snapshot and retains the original`() = unsent("recall")
    @Test fun `edit while preparing cannot dispatch the previous revision`() = unsent("edit")
    @Test fun `local input failure never dispatches and returns attachment`() = unsent("blocked")
    @Test fun `stop during input preparation leaves original user material retrievable`() = unsent("stop")
    @Test fun `revocation after durable input commit returns it without applying it to a later turn`() = unsent("revoked")
    @Test fun `input persistence fault cannot be mistaken for network retry`() = unsent("disk")

    private fun unsent(mode: String) = scenario {
        retry = RetryPolicy.NETWORK
        tools = listOf(write())
        send = {
            live.commitSupplement(target, text("withheld") + log)!!
            listOf(writeCall)
        }
        val preparing = CompletableDeferred<Unit>()
        beforeRequest = { input ->
            if (input.selected.isNotEmpty()) {
                assertFalse(input.history.toString().contains("withheld"))
                assertTrue(database.repo.hasFileReference(log.url))
                val previous = input.selected.single()
                when (mode) {
                    "withdraw" -> live.commitSupplement(target, null, previous)!!
                    "recall" -> live.commitSupplement(ConversationAction.Supplement(target, null, previous, recall = true))!!
                    "edit" -> live.commitSupplement(target, text("changed"), previous)!!
                    "stop" -> { preparing.complete(Unit); awaitCancellation() }
                    "blocked" -> error("blocked locally")
                    "revoked" -> validate = { error("authorization changed") }
                    "disk" -> fault = { value ->
                        if (value.answer.originals.last() is ModelAttempt) {
                            fault = {}
                            throw IOException("disk")
                        }
                    }
                }
            }
        }
        if (mode == "stop") {
            val worker = launch { turn() }
            preparing.await()
            worker.cancelAndJoin()
        } else assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(1, requests.size)
        assertEquals(AttemptFailure.Progress.NOT_SENT, saved.originals.filterIsInstance<AttemptFailure>().single().progress)
        val returned = saved.returnedInputs
        when (mode) {
            "withdraw" -> assertTrue(returned.isEmpty())
            "edit" -> assertEquals(text("changed"), returned.single().parts)
            else -> {
                assertEquals(text("withheld") + log, returned.single().parts)
                assertTrue(log.url in chat.attachmentUrls())
            }
        }
        beforeRequest = {}
        validate = {}
        send = { text("fresh") }
        completed(turn(resume = true))
        assertFalse(requests.last().toString().contains("withheld"))
        assertEquals(1, writes)
    }

    @Test fun `timeout after dispatch stays uncertain and is not forwarded on resume`() = scenario {
        tools = listOf(write())
        send = {
            if (it == 1) {
                live.commitSupplement(target, text("uncertain") + log)!!
                listOf(writeCall)
            } else throw java.net.SocketTimeoutException("no receipt")
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(InputDelivery.UNKNOWN, saved.delivery(saved.originals.filterIsInstance<ModelStep>().last()))
        assertTrue(saved.returnedInputs.isEmpty())
        assertEquals(2, requests.size)
        send = { text("check") }
        completed(turn(b, resume = true))
        assertFalse(requests.last().toString().contains("uncertain"))
        assertEquals(1, writes)
    }

    private fun bindSettings(target: Model = model): Settings {
        val assistant = Assistant(id = chat.assistantId, chatModelId = target.id)
        return Settings(assistants = listOf(assistant), assistantId = assistant.id,
            providers = listOf(a.copy(models = listOf(target))))
    }

    private suspend fun preparedTurn(
        settings: Settings,
        prompt: String = "system",
        notes: Boolean = false,
        regenerate: Uuid? = null,
        journal: ContextJournal? = null,
        resume: Boolean = false,
        summarize: suspend (ChatTurnContext, List<UIMessage>, String, me.rerere.rikkahub.data.ai.context.ContextTrace) -> String =
            { _, _, _, _ -> error("unexpected summary") },
        observe: (StepRequest, RequestBudget, ContextHistory) -> Unit = { _, _, _ -> },
    ): List<RequestBudget> {
        val budgets = mutableListOf<RequestBudget>()
        completed(engine.runTurn(live, Uuid.random().toString(), regenerate,
            breakpoint = if (resume) chat.replyNode!!.currentMessage else null) { source ->
            val local = LocalTurnScope(settings.localResources(source), source)
            val compiler = PromptCompiler(prompt, null, null, TurnAttachments(local.binding.target.capabilities,
                render = { _, _, _, _ -> error("unexpected render") }, ocr = { error("unexpected OCR") },
                read = { _, input -> input.readText() }, mediaRevision = AppRequestMeter.files::mediaRevision))
            val executors = if (!notes) tools else {
                fun current() = ContextHistory(chat, local.binding.access) to live.replyMessageId.value
                val note = local.toolBinding(SESSION_STATE)
                val compact = local.toolBinding(REQUEST_COMPACTION, local.compaction.execution)
                val history = if (journal == null) emptyList() else listOf(createConversationHistoryTool(
                    ConversationHistoryReader(database.archives, chat.id) { current().first.modelBranch },
                    onRead = { local.research?.read(it) },
                ))
                tools + history + local.sessionState.definition(note, current = ::current).boundTo(note) { true } +
                    local.compaction.definition(compact, ::current).boundTo(compact) { true }
            }
            val context = ChatTurnContext(RetryPolicy.NONE, source, compiler, local,
                { local.requestCurrent(settings.localResources(chat, local.choices), chat) }, executors, meter = AppRequestMeter)
            val maintenance = SessionContext(live.contextPort(), context, summarize, "summary",
                journal = journal?.let { it::open }, onPrepared = { step, budget, history -> budgets += budget; observe(step, budget, history) })
            val hooks = ChatStepHooks(GeneratedMediaSaver { error("unexpected media") }, live.inbox::takeNotices,
                prepareOriginal = { input, rejected ->
                    val project = compiler.preparation(context.providerSetting, context.chatParams(executors), null, context.meter)
                    maintenance.prepare(input.history, rejected) { projection -> project(projection.forStep(input)) }
                }) { _, _ -> error("unexpected aggregate") }
            PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { messages ->
                AgentRequest(transport ?: provider, context.providerSetting, messages, executors, stream = transport != null,
                    checkBinding = { maintenance.validateBudget() }) to hooks
            }, resumeTarget = context.resumeTarget(executors), onDurableStep = maintenance::onDurableStep)
        })
        return budgets
    }

    @Test fun `manual cleanup keeps the delivered supplement through interruption handover and regeneration`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
            policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 0))) }
        tools = listOf(Tool("read", "read", isReadOnly = true) {
            reads++
            text("payload-$reads-" + "x".repeat(2400))
        })
        send = { n -> when (n) {
            1 -> {
                live.commitSupplement(target, text("U2: Android only"))!!
                listOf(writeCall.copy(toolName = "read"))
            }
            2 -> {
                live.commitSupplement(target, text("unsent instruction"))!!
                listOf(writeCall.copy(toolName = "read"))
            }
            else -> text("response-$n")
        } }
        durable = {
            if (reads == 2 && chat.answer.calls.values.all { it.result != null }) throw CancellationException("after result")
        }
        assertTrue(runCatching { turn() }.exceptionOrNull() is CancellationException)
        val saved = reopen()
        assertEquals(2, requests.size)
        assertEquals(1, requests.last().count { it.toText() == "U2: Android only" })
        assertEquals(listOf(text("unsent instruction")), saved.returnedInputs.map { it.parts })
        val other = settings.copy(providers = listOf(b.copy(models = listOf(model))))
        val inputs = other.compressionInputs(chat)
        val options = MaintenanceOptions(MaintenanceIntent.CLEAN_TOOLS, moveCompleted = true)
        val (plan, preview) = chat.manualPlan(inputs.resources.target, options, MaintenanceOrigin.USER, access = inputs.resources.access, meter = AppRequestMeter)
        preview.requireApproval(options, preview.version, false)
        assertTrue(plan.targets.isNotEmpty())
        val next = ContextManager(null) { _, _ -> error("no model") }.applyManual(plan, System.nanoTime())
        live.commitContext(plan.window.history, next.state, requireIdle = true)
        assertEquals(saved, reopen())
        assertTrue(ContextHistory(chat).modelBranch.none { "unsent instruction" in it.toText() })
        preparedTurn(other, resume = true)
        val outbound = requests.last().joinToString { it.parts.toString() }
        assertTrue(outbound.indexOf("investigate") in 0 until outbound.indexOf("U2: Android only"))
        assertFalse("payload-1-" in outbound || "unsent instruction" in outbound)
        assertEquals(3, requests.size)
        assertEquals(2, reads)
        val node = chat.replyNode!!
        preparedTurn(other, regenerate = node.id)
        assertFalse(requests.last().any { "U2: Android only" in it.toText() })
        live.update { it.selectBranch(node.id, 0) }
        live.flush()
        assertEquals(saved.id, reopen().id)
        assertTrue(ContextHistory(chat).modelBranch.any { it.toText() == "U2: Android only" })
    }

    @Test fun `confirmed answer summary trims earlier responses atomically and respects standalone choices`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
            policy = ConversationContextPolicy(enabled = false))) }
        tools = listOf(Tool("read", "read", isReadOnly = true) { text("evidence-${++reads}-" + "x".repeat(2500)) })
        send = { n -> if (n <= 2) listOf(writeCall.copy(toolName = "read")) else text("original conclusion") }
        preparedTurn(settings)
        val card = reopen().id
        fun command(h: ContextHistory, action: ContextAction, slot: Int = -1) =
            ContextCommand(card, h.statusFor(card)!!.version, action, slot)
        val first = ContextHistory(chat)
        val slot = first.statusFor(card)!!.tools.first().index
        val scoped = first.applyCommand(command(first, ContextAction.TRIM, slot), a, TextGenerationParams(model), AppRequestMeter)
        live.commitContext(first, scoped.state, requireIdle = true)
        reopen()
        val h = ContextHistory(chat)
        val preview = command(h, ContextAction.PREVIEW)
        val (source, prompt) = h.summarySource(preview)
        assertEquals(1, source.size)
        assertTrue("original conclusion" in source.single().toText())
        val turn = settings.compressionInputs(chat).compressionContext(chat, meter = AppRequestMeter) {
            settings.liveTurn(chat, checkNotNull(chat.config), compression = true)
        }
        stream = {
            emit(StreamChunk.TextStart("summary"))
            emit(StreamChunk.TextDelta("summary", "short note"))
            emit(StreamChunk.Finish("stop", "summary"))
        }
        val summary = turn.dispatchCompression(source, prompt) { provider }.message.toText()
        stream = null
        assertEquals("short note", summary)
        assertEquals(4, requests.size)
        assertTrue(chat.contextState.summaries.isEmpty())
        assertEquals(1, chat.contextState.trimmed.size)
        val confirm = preview.copy(action = ContextAction.SUMMARY, text = summary, trimTools = true)
        val pinned = h.applyCommand(command(h, ContextAction.PIN_BODY), null)
        assertTrue(runCatching { pinned.applyCommand(confirm, null) }.isFailure)
        val combined = h.applyCommand(confirm, a, TextGenerationParams(model), AppRequestMeter)
        var saves = 0
        fault = { saves++ }
        live.commitContext(h, combined.state, requireIdle = true)
        assertEquals(1, saves)
        fault = {}
        reopen()
        assertEquals(2, chat.contextState.trimmed.size)
        assertEquals(1, chat.contextState.trimmed.count { it.owner == chat.contextState.summaries.single().id })
        submit("follow up")
        preparedTurn(settings)
        val outbound = requests.last().joinToString { it.parts.toString() }
        assertTrue("short note" in outbound && "original conclusion" !in outbound && "evidence-" !in outbound)
        val now = ContextHistory(chat)
        val restored = now.applyCommand(command(now, ContextAction.RESTORE), null)
        live.commitContext(now, restored.state, requireIdle = true)
        reopen()
        assertEquals(scoped.state.trimmed, chat.contextState.trimmed)
        assertTrue(chat.contextState.summaries.isEmpty())
    }

    @Test fun `local only floor is explained on the adopted route without a journal or maintenance write`() = scenario {
        val settings = bindSettings()
        val policy = ConversationContextPolicy(triggerTokens = 1, allowHandoff = false)
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(policy = policy)) }
        preparedTurn(settings)
        val target = checkNotNull(settings.localResources(chat).target)
        suspend fun preview() = chat.manualPlan(target, MaintenanceOptions(MaintenanceIntent.CLEAN_TOOLS),
            MaintenanceOrigin.USER, samples = live.mainInputs, meter = AppRequestMeter).second
        assertEquals("protected_floor", preview().lastDeferred)
        assertTrue(chat.contextState.records.isEmpty())
        live.update { it.copy(contextState = it.contextState.copy(policy = policy.copy(triggerTokens = 150_000))) }
        assertEquals(null, preview().lastDeferred)
        assertEquals(1, requests.size)
    }

    @Test fun `manual previews and commits have distinct research scopes without inventing a main step`() = scenario {
        val root = Files.createTempDirectory("manual-research").toFile()
        try {
            val journal = ContextJournal(backgroundScope, kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)) { root }
            journal.setEnabled(true)
            val settings = bindSettings()
            live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
                policy = ConversationContextPolicy(enabled = false, triggerTokens = 150_000, keepRecentAgentSteps = 0))) }
            tools = listOf(Tool("read", "read", isReadOnly = true) { text("private evidence".repeat(300)) })
            send = { n -> if (n == 1) listOf(writeCall.copy(toolName = "read")) else text("done") }
            preparedTurn(settings, journal = journal)
            val target = settings.localResources(chat).target
            val options = MaintenanceOptions(MaintenanceIntent.CLEAN_TOOLS, moveCompleted = true)
            val original = chat.contextState
            val (_, preview) = chat.manualPlan(target, options, MaintenanceOrigin.DEBUG, journal = journal, samples = live.mainInputs, meter = AppRequestMeter)
            assertTrue(preview.readBack && preview.canApply)
            assertEquals(2, preview.feedback!!.samples)
            assertEquals(original, chat.contextState)
            val (plan, approved) = chat.manualPlan(target, options, MaintenanceOrigin.USER, journal = journal, execute = true, meter = AppRequestMeter)
            approved.requireApproval(options, preview.version, false)
            live.applyLocalMaintenance(plan, System.nanoTime(), me.rerere.rikkahub.data.ai.AppRequestMeter) {}
            testScheduler.runCurrent()
            assertEquals(2, requests.size)
            val rows = root.listFiles()!!.flatMap { it.readLines() }.map {
                assertFalse("private evidence" in it || "never-persist-this" in it)
                kotlinx.serialization.json.Json.decodeFromString<ResearchRow>(it)
            }
            val groups = rows.groupBy { it.link.preparationId }.values.map { group -> group.map { it.event } }
            assertTrue(groups.any { group -> group.any { it is ResearchEvent.Prepare } })
            val manual = groups.filter { group -> group.any { it is ResearchEvent.Manual } }
            assertEquals(2, manual.size)
            for (events in manual) {
                val input = events.filterIsInstance<ResearchEvent.Manual>().single()
                assertTrue(input.moveCompleted && input.preview == input.debug)
                assertTrue(events.any { it is ResearchEvent.Changes })
                assertEquals(!input.preview, events.any { it is ResearchEvent.Result &&
                    it.stage == me.rerere.rikkahub.data.ai.context.ResearchStage.COMMITTED })
            }
            reopen()
            assertEquals(0, chat.contextState.records.single().summaryCalls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `a committed read index survives cold start and the next real turn never repeats a lookup`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
            policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 1))) }
        tools = listOf(Tool("workspace_read_file", "read", isReadOnly = true) {
            reads++
            text("""{"path":"/same","startLine":1,"endLine":1,"totalLines":1,"hasMore":false,"text":"payload-$reads-${"x".repeat(2000)}"}""")
        })
        send = { n ->
            if (n <= 4) listOf(UIMessagePart.Tool("read-$n", "workspace_read_file", """{"path":"/same"}"""))
            else text("finding-$n")
        }
        assertEquals(5, preparedTurn(settings).size)
        assertEquals(4, reads)
        val before = reopen()
        val inputs = settings.compressionInputs(chat)
        val options = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX, compactReads = true)
        val (plan, preview) = chat.manualPlan(inputs.resources.target, options, MaintenanceOrigin.USER,
            access = inputs.resources.access, meter = AppRequestMeter)
        assertEquals(3, preview.indexedCalls)
        assertFalse(preview.requiresModel)
        preview.requireApproval(options, preview.version, false)
        val updated = ContextManager(null) { _, _ -> error("no summary") }.applyManual(plan, System.nanoTime())
        live.commitContext(plan.window.history, updated.state, requireIdle = true)
        assertEquals(before, reopen())
        assertEquals(5, requests.size)
        assertEquals(4, reads)
        submit("continue with these findings")
        val next = preparedTurn(settings).single()
        val outbound = requests.last().joinToString { it.parts.toString() }
        assertTrue(next.canSendChat)
        val group = requests.last().flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>()
            .single { "stage=g:" in it.text }
        assertEquals(me.rerere.rikkahub.data.ai.context.estimateText(group.text), next.costs!!.indexes)
        assertEquals(1, Regex("stage=g:[a-f0-9]{20}").findAll(outbound).count())
        assertFalse((1..3).any { "payload-$it-" in outbound })
        assertTrue("payload-4-" in outbound && "finding-5" in outbound && "continue with these findings" in outbound)
        assertEquals(4, reads)
        assertEquals(6, requests.size)
        assertTrue(reopen().originals.none { it is CallDispatch || it is LocalResult })
        assertEquals(3, chat.contextState.trimmed.count { it.indexed })
    }

    @Test fun restoredObservationSurvivesOnlyTheNewAnswerCursor() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        val prompt = "abcd".repeat(12000)
        report = { if (it == 2) null else TokenUsage(6000, 3) }
        val first = preparedTurn(settings, prompt).single()
        assertNotNull(reopen().originals.filterIsInstance<ModelResponse>().single().windowKey)
        submit("again")
        val next = preparedTurn(settings, prompt).single()
        assertEquals(6000, next.reportedBase)
        assertTrue(next.restored)
        assertEquals(6000 + next.localTokens - first.localTokens, next.inputTokens)
        assertNull(reopen().originals.filterIsInstance<ModelResponse>().single().lastUsage)
        submit("after missing")
        assertFalse(preparedTurn(settings, prompt).single().restored)
        reopen()
        submit("after prefix edit")
        send = { emptyList() }
        assertFalse(preparedTurn(settings, "edited $prompt").single().restored)
        val empty = reopen().originals.filterIsInstance<ModelResponse>().single()
        assertTrue(empty.blocks.isEmpty())
        assertEquals(6000, empty.lastUsage?.reportedInput)
        assertNull(empty.windowKey)
        assertEquals(empty.lastUsage, chat.usageSummary(null).lastRequest)
        submit("after empty")
        send = { text("ok") }
        report = { TokenUsage(89000, 1) }
        assertFalse(preparedTurn(settings, "edited $prompt").single().restored)
        reopen()
        submit("after outlier")
        val after = preparedTurn(settings, "edited $prompt").single()
        assertFalse(after.restored)
        assertEquals(89000, after.ignoredInput)
    }

    @Test fun newTurnNeverRestoresAnExcludedResponseChangedModelOrMediaPrefix() = scenario {
        val imageModel = model.copy(inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val settings = bindSettings(imageModel)
        live.update { it.bindConfig(settings) }
        preparedTurn(settings)
        val answer = reopen()
        val h = ContextHistory(chat)
        val hidden = h.applyCommand(ContextCommand(answer.id, h.statusFor(answer.id)!!.version, ContextAction.EXCLUDE), null)
        live.commitContext(h, hidden.state, requireIdle = true)
        submit("after exclusion")
        assertFalse(preparedTurn(settings).single().restored)
        reopen()
        val changed = bindSettings(imageModel.copy(modelId = "other-model"))
        submit("after model change")
        assertFalse(preparedTurn(changed).single().restored)
        reopen()
        val file = java.nio.file.Files.createTempFile("calibration", ".png").toFile()
        try {
            file.writeBytes(java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
            live.inbox.enqueue(text("compare") + UIMessagePart.Image(file.toPath().toUri().toString()))
            live.commitQueuedMessage((live.inbox.takeNext() as InboxTurn.Message).message)
            val media = preparedTurn(changed).single()
            assertFalse(media.restored)
            val version = checkNotNull(media.prefix).media.single()
            reopen()
            file.writeBytes(java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg=="))
            submit("after replacement")
            val replaced = preparedTurn(changed).single()
            assertNotEquals(version, checkNotNull(replaced.prefix).media.single())
            assertFalse(replaced.restored)
        } finally {
            file.delete()
        }
    }

    @Test fun restoredToolSuffixAndSupplementKeepOnePartialTurnAndTheActualLastReport() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = it.contextState.withRecord(
            MaintenanceRecord(1, "manual", "trimmed", 1, 1, 1, 1, 1, 1, 1, 1))) }
        val last = TokenUsage(200, 3, 90, details = TokenDetails(input = 200, cacheRead = 90, output = 3))
        report = { if (it == 1) null else last }
        tools = listOf(write())
        send = { if (it == 1) { live.commitSupplement(target, text("android"))!!; listOf(writeCall) } else text("ok") }
        preparedTurn(settings)
        val saved = reopen()
        val responses = saved.originals.filterIsInstance<ModelResponse>()
        assertEquals(listOf(null, last), responses.map { it.usage })
        val summary = chat.usageSummary(null)
        assertEquals(last, summary.lastRequest)
        for (total in listOf(summary.turn, summary.branch, chat.replyNode!!.currentMessage.usage)) {
            assertEquals(200, checkNotNull(total).promptTokens)
            assertTrue(total.partial)
            assertNull(total.cacheHitRate)
        }
        assertEquals(90, ContextHistory(chat).maintenanceFollowUp()?.cacheRead)
        val record = chat.contextState.records.last().copy(time = responses.last().at.toEpochMilliseconds())
        val later = chat.copy(contextState = chat.contextState.withRecord(record))
        assertNull(ContextHistory(later).maintenanceFollowUp()?.cacheRead)
        submit("next")
        val budget = preparedTurn(settings).single()
        assertEquals(200, budget.reportedBase)
        assertTrue(budget.restored)
        assertEquals(1, writes)
        assertEquals(1, requests.last().count { it.toText() == "android" })
    }

    @Test fun forkAfterImplicitExclusionKeepsOnlyTheNewPersonalDecision() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        val opening = ContextHistory(chat).branch.single().id
        tools = listOf(write())
        fun note(value: String) = writeCall.copy(toolName = SESSION_STATE,
            input = """{"action":"update","confirmed":"$value","source":"last_user"}""")
        send = { when (it) {
            1 -> { live.commitSupplement(target, text("obsolete") + log)!!; listOf(writeCall) }
            2 -> listOf(note("old note"))
            4 -> listOf(note("new note"))
            else -> text("ok")
        } }
        preparedTurn(settings, notes = true)
        val old = reopen()
        assertEquals("old note", ContextHistory(chat).work.task.confirmed)
        val h = ContextHistory(chat)
        val hidden = h.applyCommand(ContextCommand(opening, h.statusFor(opening)!!.version, ContextAction.EXCLUDE), null)
        live.commitContext(h, hidden.state, requireIdle = true)
        submit("new decision")
        preparedTurn(settings, notes = true)
        val current = reopen()
        val newUser = ContextHistory(chat).modelBranch.last { it.personalInput }
        assertEquals("new decision", newUser.toText())
        assertEquals("new note", ContextHistory(chat).work.task.confirmed)
        val copied = database.repo.insertConversation(chat.fork(current.id, emptySet()) { "file:///copied.txt" }!!)
        val fork = ContextHistory(database.reopen(copied.id))
        assertTrue(fork.excluded(opening))
        assertTrue(fork.excluded(old.originals.filterIsInstance<HistoryInput>().single().id))
        assertEquals("new note", fork.work.task.confirmed)
        assertEquals(newUser.bodyRef(), fork.work.task.source)
        assertEquals(1, fork.state.work.size)
        assertFalse("obsolete" in ContextProjection(fork).render().requestHistory().toString())
    }

    private val google: ProviderSetting = ProviderSetting.Google(apiKey = "fixture", useInteractionsApi = false)
    private val googleCall = """data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"write","args":{}}}]}}]}""" + "\n\n"
    private val done = "data: [DONE]\n\n"
    private val refused = """data: {"error":{"code":"context_length_exceeded","message":"too large"}}""" + "\n\n"

    private fun googleFixture(respond: (Int) -> Pair<Int, String>) = httpFixture(google, true, respond)

    private fun httpFixture(route: ProviderSetting, streaming: Boolean, respond: (Int) -> Pair<Int, String>): MutableList<String> {
        val bodies = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            bodies += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val (code, response) = respond(bodies.size)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(response.toResponseBody((if (streaming) "text/event-stream" else "application/json").toMediaType())).build()
        }.build()
        transport = ProviderManager(client, null) { _, _ -> error("unexpected account") }.getProviderByType(route)
        return bodies
    }

    @Test fun invalidMissAcrossReopen() = scenario("primary-constraints\n" + "X".repeat(92_000)) {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        val bodies = httpFixture(a, true) { n ->
            val miss = if (n == 1) -1 else 4000
            val usage = """{"prompt_tokens":21000,"prompt_cache_hit_tokens":17000,"prompt_cache_miss_tokens":$miss,"completion_tokens":11}"""
            val response = """{"id":"r$n","choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}],"usage":$usage}"""
            200 to ("data: $response\n\n" + done)
        }
        preparedTurn(settings)
        assertNull(reopen().originals.filterIsInstance<ModelResponse>().single().lastUsage?.cacheHitRate)
        submit("after invalid")
        val ignored = preparedTurn(settings).single()
        assertFalse(ignored.restored)
        assertEquals(21_000, ignored.ignoredInput)
        assertNull(ignored.reportedBase)
        assertEquals(ignored.localTokens, ignored.inputTokens)
        assertEquals(InputReport.SINGLE, live.mainInputs.samples.single().report)
        reopen()
        submit("after valid")
        val recovered = preparedTurn(settings).single()
        assertTrue(recovered.restored)
        assertEquals(21_000, recovered.reportedBase)
        assertEquals(21_000 + recovered.localTokens - ignored.localTokens, recovered.inputTokens)
        assertEquals(3, bodies.size)
    }

    @Test fun inconsistentOffByOneSplit() = cacheBill(3999, InputReport.INCONSISTENT)
    @Test fun negativeMiss() = cacheBill(null, InputReport.INCONSISTENT, wire = "-1")
    @Test fun overflowMiss() = cacheBill(null, InputReport.INCONSISTENT, wire = "2147483648")
    @Test fun decimalExcessMiss() = cacheBill(4001, InputReport.INCONSISTENT, wire = "4001.0")
    @Test fun decimalMatchingMiss() = cacheBill(4000, InputReport.SINGLE, wire = "4000.0")
    @Test fun exponentMatchingMiss() = cacheBill(4000, InputReport.SINGLE, wire = "4.000e3")
    @Test fun fractionalMiss() = cacheBill(null, InputReport.INCONSISTENT, wire = "4000.00000000000001")
    @Test fun nonNumericMiss() = cacheBill(null, InputReport.INCONSISTENT, wire = "null")
    @Test fun zeroMiss() = cacheBill(0, InputReport.INCONSISTENT)
    @Test fun splitInvalidMiss() = cacheBill(null, InputReport.INCONSISTENT, updates = listOf("-1"))
    @Test fun splitInvalidAfterValidMiss() = cacheBill(null, InputReport.INCONSISTENT,
        wire = "4000", updates = listOf("2147483648"))
    @Test fun splitCorrectedMiss() = cacheBill(4000, InputReport.SINGLE,
        wire = "-1", updates = listOf("2147483648", "4000"))
    @Test fun splitCorrectedZeroMiss() = cacheBill(0, InputReport.INCONSISTENT,
        wire = "4000", updates = listOf("0"))
    @Test fun cancellingSplitsDoNotEarnAHitRate() = cacheBill(700, InputReport.INCONSISTENT, cancelError = true)
    @Test fun inconsistentShortSplit() = cacheBill(700, InputReport.INCONSISTENT)
    @Test fun inconsistentExcessSplit() = cacheBill(4001, InputReport.INCONSISTENT)
    @Test fun matchingCacheSplit() = cacheBill(4000, InputReport.SINGLE)
    @Test fun totalWithoutCache() = cacheBill(null, InputReport.SINGLE)
    @Test fun reportedHitOnly() = cacheBill(null, InputReport.SINGLE, hitOnly = true)
    @Test fun absentInput() = cacheBill(null, InputReport.MISSING)

    // Real provider decoder and main loop, intercepted at the HTTP boundary. A second
    // body here is a dispatch, not an estimate or a discarded preparation.
    private fun cacheBill(
        miss: Int?, expected: InputReport, hitOnly: Boolean = false,
        wire: String? = miss?.toString(), updates: List<String> = emptyList(), cancelError: Boolean = false,
    ) = scenario("primary-constraints\n" + "X".repeat(92_000)) {
        val ceiling = if (cancelError) 50_000 else 25_000
        val reportsRead = wire != null || hitOnly || updates.isNotEmpty()
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(policy = ConversationContextPolicy(
            enabled = false, triggerTokens = 25_000, strictInputTokens = ceiling, allowHandoff = false))) }
        val usage = when {
            wire != null -> """{"prompt_tokens":21000,"prompt_cache_hit_tokens":17000,"prompt_cache_miss_tokens":$wire,"completion_tokens":11}"""
            reportsRead -> """{"prompt_tokens":21000,"prompt_cache_hit_tokens":17000,"completion_tokens":11}"""
            expected == InputReport.MISSING -> """{"completion_tokens":11}"""
            else -> """{"prompt_tokens":21000,"completion_tokens":11}"""
        }
        val bodies = httpFixture(a, true) { n ->
            val message = if (n == 1) {
                """{"delta":{"tool_calls":[{"index":0,"id":"l1","type":"function","function":{"name":"workspace_shell","arguments":"{}"}}]},"finish_reason":"tool_calls"}"""
            } else """{"delta":{"content":"done"},"finish_reason":"stop"}"""
            val bill = when {
                n == 1 -> ",\"usage\":$usage"
                cancelError -> ""","usage":{"prompt_tokens":25000,"prompt_cache_hit_tokens":17000,"prompt_cache_miss_tokens":11300,"completion_tokens":12}"""
                else -> ""
            }
            val fragments = if (n != 1 || updates.isEmpty()) "" else (updates.map {
                """{"prompt_cache_miss_tokens":$it}"""
            } + """{"completion_tokens":11}""").joinToString("") {
                "data: {\"id\":\"r$n\",\"choices\":[],\"usage\":$it}\n\n"
            }
            200 to ("data: {\"id\":\"r$n\",\"choices\":[$message]$bill}\n\n" + fragments + done)
        }
        tools = listOf(Tool("workspace_shell", "logs", isReadOnly = true) {
            reads++
            text("FRESH-0123" + "x".repeat(12_400))
        })
        val prepared = mutableListOf<RequestBudget>()
        val failure = runCatching { preparedTurn(settings) { _, budget, _ -> prepared += budget } }.exceptionOrNull()
        val sample = live.mainInputs.samples.first()
        val trusted = expected == InputReport.SINGLE
        println("input-split wire=$wire updates=$updates hitOnly=$hitOnly report=${sample.report} prepared=${prepared.map { it.localTokens to it.inputTokens }} sent=${bodies.size} failure=$failure")
        assertEquals(if (trusted || cancelError) 2 else 1, bodies.size)
        assertEquals(1, reads)
        assertEquals(23_155, prepared.first().localTokens)
        if (trusted || cancelError) {
            assertNull(failure)
            assertEquals(26_282, prepared.last().localTokens)
            assertEquals(if (trusted) 24_127 else 26_282, prepared.last().inputTokens)
            assertTrue("FRESH-0123" in bodies.last())
        } else {
            assertEquals("INPUT_WINDOW_EXCEEDED", (failure as? ContextStateException)?.errorCode)
            assertTrue(failure?.message.orEmpty().contains("26282"))
            assertTrue(bodies.none { "FRESH-0123" in it })
        }
        assertEquals(expected, sample.report)
        assertEquals(17_000.takeIf { trusted && reportsRead }, sample.cacheRead)
        assertNull(sample.cacheWrite)
        assertEquals(21_000.takeIf { trusted }, sample.measured)
        assertEquals(if (trusted) 1 else 0, live.mainInputs.feedback!!.measured)
        val first = ContextHistory(chat).modelBranch.firstNotNullOf { it.lastUsage }
        assertEquals(21_000.takeUnless { expected == InputReport.MISSING }, first.reportedInput)
        assertEquals(miss, first.details?.uncached)
        assertEquals(11, first.completionTokens)
        assertEquals(17_000.takeIf { reportsRead }, first.details?.cacheRead)
        assertEquals(trusted && miss != null, RequestRates(0.05, 1.25).reported(checkNotNull(first.details)).input != null)
        reopen()
        val restored = ContextHistory(chat).modelBranch.firstNotNullOf { it.lastUsage }
        assertEquals(first, restored)
        assertEquals(trusted && reportsRead, restored.cacheHitRate != null)
        assertEquals(expected, restored.inputReport(23_155, 23_155, newMedia = false, bound = true))
        if (cancelError) {
            val summary = chat.usageSummary(ceiling)
            for (total in listOfNotNull(summary.turn, summary.branch).also { assertEquals(2, it.size) }) {
                assertEquals(46_000, total.promptTokens)
                assertEquals(23, total.completionTokens)
                assertEquals(34_000, total.cachedTokens)
                assertNull(total.cacheHitRate)
            }
        }
    }

    @Test fun workspaceVersionsAuthorization() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        val local = LocalTurnScope(settings.localResources(chat), chat)
        val original = WorkspaceEntity(Uuid.random().toString(), "sample", "/tmp/isolated", createdAt = 1, updatedAt = 1)
        var active = original
        var granted = true
        fun Tool.bind(ws: WorkspaceEntity = active, host: Boolean = false) =
            boundToWorkspace(local, ws, host, { active }) { granted }
        var content = "old"
        val reader = createReadFileTool(layout, { false }, { content }, { error("not an image") })
        val read = reader.bind()
        val writer = createWriteFileTool(layout, { false }) { path, next, _ ->
            writes++
            content = next
            WorkspaceFileEntry(path, "Price.kt", false, next.length.toLong(), 1L)
        }
        val write = writer.bind()
        val args = JsonInstant.parseToJsonElement("""{"path":"$pricePath","text":"new"}""")
        val source = checkNotNull(read.materialSource)
        assertEquals(source, write.materialSource)
        assertNotEquals(read.executionScope, write.executionScope)
        assertEquals(source, reader.bind(original.copy(name = "renamed", updatedAt = 9)).materialSource)
        for (other in listOf(original.copy(id = Uuid.random().toString()), original.copy(createdAt = 2),
            original.copy(root = "/tmp/other"), original.copy(storageMounts = "[{}]"))) {
            assertNotEquals(source, reader.bind(other).materialSource)
        }
        assertNotEquals(source, reader.bind(host = true).materialSource)
        val remote = SshWorkspaceSettings("test.invalid", username = "user", remoteDir = "/project")
        fun ssh(config: SshWorkspaceSettings) = reader.bind(original.copy(type = "SSH", sshConfig = JsonInstant.encodeToString(config)))
        assertNotEquals(ssh(remote).materialSource, ssh(remote.copy(host = "other.invalid")).materialSource)
        assertNotEquals(ssh(remote).materialSource, ssh(remote.copy(remoteDir = "/elsewhere")).materialSource)
        assertEquals(ssh(remote).materialSource, ssh(remote.copy(encryptedPassword = "rotated")).materialSource)

        active = original.copy(toolApprovals = """{"workspace_write_file":true}""")
        assertEquals(source, writer.bind().materialSource)
        assertNotEquals(write.executionScope, writer.bind().executionScope)
        assertEquals(read.executionScope, reader.bind().executionScope)
        assertTrue(runCatching { write.execute(args) }.exceptionOrNull() is IllegalStateException)
        active = original
        granted = false
        assertTrue(checkNotNull(write.approvalPolicy)(args) is ApprovalGate.Requirement.Reject)
        assertTrue(runCatching { write.execute(args) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, writes)
        granted = true
        assertTrue(write.execute(args).isNotEmpty())
        assertEquals(1, writes)
        assertEquals("new", content)
    }

    private val pricePath = "/workspace/src/Price.kt"
    @Test fun workspaceVersions() = priceHistory("请对比 $pricePath 的新旧版本，检查日志后必须指出原始首行。")
    @Test fun workspaceVersionsMarked() = priceHistory("请对比 $pricePath 的新旧版本，检查日志后必须指出原始首行。", mark = true)
    @Test fun workspaceVersionsImplicit() = priceHistory("请对比新旧稿，检查日志后必须指出原始首行。")
    @Test fun workspaceVersionsNegated() = priceHistory("不再对比 $pricePath 的新旧版本，仅看日志。", compare = false)

    private fun priceHistory(question: String, mark: Boolean = false, compare: Boolean = true) = scenario(question) {
        val settings = bindSettings()
        val policy = ConversationContextPolicy(triggerTokens = 5000, keepRecentAgentSteps = 0, allowHandoff = false)
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(policy = policy)) }
        val ws = WorkspaceEntity(Uuid.random().toString(), "sample", "/tmp/isolated", createdAt = 1, updatedAt = 1)
        val local = LocalTurnScope(settings.localResources(chat), chat)
        fun Tool.bound() = boundToWorkspace(local, ws, false, { ws }) { true }
        val sentinel = "BEFORE-UNIQUE-871"
        var body = "$sentinel\n" + "stable-section-234\n".repeat(550) + "TOKEN_TO_REPLACE\n"
        val read = createReadFileTool(layout, { false }, { reads++; body }, { error("unexpected image") }).bound()
        val edit = createEditFileTool(layout, { false }, { body }) { path, next ->
            writes++
            body = next
            WorkspaceFileEntry(path, "Price.kt", false, next.length.toLong(), 1L)
        }.bound()
        tools = listOf(read, edit, Tool("workspace_shell", "logs", isReadOnly = true) { text("log $it\n" + "x".repeat(10_300)) })
        report = { null }
        send = { n -> when (n) {
            1 -> listOf(UIMessagePart.Tool("one", read.name, """{"path":"$pricePath"}"""))
            2 -> listOf(UIMessagePart.Tool("two", edit.name, """{"path":"$pricePath","old_text":"TOKEN_TO_REPLACE","new_text":"NEW_VALUE_ONLY"}"""))
            in 3..8 -> buildList {
                add(UIMessagePart.Tool("log$n", "workspace_shell", """{"n":$n}"""))
                if (n == 3 && mark) add(UIMessagePart.Tool("mark", SESSION_STATE, """{"action":"processed","ref":"call:one"}"""))
            }
            else -> text("done")
        } }
        val steps = mutableListOf<StepRequest>()
        preparedTurn(settings, notes = true) { request, _, _ -> steps += request }
        val wires = steps.map { ContextBaselineWorkloads.captureWireBody(a, it) }
        assertEquals(9, requests.size)
        assertEquals(9, wires.size)
        assertTrue("NEW_VALUE_ONLY" in body && "replacements" in wires[2])
        val adopted = chat.contextState
        reopen()
        assertEquals(adopted, chat.contextState)
        val h = ContextHistory(chat)
        val originals = h.modelBranch.flatMap { it.getTools() }
        val before = originals.single { it.toolCallId == "one" }
        val after = originals.single { it.toolCallId == "two" }
        assertNotNull(before.executionScope)
        assertNotEquals(before.executionScope, after.executionScope)
        val raw = ContextHistory(chat.copy(contextState = adopted.copy(trimmed = emptySet())))
        val max = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
        val plan = raw.planMaintenance(MaintenanceOrigin.USER, max.intent, a, model = model, options = max,
            params = steps.last().params, meter = AppRequestMeter)
        val removed = plan.targets.map { it.toolCallId }
        val loss = wires.indices.drop(1).firstOrNull { sentinel !in wires[it] }?.plus(1) ?: 0
        println("workspace-versions mark=$mark compare=$compare loss=$loss manual=$removed auto=${adopted.trimmed.map { it.toolCallId }}")
        assertEquals(compare, loss == 0)
        assertEquals(compare, "one" !in removed)
        assertEquals(compare, requests.last().flatMap { it.getTools() }.any { tool ->
            tool.output.any { it is UIMessagePart.Text && sentinel in it.text }
        })
        assertTrue(removed.any { it.startsWith("log") } && adopted.trimmed.any { it.toolCallId.startsWith("log") })
        assertFalse(plan.requiresModel)
        assertNotNull(before.materialSource)
        assertEquals(before.materialSource, after.materialSource)
        assertTrue(wires.none { checkNotNull(before.materialSource) in it })
        val row = h.modelBranch.single { row -> row.getTools().any { it.toolCallId == "one" } }
        val ref = row.historyRef(row.parts.indexOf(before))
        if (!compare) assertTrue(ref in wires.last())
        assertTrue(sentinel in ConversationHistoryReader(database.archives, chat.id) { h.modelBranch }.read(ref, limit = 800).content)
        if (!compare) {
            // Keep the automatic references across the SQLite reopen. A new comparison
            // with enough headroom must recover the *old* read, never rerun either tool.
            assertTrue(adopted.trimmed.any { it.toolCallId == "one" && !it.manual })
            live.update { it.copy(contextState = adopted.copy(policy = policy.copy(triggerTokens = 0))) }
            submit("现在请对比 $pricePath 的新旧版本")
            send = { text("compared") }
            val next = mutableListOf<StepRequest>()
            preparedTurn(settings, notes = true) { request, _, _ -> next += request }
            assertTrue(sentinel in ContextBaselineWorkloads.captureWireBody(a, next.single()))
            assertEquals(adopted.trimmed.filterNot { it.toolCallId == "one" }.toSet(), chat.contextState.trimmed)
            reopen()
            assertFalse(chat.contextState.trimmed.any { it.toolCallId == "one" })
        }
        assertEquals(1, reads)
        assertEquals(1, writes)
    }

    @Test fun googleCandidateStop() = candidate("STOP", AssistantStopReason.COMPLETED)
    @Test fun googleCandidateLimit() = candidate("MAX_TOKENS", AssistantStopReason.TRUNCATED)
    @Test fun googleCandidateMalformed() = candidate("MALFORMED_FUNCTION_CALL")
    @Test fun googleCandidateUnexpected() = candidate("UNEXPECTED_TOOL_CALL")
    @Test fun googleCandidateSafety() = candidate("SAFETY")
    @Test fun googleCandidateContinuation() = candidate("CONTINUATION", AssistantStopReason.TRUNCATED)

    private fun candidate(reason: String, stop: AssistantStopReason = AssistantStopReason.ERROR) = scenario {
        tools = listOf(write())
        val call = """{"functionCall":{"id":"one","name":"write","args":{}}}"""
        val usage = """"usageMetadata":{"promptTokenCount":23,"candidatesTokenCount":2,"totalTokenCount":25}"""
        val finish = "\"finishReason\":\"$reason\""
        val next = """{"candidates":[{"content":{"parts":[{"text":"done"}]},"finishReason":"STOP"}]}"""
        for (mode in listOf("json", "sse", "split-eof", "parallel", "late-stop")) {
            if (mode != "json") submit(mode)
            val count = if (mode == "parallel") 2 else 1
            val calls = if (count == 1) call else "$call,${call.replace("one", "two")}"
            val content = """"content":{"parts":[$calls]}"""
            val body = """{"candidates":[{$content,$finish}],$usage}"""
            val streaming = mode != "json"
            val bodies = httpFixture(google, streaming) { request ->
                200 to when {
                    request > 1 -> if (streaming) "data: $next\n\n$done" else next
                    !streaming -> body
                    mode == "sse" -> "data: $body\n\n$done"
                    mode == "late-stop" -> "data: $body\n\ndata: {\"candidates\":[{\"finishReason\":\"STOP\"}]}\n\n$done"
                    else -> """data: {"candidates":[{$content}]}

                        |data: {"candidates":[{$finish}],$usage}
                    """.trimMargin() + "\n\n" + if (mode == "parallel") done else ""
                }
            }
            val before = writes
            val outcome = turn(google, streaming = streaming)
            runCurrent()
            val saved = reopen()
            val facts = saved.originals
            val attempts = facts.filterIsInstance<ModelAttempt>()
            val failures = facts.filterIsInstance<AttemptFailure>()
            val accepted = facts.filterIsInstance<ModelResponse>()
            val dispatches = facts.filterIsInstance<CallDispatch>()
            val results = facts.filterIsInstance<LocalResult>()
            val end = saved.settlement?.reason
            val observed = "$mode: $end requests=${bodies.size} attempts=${attempts.size} failures=${failures.size} " +
                "responses=${accepted.size} writes=${writes - before} dispatches=${dispatches.size} receipts=${results.map { it.outcome }}"
            println("$reason $observed")
            assertEquals(bodies.size, attempts.size)
            assertEquals(attempts.map { it.stepId }, facts.filterIsInstance<ModelStep>().map { it.id })
            val record = ledger.records.single { it.id == attempts.first().usageRecordId }
            assertEquals(23, record.promptTokens)
            assertEquals(2, record.completionTokens)
            assertEquals("$reason $observed", stop, end)
            if (stop == AssistantStopReason.COMPLETED) {
                completed(outcome)
                assertEquals(2, attempts.size)
                assertEquals(attempts.map { it.id }, accepted.map { it.attemptId })
                assertTrue(failures.isEmpty())
                assertEquals(count, writes - before)
                assertEquals(count, saved.calls.size)
                assertEquals(saved.calls.keys, dispatches.map { it.callId }.toSet())
                assertEquals(saved.calls.keys, results.map { it.callId }.toSet())
                assertTrue(results.all { it.outcome == LocalResult.Outcome.SUCCESS })
            } else {
                if (stop == AssistantStopReason.TRUNCATED) assertEquals(TurnOutcome.Truncated, outcome)
                else assertTrue(outcome is TurnOutcome.Failed)
                assertEquals(attempts.single().id, failures.single().attemptId)
                assertEquals(AttemptFailure.Progress.OUTPUT_RECEIVED, failures.single().progress)
                assertNull(failures.single().serviceCode)
                assertEquals(0, writes - before)
                assertTrue(accepted.isEmpty() && dispatches.isEmpty() && results.isEmpty() && saved.calls.isEmpty())
            }
        }
    }

    @Test fun interactionStatusReportBelongsToTheUnfinishedAttempt() = scenario {
        val route = (google as ProviderSetting.Google).copy(useInteractionsApi = true)
        val body = listOf(
            """{"event_type":"interaction.created","interaction":{"status":"in_progress"}}""",
            """{"event_type":"step.start","index":0,"step":{"type":"function_call","id":"c","name":"write","arguments":{}}}""",
            """{"event_type":"step.stop","index":0}""",
            """{"event_type":"interaction.status_update","status":"requires_continuation","usage":{"total_input_tokens":23,"total_output_tokens":2}}""",
            """{"event_type":"interaction.completed","interaction":{"status":"completed"}}""",
        ).joinToString("") { "data: $it\n\n" }
        val requests = httpFixture(route, true) { 200 to body }
        tools = listOf(write())
        assertEquals(TurnOutcome.Truncated, turn(route))
        runCurrent()
        val saved = reopen()
        val attempt = saved.originals.filterIsInstance<ModelAttempt>().single()
        assertEquals(1, requests.size)
        assertEquals(0, writes)
        assertEquals(AssistantStopReason.TRUNCATED, saved.settlement?.reason)
        assertEquals(attempt.id, saved.originals.filterIsInstance<AttemptFailure>().single().attemptId)
        assertTrue(saved.originals.none { it is ModelResponse || it is CallDispatch || it is LocalResult })
        val usage = ledger.records.single { it.id == attempt.usageRecordId }
        assertEquals(23, usage.promptTokens)
        assertEquals(2, usage.completionTokens)
    }

    @Test fun adjacentProtocolToolEndings() = scenario {
        val chat = ProviderSetting.OpenAI(apiKey = "fixture", useResponseApi = false)
        val responses = chat.copy(useResponseApi = true)
        val interactions = (google as ProviderSetting.Google).copy(useInteractionsApi = true)
        val claude = ProviderSetting.Claude(apiKey = "fixture")
        tools = listOf(write())
        // Stop at the first committed tool batch, without a second model generation.
        limit = 1
        var first = true
        suspend fun check(route: ProviderSetting, reason: String, expected: AssistantStopReason, body: String, stream: Boolean = false) {
            if (first) first = false else submit(reason)
            val before = writes
            val requests = httpFixture(route, stream) { 200 to body }
            turn(route, streaming = stream)
            val saved = reopen()
            val facts = saved.originals
            val attempt = facts.filterIsInstance<ModelAttempt>().single()
            val actual = saved.settlement?.reason
            val valid = expected == AssistantStopReason.STEP_LIMIT
            val count = if (valid) 1 else 0
            assertEquals(reason, 1, requests.size)
            assertEquals(reason, expected, actual)
            assertEquals(reason, count, writes - before)
            assertEquals(count, facts.filterIsInstance<ModelResponse>().size)
            assertEquals(count, facts.filterIsInstance<CallDispatch>().size)
            assertEquals(count, facts.filterIsInstance<LocalResult>().size)
            val failures = facts.filterIsInstance<AttemptFailure>()
            if (valid) {
                assertTrue(failures.isEmpty())
                assertEquals(attempt.id, facts.filterIsInstance<ModelResponse>().single().attemptId)
            } else {
                assertEquals(attempt.id, failures.single().attemptId)
                assertEquals(AttemptFailure.Progress.OUTPUT_RECEIVED, failures.single().progress)
                assertNull(failures.single().serviceCode)
            }
        }
        val ok = AssistantStopReason.STEP_LIMIT
        val failed = AssistantStopReason.ERROR
        val cut = AssistantStopReason.TRUNCATED
        for (end in listOf("tool_calls", "content_filter")) check(chat, end, if (end == "tool_calls") ok else failed,
            """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"a","type":"function","function":{"name":"write","arguments":"{}"}}]},"finish_reason":"$end"}]}""")
        for (end in listOf("tool_use", "refusal")) check(claude, end, if (end == "tool_use") ok else failed,
            """{"content":[{"type":"tool_use","id":"b","name":"write","input":{}}],"stop_reason":"$end"}""")
        for (end in listOf("requires_action", "cancelled")) check(interactions, end, if (end == "requires_action") ok else failed,
            """{"status":"$end","steps":[{"type":"function_call","id":"c","name":"write","arguments":{}}]}""")
        val item = """{"type":"function_call","call_id":"d","name":"write","arguments":"{}"}"""
        for (end in listOf("completed", "cancelled", "in_progress", "incomplete")) {
            val expected = when (end) { "completed" -> ok; "incomplete" -> cut; else -> failed }
            check(responses, end, expected, """{"status":"$end","output":[$item]}""")
        }
        val partial = item.dropLast(1) + """, "status":"incomplete"}"""
        check(responses, "partial item", cut, """{"status":"completed","output":[$partial]}""")
        val added = """data: {"type":"response.output_item.added","item":$item}""" + "\n\n"
        check(responses, "partial stream item", cut, added +
            """data: {"type":"response.output_item.done","item":$partial}""" + "\n\n$done", stream = true)
        check(responses, "partial final snapshot", cut, added +
            """data: {"type":"response.completed","response":{"status":"completed","output":[$partial]}}""" + "\n\n", stream = true)
        check(interactions, "requires_continuation", cut,
            """{"status":"requires_continuation","steps":[{"type":"function_call","id":"c","name":"write","arguments":{}}]}""")
        check(claude, "pause with local tool", cut,
            """{"content":[{"type":"tool_use","id":"b","name":"write","input":{}}],"stop_reason":"pause_turn"}""")
        fun message(end: String) = """
            event: content_block_start
            data: {"index":0,"content_block":{"type":"tool_use","id":"p","name":"write","input":{}}}

            event: content_block_stop
            data: {"index":0}

            event: message_delta
            data: {"delta":{"stop_reason":"$end"}}

            event: message_stop
            data: {}
        """.trimIndent() + "\n\n"
        check(claude, "paused stream with local tool", cut, message("pause_turn"), stream = true)
        check(claude, "complete stream with local tool", ok, message("tool_use"), stream = true)
    }

    @Test fun editedQuestionSummaryCannotLendItsPreviousSignatureToTheNextRequest() = scenario {
        val settings = bindSettings().copy(providers = listOf((google as ProviderSetting.Google).copy(models = listOf(model))))
        live.update { it.bindConfig(settings) }
        val bodies = googleFixture { index ->
            200 to """data: {"candidates":[{"content":{"parts":[{"text":"public-$index","thoughtSignature":"signature-$index"}]},"finishReason":"STOP"}]}""" + "\n\n$done"
        }
        val question = chat.messageNodes.first().selectedId
        suspend fun summary(value: String): Uuid {
            val h = ContextHistory(chat)
            val changed = h.applyCommand(ContextCommand(question, h.statusFor(question)!!.version, ContextAction.SUMMARY,
                text = value), google)
            live.commitContext(h, changed.state, requireIdle = true)
            return changed.state.summaries.single().id
        }
        preparedTurn(settings)
        val original = reopen()
        val id = summary("summary-A")
        preparedTurn(settings, regenerate = chat.replyNode!!.id)
        val regenerated = reopen()
        assertNotEquals(original.id, regenerated.id)
        assertTrue("summary-A" in bodies[1] && "signature-1" !in bodies[1])
        assertEquals(id, summary("summary-B"))
        assertEquals(regenerated, reopen())
        submit("next")
        preparedTurn(settings)
        val edited = bodies[2]
        assertTrue("summary-B" in edited && "summary-A" !in edited && "public-2" in edited)
        assertFalse("signature-2" in edited)
        reopen()
        assertEquals(id, summary("summary-A"))
        reopen()
        submit("again")
        preparedTurn(settings)
        assertTrue("signature-2" in bodies[3] && "signature-3" in bodies[3])
        assertEquals(4, bodies.size)
    }

    @Test fun googleErrorThenClose() = googleRejection(false, false)
    @Test fun googleErrorThenDone() = googleRejection(false, true)
    @Test fun googleCallThenErrorThenDone() = googleRejection(true, true)

    private fun googleRejection(output: Boolean, terminator: Boolean) = scenario {
        tools = listOf(write())
        val bodies = googleFixture { number ->
            200 to if (number > 2 || output && number > 1) done else (if (output) googleCall else "") + refused + (if (terminator) done else "")
        }
        val result = turn(google)
        val facts = reopen().originals
        assertEquals(0, writes)
        assertTrue(result is TurnOutcome.Failed)
        assertTrue(facts.none { it is ModelResponse || it is LocalResult || it is CallDispatch })
        val failures = facts.filterIsInstance<AttemptFailure>()
        assertEquals(facts.filterIsInstance<ModelAttempt>().map { it.id }, failures.map { it.attemptId })
        assertEquals(if (output) 1 else 2, bodies.size)
        assertEquals(bodies.size, failures.size)
        failures.forEach {
            assertEquals(200, it.httpStatus)
            assertEquals("context_length_exceeded", it.serviceCode)
            assertEquals(if (output) AttemptFailure.Progress.OUTPUT_RECEIVED else AttemptFailure.Progress.REJECTED, it.progress)
        }
    }

    @Test fun googleEmptyAndInterruptedAreDifferent() = scenario {
        val bodies = googleFixture { 200 to if (it == 1) done else "" }
        completed(turn(google))
        assertTrue(reopen().originals.filterIsInstance<ModelResponse>().single().blocks.isEmpty())
        submit("next")
        assertTrue(turn(google) is TurnOutcome.Failed)
        val failure = reopen().originals.filterIsInstance<AttemptFailure>().single()
        assertNull(failure.httpStatus)
        assertNull(failure.serviceCode)
        assertEquals(AttemptFailure.Progress.OUTCOME_UNKNOWN, failure.progress)
        assertEquals(2, bodies.size)
    }

    @Test fun googleHttpStatusControlsRecoveryNotTheIdenticalServiceCode() = scenario {
        for (code in listOf(400, 422, 429, 502)) {
            if (code != 400) submit("status $code")
            val bodies = googleFixture { code to refused.removePrefix("data: ").trim() }
            assertTrue(turn(google) is TurnOutcome.Failed)
            val facts = reopen().originals
            val attempts = facts.filterIsInstance<ModelAttempt>()
            assertEquals(if (code in setOf(400, 422)) 2 else 1, bodies.size)
            assertEquals(bodies.size, attempts.size)
            assertEquals(1, attempts.map { it.stepId }.distinct().size)
            assertEquals(attempts.map { it.id }, facts.filterIsInstance<AttemptFailure>().map {
                assertEquals(code, it.httpStatus)
                assertEquals("context_length_exceeded", it.serviceCode)
                assertEquals(AttemptFailure.Progress.REJECTED, it.progress)
                it.attemptId
            })
            assertTrue(facts.none { it is ModelResponse || it is CallDispatch || it is LocalResult })
        }
    }

    @Test fun googleSignedResponseBindsAllActualInputsButNotEarlierResponsesOrNotes() = scenario {
        tools = listOf(Tool("write", "write") {
            writes++
            live.commitSupplement(target, text("supplement-A") + log)!!
            live.commitSupplement(target, text("supplement-B"))!!
            text("returned")
        })
        fun signed(tag: String) = """data: {"candidates":[{"content":{"parts":[{"text":"answer-$tag","thoughtSignature":"sig-$tag"}]}}]}""" + "\n\n"
        val bodies = googleFixture { 200 to when (it) {
            1 -> signed("before") + googleCall + done
            2 -> refused + done
            else -> signed("after") + done
        } }
        completed(turn(google))
        assertEquals(3, bodies.size)
        assertEquals(1, writes)
        val facts = reopen().originals
        val (first, second) = facts.filterIsInstance<HistoryInput>()
        assertEquals(listOf(first.id, second.id), facts.filterIsInstance<ModelStep>().last().supplements)
        val responses = facts.filterIsInstance<ModelResponse>()
        assertEquals(second.id, responses.last().replayInput)
        assertNotNull(responses.last().replayGroup)
        assertTrue(bodies.drop(1).all { "sig-before" in it && "supplement-A" in it && "supplement-B" in it })
        val h = ContextHistory(chat)
        suspend fun wire(view: ContextHistory) = ContextBaselineWorkloads.captureWireBody(google,
            StepRequest(ContextProjection(view).render().requestHistory(), TextGenerationParams(model)))
        suspend fun ContextHistory.action(id: Uuid, action: ContextAction) =
            applyCommand(ContextCommand(id, statusFor(id)!!.version, action), google)
        val full = wire(h)
        assertTrue("sig-after" in full && "sig-before" in full)
        for (id in listOf(first.id, second.id)) {
            val excluded = h.action(id, ContextAction.EXCLUDE)
            val body = wire(excluded)
            assertTrue("sig-after" !in body && "sig-before" in body && "returned" in body && "answer-after" in body)
            assertEquals(full, wire(excluded.action(id, ContextAction.INCLUDE)))
        }
        val omitted = h.omitting(listOf(AttachmentSize(first.id, 1, 1, log.fileName, 500, false)))
        assertFalse("sig-after" in wire(omitted))
        val alternate = chat.addCandidate(chat.messageNodes.first().id, HistoryCandidate.input(HistoryInput(InputOrigin.User, text("edited"))))
        val changed = wire(ContextHistory(alternate))
        assertFalse("sig-before" in changed || "sig-after" in changed || "supplement-B" in changed)
        assertEquals(full, wire(ContextHistory(alternate.selectBranch(alternate.messageNodes.first().id, 0))))
    }

    @Test fun googleRejectionWithSupplement() = scenario {
        tools = listOf(Tool("write", "write") {
            writes++
            live.commitSupplement(target, text("constraint"))!!
            text("receipt")
        })
        val bodies = googleFixture { 200 to when (it) {
            1 -> googleCall + done
            2 -> refused + done
            else -> done
        } }
        completed(turn(google))
        val facts = reopen().originals
        assertEquals(3, bodies.size)
        assertEquals(1, writes)
        assertEquals(1, facts.filterIsInstance<HistoryInput>().size)
        assertEquals(2, facts.filterIsInstance<ModelResponse>().size)
        val attempts = facts.filterIsInstance<ModelAttempt>()
        assertEquals(attempts[1].stepId, attempts[2].stepId)
        assertEquals(attempts[1].id, facts.filterIsInstance<AttemptFailure>().single().attemptId)
        assertTrue(bodies[2].length < bodies[1].length)
        assertTrue(bodies.drop(1).all { it.split("constraint").size == 2 && "receipt" in it })
    }

    @Test fun gatewayDoesNotAdoptSupplement() = notAdopted(502)
    @Test fun repeatedInputRejectionDoesNotAdoptSupplement() = notAdopted(400)
    @Test fun partialStreamDoesNotAdoptSupplement() = notAdopted(null)

    private fun notAdopted(status: Int?) = scenario {
        tools = listOf(write())
        stream = {
            if (requests.size == 1) {
                live.commitSupplement(target, text("not adopted") + log)!!
                emit(StreamChunk.ToolCallStart("first", "write"))
                emit(StreamChunk.ToolCallDelta("first", inputDelta = "{}"))
                emit(StreamChunk.ToolCallEnd("first"))
                emit(StreamChunk.Finish("tool_calls"))
            } else if (status != null) {
                throw HttpException("rejected", "context_length_exceeded", status)
            } else {
                emit(StreamChunk.TextStart("t"))
                emit(StreamChunk.TextDelta("t", "unfinished"))
                throw IOException("stream reset")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        val count = if (status == 400) 3 else 2
        assertEquals(count, requests.size)
        assertTrue(requests.drop(1).all { it.last().parts == text("not adopted") + log })
        val step = saved.originals.filterIsInstance<ModelStep>().last()
        assertEquals(InputDelivery.SENT, saved.delivery(step))
        assertEquals(listOf(saved.originals.filterIsInstance<HistoryInput>().single().id), step.supplements)
        assertEquals(1, saved.originals.filterIsInstance<ModelResponse>().size)
        assertTrue(saved.returnedInputs.isEmpty())
        val progress = if (status == null) AttemptFailure.Progress.OUTPUT_RECEIVED else AttemptFailure.Progress.REJECTED
        assertEquals(List(count - 1) { progress }, saved.originals.filterIsInstance<AttemptFailure>().map { it.progress })
        stream = null
        completed(turn(b, resume = true))
        assertTrue(reopen().returnedInputs.isEmpty())
        submit("next")
        completed(turn())
        assertEquals(count + 2, requests.size)
        assertFalse(requests.drop(count).flatten().any { "not adopted" in it.toText() || log in it.parts })
        assertEquals(1, writes)
    }

    @Test fun `one rejected step adopts two same name reads and reopens their reversed results by declaration`() =
        sameReads(reverse = true)

    @Test fun `same reads completing in declaration order have identical step and attempt ownership`() =
        sameReads(reverse = false)

    private fun sameReads(reverse: Boolean) = scenario {
        val second = CompletableDeferred<Unit>()
        tools = listOf(Tool("read", "read", isReadOnly = true, parallelRead = { true }) {
            val first = ++reads == 1
            if (first == reverse) second.await()
            text(if (first) "first" else "second")
        })
        val receipts = mutableListOf<DurableStep>()
        durable = { receipt ->
            receipts += receipt
            if (receipt is DurableStep.Result) second.complete(Unit)
        }
        send = { when (it) {
            1 -> throw HttpException("too long", "context_length_exceeded", 400)
            2 -> List(2) { writeCall.copy(toolName = "read") }
            else -> text("done")
        } }
        completed(turn())
        val saved = reopen()
        val attempts = saved.originals.filterIsInstance<ModelAttempt>()
        val step = saved.originals.filterIsInstance<ModelStep>().first()
        assertEquals(listOf(step.id, step.id), attempts.take(2).map { it.stepId })
        val results = saved.originals.filterIsInstance<LocalResult>()
        val outputs = listOf(text("first"), text("second"))
        assertEquals(if (reverse) outputs.reversed() else outputs, results.map { it.output })
        assertEquals(outputs, saved.calls.values.map { it.result?.output })
        assertEquals(results.map { it.callId }, receipts.filterIsInstance<DurableStep.Result>().map { it.callId })
        assertEquals(2, receipts.count { it is DurableStep.Response })
        for (result in results) {
            val call = saved.calls.getValue(result.callId)
            val adopted = saved.originals.single { it.id == call.responseId } as ModelResponse
            assertEquals(attempts[1].id, adopted.attemptId)
            assertEquals(step.id, adopted.stepId)
            assertEquals(step.executionId, saved.originals.filterIsInstance<ExecutionStart>().single().id)
        }
    }

    @Test fun `explicit rejection recompiles the same step without draining new supplements`() = scenario {
        tools = listOf(write())
        var checks = 0
        validate = { checks++ }
        send = { when (it) {
            1 -> { live.commitSupplement(target, text("first"))!!; listOf(writeCall) }
            2 -> {
                live.commitSupplement(target, text("late"))!!
                throw HttpException("too long", "context_length_exceeded", 400)
            }
            else -> text("ok")
        } }
        completed(turn())
        val saved = reopen()
        assertEquals(3, checks)
        assertEquals(requests[1].drop(1), requests[2])
        assertEquals("first", requests[2].last().toText())
        assertEquals(text("late"), saved.returnedInputs.single().parts)
        assertEquals(1, saved.originals.filterIsInstance<HistoryInput>().size)
        assertEquals(2, saved.originals.filterIsInstance<ModelStep>().size)
        assertEquals(3, saved.originals.filterIsInstance<ModelAttempt>().size)
        submit("another question")
        completed(turn(b))
        assertEquals(1, requests.last().count { it.toText() == "first" })
        assertFalse(requests.last().any { it.toText() == "late" })
    }

    @Test fun `mixed marks can accumulate below preference`() = mixedLogs(30_000)
    @Test fun `mixed marks retire the preceding log under continuing pressure`() = mixedLogs(25_000)

    private fun mixedLogs(watermark: Int) = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(policy =
            ConversationContextPolicy(keepRecentAgentSteps = 0, triggerTokens = watermark, allowHandoff = false))) }
        report = { null }
        tools = listOf(Tool("workspace_shell", "build", isReadOnly = true) {
            text("log-${++reads}:" + "x".repeat(56_000))
        })
        send = { n ->
            if (n > 8) text("done") else buildList {
                val log = UIMessagePart.Tool("log$n", "workspace_shell", "{}")
                if (n % 2 == 1) add(log)
                if (n > 1) add(UIMessagePart.Tool("mark$n", SESSION_STATE,
                    """{"action":"processed","ref":"call:log${n - 1}"}"""))
                if (n % 2 == 0) add(log)
            }
        }
        val budgets = preparedTurn(settings, notes = true).drop(1)
        assertEquals(9, requests.size)
        assertEquals(8, reads)
        reopen()
        val saved = ContextHistory(chat)
        assertEquals(7, saved.work.processed.size)
        assertNull(saved.work.progressAt)
        val lastMoved = if (watermark == 30_000) 6 else 7
        assertEquals((1..lastMoved).map { "log$it" }.toSet(), saved.state.trimmed.map { it.toolCallId }.toSet())
        assertTrue(budgets.map { it.inputTokens }.toString(), budgets.all { it.inputTokens <= watermark })
        val reader = ConversationHistoryReader(database.archives, chat.id) { saved.modelBranch }
        for (i in 1..8) {
            val sent = requests[i].flatMap { it.getTools() }
            assertEquals(i - 1, sent.count { it.toolName == SESSION_STATE })
            assertEquals(1, sent.count { call -> call.output.any { it is UIMessagePart.Text && it.text.startsWith("log-$i:") } })
            val first = if (watermark == 30_000 && i % 2 == 0) i - 1 else i
            assertEquals((first..i).map { "log$it" }, sent.filter { call ->
                call.output.any { it is UIMessagePart.Text && it.text.startsWith("log-") }
            }.map { it.toolCallId })
            val ref = reader.search("log-$i:", tool = "workspace_shell").hits.single().ref
            assertTrue("log-$i:" in reader.read(ref, limit = 128).content)
        }
    }

    @Test fun `processed remains a judgement when calibrated input fits`() = markedPair(pressured = false)
    @Test fun `processed is a committed batch judgement not a new model step or permission`() = markedPair(pressured = true)

    private fun markedPair(pressured: Boolean) = scenario {
        if (pressured) report = { null } // no small synthetic input anchor on the deciding step
        val root = Files.createTempDirectory("processed-research").toFile()
        try {
            val journal = ContextJournal(backgroundScope, kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)) { root }
            journal.setEnabled(true)
            val settings = bindSettings()
            val policy = ConversationContextPolicy(keepRecentAgentSteps = 0, triggerTokens = 4000, allowHandoff = false)
            live.update { it.bindConfig(settings).copy(contextState = ConversationContext(policy = policy)) }
            val secret = "PRIVATE-PROCESSED-LOG"
            tools = listOf(Tool("workspace_shell", "test logs", isReadOnly = true) {
                reads++
                text(if (reads <= 2) secret.repeat(500) else "short")
            })
            fun shell(id: String) = UIMessagePart.Tool(id, "workspace_shell", "{}")
            send = { n -> when (n) {
                1 -> listOf(shell("wrong"), shell("searched"))
                2 -> listOf(shell("next"), writeCall.copy(toolName = SESSION_STATE,
                    input = """{"action":"processed","ref":"call:wrong,call:searched"}"""))
                else -> text("done")
            } }
            val budgets = preparedTurn(settings, notes = true, journal = journal)
            assertEquals(3, budgets.size)
            assertEquals(3, reads)
            val moved = if (pressured) 2 else 0
            assertEquals(moved, chat.contextState.trimmed.size)
            assertEquals(pressured, budgets.last().localTokens < budgets[1].localTokens)
            assertEquals(2 - moved, requests.last().flatMap { it.getTools() }.count { call ->
                call.output.any { it is UIMessagePart.Text && secret in it.text }
            })
            reopen()
            val h = ContextHistory(chat)
            assertEquals(2, h.work.processed.size)
            assertNull(h.work.progressAt)
            assertNull(h.work.prompt())
            val ref = h.work.processed.keys.first()
            val reader = ConversationHistoryReader(database.archives, chat.id) { h.modelBranch }
            assertTrue(secret in reader.read(ref, limit = 128).content)
            testScheduler.runCurrent()
            val records = root.listFiles()!!.flatMap { it.readLines() }
            assertFalse(records.any { secret in it || "call:wrong" in it })
            val events = records.map { kotlinx.serialization.json.Json.decodeFromString<ResearchRow>(it).event }
            assertEquals(listOf(10, 10, 10), events.filterIsInstance<ResearchEvent.Prepare>().map { it.policyVersion })
            assertEquals(2, events.filterIsInstance<ResearchEvent.Staged>().single().refs.size)
            assertEquals(2, events.filterIsInstance<ResearchEvent.Work>().single { it.use == WorkUse.COMMITTED }.processed.size)
            assertEquals(moved, events.filterIsInstance<ResearchEvent.Changes>().flatMap { it.items }.count {
                me.rerere.rikkahub.data.ai.context.UseSignal.PROCESSED in it.signals
            })
            assertEquals(3, events.filterIsInstance<ResearchEvent.Sample>().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `staged processed refs never survive a failed work commit or replay after reopening`() = scenario {
        val root = Files.createTempDirectory("processed-staged").toFile()
        try {
            val journal = ContextJournal(backgroundScope, kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)) { root }
            journal.setEnabled(true)
            val settings = bindSettings()
            live.update { it.bindConfig(settings) }
            tools = listOf(Tool("workspace_search", "search", isReadOnly = true) { text("no matches") })
            send = { n -> if (n == 1) listOf(UIMessagePart.Tool("query", "workspace_search", "{}"))
                else listOf(writeCall.copy(toolName = SESSION_STATE, input = """{"action":"processed","ref":"call:query"}""")) }
            var attempted = false
            fault = { value ->
                if (value.contextState.work.isNotEmpty()) {
                    attempted = true
                    throw IOException("work commit")
                }
            }
            assertTrue(runCatching { preparedTurn(settings, notes = true, journal = journal) }.isFailure)
            assertTrue(attempted)
            fault = {}
            reopen()
            assertTrue(ContextHistory(chat).work.processed.isEmpty())
            submit("continue")
            send = { text("ok") }
            preparedTurn(settings, notes = true, journal = journal)
            testScheduler.runCurrent()
            val events = root.listFiles()!!.flatMap { it.readLines() }.map {
                kotlinx.serialization.json.Json.decodeFromString<ResearchRow>(it).event
            }
            assertEquals(1, events.filterIsInstance<ResearchEvent.Staged>().size)
            assertTrue(events.filterIsInstance<ResearchEvent.Work>().none { it.processed.isNotEmpty() })
            assertTrue(ContextHistory(chat).work.processed.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `research follows durable decisions replacements and a bounded read without copying evidence`() = scenario {
        val root = Files.createTempDirectory("decision-research").toFile()
        try {
            val journal = ContextJournal(backgroundScope, kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)) { root }
            journal.setEnabled(true)
            val settings = bindSettings()
            live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
                policy = ConversationContextPolicy(enabled = false))) }
            fun note(input: String) = writeCall.copy(toolName = SESSION_STATE, input = input)
            val secret = "PRIVATE-NOTE-AND-PATH-/tmp/result.txt"
            send = { n -> when (n) {
                1 -> listOf(note("""{"action":"decide","scope":"$secret","source":"last_user","confirmed":"investigate"}"""))
                2 -> listOf(note("""{"action":"update","progress":"$secret"}"""))
                3 -> {
                    val earlier = ContextHistory(chat).work.decisions.keys.single()
                    listOf(note("""{"action":"decide","target":"$earlier","scope":"updated","source":"last_user","confirmed":"investigate"}"""))
                }
                4 -> listOf(UIMessagePart.Tool("payload", "workspace_read_file", """{"path":"$secret"}"""))
                5 -> {
                    val ref = ConversationHistoryReader(database.archives, chat.id) { ContextHistory(chat).modelBranch }
                        .search("", tool = "workspace_read_file").hits.single().ref
                    listOf(UIMessagePart.Tool("recall", "conversation_history", """{"action":"read","ref":"$ref","offset":4,"limit":64}"""))
                }
                else -> text("done")
            } }
            tools = listOf(Tool("workspace_read_file", "read", isReadOnly = true) { text(secret.repeat(100)) })
            preparedTurn(settings, notes = true, journal = journal)
            testScheduler.runCurrent()
            val records = root.listFiles()!!.flatMap { it.readLines() }
            assertFalse(records.any { secret in it || "investigate" in it || "workspace_read_file" in it })
            val events = records.map { kotlinx.serialization.json.Json.decodeFromString<ResearchRow>(it).event }
            val notes = events.filterIsInstance<ResearchEvent.Work>()
            val committed = notes.filter { it.use == WorkUse.COMMITTED }
            assertEquals(3, committed.size)
            assertEquals(committed.first().decisionId, committed.last().replaces)
            val last = notes.filter { it.use == WorkUse.INCLUDED && it.decisionId != null }.last()
            assertEquals(committed.last().decisionId, last.decisionId)
            assertNotNull(last.source)
            val read = events.filterIsInstance<ResearchEvent.Read>().single()
            assertEquals(64, read.length)
            assertEquals(4, read.offset)
            assertTrue(read.total > 2000)
            assertTrue(requests.last().any { secret in it.toText() })
            assertEquals(6, requests.size)
            assertEquals(6, events.filterIsInstance<ResearchEvent.Sample>().size)
            assertTrue(events.filterIsInstance<ResearchEvent.Choice>().all { it.reason == ResearchCode.DISABLED })
            assertTrue(reopen().originals.filterIsInstance<ModelResponse>().any { it.id == read.originalId })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `durable accepted receipt without the work commit cannot create a decision on restart`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        send = { listOf(writeCall.copy(toolName = SESSION_STATE,
            input = """{"action":"decide","scope":"draft phase only","source":"last_user","confirmed":"investigate"}""")) }
        var failed = false
        fault = { value ->
            if (value.contextState.work.isNotEmpty()) {
                failed = true
                throw IOException("work commit")
            }
        }
        assertTrue(runCatching { preparedTurn(settings, notes = true) }.isFailure)
        assertTrue(failed)
        assertEquals(1, requests.size)
        assertTrue(ContextHistory(chat).work.decisions.isEmpty())
        fault = {}
        assertEquals(LocalResult.Outcome.SUCCESS, reopen().calls.values.single().result?.outcome)
        assertTrue(chat.contextState.work.isEmpty())
        submit("continue")
        send = { text("ok") }
        preparedTurn(settings, notes = true)
        assertFalse("draft phase only" in requests.last().toString())
        assertEquals(2, requests.size)
    }

    @Test fun `scoped decisions survive a phase and switch with their own evidence not the old phase task`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        fun note(input: String) = writeCall.copy(toolName = SESSION_STATE, input = input)
        send = { n -> when (n) {
            1 -> text("Plan B: offline preview, no OCR. Plan A: online preview.")
            2 -> {
                val plan = ContextHistory(chat).modelBranch.last { "Plan B:" in it.toText() }.bodyRef()
                listOf(note("""{"action":"decide","scope":"preview","source":"last_user","basis":"$plan","confirmed":"Plan B: offline preview, no OCR"}"""))
            }
            4 -> listOf(
                note("""{"action":"decide","scope":"billing","source":"last_user","confirmed":"Count all retries"}"""),
                note("""{"action":"update","progress":"draft only","confirmed":"no edits this time","source":"last_user"}"""),
            )
            5 -> listOf(note("""{"action":"end_phase"}"""))
            else -> text("ok")
        } }
        preparedTurn(settings, notes = true)
        submit("对，是 B")
        preparedTurn(settings, notes = true)
        val first = ContextHistory(chat).work.decisions.values.single()
        assertNotNull(first.basis)
        assertNotEquals(first.basis, first.source)
        submit("Count all retries; no edits this time")
        preparedTurn(settings, notes = true)
        val both = reopen()
        val h = ContextHistory(chat)
        val second = h.work.decisions.values.single { it.id != first.id }
        assertNull(h.work.task.confirmed)
        assertNull(h.work.task.progress)
        val copy = chat.fork(both.id, emptySet()) { it }!!
        assertEquals(h.work.decisions, ContextHistory(copy).work.decisions)
        fun snapshot() = requests.last().filter { it.isSynthetic }.joinToString { it.toText() }
        val other = bindSettings(model.copy(modelId = "other-model"))
        submit("continue")
        preparedTurn(other, notes = true)
        assertTrue(first.text in snapshot() && second.text in snapshot())
        assertFalse("draft only" in snapshot() || "no edits this time" in snapshot())
        // The first synthetic message is normally the system prompt, not the decision.
        fun prefix() = requests.last().let { rows ->
            val start = rows.indexOfFirst { it.isSynthetic && first.id in it.toText() }
            val end = rows.indexOfFirst { it.isSynthetic && second.id in it.toText() }
            assertTrue(start > 0 && end > start)
            rows.take(end + 1).map { Triple(it.id, it.role, it.parts) }
        }
        val baseline = prefix()
        submit("progress?")
        send = { if (it == 8) listOf(note("""{"action":"update","open":"check the new evidence"}""")) else text("ok") }
        preparedTurn(other, notes = true)
        assertEquals(baseline, prefix())
        assertTrue("check the new evidence" in snapshot())
        submit("Use local OCR only")
        send = { if (it == 10) listOf(note("""{"action":"decide","target":"${first.id}","scope":"preview","source":"last_user","confirmed":"Use local OCR only"}""")) else text("ok") }
        preparedTurn(other, notes = true)
        reopen()
        val replacement = ContextHistory(chat).work.decisions.values.single { it.id != second.id }
        assertEquals(first.id, replacement.target)
        assertTrue(first.text !in snapshot() && second.text in snapshot() && replacement.text in snapshot())
        submit("Withdraw the retry decision")
        send = { if (it == 12) listOf(
            note("""{"action":"revoke","target":"${second.id}","source":"last_user","reason":"withdrawn"}"""),
            note("""{"action":"expire","target":"${replacement.id}","reason":"preview work ended"}"""),
        ) else text("ok") }
        preparedTurn(other, notes = true)
        reopen()
        assertTrue(ContextHistory(chat).work.decisions.isEmpty())
        assertTrue(first.text !in snapshot() && second.text !in snapshot() && replacement.text !in snapshot())
        assertEquals(13, requests.size)
    }

    @Test fun `a separate progress update costs a real main step but a parallel update does not`() = scenario {
        val read = writeCall.copy(toolName = "read")
        val note = writeCall.copy(toolName = SESSION_STATE, toolCallId = "note",
            input = """{"action":"update","progress":"inspect the second log"}""")
        tools = listOf(Tool("read", "read", isReadOnly = true) { reads++; text("same evidence") })
        suspend fun replay(parallel: Boolean): Int {
            val settings = bindSettings()
            live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
                policy = ConversationContextPolicy(enabled = false, triggerTokens = 272_000))) }
            val start = requests.size
            send = { when (it - start) {
                1 -> if (parallel) listOf(read, note) else listOf(read)
                2 -> if (!parallel) listOf(note) else text("done")
                else -> text("done")
            } }
            val budgets = preparedTurn(settings, notes = true)
            val count = if (parallel) 2 else 3
            assertEquals(count, requests.size - start)
            assertEquals(count, live.mainInputs.feedback!!.steps)
            assertEquals(budgets.map { it.localTokens }, live.mainInputs.samples.map { it.local })
            assertTrue(requests.last().any { it.isSynthetic && "inspect the second log" in it.toText() })
            assertTrue(requests.last().toString().contains("same evidence"))
            assertTrue(budgets.last().comparison!!.selected.reuse.common!! > 0)
            assertTrue(budgets.last().costs!!.promptsAndMemory > budgets.first().costs!!.promptsAndMemory)
            assertTrue(chat.contextState.records.isEmpty())
            return budgets.sumOf { it.localTokens }
        }
        val together = replay(true)
        open()
        submit("investigate")
        val separate = replay(false)
        assertTrue(separate > together)
        assertEquals(2, reads)
    }

    @Test fun `progress nudge refs work directly for batch processed and activate beside the next read`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(policy =
            ConversationContextPolicy(enabled = false))) }
        tools = listOf(Tool("read", "read", isReadOnly = true) { text("evidence ${++reads}") })
        fun read(n: Int) = UIMessagePart.Tool("read$n", "read", "{}")
        var refs = emptyList<String>()
        send = { n -> when (n) {
            in 1..6 -> listOf(read(n))
            7 -> {
                val note = requests.last().single { it.isSynthetic && PROGRESS_HINT in it.toText() }.toText()
                refs = Regex("t:[a-f0-9]{20}").findAll(note).map { it.value }.toList()
                assertEquals(3, refs.size)
                listOf(read(n), UIMessagePart.Tool("done", SESSION_STATE,
                    """{"action":"processed","ref":"${refs.drop(1).joinToString(",")}"}"""),
                    UIMessagePart.Tool("keep", SESSION_STATE, """{"action":"activate","ref":"${refs.first()}"}"""))
            }
            else -> text("done")
        } }
        assertEquals(8, preparedTurn(settings, notes = true).size)
        assertEquals(7, reads)
        reopen()
        val saved = ContextHistory(chat)
        assertEquals(refs.drop(1).toSet(), saved.work.processed.keys)
        assertEquals(setOf(refs.first()), saved.work.active)
        val reader = ConversationHistoryReader(database.archives, chat.id) { saved.modelBranch }
        for ((i, ref) in refs.withIndex()) assertTrue("evidence ${6 - i}" in reader.read(ref).content)
        assertFalse(PROGRESS_HINT in saved.branch.toString())
    }

    @Test fun `progress nudge is measured only after six exploration batches across turns and not written to chat`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings).copy(contextState = ConversationContext(
            policy = ConversationContextPolicy(enabled = false))) }
        tools = listOf(Tool("read", "read", isReadOnly = true) { text("investigation evidence ${++reads}") })
        val read = writeCall.copy(toolName = "read")
        send = { n -> when (n) {
            1 -> listOf(read, read.copy(toolCallId = "parallel"))
            2, 3, 4, 5, 8, 10 -> listOf(read)
            9 -> listOf(writeCall.copy(toolName = SESSION_STATE, input = """{"action":"view"}"""))
            else -> text("ok")
        } }
        preparedTurn(settings, notes = true)
        reopen()
        submit("just chatting")
        preparedTurn(settings, notes = true)
        submit("continue investigation")
        val budgets = preparedTurn(settings, notes = true)
        assertEquals(4, budgets.size)
        assertEquals(5, live.mainInputs.samples.size) // one after reopen, then four, including the control-only step
        assertEquals(budgets.map { it.localTokens }, live.mainInputs.samples.takeLast(4).map { it.local })
        assertNull(live.mainInputs.feedback) // adaptive is not an implicit 1M preference
        assertTrue(budgets[1].canSendChat)
        assertEquals(8, reads)
        assertEquals(listOf(9), requests.mapIndexedNotNull { i, messages ->
            (i + 1).takeIf { messages.any { it.isSynthetic && PROGRESS_HINT in it.toText() } }
        })
        assertEquals(1, requests[8].count { PROGRESS_HINT in it.toText() })
        assertTrue("investigation evidence 7" in requests[8].toString())
        reopen()
        assertFalse(PROGRESS_HINT in ContextHistory(chat).branch.toString())
        assertTrue(chat.contextState.records.isEmpty())
        assertTrue(chat.contextState.work.isEmpty())
    }

    @Test fun `adopted supplement supports both refs but regeneration cannot see it or the task decision`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        tools = listOf(Tool("read", "read", isReadOnly = true) {
            live.commitSupplement(target, text("Keep Android 16 compatibility"))!!
            text("result")
        })
        fun note(input: String) = writeCall.copy(toolName = SESSION_STATE, input = input)
        send = { when (it) {
            1 -> listOf(writeCall.copy(toolName = "read"),
                note("""{"action":"update","confirmed":"opening","source":"last_user"}"""))
            2 -> listOf(note("""{"action":"update","confirmed":"new constraint","source":"last_user"}"""))
            3 -> {
                val ref = ContextHistory(chat).modelBranch.last { it.personalInput }.bodyRef()
                listOf(note("""{"action":"decide","scope":"release","confirmed":"Keep Android 16 compatibility","source":"$ref"}"""))
            }
            else -> text("ok")
        } }
        preparedTurn(settings, notes = true)
        assertEquals(4, live.mainInputs.samples.size)
        reopen()
        assertTrue(live.mainInputs.samples.isEmpty())
        val h = ContextHistory(chat)
        assertEquals(h.branch.first().bodyRef(), h.state.work.first().patch.source)
        val adopted = h.modelBranch.single { it.originalSite?.supplement == true }
        assertEquals(adopted.bodyRef(), h.work.task.source)
        assertEquals(adopted.bodyRef(), h.work.decisions.values.single().source)
        val hidden = h.applyCommand(ContextCommand(adopted.id, h.statusFor(adopted.id)!!.version, ContextAction.EXCLUDE), null)
        assertTrue(hidden.work.decisions.isEmpty())
        assertFalse("Android 16" in ContextProjection(hidden).render().toString())
        preparedTurn(settings, notes = true, regenerate = chat.replyNode!!.id)
        assertEquals(5, requests.size)
        assertFalse("Android 16" in requests.last().toString())
        assertTrue(ContextHistory(chat).work.decisions.isEmpty())
    }

    @Test fun `real compiler transforms and meters a supplement without publishing it to maintenance`() = scenario {
        val settings = bindSettings()
        live.update { it.bindConfig(settings) }
        val before = ContextHistory(chat)
        val opening = before.statusFor(before.branch.single().id)!!
        val once = before.applyCommand(ContextCommand(opening.messageId, opening.version, ContextAction.NEXT), null)
        live.commitContext(before, once.state, requireIdle = true)
        val file = java.nio.file.Files.createTempFile("supplement", ".txt").toFile()
        val content = "isolated log ".repeat(400)
        val doc = log.copy(url = file.toPath().toUri().toString())
        try {
            file.writeText(content)
            val measured = mutableListOf<Int>()
            val delivered = mutableListOf<List<UIMessage>>()
            val read = Tool("read", "read", isReadOnly = true) {
                live.commitSupplement(target, text("Android 16") + doc)!!
                text("result")
            }
            send = { if (it == 1) listOf(
                writeCall.copy(toolName = "read"),
                writeCall.copy(toolName = SESSION_STATE, input = """{"action":"update","progress":"read completed","confirmed":"opening","source":"last_user"}"""),
                writeCall.copy(toolName = REQUEST_COMPACTION, input = """{"reason":"finish","focus":"logs"}"""),
            ) else if (it == 2) listOf(writeCall.copy(toolName = SESSION_STATE,
                input = """{"action":"update","confirmed":"constraint applied","source":"last_user"}"""))
            else text("summary") }
            tools = listOf(read)
            preparedTurn(settings, notes = true) { step, budget, history ->
                assertEquals(delivered.size >= 2, history.branch.any { "Android 16" in it.toText() })
                assertTrue(history.units(opening.messageId).single().temporary)
                val bound = history.liveRetain.single().replyId
                assertEquals(if (delivered.isEmpty()) null else chat.answer.id, bound)
                measured += budget.localTokens
                delivered += step.messages
            }
            assertEquals(3, delivered.size)
            assertEquals(delivered, requests)
            for (request in delivered.drop(1)) {
                assertEquals(1, request.count { content in it.toText() })
                val wire = ContextBaselineWorkloads.captureWireBody(a, StepRequest(request, TextGenerationParams(model)))
                assertTrue("Android 16" in wire && content in wire)
            }
            assertTrue(measured[1] > measured.first() + 500)
            val stored = reopen()
            assertEquals(doc, stored.originals.filterIsInstance<HistoryInput>().single().parts.last())
            val history = ContextHistory(chat)
            val applied = stored.originals.filterIsInstance<HistoryInput>().single()
            assertTrue(history.state.retain.isEmpty())
            assertEquals(listOf(opening.messageId, applied.id, applied.id),
                stored.originals.filterIsInstance<ModelResponse>().map { it.replayInput })
            assertEquals("read completed", history.work.task.progress)
            assertEquals(history.branch.first().bodyRef(), chat.contextState.work.first().patch.source)
            assertEquals(history.byId.getValue(applied.id).bodyRef(), history.work.task.source)
            assertEquals("constraint applied", history.work.task.confirmed)
            val copy = chat.fork(stored.id, emptySet()) { "file:///another.txt" }!!
            assertEquals(history.work.task, ContextHistory(copy).work.task)
            val hidden = history.applyCommand(ContextCommand(applied.id, history.statusFor(applied.id)!!.version,
                ContextAction.EXCLUDE), null)
            assertEquals("opening", hidden.work.task.confirmed)
            val projected = ContextProjection(hidden).render().requestHistory().toString()
            assertFalse("Android 16" in projected || "constraint applied" in projected)
            assertTrue(stored.calls.values.all { it.result?.outcome == LocalResult.Outcome.SUCCESS })
        } finally {
            file.delete()
        }
    }

    @Test fun `crash after a write before receipt retains durable unknown and ignores late result`() = scenario {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        tools = listOf(write().copy(execute = {
            writes++
            entered.complete(Unit)
            release.await()
            text("late result")
        }))
        send = { listOf(writeCall) }
        val old = live
        val worker = async { turn() }
        entered.await()
        val original = target
        // No orderly terminal flush. A new owner sees only what SQLite acknowledged.
        val saved = reopen()
        assertTrue(saved.calls.values.single().unknown)
        assertEquals(AssistantStopReason.ERROR, saved.settlement!!.reason)
        assertNull(live.commitSupplement(original, text("old execution")))
        assertFalse(live === old)
        release.complete(Unit)
        assertTrue(worker.await() is TurnOutcome.Failed)
        assertEquals(saved, reopen())
        assertEquals(1, writes)
    }

    @Test fun `capability revoked during dispatch barrier never reaches tool`() = scenario {
        var allowed = true
        tools = listOf(write().copy(approvalPolicy = {
            if (allowed) ApprovalGate.Requirement.Allow else ApprovalGate.Requirement.Reject("revoked")
        }))
        fault = { if (it.replyNode?.selectedCandidate?.originals?.lastOrNull() is CallDispatch) allowed = false }
        send = { if (it == 1) listOf(writeCall) else text("denied") }
        completed(turn())
        assertEquals(0, writes)
        assertEquals(LocalResult.Outcome.DENIED, reopen().calls.values.single().result!!.outcome)
    }

    @Test fun `identical tool retry has independent local identity and cannot adopt failed result`() = scenario {
        tools = listOf(Tool("read", "read", isReadOnly = true) {
            if (++reads == 1) error("private failure")
            emptyList()
        })
        send = { if (it <= 2) listOf(writeCall.copy(toolName = "read")) else text("ok") }
        completed(turn())
        val calls = reopen().calls.values.toList()
        assertEquals(2, reads)
        assertNotEquals(calls[0].declaration.id, calls[1].declaration.id)
        assertEquals(LocalResult.Outcome.FAILED, calls[0].result!!.outcome)
        assertFalse(calls[0].result.toString().contains("private failure"))
        assertEquals(LocalResult.Outcome.SUCCESS, calls[1].result!!.outcome)
        assertTrue(calls[1].result!!.output.isEmpty())
    }

    @Test fun `switching away while a response is in flight returns the hidden inbox and rejects stale callbacks`() = scenario {
        completed(turn())
        val node = chat.replyNode!!.id
        val previous = chat.answer
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        tools = listOf(write())
        send = {
            entered.complete(Unit)
            release.await()
            listOf(writeCall)
        }
        val worker = async { turn(regenerate = node) }
        entered.await()
        val old = target
        live.commitSupplement(old, text("mine") + log)!!
        live.update { it.selectBranch(node, 0) }
        live.flush()
        assertNull(live.commitSupplement(old, text("too late")))
        release.complete(Unit)
        assertTrue(worker.await() is TurnOutcome.Failed)
        assertEquals(previous, reopen())
        val hidden = chat.replyNode!!.candidates!!.last()
        assertEquals(old.replyId, hidden.id)
        assertEquals(text("mine") + log, hidden.returnedInputs.single().parts)
        assertEquals(AssistantStopReason.CANCELLED, hidden.settlement!!.reason)
        assertTrue(hidden.calls.isEmpty())
        assertEquals(0, writes)
    }

    @Test fun `a later model step sees only its own newly selected inputs and regeneration starts clean`() = scenario {
        tools = listOf(write())
        send = { if (it <= 2) listOf(writeCall) else text("answer") }
        beforeRequest = {
            if (requests.size < 2) live.commitSupplement(target, text("extra ${requests.size}"))!!
        }
        completed(turn())
        val previous = reopen()
        assertEquals(listOf(0, 1, 1), previous.originals.filterIsInstance<ModelStep>().map { it.supplements.size })
        assertEquals(listOf("extra 0", "extra 1"), requests[2].map { it.toText() }.filter { it.startsWith("extra") })
        val node = chat.replyNode!!.id
        completed(turn(regenerate = node))
        assertFalse(requests.last().any { it.toText().startsWith("extra") })
        live.update { it.selectBranch(node, 0) }
        live.flush()
        assertEquals(previous, reopen())
        submit("next")
        completed(turn())
        assertEquals(listOf("extra 0", "extra 1"), requests.last().map { it.toText() }.filter { it.startsWith("extra") })
    }

    private fun deleteProposal(id: Uuid): ConversationAction.Delete {
        val args = kotlinx.serialization.json.buildJsonObject {
            put("action", kotlinx.serialization.json.JsonPrimitive("delete"))
            put("messageId", kotlinx.serialization.json.JsonPrimitive(id.toString()))
        }
        return parseDebugCommand(args, chat) { null }.action as ConversationAction.Delete
    }

    @Test fun `delete confirmation cannot erase later approval continuation or shared material`() = scenario {
        tools = listOf(write(true))
        send = { if (it == 1) listOf(writeCall) else text("adopted") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val id = chat.answer.id
        val proposal = deleteProposal(id)
        val web = ConversationAction.Delete(id, chat.toDto().selectionStateVersion)
        assertEquals(proposal, web)
        val extra = live.commitSupplement(target, text("attached") + log)!!
        val beforeApproval = deleteProposal(id)
        val card = chat.pendingToolCalls.single()
        assertTrue(engine.resolveToolApproval(live, card.approvalId, approve) {
            assertFalse(live.deleteMessage(beforeApproval))
            completed(turn(claim = it))
        })
        val done = reopen()
        assertEquals(id, done.id)
        assertTrue(extra.input in done.originals)
        assertEquals(2, done.originals.filterIsInstance<ModelResponse>().size)
        assertNotEquals(proposal, deleteProposal(id))
        fault = { error("stale delete must not reach storage") }
        assertFalse(live.deleteMessage(web))
        assertFalse(live.deleteMessage(beforeApproval))
        assertEquals(done, chat.answer)
        assertEquals(done, database.repo.getConversationById(chat.id)!!.answer)
        fault = {}
        assertEquals(done, reopen())
        assertEquals(2, requests.size)
        assertEquals(1, writes)
        assertTrue(database.repo.hasFileReference(log.url))
    }

    @Test fun `pending add edit and withdrawal invalidate delete without context changes`() = scenario {
        tools = listOf(buildAskUserTool())
        send = { listOf(ask) }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val id = chat.answer.id
        val revision = live.revisions.value
        val before = revision.conversation.toDto()
        val empty = deleteProposal(id)
        val added = live.commitSupplement(target, text("draft") + log)!!
        assertEquals(before.messages.last().contextStatus?.version, chat.toDto().messages.last().contextStatus?.version)
        val committed = ConversationStreamState(live.revisions.value, null, false, false, false)
        val delta = checkNotNull(committed.commitSince(revision, keepPreview = false)).delta
        assertNotEquals(before.selectionStateVersion, delta.selectionStateVersion)
        assertEquals(chat.toDto().selectionStateVersion, delta.selectionStateVersion)
        assertNotEquals(empty, deleteProposal(id))
        assertFalse(live.deleteMessage(empty))
        assertFalse(live.deleteMessage(ConversationAction.Delete(id, before.selectionStateVersion)))
        val original = deleteProposal(id)
        val edited = live.commitSupplement(target, text("changed") + log, added)!!
        assertNotEquals(original, deleteProposal(id))
        assertFalse(live.deleteMessage(original))
        assertEquals(edited, database.repo.getConversationById(chat.id)!!.answer.pending.single())
        assertTrue(database.repo.hasFileReference(log.url))
        val latest = deleteProposal(id)
        assertNotNull(live.commitSupplement(target, null, edited))
        assertNotEquals(latest, deleteProposal(id))
        assertFalse(live.deleteMessage(latest))
        assertTrue(reopen().pending.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test fun `displaced prefix allows explicit recall of only the owned pending revision after restart`() = scenario {
        completed(turn())
        submit("Q2")
        completed(turn())
        submit("Q3")
        tools = listOf(buildAskUserTool())
        send = { listOf(ask) }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val owner = target
        val saved = live.commitSupplement(owner, text("draft") + log)!!
        val current = live.commitSupplement(owner, text("updated") + log, saved)!!
        val q1 = chat.messageNodes[0]
        val q2 = chat.messageNodes[2]
        live.update { it.editMessage(q1.selectedId, text("Q1b")).selectBranch(q1.id, 0) }
        live.update { it.editMessage(q2.selectedId, text("Q2b")) }
        assertNull(chat.supplementTarget())
        live.update { checkNotNull(it.deleteMessage(q1.selectedId)).selectBranch(q2.id, 0) }
        live.flush()
        reopen()
        assertNull(chat.supplementTarget())
        val item = chat.supplements().single()
        assertEquals(SupplementState.WAITING, item.state)
        assertNull(item.editable)
        assertNull(live.commitSupplement(owner, text("cannot edit"), current))
        assertNull(live.commitSupplement(owner, null, saved))
        val recall = checkNotNull(item.recall)
        suspend fun applyRecall(action: ConversationAction.Supplement) =
            ConversationTurnCoordinator.supplement(sessions, { error("no dispatch") }, action)
        assertNull(applyRecall(recall.copy(previous = saved)))
        assertNull(applyRecall(recall.copy(target = owner.copy(replyId = Uuid.random()))))
        assertNull(applyRecall(recall.copy(parts = text("not an edit"))))
        assertEquals(current, applyRecall(recall))
        assertNull(applyRecall(recall))
        assertTrue(reopen().pending.single().returned)
        val returned = chat.supplements().single()
        assertEquals(SupplementState.UNSENT, returned.state)
        assertEquals(text("updated") + log, returned.input.parts)
        assertTrue(database.repo.hasFileReference(log.url))
        assertTrue(live.inbox.state.value.items.isEmpty())
        assertEquals(3, requests.size)
    }

    @Test fun `delete targets the confirmed candidate and leaves sibling attachment references intact`() = scenario {
        completed(turn())
        val node = chat.messageNodes.first()
        live.update { it.editMessage(node.selectedId, text("one") + log) }
        val first = chat.messageNodes.first().selectedId
        val before = deleteProposal(first)
        live.update { it.editMessage(first, text("two") + log) }
        val second = chat.messageNodes.first().selectedId
        live.flush()
        assertFalse(live.deleteMessage(before))
        live.update { it.selectBranch(node.id, 1) }
        live.flush()
        assertFalse(live.deleteMessage(before))
        val fresh = deleteProposal(first)
        val active = launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        live.setJob(active)
        try {
            assertFalse(live.deleteMessage(before))
            assertFalse(live.deleteMessage(fresh))
            assertTrue(active.isActive)
        } finally {
            active.cancelAndJoin()
            live.setJob(null)
        }
        live.update { it.copy(title = "unrelated title") }
        assertTrue(live.deleteMessage(fresh))
        assertFalse(live.deleteMessage(fresh))
        reopen()
        assertEquals(listOf(node.selectedId, second), chat.messageNodes.first().candidates!!.map { it.id })
        assertTrue(database.repo.hasFileReference(log.url))
        assertEquals(1, requests.size)
    }

    @Test fun `explicit recall defeats later branch restoration and cannot withdraw a committed step`() = scenario {
        tools = listOf(write(true))
        send = { if (it == 1) listOf(writeCall) else text("continued") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val node = chat.messageNodes.first()
        val owner = target
        val keep = live.commitSupplement(owner, text("keep"))!!
        val pending = live.commitSupplement(owner, text("recall") + log)!!
        live.update { it.editMessage(node.selectedId, text("temporarily hidden")) }
        val held = chat.supplements().map { checkNotNull(it.recall) }
        assertEquals(pending, live.commitSupplement(held.last()))
        live.update { it.selectBranch(node.id, 0) }
        live.flush()
        assertEquals(keep, chat.supplements().first().editable)
        assertTrue(engine.resolveToolApproval(live, chat.pendingToolCalls.single().approvalId, approve) {
            completed(turn(claim = it))
        })
        assertEquals(2, requests.size)
        assertEquals(1, requests.last().count { it.toText() == "keep" })
        assertFalse(requests.last().any { it.toText() == "recall" })
        assertNull(live.commitSupplement(held.first()))
        assertEquals(listOf(keep.input), reopen().originals.filterIsInstance<HistoryInput>())
        assertEquals(SupplementState.UNSENT, chat.supplements().single().state)
    }

    @Test fun `truncation confirms hidden candidates and pending revisions even after switching back`() = scenario {
        tools = listOf(buildAskUserTool())
        send = { listOf(ask) }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val question = chat.messageNodes.first().selectedId
        val reply = chat.messageNodes.last()
        val originalScope = checkNotNull(chat.regenerateScope(question))
        val restored = chat.editMessage(reply.selectedId, text("another answer")).selectBranch(reply.id, 0)
        assertEquals(reply.selectedId, restored.messageNodes.last().selectedId)
        assertNotEquals(originalScope, restored.regenerateScope(question))
        val pending = checkNotNull(live.commitSupplement(target, text("after confirmation")))
        val beforeEdit = checkNotNull(chat.regenerateScope(question))
        assertNotEquals(originalScope, beforeEdit)
        live.commitSupplement(target, text("updated"), pending)!!
        assertFalse(ConversationTurnCoordinator.startRegenerate(
            session = live, messageId = question, expectedScope = beforeEdit,
            launchJob = { error("stale confirmation claimed job") },
            runTurn = { _, _, _ -> error("stale confirmation dispatched") },
        ))
        assertEquals(text("updated"), chat.supplements().single().input.parts)
        assertEquals(1, requests.size)
    }

    @Test fun `stale user regenerate cannot truncate appended turns or cancel active successor while normal regenerates work`() = scenario {
        send = { text("A$it") }
        completed(turn())
        val q1Id = chat.messageNodes[0].selectedId
        val a1Id = chat.messageNodes[1].selectedId
        val staleScope = checkNotNull(chat.regenerateScope(q1Id))

        // 1. Another client appends Q2/A2 -> old confirmation for Q1 must reject without truncating or dispatching!
        submit("Q2")
        completed(turn())
        assertEquals(4, chat.messageNodes.size)
        val beforeCalls = requests.size
        var dispatches = 0
        val rejectedStale = ConversationTurnCoordinator.startRegenerate(
            session = live,
            messageId = q1Id,
            expectedScope = staleScope,
            launchJob = { block -> launch(start = CoroutineStart.LAZY) { block() } },
            runTurn = { _, nodeId, _ -> dispatches++; completed(turn(regenerate = nodeId)) },
        )
        assertFalse(rejectedStale)
        assertEquals(4, chat.messageNodes.size)
        assertEquals(beforeCalls, requests.size)
        assertEquals(0, dispatches)

        // 2. While a successor generation job is running, even a fresh-scope regenerate MUST NOT cancel it!
        val currentQ1Scope = checkNotNull(chat.regenerateScope(q1Id))
        val gate = CompletableDeferred<Unit>()
        val successor = launch(start = CoroutineStart.LAZY) { gate.await() }
        live.setJob(successor, cancelPrevious = false)
        assertTrue(successor.isActive)
        val rejectedBusy = ConversationTurnCoordinator.startRegenerate(
            session = live,
            messageId = q1Id,
            expectedScope = currentQ1Scope,
            launchJob = { block -> launch(start = CoroutineStart.LAZY) { block() } },
            runTurn = { _, nodeId, _ -> dispatches++; completed(turn(regenerate = nodeId)) },
        )
        assertFalse(rejectedBusy)
        assertTrue("Active successor job must NOT be cancelled", successor.isActive)
        assertEquals(4, chat.messageNodes.size)
        assertEquals(0, dispatches)
        gate.complete(Unit)
        successor.join()

        // 3. Normal assistant regenerate at A1 creates a sibling candidate without truncating Q2/A2.
        val a1Scope = checkNotNull(chat.regenerateScope(a1Id))
        assertTrue(ConversationTurnCoordinator.startRegenerate(
            session = live,
            messageId = a1Id,
            expectedScope = a1Scope,
            launchJob = { block -> launch(start = CoroutineStart.LAZY) { block() } },
            runTurn = { _, nodeId, _ -> dispatches++; completed(turn(regenerate = nodeId)) },
        ))
        live.getJob()?.join()
        assertEquals(1, dispatches)
        assertEquals(4, chat.messageNodes.size)
        assertEquals(2, chat.messageNodes[1].candidates!!.size)
        assertEquals(1, chat.messageNodes[1].selectIndex)

        // 4. Normal user regenerate at Q1 with fresh scope truncates Q2/A2 and generates a new reply.
        val freshQ1Scope = checkNotNull(chat.regenerateScope(q1Id))
        assertTrue(ConversationTurnCoordinator.startRegenerate(
            session = live,
            messageId = q1Id,
            expectedScope = freshQ1Scope,
            launchJob = { block -> launch(start = CoroutineStart.LAZY) { block() } },
            runTurn = { _, nodeId, _ -> dispatches++; completed(turn(regenerate = nodeId)) },
        ))
        live.getJob()?.join()
        assertEquals(2, dispatches)
        assertEquals(2, chat.messageNodes.size)
        assertEquals("A4", chat.messageNodes[1].currentMessage.toText())
    }

    @Test fun `orphan first-node consecutive-assistant and deleted-question histories reject regenerate safely without hijacking`() = scenario {
        send = { text("A$it") }
        completed(turn())
        submit("Q2")
        completed(turn())
        val q1Id = chat.messageNodes[0].selectedId
        val a1Id = chat.messageNodes[1].selectedId
        val q2Id = chat.messageNodes[2].selectedId
        val a2Id = chat.messageNodes[3].selectedId

        // 1. Delete Q2 -> consecutive assistants [Q1, A1, A2(questionRemoved=true)].
        val afterDeleteQ2 = checkNotNull(chat.deleteMessage(q2Id))
        assertEquals(3, afterDeleteQ2.messageNodes.size)
        assertTrue(afterDeleteQ2.messageNodes[2].selectedCandidate!!.questionRemoved)
        assertNull(afterDeleteQ2.regenerateScope(a2Id))
        assertNotNull(afterDeleteQ2.regenerateScope(a1Id))
        // replyTargetOf for regenerating A2's node must never hijack A1 as continuedMessageId!
        val a2Target = replyTargetOf(afterDeleteQ2, afterDeleteQ2.messageNodes[2].id)
        assertEquals(afterDeleteQ2.messageNodes[2].id, a2Target.nodeId)
        assertNull(a2Target.continuedMessageId)

        // 2. Delete Q1 -> first node is assistant [A1(questionRemoved=true), A2(questionRemoved=true)].
        val firstAssistant = checkNotNull(afterDeleteQ2.deleteMessage(q1Id))
        assertEquals(2, firstAssistant.messageNodes.size)
        assertNull(firstAssistant.regenerateScope(a1Id))
        assertNull(firstAssistant.regenerateScope(a2Id))
        // Viewing, copying and DTO conversion continue working cleanly.
        assertEquals("A1", firstAssistant.messageNodes[0].currentMessage.toText())
        assertNull(firstAssistant.toDto().messages[0].regenerateScope)
        live.update { firstAssistant }
        live.flush()
        var unavailableErrors = 0
        var dispatches = 0
        assertFalse(ConversationTurnCoordinator.startRegenerate(
            session = live,
            messageId = a1Id, expectedScope = "invalid",
            onUnavailable = { unavailableErrors++ },
            launchJob = { block -> launch(start = CoroutineStart.LAZY) { block() } },
            runTurn = { _, nodeId, _ -> dispatches++; completed(turn(regenerate = nodeId)) },
        ))
        assertEquals(1, unavailableErrors)
        assertEquals(0, dispatches)

        // 3. Edit Q1 creating sibling Q1b, then delete original Q1a -> A1 must NOT rebind to Q1b!
        open()
        submit("Q1a")
        completed(turn())
        val origQ1a = chat.messageNodes[0].selectedId
        val origA1 = chat.messageNodes[1].selectedId
        val withSiblingQ1b = chat.editMessage(origQ1a, text("Q1b"))
        // Temporarily on Q1b while Q1a still exists -> A1 is NOT questionRemoved.
        assertFalse(withSiblingQ1b.messageNodes[1].selectedCandidate!!.questionRemoved)
        // Switch back to Q1a and permanently delete Q1a -> Q1b remains, A1 marked questionRemoved=true!
        val deletedQ1a = checkNotNull(withSiblingQ1b.selectBranch(withSiblingQ1b.messageNodes[0].id, 0).deleteMessage(origQ1a))
        assertTrue(deletedQ1a.messageNodes[1].selectedCandidate!!.questionRemoved)
        assertNull(deletedQ1a.regenerateScope(origA1))
        live.update { deletedQ1a }
        val beforeOrphanCalls = requests.size
        assertTrue(turn(regenerate = deletedQ1a.messageNodes[1].id) is TurnOutcome.Failed)
        assertEquals(beforeOrphanCalls, requests.size)
        assertEquals(1, chat.messageNodes[1].candidates!!.size)
    }

    @Test fun `waiting supplement distinguishes permanent receiver loss from temporary hiding and never downgrades sent or unknown`() = scenario {
        tools = listOf(buildAskUserTool())
        send = { if (it == 1) listOf(ask) else text("final") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val q1Node = chat.messageNodes[0]
        val q1Id = q1Node.selectedId
        val a1Node = chat.messageNodes[1]
        val supp = checkNotNull(live.commitSupplement(target, text("keep me") + log))
        assertEquals(SupplementState.WAITING, chat.supplements().single().state)
        assertNotNull(chat.supplements().single().editable)

        // 1. Temporary hiding: edit Q1 creating Q1b (Q1a still exists) -> target == null, but stays WAITING (NOT UNSENT!).
        val onQ1b = chat.editMessage(q1Id, text("Q1b"))
        assertNull(onQ1b.supplementTarget())
        val onQ1bItem = onQ1b.supplements().single()
        assertEquals(SupplementState.WAITING, onQ1bItem.state)
        assertNull(onQ1bItem.editable)
        // Switching back to Q1a restores target and editability.
        val backToQ1a = onQ1b.selectBranch(q1Node.id, 0)
        assertNotNull(backToQ1a.supplementTarget())
        assertEquals(SupplementState.WAITING, backToQ1a.supplements().single().state)
        assertNotNull(backToQ1a.supplements().single().editable)

        // 2. Temporary exclusion of Q1 -> target == null, stays WAITING (NOT UNSENT!).
        val excludedQ1 = chat.copy(contextState = chat.contextState.copy(excludedMessages = setOf(q1Id)))
        assertNull(excludedQ1.supplementTarget())
        assertEquals(SupplementState.WAITING, excludedQ1.supplements().single().state)

        // 3. Reopen while still waiting on ask_user -> stays WAITING (NOT wrongly retired!).
        val reopenedWaiting = reopen()
        assertFalse(reopenedWaiting.pending.single().returned)
        assertEquals(SupplementState.WAITING, chat.supplements().single().state)

        // 4. Permanent loss: delete Q1 -> supplementTarget == null, returned == true, state == UNSENT (retrievable with attachment!).
        val deletedQ1 = checkNotNull(chat.deleteMessage(q1Id))
        assertNull(deletedQ1.supplementTarget())
        val unsent = deletedQ1.supplements().single()
        assertEquals(SupplementState.UNSENT, unsent.state)
        assertNull(unsent.editable)
        assertEquals(text("keep me") + log, unsent.input.parts)

        // 5. Permanent loss: edit A1 creating A1_edited then append Q2 -> A1 loses tail slot, becomes UNSENT!
        val editedA1 = chat.editMessage(a1Node.selectedId, text("manual"))
        val appendedQ2 = editedA1.addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, text("Q2"))))
            .retireOrphanedPending()
        val backOnA1 = appendedQ2.selectBranch(a1Node.id, 0)
        assertEquals(SupplementState.UNSENT, backOnA1.supplements().single().state)

        // 6. Transitional approval: after answering ask_user, generating=true stays WAITING; generating=false/reopen becomes UNSENT!
        val callId = chat.answer.calls.values.single().declaration.id.toString()
        val answeredChat = checkNotNull(chat.withToolApproval(callId, answered))
        assertEquals(SupplementState.WAITING, answeredChat.supplements(generating = true).single().state)
        assertEquals(SupplementState.UNSENT, answeredChat.supplements(generating = false).single().state)
        live.update { answeredChat }
        live.flush()
        reopen()
        assertTrue(chat.answer.pending.single().returned)
        assertEquals(SupplementState.UNSENT, chat.supplements().single().state)

        // 7. Already dispatched (SENT) or UNKNOWN supplement never becomes UNSENT even after Q1 is deleted.
        open()
        submit("Q-sent")
        tools = listOf(write())
        val baseSentReq = requests.size
        send = {
            if (it == baseSentReq + 1) {
                live.commitSupplement(target, text("already sent"))!!
                listOf(writeCall)
            } else throw HttpException("rejected", "context_length_exceeded", 400)
        }
        assertTrue(turn() is TurnOutcome.Failed)
        assertEquals(SupplementState.SENT, chat.supplements().single().state)
        val deletedAfterSent = checkNotNull(chat.deleteMessage(chat.messageNodes[0].selectedId))
        assertEquals(SupplementState.SENT, deletedAfterSent.supplements().single().state)
    }

    @Test fun `live supplement step distinguishes WAITING PREPARING SENDING retry and omits Unknown source mark`() = scenario {
        tools = listOf(write())
        retry = RetryPolicy(maxRetries = 1, initialDelay = Duration.ZERO)
        val observedStates = mutableListOf<Pair<String, SupplementState>>()
        val observedEditable = mutableListOf<Boolean>()
        var attempts = 0
        beforeRequest = { input ->
            if (input.selected.isNotEmpty()) {
                val item = chat.supplements(live.liveSupplementStep.value, generating = true).single()
                observedStates += "selectInput" to item.state
                observedEditable += item.editable != null
            }
        }
        validate = {
            // Runs inside OriginalStep.begin() AFTER ModelStep + ModelAttempt committed, BEFORE dispatch()!
            val step = live.liveSupplementStep.value
            if (step != null && step.selectedIds.isNotEmpty()) {
                val item = chat.supplements(step, generating = true).first { it.input.parts == text("extra constraint") }
                observedStates += "afterFenceBeforeDispatch" to item.state
            }
        }
        send = { callNo ->
            when (callNo) {
                1 -> {
                    live.commitSupplement(target, text("extra constraint"))!!
                    val item = chat.supplements(live.liveSupplementStep.value, generating = true).single()
                    observedStates += "submitted" to item.state
                    listOf(writeCall)
                }
                2 -> {
                    val item = chat.supplements(live.liveSupplementStep.value, generating = true).single()
                    observedStates += "inProviderAttempt1" to item.state
                    // Add a late supplement during attempt 1 -> same-step retry must NOT drain it!
                    live.commitSupplement(target, text("late during retry"))!!
                    attempts++
                    throw IOException("transient socket drop")
                }
                else -> {
                    val items = chat.supplements(live.liveSupplementStep.value, generating = true)
                    observedStates += "inProviderAttempt2" to items.first { it.input.parts == text("extra constraint") }.state
                    observedStates += "lateStillWaiting" to items.first { it.input.parts == text("late during retry") }.state
                    text("done with constraint")
                }
            }
        }
        completed(turn())
        assertEquals(1, attempts)
        assertNull(live.liveSupplementStep.value)
        assertEquals(listOf(true), observedEditable)
        assertEquals(
            listOf(
                "submitted" to SupplementState.WAITING,
                "selectInput" to SupplementState.PREPARING,
                "afterFenceBeforeDispatch" to SupplementState.PREPARING,
                "inProviderAttempt1" to SupplementState.SENDING,
                "afterFenceBeforeDispatch" to SupplementState.PREPARING,
                "inProviderAttempt2" to SupplementState.SENDING,
                "lateStillWaiting" to SupplementState.WAITING,
            ),
            observedStates,
        )
        // Late supplement missed final answer -> returned as UNSENT; adopted supplement rendered without Unknown source!
        assertEquals(listOf(SupplementState.UNSENT), chat.supplements().map { it.state })
        val replyMsg = chat.replyNode!!.currentMessage
        assertTrue("Single-model reply with adopted supplement must have no visibleMarks", replyMsg.visibleMarks().isEmpty())
        assertTrue("replyMarks must never emit Unknown source (label == null)", replyMsg.replyMarks().none { it.label == null })
        assertTrue(replyMsg.toDto().marks.isEmpty())

        // Verify handover A -> B with adopted supplement also has NO Unknown source mark before supplement!
        val secondAnswer = chat.answer
        val nextRun = checkNotNull(secondAnswer.execution).copy(id = Uuid.random(), source = b.executionSource(model))
        val handoverStep = ModelStep(nextRun.id, nextRun.source)
        val attempt = ModelAttempt(handoverStep.id)
        val handoverResponse = ModelResponse(handoverStep.id, listOf(ResponseBlock.Content(UIMessagePart.Text("from B"))),
            attemptId = attempt.id)
        val handoverMsg = MessageNode(candidates = listOf(secondAnswer.append(nextRun, handoverStep, attempt, handoverResponse,
            ExecutionEnd(nextRun.id, AssistantStopReason.COMPLETED)))).currentMessage
        val marks = handoverMsg.replyMarks()
        assertEquals(2, marks.size)
        assertTrue(marks.none { it.label == null })
        assertEquals(listOf("investigator · A", "investigator · B"), marks.map { it.label })

        // Verify process crash after ModelStep+ModelAttempt fence without failure still projects UNKNOWN on reopen!
        open()
        submit("Q-fence")
        val (started, tgt) = chat.startOriginalTurn(Uuid.random(), null, a.executionSource(model), approval = false, breakpoint = false)
        val fencedInput = HistoryInput(InputOrigin.User, text("fence only"))
        val fencedStep = ModelStep(tgt.run.id, a.executionSource(model), listOf(fencedInput.id))
        val fencedAttempt = ModelAttempt(fencedStep.id)
        val crashed = started.changeCandidate(tgt.nodeId) { it.append(fencedInput, fencedStep, fencedAttempt) }
        live.update { crashed }
        live.flush()
        reopen()
        assertEquals(listOf(SupplementState.UNKNOWN), chat.supplements().map { it.state })
    }

    @Test fun `fork cannot export a provisional tool result rolled back behind its checkpoint`() = scenario {
        tools = listOf(write())
        send = { listOf(writeCall) }
        var checked = false
        fault = { snapshot ->
            if (snapshot.answer.originals.lastOrNull() is LocalResult) {
                val id = snapshot.answer.id
                // A valid confirmed prefix is allowed; a stale selection can also be rejected.
                val source = try { live.forkSource(id, snapshot.prefixKey(id)) }
                    catch (_: ConversationRejected.Stale) { null }
                if (source != null) {
                    val fork = checkNotNull(source.fork(id, emptySet()) { it })
                    database.repo.insertFork(source.id, fork)
                    assertTrue(checkNotNull(database.repo.getConversationById(fork.id)).answer.originals.none { it is LocalResult })
                }
                checked = true
                fault = {}
                throw IOException("result commit failed")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        assertTrue(checked)
        assertTrue(reopen().originals.none { it is LocalResult })
        assertEquals(1, writes)
    }

    @Test fun `SQL acknowledgement and rejection preserve the next edit without publishing failed context`() = scenario {
        completed(turn())
        for (fail in listOf(true, false)) {
            val before = chat
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fault = {
                entered.complete(Unit)
                release.await()
                if (fail) throw IOException("rollback")
            }
            val writing = async { runCatching { live.writeContext { it.copy(chatSuggestions = listOf("saved")) } } }
            entered.await()
            val title = "while writing $fail"
            live.update { it.copy(title = title) }
            release.complete(Unit)
            assertEquals(fail, writing.await().isFailure)
            val disk = checkNotNull(database.repo.getConversationById(chat.id))
            assertEquals(before.title, disk.title)
            assertEquals(disk.title, live.revisions.value.conversation.title)
            assertEquals(if (fail) before.chatSuggestions else listOf("saved"), disk.chatSuggestions)
            assertEquals(disk.chatSuggestions, chat.chatSuggestions)
            assertEquals(title, chat.title)
            fault = {}
            live.flush()
            reopen()
            assertEquals(title, chat.title)
            assertEquals(disk.chatSuggestions, chat.chatSuggestions)
        }
    }

    @Test fun `cancelling exclusion during durable write never rolls back an acknowledgement`() = scenario {
        completed(turn())
        val original = ContextHistory(chat)
        val id = original.branch.first().id
        val excluded = original.applyCommand(ContextCommand(id, original.statusFor(id)!!.version, ContextAction.EXCLUDE), null)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val baseline = live.revisions.value.commitSeq
        var publishedEarly = false
        fault = {
            publishedEarly = ContextHistory(chat).excluded(id)
            started.complete(Unit)
            release.await()
        }
        val job = async { live.commitContext(original, excluded.state, requireIdle = true) }
        started.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        fault = {}
        assertTrue(job.isCancelled)
        assertTrue(live.revisions.value.commitSeq > baseline)
        assertTrue(ContextHistory(live.revisions.value.conversation).excluded(id))
        val visible = ContextHistory(chat).modelBranch.any { it.id == id }
        live.update { it.copy(title = "unrelated edit") }
        live.flush()
        reopen()
        assertTrue("a later flush resurrected the excluded input", ContextHistory(chat).excluded(id))
        assertFalse(visible)
        assertFalse(publishedEarly)
        assertFalse(ContextProjection(ContextHistory(chat)).render().any { it.id == id })
    }

    @Test fun `failed reinclusion cannot ride a concurrent policy edit through flush and reopen`() = scenario {
        completed(turn())
        val original = ContextHistory(chat)
        val id = original.branch.first().id
        val excluded = original.applyCommand(ContextCommand(id, original.statusFor(id)!!.version, ContextAction.EXCLUDE), null)
        live.commitContext(original, excluded.state, requireIdle = true)
        val source = ContextHistory(chat)
        val included = source.applyCommand(ContextCommand(id, source.statusFor(id)!!.version, ContextAction.INCLUDE), null)
        val baseline = live.revisions.value
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fault = { started.complete(Unit); release.await(); throw IOException("unconfirmed") }
        val job = async { runCatching { live.commitContext(source, included.state, requireIdle = true) } }
        started.await()
        val visible = !ContextHistory(chat).excluded(id)
        val policy = source.state.policy.copy(triggerTokens = 24680)
        live.update { it.copy(contextState = it.contextState.copy(policy = policy), title = "kept") }
        release.complete(Unit)
        assertTrue(job.await().isFailure)
        assertSame(baseline, live.revisions.value)
        fault = {}
        val state = chat.contextState
        live.flush()
        reopen()
        assertTrue("failed inclusion was persisted", ContextHistory(chat).excluded(id))
        assertEquals(source.state.copy(policy = policy), state)
        assertEquals(state, chat.contextState)
        assertEquals("kept", chat.title)
        assertFalse(visible)
        assertFalse(ContextProjection(ContextHistory(chat)).render().any { it.id == id })
    }


    @Test fun `cancellation after primary acknowledgement and auxiliary failure cannot rewind exclusion`() = scenario {
        completed(turn())
        val original = ContextHistory(chat)
        val id = original.branch.first().id
        val excluded = original.applyCommand(ContextCommand(id, original.statusFor(id)!!.version, ContextAction.EXCLUDE), null)
        val baseline = live.revisions.value.commitSeq
        val acknowledged = CompletableDeferred<Unit>()
        after = { acknowledged.complete(Unit); awaitCancellation() }
        var receipt = false
        val job = async { live.commitContext(original, excluded.state, requireIdle = true, onAcknowledged = { receipt = true }) }
        acknowledged.await()
        assertTrue(live.revisions.value.commitSeq > baseline)
        assertEquals(excluded.state, live.revisions.value.conversation.contextState)
        job.cancelAndJoin()
        assertTrue(receipt)
        after = { throw IOException("auxiliary failure") }
        assertEquals(excluded.state, live.flush().contextState)
        assertEquals(excluded.state, chat.contextState)
        after = { true }
        live.flush()
        reopen()
        assertEquals(excluded.state, chat.contextState)
        assertFalse(ContextProjection(ContextHistory(chat)).render().any { it.id == id })
    }


    @Test fun `a late target change stops continuation but leaves confirmed exclusion intact`() = scenario {
        completed(turn())
        val source = ContextHistory(chat)
        val id = source.branch.first().id
        val changed = source.applyCommand(ContextCommand(id, source.statusFor(id)!!.version, ContextAction.EXCLUDE), null)
        val before = live.revisions.value.commitSeq
        var valid = true
        fault = {
            assertFalse(ContextHistory(chat).excluded(id))
            live.update { it.copy(title = "during SQL") }
            valid = false
        }
        val stopped = runCatching { live.commitContext(source, changed.state, requireIdle = true) { check(valid) { "switched" } } }
        fault = {}
        assertEquals("switched", stopped.exceptionOrNull()?.message)
        assertTrue(live.revisions.value.commitSeq > before)
        assertEquals(changed.state, live.revisions.value.conversation.contextState)
        assertEquals("during SQL", chat.title)
        assertEquals(changed.state, chat.contextState)
        live.flush()
        reopen()
        assertEquals("during SQL", chat.title)
        assertFalse(ContextProjection(ContextHistory(chat)).render().any { it.id == id })
    }

    @Test fun `direct manual handoff acknowledges its own context change`() = manualHandoff(preview = false)
    @Test fun `approved manual handoff acknowledges its own context change`() = manualHandoff(preview = true)

    @Test fun `target loss before handoff commit blocks persistence`() = manualHandoff(true, Revoke.AFTER_GENERATION)
    @Test fun `target loss during handoff commit blocks continuation not the write`() = manualHandoff(false, Revoke.DURING_WRITE)

    @Test fun `handoff losing its task slot stops after acknowledgement`() = manualHandoff(true, Revoke.OWNER)

    @Test fun `handoff losing its task slot during reservation never dispatches`() = manualHandoff(true, Revoke.RESERVATION)

    private enum class Revoke { RESERVATION, AFTER_GENERATION, DURING_WRITE, OWNER }

    private fun manualHandoff(preview: Boolean, revoke: Revoke? = null) = scenario {
        val sample = ContextBaselineWorkloads.readOnlyInvestigationInterruptedFixture(withWorkingNotes = true)
        val settings = sample.settings
        // This test must reach acknowledgement rather than rejecting a longer replacement.
        // Keep the shared frozen investigation intact; expand only this test's earlier question.
        val nodes = sample.conversation.messageNodes.toMutableList()
        val old = nodes.first().currentMessage
        nodes[0] = old.copy(parts = listOf(UIMessagePart.Text(old.toText().repeat(40)))).toMessageNode()
        val initial = sample.conversation.copy(messageNodes = nodes).originalWorkload().bindConfig(settings)
        open(database.repo.insertConversation(initial))
        val source = chat
        val inputs = settings.compressionInputs(source)
        var current = settings
        val turn = inputs.compressionContext(source, meter = AppRequestMeter) {
            current.liveTurn(chat, checkNotNull(source.config), compression = true)
        }
        fun revokeTarget() { current = settings.copy(providers = emptyList()) }
        fault = { value ->
            if (revoke == Revoke.RESERVATION && value.contextState.lastUnproductiveSource != null) {
                live.setJob(null, cancelPrevious = false)
            }
            if (value.contextState.checkpoints != source.contextState.checkpoints) {
                if (revoke == Revoke.DURING_WRITE) revokeTarget()
                if (revoke == Revoke.OWNER) live.setJob(null, cancelPrevious = false)
            }
        }
        val options = MaintenanceOptions(intent = MaintenanceIntent.HANDOFF, keepTurns = 0)
        val plan = if (!preview) null else {
            val (approved, shown) = source.manualPlan(turn.target, options, MaintenanceOrigin.USER,
                access = turn.scope.binding.access, meter = turn.meter)
            assertTrue(shown.requiresModel)
            shown.requireApproval(options, shown.version, true)
            approved
        }
        val dir = Files.createTempDirectory("handoff-diagnostics").toFile()
        try {
            val diagnostics = ChatDiagnostics(backgroundScope) { dir }
            val observer = Uuid.random()
            val targetId = checkNotNull(diagnostics.authorize(observer, source.id, DebugTargetSnapshot(source.id, "")))
            val key = source.debugScopeKey(settings.localResources(source))
            val proposal = diagnostics.ensureProposal(observerId = observer, toolCallId = "manual",
                target = targetId, preview = "manual", reason = "handoff", targetVersion = "v1",
                action = ConversationAction.Compress("", keep = 0), scopeKey = key)
            val id = proposal.requestId
            diagnostics.consumeProposal(observer, "manual", approved = true, expectedId = id)
            assertTrue(diagnostics.schedule(proposal, key, null) {
                diagnostics.updateRequest(id, DebugRequestStatus.ACCEPTED, id)
            })
            val marker = "Retained verified handoff 0371"
            send = {
                if (revoke == Revoke.AFTER_GENERATION) revokeTarget()
                text(marker)
            }
            val job = async(start = CoroutineStart.LAZY) {
                runCatching {
                    runTrackedCompaction(live, turn.target, 0, "", diagnostics, debugRequestId = id,
                        approved = plan, params = turn.scope.binding.params(), access = turn.scope.binding.access,
                        meter = turn.meter, validateTarget = live.handoffBinding(turn),
                    ) { projection, instructions, trace, reserved ->
                        assertNotNull(reserved.lastUnproductiveSource)
                        assertEquals(source.contextState.copy(lastUnproductiveSource = reserved.lastUnproductiveSource), chat.contextState)
                        val response = turn.dispatchCompression(projection.render(), buildCompressPrompt(instructions), trace, reserved) { provider }
                        checkNotNull(response.message.compressionSummaryOrNull())
                    }
                }
            }
            live.setJob(job, activity = SessionActivity.Compressing)
            val execution = job.await()
            val record = checkNotNull(diagnostics.request(id))
            assertEquals(if (revoke == Revoke.RESERVATION) 0 else 1, requests.size)
            val saved = revoke != Revoke.RESERVATION && revoke != Revoke.AFTER_GENERATION
            assertEquals(saved, record.persisted)
            assertEquals(saved, chat.contextState.lastUnproductiveSource == null)
            assertEquals(source.messageNodes, chat.messageNodes)
            assertEquals(source.config, chat.config)
            assertEquals(source.contextState.checkpoints.size + (if (saved) 1 else 0), chat.contextState.checkpoints.size)
            val reopened = database.reopen(chat.id)
            assertEquals(chat.contextState, reopened.contextState)
            assertEquals(saved, ContextProjection(ContextHistory(reopened)).render().requestHistory().any { marker in it.toText() })
            if (revoke == null) {
                execution.getOrThrow()
                assertEquals(DebugExecution.COMPLETED, record.execution)
                assertEquals("completed", record.stage)
            } else {
                assertTrue(execution.isFailure)
                assertEquals(DebugExecution.FAILED, record.execution)
                assertEquals(when (revoke) {
                    Revoke.RESERVATION -> "planning"
                    Revoke.AFTER_GENERATION -> "summarizing"
                    else -> "persisting"
                }, record.stage)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun rejectedManualResultDoesNotBuyTheSameHandoffAfterReopen() = manualRetry(direct = false)
    @Test fun interruptedDirectHandoffDoesNotBuyTheSameHandoffAfterReopen() = manualRetry(direct = true)

    private fun manualRetry(direct: Boolean) = scenario("old") {
        val settings = bindSettings(model.copy(contextLength = 128000))
        live.update { it.bindConfig(settings) }
        send = { text("证".repeat(24000)) }
        completed(turn())
        submit("recent")
        send = { text("近".repeat(5000)) }
        completed(turn())
        submit("next")
        live.update { it.copy(contextState = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 9000))) }
        live.flush()
        val target = checkNotNull(settings.localResources(chat).target)
        val dir = Files.createTempDirectory("manual-retry").toFile()
        try {
            val diagnostics = ChatDiagnostics(backgroundScope) { dir }
            var calls = 0
            suspend fun manual(intent: MaintenanceIntent?, result: () -> String) {
                val approved = intent?.let {
                    val options = MaintenanceOptions(intent = it, keepTurns = 1)
                    val (plan, shown) = chat.manualPlan(target, options, MaintenanceOrigin.USER, meter = AppRequestMeter)
                    assertTrue(shown.requiresModel)
                    if (it != MaintenanceIntent.HANDOFF) {
                        val unpaid = runCatching { shown.requireApproval(options, shown.version, false) }
                        assertEquals("CONFIRM_MODEL", (unpaid.exceptionOrNull() as ContextStateException).errorCode)
                    }
                    shown.requireApproval(options, shown.version, true)
                    plan
                }
                runTrackedCompaction(live, target, 1, "", diagnostics, approved = approved, meter = AppRequestMeter) { projection, _, _, _ ->
                    calls++
                    assertEquals(listOf("old", "证".repeat(24000)), projection.render().map { it.toText() })
                    result()
                }
            }
            if (direct) {
                fault = { throw IOException("reservation failed") }
                val blocked = runCatching { manual(null) { "must not dispatch" } }
                assertTrue(blocked.exceptionOrNull() is IOException)
                assertEquals(0, calls)
                assertNull(chat.contextState.lastUnproductiveSource)
                fault = {}
                val failure = runCatching { manual(null) { throw CancellationException("after dispatch") } }
                assertTrue(failure.exceptionOrNull() is CancellationException)
            } else {
                manual(MaintenanceIntent.FINISHED) { "摘".repeat(25000) }
                assertEquals("insufficient_gain", chat.contextState.records.single().result)
            }
            assertEquals(1, calls)
            open(database.reopen(chat.id))
            assertTrue(chat.contextState.checkpoints.isEmpty())
            val manager = ContextManager(null) { _, _ -> calls++; "unexpected repeat" }
            val results = listOf(null, AgentCompaction("finish", "new focus")).map { agent ->
                manager.prepare(ContextHistory(chat), { throw it }, agent = agent) {
                    val request = StepRequest(it.render().requestHistory(), TextGenerationParams(target.model)).measure(null)
                    request.copy(budget = request.budget.copy(reportedBase = request.budget.inputTokens))
                }
            }
            assertEquals(1, calls)
            assertEquals(listOf("same_source", "same_source"), results.map { it.record?.result })
            assertTrue(results.last().request.messages.any { "no new evidence" in it.toText() })
            manual(if (direct) MaintenanceIntent.HANDOFF else MaintenanceIntent.FINISHED) { "explicit retry" }
            assertEquals(2, calls)
            val saved = database.reopen(chat.id).contextState
            assertNull(saved.lastUnproductiveSource)
            assertEquals("explicit retry", saved.checkpoints.single().handoff)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun successfulAutomaticSummaryCommitsAfterReservation() = automaticReservation(false)
    @Test fun failedReservationWritePreventsIndependentCall() = automaticReservation(true)

    private fun automaticReservation(failWrite: Boolean) = scenario("old") {
        val settings = bindSettings(model.copy(contextLength = 128000))
        live.update { it.bindConfig(settings) }
        send = { text("证".repeat(24000)) }
        completed(turn())
        submit("recent")
        send = { text("近".repeat(5000)) }
        completed(turn())
        submit("next")
        live.update { it.copy(contextState = ConversationContext(policy = ConversationContextPolicy(strictInputTokens = 26000))) }
        var writes = 0
        var calls = 0
        fault = { value ->
            if (value.contextState.lastUnproductiveSource != null) {
                writes++
                if (failWrite) error("reservation not durable")
            }
        }
        send = { text("finished") }
        val outcome = runCatching {
            preparedTurn(settings, summarize = { _, _, _, _ ->
                calls++
                assertNotNull(chat.contextState.lastUnproductiveSource)
                assertTrue(chat.contextState.checkpoints.isEmpty())
                "carry these facts"
            })
        }
        assertEquals(1, writes)
        if (failWrite) {
            assertTrue(outcome.isFailure)
            assertEquals(0, calls)
            assertEquals(2, requests.size)
        } else {
            assertTrue(outcome.getOrThrow().single().canSendChat)
            assertEquals(1, calls)
            assertEquals(3, requests.size)
            val sent = requests.last().joinToString { it.toText() }
            assertTrue("carry these facts" in sent && "证".repeat(500) !in sent)
        }
        val persisted = database.reopen(chat.id).contextState
        assertNull(persisted.lastUnproductiveSource)
        assertEquals(calls, persisted.checkpoints.size)
    }

    @Test fun reviewTruncatedAcrossReopen() = failedSummary(true)
    @Test fun reviewOversizedAcrossReopen() = failedSummary(false)

    private fun failedSummary(cut: Boolean) = scenario("old") {
        val settings = bindSettings(model.copy(contextLength = 128000))
        live.update { it.bindConfig(settings) }
        send = { text("证".repeat(24000)) }
        completed(turn())
        submit("recent")
        send = { text("近".repeat(5000)) }
        completed(turn())
        submit("next")
        live.update { it.copy(contextState = ConversationContext(policy = ConversationContextPolicy(strictInputTokens = 26000))) }
        var calls = 0
        repeat(2) { attempt ->
            val error = runCatching {
                preparedTurn(settings, regenerate = if (attempt == 0) null else chat.replyNode!!.id, summarize = { target, history, prompt, _ ->
                    calls++
                    val step = target.meter.prepareCompressionStep(me.rerere.rikkahub.data.ai.compressionMessages(history, prompt),
                        target.chatParams(emptyList()), target.providerSetting, 26000)
                    println("summary input=${step.budget.inputTokens} goal=${prompt.substringAfter("about ").take(12)}")
                    if (cut) throw ContextStateException("INCOMPLETE_HANDOFF", "cut")
                    "摘".repeat(24500)
                })
            }.exceptionOrNull()
            assertTrue(chat.contextState.lastUnproductiveSource != null)
            println("blocked cut=$cut attempt=$attempt error=${(error as? ContextStateException)?.errorCode} calls=$calls")
            assertTrue(error is ContextStateException)
            assertEquals(2, requests.size)
            val persisted = database.reopen(chat.id)
            assertEquals(chat.contextState.lastUnproductiveSource, persisted.contextState.lastUnproductiveSource)
            open(persisted)
        }
        assertEquals(1, calls)
        assertTrue(chat.contextState.checkpoints.isEmpty())
    }

    @Test fun reviewResponseTerminal() = scenario {
        val route = a.copy(useResponseApi = true)
        val body = "生产禁用，除非"
        val original = UIMessage.assistant("原件".repeat(5000))
        val history = ContextHistory(listOf(UIMessage.user("past"), original, UIMessage.user("current")), ConversationContext())
        for (status in listOf("incomplete", "cancelled", "refusal", "unfinished_message", "completed")) {
            val delta = """data: {"type":"response.output_text.delta","item_id":"x","delta":"$body"}"""
            val refusal = if (status == "refusal") "data: {\"type\":\"response.refusal.done\"}\n\n" else ""
            val terminal = if (status == "refusal" || status == "unfinished_message") "completed" else status
            val output = if (status == "unfinished_message") """[{"type":"message","status":"incomplete"}]""" else "[]"
            val end = """data: {"type":"response.$terminal","response":{"id":"x","status":"$terminal","output":$output,"usage":{"input_tokens":522,"output_tokens":7}}}"""
            val posts = httpFixture(route, true) { 200 to "$delta\n\n$refusal$end\n\n" }
            val before = ledger.records.size
            val billed = usageStorage(ledger, scope).wrap(checkNotNull(transport), UsageTag(UsageSource.COMPRESSION, conversationId = chat.id))
            val manager = me.rerere.rikkahub.data.ai.context.ContextManager(route, manualModel = model, meter = AppRequestMeter) { cut, _ ->
                val request = me.rerere.rikkahub.data.ai.compressionMessages(cut.render(), "Summarize.")
                val req = AppRequestMeter.prepareCompressionStep(request, TextGenerationParams(model), route)
                val response = billed.generateCompression(route, req.step, true)
                assertEquals(body, response.message.toText())
                response.requireHandoff(route) { "unexpected tool" }
            }
            val outcome = runCatching { manager.compact(history, 1, "") }
            runCurrent()
            assertEquals(1, posts.size)
            val usage = ledger.records.drop(before).single()
            assertEquals(522, usage.promptTokens)
            assertEquals(7, usage.completionTokens)
            val accepted = status == "completed"
            if (!accepted) assertEquals("INCOMPLETE_HANDOFF", (outcome.exceptionOrNull() as ContextStateException).errorCode)
            val next = outcome.getOrElse { history }
            assertEquals(accepted, next.stages.isNotEmpty())
            val outgoing = ContextBaselineWorkloads.offlineCompiler(route, model)
                .preparation(route, TextGenerationParams(model), null, AppRequestMeter)(ContextProjection(next))
            val wire = ContextBaselineWorkloads.captureWireBody(route, outgoing.step)
            assertEquals(accepted, body in wire)
            assertEquals(!accepted, "原件".repeat(2000) in wire)
            println("terminal $status accepted=$accepted main=${outgoing.budget.inputTokens} usage=522+7")
        }
    }
}
