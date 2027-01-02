package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.ai.selectedSource
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.localOptions
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AIRequestInterceptor
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.ResearchLink
import me.rerere.rikkahub.data.ai.context.ResearchStage
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenancePlan
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.maintenanceVersion
import me.rerere.rikkahub.data.ai.context.requireApproval
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.AuthoredText
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.LocalReview
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.repository.writeLocalWorkspaceDebugFile
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceType
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.uuid.Uuid

class CrossSessionCoordinatorTest {
    private val model = Model(modelId = "gpt-test", displayName = "GPT Test")
    private val providerApiKey = "sk-super-secret-openai-key-1234567890"
    private val claudeApiKey = "ant-super-secret-claude-key-0987654321"
    private val googleUrlKey = "AIzaSySuperSecretGoogleQueryKey123456"

    @Test
    fun `CONSUMED write-ahead barrier prevents target dispatch on flush failure and blocks generic Web tool-approval`() = runTest {
        val harness = TestHarness(backgroundScope).apply { initialize() }
        val shortId = checkNotNull(harness.coordinator.authorizeDiagnostics(harness.observerId, harness.targetId))
        assertEquals("d1", shortId)

        val rename = """{"target":"d1","action":"set_title","text":"Renamed"}"""
        val prepared = harness.propose("call-title", rename)
        val requestId = prepared.metadata!!.getValue("debug_request_id").jsonPrimitive.content
        assertTrue(requestId.isNotBlank())

        // 1. Generic/Web tool-approval route must reject debug_action 100% of the time.
        val engine = TurnEngine()
        var genericContinuations = 0
        val genericAccepted = engine.resolveToolApproval(
            session = harness.observerSession,
            toolCallId = prepared.approvalId,
            decision = ToolApprovalState.Approved,
        ) { genericContinuations++ }
        assertFalse("Web/generic /tool-approval must never authorize debug_action", genericAccepted)
        assertEquals(0, genericContinuations)
        assertEquals(0, harness.targetActionsPerformed.size)

        // 2. Inject failure on the CONSUMED write-ahead barrier flush -> zero target actions dispatched.
        harness.observerStore.beforeWrite = {
            val state = harness.observerSession.committed.value.currentMessages.last().getTools().single().approvalState
            if (state is ToolApprovalState.Answered && state.answer.contains("\"status\":\"consumed\"")) {
                throw IOException("observer DB offline on CONSUMED barrier")
            }
        }
        val barrierFailure = runCatching {
            harness.coordinator.resolveDebugSend(
                session = harness.observerSession,
                decision = DebugCardDecision(prepared.approvalId, requestId, approved = true),
                automatic = false,
            )
        }.exceptionOrNull()
        assertTrue(barrierFailure is IOException)
        assertEquals(0, harness.targetActionsPerformed.size)
        assertEquals(DebugRequestStatus.UNKNOWN, harness.diagnostics.request(requestId)?.status)

        // 3. With working storage, verify CONSUMED is already durable on disk BEFORE target action runs.
        harness.observerStore.beforeWrite = {}
        harness.observerSession.flush()
        assertEquals(prepared.approvalId, harness.observerSession.committed.value.pendingToolCalls.single().approvalId)
        assertEquals(prepared.approvalId, harness.observerStore.persisted!!.pendingToolCalls.single().approvalId)
        // The runtime proposal was spent. The now-expired card can only be closed as denied.
        assertTrue(harness.coordinator.resolveDebugSend(harness.observerSession,
            DebugCardDecision(prepared.approvalId, requestId, approved = true), automatic = false))
        assertTrue(harness.targetActionsPerformed.isEmpty())
        assertEquals(DebugRequestStatus.UNKNOWN, harness.diagnostics.request(requestId)?.status)
        val prepared2 = harness.propose("call-title-2", rename)
        val requestId2 = prepared2.metadata!!.getValue("debug_request_id").jsonPrimitive.content

        var sawConsumedOnDiskBeforeTargetMutation = false
        harness.onBeforeTargetPerform = {
            val persistedAnswer = (harness.observerStore.persisted!!.currentMessages.last()
                .getTools().single().approvalState as ToolApprovalState.Answered).answer
            sawConsumedOnDiskBeforeTargetMutation = persistedAnswer.contains("\"status\":\"consumed\"")
        }
        val resolved = harness.coordinator.resolveDebugSend(
            session = harness.observerSession,
            decision = DebugCardDecision(prepared2.approvalId, requestId2, approved = true),
            automatic = false,
        )
        assertTrue(resolved)
        assertTrue("Answered(CONSUMED) must be persisted before target action executes", sawConsumedOnDiskBeforeTargetMutation)
        assertEquals(listOf(ConversationAction.SetTitle("Renamed")), harness.targetActionsPerformed)
        assertEquals("Renamed", harness.targetSession.committed.value.title)
    }

    @Test fun `receipt write failure retains consumed approval and never repeats target action`() = runTest {
        val h = TestHarness(backgroundScope).apply { initialize() }
        val target = checkNotNull(h.coordinator.authorizeDiagnostics(h.observerId, h.targetId))
        val tool = h.propose("once", """{"target":"$target","action":"set_title","text":"once"}""")
        val id = tool.metadata!!.getValue("debug_request_id").jsonPrimitive.content
        val decision = DebugCardDecision(tool.approvalId, id, approved = true)
        val refused = IOException("lost delivery receipt")
        h.onBeforeTargetPerform = { h.observerStore.beforeWrite = { throw refused } }
        val result = runCatching { h.coordinator.resolveDebugSend(h.observerSession, decision, automatic = false) }
        assertEquals("once", h.targetStore.persisted!!.title)
        assertEquals(refused, result.exceptionOrNull())
        h.observerStore.beforeWrite = {}
        h.observerSession.flush()
        val call = h.observerStore.persisted!!.messageNodes.last().selectedCandidate!!.calls.values.single()
        assertTrue((call.approval as ToolApprovalState.Answered).answer.contains("\"status\":\"consumed\""))
        assertEquals(null, call.receipt)
        assertFalse(h.coordinator.resolveDebugSend(h.observerSession, decision, automatic = false))
        assertEquals(listOf(ConversationAction.SetTitle("once")), h.targetActionsPerformed)
    }

    @Test
    fun `approved edit of a transient queue item cannot claim a durable write`() = runTest {
        val h = TestHarness(backgroundScope).apply { initialize() }
        val target = h.coordinator.authorizeDiagnostics(h.observerId, h.targetId)!!
        val inbox = h.targetSession.inbox
        inbox.enqueue(listOf(UIMessagePart.Text("before")), diagnostic = DiagnosticDispatch("prior"))
        val item = inbox.state.value.messages.single()
        val prepared = h.propose("replace", """{"target":"$target","action":"edit_queued","itemId":"${item.id}","text":"new"}""")
        val request = prepared.metadata!!.getValue("debug_request_id").jsonPrimitive.content
        h.coordinator.resolveDebugSend(h.observerSession, DebugCardDecision(prepared.approvalId, request, true), automatic = false)
        val receipt = checkNotNull(h.diagnostics.request(request))
        assertEquals(DebugExecution.COMPLETED, receipt.execution)
        assertEquals(request, inbox.state.value.messages.single().editedBy)
        assertFalse(receipt.persisted)
        val remove = h.propose("withdraw", """{"target":"$target","action":"remove_queued","itemId":"${item.id}"}""")
        val removeId = remove.metadata!!.getValue("debug_request_id").jsonPrimitive.content
        h.coordinator.resolveDebugSend(h.observerSession, DebugCardDecision(remove.approvalId, removeId, true), automatic = false)
        assertTrue(inbox.state.value.messages.isEmpty())
        val withdrawn = checkNotNull(h.diagnostics.request(removeId))
        assertEquals(DebugExecution.COMPLETED, withdrawn.execution)
        assertFalse(withdrawn.persisted)
    }

    @Test
    fun `switching the observer branch during CONSUMED prevents dispatch even if switched back`() = runTest {
        val h = TestHarness(backgroundScope).apply { initialize() }
        val target = h.coordinator.authorizeDiagnostics(h.observerId, h.targetId)!!
        val proposal = h.propose("rename", """{"target":"$target","action":"set_title","text":"do not apply"}""")
        val card = proposal.metadata!!.getValue("debug_request_id").jsonPrimitive.content
        val node = h.observerSession.committed.value.messageNodes.last()
        val other = AuthoredText(me.rerere.ai.core.MessageRole.ASSISTANT, listOf(UIMessagePart.Text("unchanged")))
        h.observerSession.update {
            it.addCandidate(node.id, HistoryCandidate(other.id, node.selectedCandidate!!.questionId, listOf(other)))
                .selectBranch(node.id, 0)
        }
        h.observerSession.flush()
        h.observerStore.beforeWrite = {
            h.observerSession.update { it.selectBranch(node.id, 1) }
            h.observerSession.update { it.selectBranch(node.id, 0) }
        }
        assertFalse(h.coordinator.resolveDebugSend(h.observerSession, DebugCardDecision(proposal.approvalId, card, true), false) {
            error("observer resumed after switch")
        })
        assertTrue(h.targetActionsPerformed.isEmpty())
        assertEquals(other, h.observerSession.committed.value.messageNodes.last().candidates!!.last().authored)
    }

    @Test
    fun `one approved plan publishes attachment markers and a handoff together or neither on stale input`() = runTest {
        val harness = TestHarness(backgroundScope).apply { initialize() }
        val session = harness.targetSession
        val image = UIMessagePart.Image("data:image/png;base64," + "A".repeat(2048))
        val first = UIMessage.user("old").copy(parts = listOf(UIMessagePart.Text("old"), image))
        val notes = "Architecture notes on the previous investigation.\n".repeat(32)
        session.update { it.copy(messageNodes = listOf(first, UIMessage.assistant(notes), UIMessage.user("new"))
            .map { message ->
                val entry = me.rerere.rikkahub.data.model.AuthoredText(message.role, message.parts)
                MessageNode(candidates = listOf(me.rerere.rikkahub.data.model.HistoryCandidate(entry.id, null, listOf(entry))))
            }) }
        val source = session.committed.value
        val options = MaintenanceOptions(intent = MaintenanceIntent.HANDOFF, includeAttachments = true)
        val (approved, display) = source.manualPlan(harness.settingsFlow.value.localTarget(source), options, MaintenanceOrigin.DEBUG, meter = AppRequestMeter)
        display.requireApproval(options, display.version, false)
        assertTrue(display.requiresModel)
        assertEquals(1, display.attachments)
        val reserved = source.contextState.copy(lastUnproductiveSource = checkNotNull(approved.selection.handoff?.source))
        var calls = 0
        suspend fun execute(plan: MaintenancePlan = approved) =
            runTrackedCompaction(session, LocalExecutionTarget(model, harness.provider, false), 0, "", harness.diagnostics,
                approved = plan, meter = AppRequestMeter) { projection, _, _, _ ->
                calls++
                assertFalse(projection.messages.any { image in it.parts })
                assertEquals(source.copy(contextState = reserved), session.committed.value)
                "notes"
            }
        // A model switch after planning does not modify a single message or context record.
        session.update { it.copy(config = ConversationConfig(chatModelId = Uuid.random())) }
        val switched = runCatching { execute() }.exceptionOrNull()
        assertEquals("STALE_MAINTENANCE", (switched as ContextStateException).errorCode)
        assertEquals(0, calls)
        session.update { source.copy(messageNodes = source.messageNodes + MessageNode.of(UIMessage.user("changed"))) }
        val error = runCatching { execute() }.exceptionOrNull()
        assertEquals("STALE_MAINTENANCE", (error as ContextStateException).errorCode)
        assertEquals(0, calls)
        assertFalse(session.committed.value.currentMessages.first().parts.last().isOmitted())
        session.update { source }
        val changedDuringSummary = runCatching {
            runTrackedCompaction(session, LocalExecutionTarget(model, harness.provider, false), 0, "", harness.diagnostics, approved = approved, meter = AppRequestMeter) { _, _, _, _ ->
                session.update { it.copy(config = ConversationConfig(chatModelId = Uuid.random())) }
                "obsolete handoff"
            }
        }.exceptionOrNull()
        assertEquals("STALE_MAINTENANCE", (changedDuringSummary as ContextStateException).errorCode)
        assertEquals(reserved, session.committed.value.contextState)
        assertFalse(session.committed.value.currentMessages.first().parts.last().isOmitted())
        session.update { source }
        // Omitting the image must not subsidize a handoff that saves nothing on its own.
        val noGain = runCatching {
            runTrackedCompaction(session, LocalExecutionTarget(model, harness.provider, false), 0, "", harness.diagnostics,
                approved = approved, meter = AppRequestMeter) { _, _, _, _ -> notes }
        }.exceptionOrNull()
        assertEquals("INSUFFICIENT_GAIN", (noGain as ContextStateException).errorCode)
        assertEquals(reserved, session.committed.value.contextState)
        assertFalse(ContextHistory(session.committed.value).branch.first().parts.last().isOmitted())
        val stale = runCatching { execute() }.exceptionOrNull()
        assertEquals("STALE_MAINTENANCE", (stale as ContextStateException).errorCode)
        val (retry, preview) = session.committed.value.manualPlan(harness.settingsFlow.value.localTarget(source), options, MaintenanceOrigin.DEBUG, meter = AppRequestMeter)
        preview.requireApproval(options, preview.version, false)
        execute(retry)
        assertEquals(1, calls)
        val saved = checkNotNull(harness.targetStore.persisted)
        assertNull(saved.contextState.lastUnproductiveSource)
        assertFalse(saved.currentMessages.first().parts.last().isOmitted())
        assertTrue(ContextHistory(saved).branch.first().parts.last().isOmitted())
        assertEquals(1, ContextHistory(saved).stages.size)
        val record = saved.contextState.records.single()
        assertTrue(record.after < record.afterTrim)
        assertEquals(display.estimatedNetTokens, record.estimatedNetTokens)
    }

    @Test
    fun `replanning after an append cannot widen an idle confirmation or call the compressor`() = runTest {
        val harness = TestHarness(backgroundScope).apply { initialize() }
        val session = harness.targetSession
        val model = Model()
        session.update { it.copy(messageNodes = it.messageNodes + MessageNode.of(UIMessage.assistant("first answer"))) }
        val approved = ContextHistory(session.committed.value).maintenanceVersion(model, LocalExecutionTarget(model, harness.provider, false).requestKey)
        session.update { it.copy(messageNodes = it.messageNodes + MessageNode.of(UIMessage.user("new request"))) }
        val latest = session.committed.value
        var calls = 0
        val error = runCatching {
            runTrackedCompaction(session, LocalExecutionTarget(model, harness.provider, false), 0, "", harness.diagnostics, version = approved, meter = AppRequestMeter) { _, _, _, _ ->
                calls++
                "unexpected"
            }
        }.exceptionOrNull()
        assertEquals("STALE_MAINTENANCE", (error as ContextStateException).errorCode)
        assertEquals(0, calls)
        assertEquals(latest, session.committed.value)
    }

    @Test
    fun `manual and debug Compress action tracks planning summarizing persisting completed stages and ContextTrace timeline`() = runTest {
        val harness = TestHarness(backgroundScope).apply { initialize() }
        val shortId = checkNotNull(harness.coordinator.authorizeDiagnostics(harness.observerId, harness.targetId))
        harness.targetSession.update { chat ->
            chat.copy(
                messageNodes = listOf(
                    MessageNode.of(UIMessage.user("Question 1 about architecture")),
                    MessageNode.of(UIMessage.assistant("Answer 1 with detailed architecture notes.\n".repeat(32))),
                    MessageNode.of(UIMessage.user("Question 2 follow up")),
                    MessageNode.of(UIMessage.assistant("Answer 2 ready for compaction")),
                )
            )
        }
        harness.targetSession.flush()

        val scopeKey = harness.targetSession.committed.value.let { it.debugScopeKey(harness.settingsFlow.value.localResources(it)) }
        val compressAction = ConversationAction.Compress("preserve facts", keep = 1)
        val proposal = harness.diagnostics.ensureProposal(
            observerId = harness.observerId,
            toolCallId = "call-compress",
            target = shortId,
            preview = "compress\nkeep: 1",
            reason = "test compaction",
            targetVersion = "v1",
            action = compressAction,
            scopeKey = scopeKey,
        )
        harness.diagnostics.consumeProposal(harness.observerId, "call-compress", approved = true, expectedId = proposal.requestId)
        assertTrue(
            harness.diagnostics.schedule(proposal, scopeKey, null) {
                harness.diagnostics.updateRequest(proposal.requestId, DebugRequestStatus.ACCEPTED, proposal.requestId)
            }
        )

        val observedStages = mutableListOf<String?>()
        val enteredSummarize = CompletableDeferred<Unit>()
        val releaseSummarize = CompletableDeferred<Unit>()

        val job = launch {
            runTrackedCompaction(
                session = harness.targetSession,
                target = LocalExecutionTarget(model, harness.provider, false),
                keep = 1,
                instructions = "preserve facts",
                diagnostics = harness.diagnostics,
                debugRequestId = proposal.requestId,
                onRefresh = harness.coordinator::refreshDiagnostics,
                meter = AppRequestMeter,
            ) { _, _, trace, _ ->
                observedStages += harness.diagnostics.request(proposal.requestId)?.stage
                trace("handoff_input", 240)
                enteredSummarize.complete(Unit)
                releaseSummarize.await()
                trace("handoff_output", 64)
                "## Handoff Summary\nFacts preserved."
            }
        }
        enteredSummarize.await()
        assertEquals("summarizing", harness.diagnostics.request(proposal.requestId)?.stage)
        assertEquals(DebugExecution.RUNNING, harness.diagnostics.request(proposal.requestId)?.execution)

        var stageDuringPersist: String? = null
        harness.targetStore.beforeWrite = {
            stageDuringPersist = harness.diagnostics.request(proposal.requestId)?.stage
        }
        releaseSummarize.complete(Unit)
        job.join()

        assertEquals(listOf("summarizing"), observedStages)
        assertEquals("persisting", stageDuringPersist)
        val finalRecord = checkNotNull(harness.diagnostics.request(proposal.requestId))
        assertEquals(DebugExecution.COMPLETED, finalRecord.execution)
        assertEquals("completed", finalRecord.stage)
        assertTrue(finalRecord.persisted)

        val traceJson = JsonInstant.parseToJsonElement(
            harness.diagnostics.traceJson(harness.observerId, shortId, afterSeq = 0, limit = 64)
        ).jsonObject
        val kinds = traceJson.getValue("events").jsonArray.map {
            val obj = it.jsonObject
            "${obj.getValue("phase").jsonPrimitive.content}:${obj.getValue("kind").jsonPrimitive.content}"
        }
        assertTrue(kinds.contains("compress:planning"))
        assertTrue(kinds.contains("compress:handoff_messages"))
        assertTrue(kinds.contains("compress:handoff_tools"))
        assertTrue(kinds.contains("compress:summarizing"))
        assertTrue(kinds.contains("compress:handoff_input"))
        assertTrue(kinds.contains("compress:handoff_output"))
        assertTrue(kinds.contains("compress:handoff_ms"))
        assertTrue(kinds.contains("compress:persisting"))
        assertTrue(kinds.contains("compress:completed"))

        // Also verify planning failure (keep too large -> NO_COMPACTABLE_HISTORY) records failed stage & errorCode.
        val failProposal = harness.diagnostics.ensureProposal(
            observerId = harness.observerId,
            toolCallId = "call-compress-fail",
            target = shortId,
            preview = "compress\nkeep: 99",
            reason = "empty range",
            targetVersion = "v2",
            action = ConversationAction.Compress("", keep = 99),
            scopeKey = scopeKey,
        )
        harness.diagnostics.consumeProposal(harness.observerId, "call-compress-fail", approved = true, expectedId = failProposal.requestId)
        harness.diagnostics.schedule(failProposal, scopeKey, null) {
            harness.diagnostics.updateRequest(failProposal.requestId, DebugRequestStatus.ACCEPTED, failProposal.requestId)
        }
        assertTrue(
            runCatching {
                runTrackedCompaction(
                    session = harness.targetSession,
                    target = LocalExecutionTarget(model, harness.provider, false),
                    keep = 99,
                    instructions = "",
                    diagnostics = harness.diagnostics,
                    debugRequestId = failProposal.requestId,
                    meter = AppRequestMeter,
                ) { _, _, _, _ -> error("unreachable") }
            }.isFailure
        )
        val failedRecord = checkNotNull(harness.diagnostics.request(failProposal.requestId))
        assertEquals(DebugExecution.FAILED, failedRecord.execution)
        assertEquals("planning", failedRecord.stage)
        assertEquals("NO_COMPACTABLE_HISTORY", failedRecord.errorCode)
        assertFalse(failedRecord.persisted)
    }

    @Test
    fun `dump_request enforces manual single-shot approval even under an active continuous lease, strips secrets, folds Base64, and delivers to workspace or paginated dump view`() = runTest {
        val workspaceDir = Files.createTempDirectory("observer-workspace").toFile()
        try {
            val harness = TestHarness(backgroundScope, workspaceRoot = workspaceDir).apply { initialize() }
            val interceptor = AIRequestInterceptor(harness.diagnostics)
            val largeBase64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVowMTIzNDU2Nzg5".repeat(20) // 960 chars

            // 1. Untracked conversation captures ZERO outbound requests.
            val untrackedId = Uuid.random()
            interceptor.intercept(
                proxyChain(
                    Request.Builder()
                        .url("https://generativelanguage.googleapis.com/v1beta/models/gemini:streamGenerateContent?key=$googleUrlKey")
                        .header("X-Session-ID", untrackedId.toString())
                        .header("Authorization", "Bearer $providerApiKey")
                        .post("""{"messages":[{"content":"untracked"}]}""".toRequestBody("application/json".toMediaType()))
                        .build()
                )
            )
            val shortId = checkNotNull(harness.coordinator.authorizeDiagnostics(harness.observerId, harness.targetId))
            assertNull("Untracked requests must never be retained", harness.diagnostics.latestCapture(harness.observerId, shortId))

            // 2. Tracked target records projected StepRequest + outbound HTTP with secrets stripped and Base64 folded.
            val step = StepRequest(
                messages = listOf(
                    UIMessage.user("inspect image").copy(
                        parts = listOf(
                            UIMessagePart.Text("Check https://proxy.example/v1?api_key=$providerApiKey"),
                            UIMessagePart.Image("data:image/png;base64,$largeBase64"),
                        )
                    )
                ),
                params = TextGenerationParams(
                    model = model,
                    customHeaders = listOf(
                        CustomHeader("Authorization", "Bearer $providerApiKey"),
                        CustomHeader("x-api-key", claudeApiKey),
                        CustomHeader("X-Custom-Trace", "trace-ok"),
                    ),
                    customBody = listOf(
                        CustomBody("api_key", JsonInstant.parseToJsonElement("\"$providerApiKey\"")),
                        CustomBody("seed", JsonInstant.parseToJsonElement("42")),
                    ),
                    sessionId = harness.targetId.toString(),
                ),
            )
            harness.diagnostics.recordProjectedStep(harness.targetId, "t-1", step.toSanitizedProjectedJson("t-1"))
            val outboundBody = buildJsonObject {
                put("model", "gpt-test")
                put("api_key", providerApiKey)
                put(
                    "messages",
                    JsonInstant.parseToJsonElement(
                        """[{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,$largeBase64"}},{"type":"input_image","data":"$largeBase64"}]}]"""
                    )
                )
            }.toString()
            interceptor.intercept(
                proxyChain(
                    Request.Builder()
                        .url("https://api.example.com/v1/chat/completions?key=$googleUrlKey&alt=sse")
                        .header("X-Session-ID", harness.targetId.toString())
                        .header("Authorization", "Bearer $providerApiKey")
                        .header("x-api-key", claudeApiKey)
                        .header("X-Custom-Token", "secret-custom-token")
                        .header("Accept", "text/event-stream")
                        .post(outboundBody.toRequestBody("application/json".toMediaType()))
                        .build()
                )
            )

            // 3. Start an active 30-minute continuous lease on (observerId, targetId).
            val grantTarget = checkNotNull(harness.coordinator.prepareDebugGrant(harness.observerId, harness.targetId))
            assertTrue(harness.coordinator.startContinuous(harness.observerId, grantTarget, DebugGrantOptions(30)))
            assertTrue(harness.diagnostics.leases.value.isNotEmpty())

            // Verify a normal action (set_title) DOES get a continuous lease under this grant.
            val titleTool = harness.propose("call-auto-title",
                """{"target":"$shortId","action":"set_title","text":"Auto Leased"}""")
            assertEquals(true, titleTool.metadata?.get("debug_continuous")?.jsonPrimitive?.booleanOrNull)
            assertNotNull(harness.diagnostics.proposal(harness.observerId, titleTool.approvalId)?.leaseId)

            // 4. Now propose dump_request under the SAME active continuous lease!
            val dumpTool = harness.propose("call-dump-ws",
                """{"target":"$shortId","action":"dump_request","reason":"inspect outbound payload"}""")
            val dumpProposal = checkNotNull(harness.diagnostics.proposal(harness.observerId, dumpTool.approvalId))
            assertNull("dump_request must ALWAYS force leaseId = null even with active continuous lease", dumpProposal.leaseId)
            assertEquals(false, dumpTool.metadata!!["debug_continuous"]!!.jsonPrimitive.boolean)
            assertEquals(true, dumpTool.metadata!!["debug_single_only"]!!.jsonPrimitive.boolean)

            // Auto-resolve via TurnApprovalHandler must NOT approve dump_request!
            val approvalHandler = harness.coordinator.turnApprovalHandler(harness.observerId)
            assertFalse(approvalHandler.tryAutoResolve(harness.observerSession, listOf(dumpTool)))
            // Automatic consumption must fail!
            assertFalse(
                harness.coordinator.resolveDebugSend(
                    harness.observerSession,
                    DebugCardDecision(dumpTool.approvalId, dumpProposal.requestId, approved = true),
                    automatic = true,
                )
            )
            // Bundling continuous DebugGrantOptions with dump_request must ALSO be rejected!
            assertFalse(
                harness.coordinator.resolveDebugSend(
                    harness.observerSession,
                    DebugCardDecision(dumpTool.approvalId, dumpProposal.requestId, approved = true, grant = DebugGrantOptions(15)),
                    automatic = false,
                )
            )
            // Before manual approval, debug_read(view=dump) must NOT expose any unapproved capture!
            val preRead = JsonInstant.parseToJsonElement(
                harness.coordinator.readDebug(
                    harness.observerId,
                    buildJsonObject { put("target", shortId); put("view", "dump") },
                )
            ).jsonObject
            assertEquals(false, preRead.getValue("available").jsonPrimitive.boolean)

            // As in production both rows were bound on load. Source deletion grants nothing,
            // but cannot sever the observer's own workspace or invalidate an unrelated target.
            harness.settingsFlow.value = harness.settingsFlow.value.copy(assistants = listOf(harness.targetAssistant),
                assistantId = harness.targetAssistant.id)
            // 5. Manual single-shot local approval (automatic = false, grant = null) -> delivers to /workspace/.debug/!
            assertTrue(
                harness.coordinator.resolveDebugSend(
                    harness.observerSession,
                    DebugCardDecision(dumpTool.approvalId, dumpProposal.requestId, approved = true, grant = null),
                    automatic = false,
                )
            )
            val dumpRecord = checkNotNull(harness.diagnostics.request(dumpProposal.requestId))
            assertEquals(DebugExecution.COMPLETED, dumpRecord.execution)
            assertEquals("workspace", dumpRecord.result?.get("delivered")?.jsonPrimitive?.content)
            assertEquals("/workspace/.debug/${dumpProposal.requestId}.json", dumpRecord.result?.get("path")?.jsonPrimitive?.content)

            val manager = checkNotNull(harness.workspaceManager)
            val writtenFile = File(manager.filesDir(harness.workspaceRootName), ".debug/${dumpProposal.requestId}.json")
            assertTrue("Expected dump file in newly initialized local workspace files/.debug/", writtenFile.isFile)
            val exportedContent = manager.readText(harness.workspaceRootName, ".debug/${dumpProposal.requestId}.json")
            assertFalse(exportedContent.contains(providerApiKey))
            assertFalse(exportedContent.contains(claudeApiKey))
            assertFalse(exportedContent.contains(googleUrlKey))
            assertFalse(exportedContent.contains("secret-custom-token"))
            assertFalse(exportedContent.contains(largeBase64))
            assertTrue(exportedContent.contains("[REDACTED]"))
            assertTrue(exportedContent.contains("BASE64 len=${largeBase64.length} sha256="))
            assertTrue(exportedContent.contains("\"projectedStep\""))
            assertTrue(exportedContent.contains("\"outboundHttp\""))
            assertNull(
                "SSH workspaces have no local file drop and must return null for paginated fallback",
                writeLocalWorkspaceDebugFile(
                    harness.workspaceEntity.copy(type = WorkspaceType.SSH.name),
                    manager,
                    ".debug/ssh.json",
                    "{}",
                ),
            )
            assertTrue(
                "Path traversal outside workspace root must be rejected",
                runCatching {
                    writeLocalWorkspaceDebugFile(harness.workspaceEntity, manager, "../../escape.json", "{}")
                }.isFailure,
            )

            // 6. Unbind observer workspace -> manual single-shot approval supports paginated readback via debug_read(view=dump)!
            harness.bindObserverWorkspace(enabled = false)
            val noWsTool = harness.propose("call-dump-mem", """{"target":"$shortId","action":"dump_request"}""")
            val memRequestId = noWsTool.metadata!!.getValue("debug_request_id").jsonPrimitive.content
            assertTrue(
                harness.coordinator.resolveDebugSend(
                    harness.observerSession,
                    DebugCardDecision(noWsTool.approvalId, memRequestId, approved = true),
                    automatic = false,
                )
            )
            val memRecord = checkNotNull(harness.diagnostics.request(memRequestId))
            assertEquals("paginated", memRecord.result?.get("delivered")?.jsonPrimitive?.content)
            val page1 = JsonInstant.parseToJsonElement(
                harness.coordinator.readDebug(
                    harness.observerId,
                    buildJsonObject {
                        put("target", shortId)
                        put("view", "dump")
                        put("requestId", memRequestId)
                        put("offset", 0)
                    },
                )
            ).jsonObject
            assertTrue(page1.getValue("totalChars").jsonPrimitive.int > 0)
            assertFalse(page1.toString().contains(providerApiKey))

            // 7. Revoking access immediately wipes captured requests and approved in-memory dumps.
            harness.coordinator.revokeDiagnostics(harness.observerId, harness.targetId)
            val afterRevoke = harness.coordinator.readDebug(
                harness.observerId,
                buildJsonObject { put("target", shortId); put("view", "dump") },
            )
            assertTrue(afterRevoke.contains("unknown_target"))
        } finally {
            workspaceDir.deleteRecursively()
        }
    }

    private fun proxyChain(request: Request): Interceptor.Chain =
        Proxy.newProxyInstance(
            Interceptor.Chain::class.java.classLoader,
            arrayOf(Interceptor.Chain::class.java),
        ) { _, method, args ->
            when (method.name) {
                "request" -> request
                "proceed" -> Response.Builder()
                    .request(args[0] as Request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()

                else -> error("Unexpected Chain call: ${method.name}")
            }
        } as Interceptor.Chain

    @Test
    fun `post restart research reads only selected authorized originals and revocation ends pagination`() = runTest {
        val harness = TestHarness(backgroundScope).apply { initialize() }
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val earlier = ContextJournal(backgroundScope, dispatcher) { File(harness.diagnosticsDir, "context") }
        earlier.setEnabled(true)
        val target = harness.targetSession.update {
            it.withTestResponse(checkNotNull(harness.settingsFlow.value.selectedSource(it)),
                listOf(ResponseBlock.Content(UIMessagePart.Text(providerApiKey))),
                reason = me.rerere.ai.ui.AssistantStopReason.COMPLETED)
        }
        val answer = target.messageNodes.last().selectedCandidate!!
        val step = answer.originals.filterIsInstance<me.rerere.rikkahub.data.model.ModelStep>().single()
        val link = ResearchLink(target.id, answer.id, step.executionId, step.id, Uuid.random())
        val recorder = checkNotNull(earlier.open(link))
        val foreignId = Uuid.random()
        val foreign = checkNotNull(earlier.open(link.copy(conversationId = foreignId)))
        repeat(4) {
            recorder.result(ResearchStage.READY)
            foreign.result(ResearchStage.CANCELLED)
        }
        val old = target.messageNodes.first().selectedId
        recorder.record { ResearchEvent.Processed(old, 0, me.rerere.rikkahub.data.ai.context.MarkStatus.HELD) }
        // A staged mark may refer to a different (no longer visible) original. Never let
        // the surviving receipt lend it visibility after authorization or on a later page.
        recorder.staged(old, 0, listOf("t:0123456789abcdef0123"))
        recorder.record { ResearchEvent.Read(old, null, "m:0123456789abcdef0123", 10, 64, 2000) }
        testScheduler.runCurrent()
        earlier.setEnabled(false)
        assertFalse(harness.diagnostics.isTracked(target.id))
        assertFalse(harness.diagnostics.contextJournal.enabled.value)
        suspend fun page(cursor: String? = null, id: Uuid = step.id) = JsonInstant.parseToJsonElement(
            harness.coordinator.readDebug(harness.observerId, buildJsonObject {
                put("target", "d1"); put("view", "research"); put("stepId", id.toString()); put("limit", 2)
                if (cursor != null) put("cursor", cursor)
            })
        ).jsonObject
        assertTrue("error" in page())
        assertEquals("d1", harness.coordinator.authorizeDiagnostics(harness.observerId, target.id))
        assertFalse(harness.diagnostics.isTracked(foreignId))
        assertNull(harness.diagnostics.latestCapture(harness.observerId, "d1"))
        val first = page()
        assertEquals(2, first.getValue("events").jsonArray.size)
        assertTrue(old.toString() in first.toString())
        assertTrue("HELD" in first.toString())
        assertFalse("t:0123456789abcdef0123" in first.toString())
        assertFalse(providerApiKey in first.toString())
        val next = first.getValue("nextCursor").jsonPrimitive.content
        assertFalse("CANCELLED" in page(next).toString())
        assertEquals(2, page(next).getValue("events").jsonArray.size)
        assertTrue(page(id = Uuid.random()).getValue("events").jsonArray.isEmpty())
        harness.targetSession.update { it.copy(contextState = it.contextState.copy(excludedMessages = setOf(old))) }
        assertFalse(old.toString() in page().toString())
        harness.targetSession.update { it.copy(contextState = it.contextState.copy(excludedMessages = setOf(answer.id))) }
        assertTrue(page(next).getValue("events").jsonArray.isEmpty())
        harness.coordinator.revokeDiagnostics(harness.observerId, target.id)
        assertEquals("unknown_target", page(next).getValue("error").jsonPrimitive.content)
    }

    private inner class TestHarness(
        private val scope: kotlinx.coroutines.CoroutineScope,
        private val workspaceRoot: File? = null,
    ) {
        val workspaceUuid: Uuid = Uuid.random()
        val workspaceRootName = "observer-ws"
        val workspaceManager: WorkspaceManager? = workspaceRoot?.let { WorkspaceManager(baseDir = it) }
        val workspaceEntity = WorkspaceEntity(
            id = workspaceUuid.toString(),
            name = "Observer Workspace",
            root = workspaceRootName,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val observerAssistant = Assistant(
            id = Uuid.random(),
            workspaceId = if (workspaceRoot != null) workspaceUuid else null,
        )
        val targetAssistant = Assistant(id = Uuid.random())
        val provider = ProviderSetting.OpenAI(models = listOf(model), apiKey = providerApiKey)
        val settingsFlow = MutableStateFlow(
            Settings(
                providers = listOf(provider),
                assistants = listOf(observerAssistant, targetAssistant),
                assistantId = observerAssistant.id,
            )
        )

        val observerId: Uuid = Uuid.random()
        val targetId: Uuid = Uuid.random()
        val diagnosticsDir = Files.createTempDirectory("coord-diag").toFile()
        val diagnostics = ChatDiagnostics(scope, { diagnosticsDir }, ContinuousDebug { 100L })

        private val initialObserver = Conversation.ofId(observerId, assistantId = observerAssistant.id)
            .copy(
                config = ConversationConfig(
                    chatModelId = model.id,
                    workspaceId = observerAssistant.workspaceId,
                ),
            ).bindConfig(settingsFlow.value)
        private val initialTarget = Conversation.ofId(targetId, assistantId = targetAssistant.id)
            .copy(
                title = "Initial Target",
                messageNodes = listOf(MessageNode.of(UIMessage.user("hello target"))),
                config = ConversationConfig(chatModelId = model.id),
            ).bindConfig(settingsFlow.value)

        val observerStore = FakeConversationStore(initialObserver)
        val targetStore = FakeConversationStore(initialTarget)
        val observerSession = ConversationSession(observerId, initialObserver, scope, observerStore, {})
        val targetSession = ConversationSession(targetId, initialTarget, scope, targetStore, {})

        val targetActionsPerformed = mutableListOf<ConversationAction>()
        var onBeforeTargetPerform: () -> Unit = {}

        suspend fun initialize() {
            observerSession.initialize(load = { initialObserver })
            targetSession.initialize(load = { initialTarget })
        }

        suspend fun propose(protocolId: String, args: String): UIMessagePart.Tool {
            val call = ResponseBlock.Call(protocolId, DEBUG_ACTION_TOOL_NAME, args, requiresDecision = true)
            val chat = observerSession.update {
                it.withTestResponse(checkNotNull(settingsFlow.value.selectedSource(it)), listOf(call))
            }
            val tool = coordinator.turnApprovalHandler(observerId)
                .prepareReview(chat.pendingToolCalls.single())
            val review = LocalReview(call.id, checkNotNull(tool.metadata))
            observerSession.update { it.changeCandidate(chat.messageNodes.last().id) { candidate -> candidate.append(review) } }
            observerSession.flush()
            return tool
        }

        fun bindObserverWorkspace(enabled: Boolean) {
            val wsId = workspaceUuid.takeIf { enabled }
            settingsFlow.value = settingsFlow.value.copy(
                assistants = settingsFlow.value.assistants.map {
                    if (it.id == observerAssistant.id) it.copy(workspaceId = wsId) else it
                }
            )
            observerSession.update {
                it.copy(config = it.config?.copy(workspaceId = wsId))
            }
        }

        private val sessions = mapOf(
            observerId to observerSession,
            targetId to targetSession,
        )

        val coordinator = CrossSessionCoordinator(
            scope = scope,
            diagnostics = diagnostics,
            monotonicClock = { 100L },
            watchLeases = false,
            host = object : CrossSessionHost {
                override val requestMeter = me.rerere.rikkahub.data.ai.AppRequestMeter
                override val resourceChanges = settingsFlow.map { Unit }
                override fun resources(chat: Conversation) = settingsFlow.value.localResources(chat)
                override fun picker(chat: Conversation) = settingsFlow.value.localOptions(chat)
                override fun getOrCreateSession(conversationId: Uuid): ConversationSession = sessions.getValue(conversationId)

                override suspend fun <T> withSession(
                    conversationId: Uuid,
                    block: suspend (ConversationSession) -> T,
                ): T = block(sessions.getValue(conversationId))

                override suspend fun <T> withLoadedSession(
                    conversationId: Uuid,
                    createIfMissing: Boolean,
                    block: suspend (ConversationSession) -> T,
                ): T {
                    val session = sessions.getValue(conversationId)
                    ensureInitialized(session)
                    return block(session)
                }

                override suspend fun ensureInitialized(session: ConversationSession) {
                    if (!session.isInitialized) {
                        val initial = if (session.id == observerId) initialObserver else initialTarget
                        session.initialize(load = { initial })
                    }
                }

                override suspend fun getConversation(conversationId: Uuid): Conversation? {
                    val session = sessions[conversationId] ?: return null
                    ensureInitialized(session)
                    return session.committed.value
                }

                override fun createHistoryReader(
                    conversationId: Uuid,
                    messages: () -> List<UIMessage>,
                ): ConversationHistoryReader = error("unused in this test")

                override suspend fun writeWorkspaceDebugFile(
                    workspaceId: String,
                    fileName: String,
                    content: String,
                ): String? {
                    val manager = workspaceManager ?: return null
                    if (workspaceId != workspaceUuid.toString()) return null
                    return writeLocalWorkspaceDebugFile(workspaceEntity, manager, ".debug/$fileName", content)
                }

                override fun launchObserverJob(observerId: Uuid, block: suspend () -> Unit): Job =
                    scope.launch(start = CoroutineStart.LAZY) { block() }

                override suspend fun continueObserverTurn(session: ConversationSession, claim: ReplyClaim) {}
                override suspend fun emitObserverTurnDone(observerId: Uuid) {}
                override suspend fun reportObserverApprovalFailure(session: ConversationSession, error: Exception) {
                    throw error
                }

                override fun stopTargetJobs(target: ConversationSession): List<Job> = target.cancelJobs()
                override fun submitTargetAction(id: Uuid, action: ConversationAction.Immediate, requestId: String) {
                    targetActionsPerformed += action
                }

                override suspend fun performTargetAction(
                    id: Uuid,
                    action: ConversationAction,
                    requestId: String,
                ): ActionResult {
                    onBeforeTargetPerform()
                    targetActionsPerformed += action
                    if (action is ConversationAction.EditQueued || action is ConversationAction.RemoveQueued) {
                        val item = targetSession.inbox.state.value.messages.single()
                        return ActionResult(queue = targetSession.changeQueued(item,
                            (action as? ConversationAction.EditQueued)?.parts, requestId))
                    }
                    if (action is ConversationAction.SetTitle) {
                        targetSession.update { it.copy(title = action.title) }
                        targetSession.flush()
                    }
                    return ActionResult()
                }
            },
        )
    }
}
