package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.model.*
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.ai.localOptions
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.web.routes.restoreWebParts
import me.rerere.rikkahub.web.dto.toDto
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.displayCard
import me.rerere.rikkahub.data.ai.context.isDebugDelegated
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.MaintenancePreview
import me.rerere.rikkahub.data.ai.context.requireApproval
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.ai.context.applyCommand
import me.rerere.rikkahub.data.ai.tools.local.buildDebugActionTool
import me.rerere.rikkahub.data.ai.tools.local.buildDebugReadTool
import me.rerere.rikkahub.data.ai.selectedSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class DebugActionsTest {
    private val model = Model(modelId = "test-model")
    private val assistant = Assistant(id = Uuid.random())
    private val settings = Settings(
        providers = listOf(ProviderSetting.OpenAI(models = listOf(model), apiKey = "never-expose-this")),
        assistants = listOf(assistant), assistantId = assistant.id,
    )
    private val image = UIMessagePart.Image("file:///private.png")
    private val message = UIMessage.user("first").copy(parts = listOf(UIMessagePart.Text("first"), image))
    private val alternative = UIMessage.user("z".repeat(9000))
    private val node = MessageNode(messages = listOf(message, alternative))
    private val chat = Conversation(assistantId = assistant.id, messageNodes = listOf(node), config = ConversationConfig(chatModelId = model.id))

    private fun args(fields: String) = JsonInstant.parseToJsonElement("""{"target":"d1",$fields}""").jsonObject
    private fun action(fields: String) = parseDebugCommand(args(fields), chat) { SettingsCatalog(settings).selectableModel(it).displayName }.action
    private suspend fun read(fields: String, value: Conversation = chat): JsonObject =
        debugReadView(args(fields), value.bindConfig(settings), InboxState(), settings.localOptions(value.bindConfig(settings)), null, meter = AppRequestMeter) { error("unexpected archive access") }

    private fun deleteAction() = action(""""action":"delete","messageId":"${message.id}"""")

    @Test fun `legacy equal sized tool decision invalidates a delete proposal`() {
        val tool = UIMessagePart.Tool("id", "write", "{}", approvalState = ToolApprovalState.Pending)
        val reply = UIMessage.assistant("").copy(parts = listOf(tool))
        val original = MessageNode.of(reply)
        fun proposal(part: UIMessagePart.Tool): ConversationAction {
            val current = chat.copy(messageNodes = listOf(original.copy(messages = listOf(reply.copy(parts = listOf(part))))))
            return parseDebugCommand(args(""""action":"delete","messageId":"${reply.id}""""), current) { null }.action
        }
        assertNotEquals(proposal(tool), proposal(tool.copy(approvalState = ToolApprovalState.Approved)))
    }

    @Test fun `legacy diagnostic history edits retain their marker through replacement and never export a request ID`() {
        val edit = action(""""action":"edit","messageId":"${message.id}","text":"from observer"""") as ConversationAction.Edit
        val changed = chat.editMessage(edit.messageId, edit.parts, delegatedBy = "private-request")
        val row = changed.currentMessages.single()
        assertTrue(row.isDebugDelegated)
        assertFalse(row.personalInput)
        assertFalse(JsonInstant.encodeToString(row).contains("private-request"))
        val replaced = changed.editMessage(row.id, listOf(image))
        assertTrue(checkNotNull(replaced.toDto().messages.single().contextStatus).delegated)
        assertFalse(replaced.currentMessages.single().personalInput)
    }

    @Test fun `diagnostic and Web status distinguish preset USER from a diagnostic edit`() = runTest {
        val source = settings.copy(assistants = listOf(assistant.copy(presetMessages = listOf(message))))
            .newConversation(Uuid.random(), assistant.id, null)
        val id = source.messageNodes.single().selectedId
        suspend fun origin(chat: Conversation): String {
            val row = read("\"view\":\"messages\"", chat).getValue("messages").jsonArray
                .map { it.jsonObject }.single { it.getValue("selected").jsonPrimitive.content == "true" }
            assertEquals(chat.messageNodes.single().selectedId.toString(), row.getValue("messageId").jsonPrimitive.content)
            val sourceLabel = row.getValue("context").jsonObject.getValue("origin").jsonPrimitive.content
            assertEquals(sourceLabel, chat.toDto().messages.single().contextStatus?.origin?.name)
            return sourceLabel
        }
        assertEquals("AUTHORED", origin(source))
        val edited = source.editMessage(id, listOf(image), delegatedBy = "private-id")
        assertEquals("DELEGATED", origin(edited))
        assertFalse(read("\"view\":\"messages\"", edited).toString().contains("private-id"))
    }

    @Test fun `v2 diagnostic card maps a shifted index to the exact receipt and respects exclusion and stale selection`() = runTest {
        val opening = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("opening")))
        val candidate = HistoryCandidate.answer(opening.id)
        val extra = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("constraint")))
        val step = ModelStep(Uuid.random(), settings.providers.first().executionSource(model), listOf(extra.id))
        val call = ResponseBlock.Call("provider", "read", "{}", false)
        val response = ModelResponse(step.id, listOf(call))
        val answer = candidate.append(extra, step, response, LocalResult(call.id, LocalResult.Outcome.SUCCESS,
            listOf(UIMessagePart.Text("receipt"))))
        val stored = chat.copy(messageNodes = emptyList()).addCandidate(Uuid.random(), HistoryCandidate.input(opening))
            .addCandidate(node.id, answer).bindConfig(settings)
        val view = read("\"view\":\"messages\"", stored)["messages"]!!.jsonArray.first().jsonObject
        assertEquals(candidate.id.toString(), view["messageId"]!!.jsonPrimitive.content)
        val block = view["parts"]!!.jsonArray.last().jsonObject
        assertEquals(response.id.toString(), block["originalId"]!!.jsonPrimitive.content)
        assertEquals("0", block["block"]!!.jsonPrimitive.content)
        assertEquals("2", block["index"]!!.jsonPrimitive.content)
        val version = view["context"]!!.jsonObject["version"]!!.jsonPrimitive.content
        val request = args("\"action\":\"select\",\"nodeId\":\"${node.id}\",\"index\":0,\"version\":\"$version\"")
        assertTrue(parseDebugCommand(request, stored) { null }.action is ConversationAction.Select)
        val switched = stored.addCandidate(node.id, HistoryCandidate.answer(opening.id))
        assertTrue(runCatching { parseDebugCommand(request, switched) { null } }.isFailure)
        val hidden = stored.copy(contextState = stored.contextState.copy(excludedMessages = setOf(extra.id)))
        val redacted = read("\"view\":\"messages\"", hidden).toString()
        assertTrue("constraint" !in redacted && "provider" !in redacted)
        assertTrue(runCatching { read("\"view\":\"message\",\"messageId\":\"${candidate.id}\"", hidden) }.isFailure)
    }

    @Test
    fun `diagnostic config and Web use selections only even after the role is frozen`() = runTest {
        val privateRole = assistant.copy(name = "private-name", systemPrompt = "private-instructions", maxTokens = 52371)
        val bound = chat.bindConfig(settings.copy(assistants = listOf(privateRole)))
        assertEquals(privateRole.systemPrompt, bound.config?.role?.systemPrompt)
        val output = read("\"view\":\"config\"", bound).toString() + JsonInstant.encodeToString(bound.toDto())
        assertTrue(model.id.toString() in output)
        for (marker in listOf("private-name", "private-instructions", "52371", "requiresConnectionParameters")) {
            assertFalse(marker in output)
        }
    }

    @Test
    fun `same UUID changed channel exposes explicit handover but never the approval binding or excluded originals`() = runTest {
        val target = checkNotNull(settings.selectedSource(chat))
        val hidden = "do-not-export"
        val call = ResponseBlock.Call("reused", "publish", "{}", requiresDecision = true,
            executionScope = hidden, metadata = args("\"signature\":\"$hidden\""))
        val reasoning = ResponseBlock.Content(UIMessagePart.Reasoning("ok", metadata = call.metadata))
        val waiting = chat.copy(messageNodes = emptyList()).withTestResponse(target, listOf(reasoning, call),
            question = message.parts)
        val message = ContextHistory(waiting).displayCard(waiting.currentMessages.last())
        val tool = message.getTools().single()
        assertTrue(tool.isPending)
        val command = ConversationAction.Continue(message.id)
        assertTrue(command.blocked(waiting, false, settings.selectedSource(waiting)))
        val rerouted = settings.copy(providers = listOf((settings.providers.single() as ProviderSetting.OpenAI)
            .copy(baseUrl = "https://different.invalid")))
        assertFalse(command.blocked(waiting, false, rerouted.selectedSource(waiting)))
        assertTrue(command.blocked(waiting, true, rerouted.selectedSource(waiting)))
        suspend fun row(source: Conversation) = debugReadView(args("\"view\":\"messages\""), source.bindConfig(rerouted), InboxState(), rerouted.localOptions(source.bindConfig(rerouted)), null, meter = AppRequestMeter) {
            error("no tool result requested")
        }.getValue("messages").jsonArray.first().jsonObject
        val exposed = row(waiting)
        assertEquals("true", exposed.getValue("canContinue").jsonPrimitive.content)
        val dto = waiting.toDto().messages.last().messages.single()
        assertEquals(message.parts, message.restoreWebParts(dto.parts))
        assertTrue(runCatching { message.restoreWebParts(dto.parts + tool) }.isFailure)
        val web = JsonInstant.encodeToString(dto)
        assertTrue(call.id.toString() in web)
        for (secret in listOf(hidden, target.continuationKey, "never-expose-this")) {
            assertFalse(secret in web || secret in exposed.toString())
        }
        val excluded = waiting.copy(contextState = ConversationContext(excludedMessages = setOf(message.id)))
        assertTrue(command.blocked(excluded, false, rerouted.selectedSource(excluded)))
        val omitted = row(excluded)
        assertEquals("false", omitted.getValue("canContinue").jsonPrimitive.content)
        assertFalse("parts" in omitted || "sources" in omitted)
    }

    @Test fun `web and debug cannot combine grants or reuse a preview across material choices`() = runTest {
        val answer = UIMessage.assistant("early condition ".repeat(2000))
        val source = chat.bindConfig(settings).copy(messageNodes = listOf(node, MessageNode.of(answer),
            MessageNode.of(UIMessage.user("continue"))))
        val target = settings.localTarget(source)
        val access = settings.localOptions(source).resources.access
        val options = MaintenanceOptions(MaintenanceIntent.FINISHED, includeRecent = true, focus = "private focus")
        val fields = """"options":${JsonInstant.encodeToString(options)}"""
        val result = read(""""view":"maintenance",$fields""", source)
        val preview = JsonInstant.decodeFromString<MaintenancePreview>(result.toString())
        val web = kotlinx.serialization.json.Json.decodeFromString<me.rerere.rikkahub.web.dto.MaintainRequest>(
            """{$fields,"version":"${preview.version}","confirmModel":true}""")
        val android = source.manualPlan(target, options, MaintenanceOrigin.USER, access = access, meter = AppRequestMeter).second
        assertEquals(android, preview)
        assertTrue(preview.requiresModel)
        assertFalse(source.manualPlan(null, options, MaintenanceOrigin.USER, access = access, meter = AppRequestMeter).second.readBack)
        assertFalse("private focus" in result.toString() || "early condition" in result.toString())
        android.requireApproval(web.options, web.version, web.confirmModel)
        val paid = action(""""action":"maintain",$fields,"version":"${web.version}","confirmModel":true""")
        assertTrue(paid.requiresModel)
        for (change in listOf(options.copy(includeRecent = false), options.copy(includeAttachments = true),
            options.copy(protect = listOf(answer.id)))) {
            val rebuilt = source.manualPlan(target, change, MaintenanceOrigin.DEBUG, access = access, meter = AppRequestMeter).second
            assertTrue(runCatching { rebuilt.requireApproval(change, web.version, true) }.isFailure)
        }
        for (invalid in listOf("""{"intent":"SMART","moveCompleted":true}""",
            """{"intent":"CLEAN_TOOLS","includeActivated":true}""",
            """{"intent":"TARGET","goal":"SIZE","tokens":1,"toolsOnly":true,"includeAttachments":true}""")) {
            assertTrue(runCatching { read(""""view":"maintenance","options":$invalid""", source) }.isFailure)
        }
        val old = args(""""options":{"intent":"TRIM_ONLY","goal":"MAX","protectActive":false}""").maintenanceOptions()
        assertFalse(old.moveCompleted || old.includeActivated || old.indexReads)
    }

    @Test
    fun `maintenance read is local paged and equivalent to the separately approved command`() = runTest {
        val current = UIMessage.user("next")
        val hidden = UIMessage.user("hidden")
        val source = chat.bindConfig(settings).copy(messageNodes = listOf(node, MessageNode.of(UIMessage.assistant("old")),
            MessageNode.of(hidden), MessageNode.of(current)), contextState = ConversationContext(excludedMessages = setOf(hidden.id)))
        val options = MaintenanceOptions(intent = MaintenanceIntent.HANDOFF, focus = "do not publish")
        val fields = """"options":${JsonInstant.encodeToString(options)}"""
        val view = read(""""view":"maintenance","limit":1,$fields""", source)
        val preview = JsonInstant.decodeFromString<MaintenancePreview>(view.toString())
        val manual = source.manualPlan(settings.localTarget(source), options, MaintenanceOrigin.USER,
            access = settings.localOptions(source).resources.access, meter = AppRequestMeter).second
        assertEquals(manual.copy(rows = manual.rows.take(1), nextOffset = 1), preview)
        assertTrue(preview.requiresModel)
        assertFalse(manual.rows.any { it.messageId == hidden.id })
        listOf("private.png", "never-expose-this", "do not publish", "first", "contextState").forEach {
            assertFalse(view.toString().contains(it))
        }
        val apply = """"action":"maintain","version":"${preview.version}",$fields"""
        val action = parseDebugCommand(args(apply), source) { SettingsCatalog(settings).selectableModel(it).displayName }.action as ConversationAction.Maintain
        assertTrue(action.requiresModel)
        assertTrue(action.blocked(source, true, null))
        preview.requireApproval(action.options, action.version, action.confirmModel)
        assertTrue(runCatching { action(""""action":"maintain",$fields""") }.isFailure)
        assertTrue(runCatching { action("""$apply,"confirmModel":true""") }.isFailure)
        assertTrue(runCatching { action(""""action":"maintain","version":"v","options":{"scop":"ALL"}""") }.isFailure)
        assertFalse(action(""""action":"maintain","version":"v","options":{}""").requiresModel)
        assertTrue(action(""""action":"maintain","version":"v","options":{},"confirmModel":true""").requiresModel)
        assertTrue(source.contextState.records.isEmpty())
    }

    @Test
    fun `read never authorizes execution and direct execution fails closed`() = runTest {
        val input = args(""""action":"stop"""")
        val readTool = buildDebugReadTool { "read" }
        val execute = buildDebugActionTool()
        assertTrue(readTool.isReadOnly)
        assertFalse(execute.isReadOnly)
        assertEquals(Requirement.Answer, execute.approvalPolicy?.invoke(input))
        assertTrue(runCatching { execute.execute(input) }.isFailure)
        val observer = Uuid.random()
        val d = ChatDiagnostics(this) { File("unused") }
        assertNull(d.authorize(observer, observer))
        d.authorize(observer, chat.id, DebugTargetSnapshot(chat.id, ""))
        val card = d.ensureProposal(observer, "call", "d1", "stop", "", "v", ConversationAction.Stop, "scope")
        assertNull(card.leaseId)
        assertFalse(d.schedule(card, "scope", null) { error("no approval") })
        assertTrue(runCatching {
            d.ensureProposal(observer, "call", "d1", "stop", "", "v", deleteAction(), "scope")
        }.isFailure)
        d.consumeProposal(observer, "call", true, card.requestId)
        d.revoke(observer, chat.id)
        assertFalse(d.schedule(card, "scope", null) { error("revoked") })
    }

    @Test
    fun `queued action cannot start after revoke and regrant or scope change`() = runTest {
        val observer = Uuid.random()
        val d = ChatDiagnostics(this) { File("unused") }
        val snapshot = DebugTargetSnapshot(chat.id, "")
        val short = d.authorize(observer, chat.id, snapshot)!!
        fun enqueue(call: String): String {
            val action = ConversationAction.Send(message.parts)
            val p = d.ensureProposal(observer, call, short, "send", "", "v", action, "scope")
            d.consumeProposal(observer, call, true, p.requestId)
            assertTrue(d.schedule(p, "scope", null) { d.progress(p.requestId, "queued") })
            return p.requestId
        }
        val first = enqueue("first")
        assertFalse(d.beginQueued(first, chat.id, "changed"))
        assertTrue(d.beginQueued(first, chat.id, "scope"))
        assertFalse(d.beginQueued(first, chat.id, "scope"))
        val second = enqueue("second")
        d.revoke(observer, chat.id)
        d.authorize(observer, chat.id, snapshot)
        assertFalse(d.beginQueued(second, chat.id, "scope"))
    }

    @Test
    fun `attachments resolve only within target and queue preserves receipt across edits`() {
        val send = action(""""action":"send","answer":false,"attachments":[{"messageId":"${message.id}","index":1}]""") as ConversationAction.Send
        assertEquals(listOf(image), send.parts)
        assertFalse(send.answer)
        assertFalse(send.requiresModel)
        assertFalse(send.blocked(chat, true, null))
        val inbox = ConversationInbox()
        inbox.enqueue(send.parts, send.answer, diagnostic = DiagnosticDispatch("request"))
        val id = inbox.state.value.messages.single().id
        inbox.finishEdit(id, listOf(UIMessagePart.Text("edited")))
        val queued = (inbox.takeNext() as InboxTurn.Message).message
        assertEquals("request", queued.debugRequestId)
        assertFalse(queued.answer)
        assertEquals(UIMessagePart.Text("edited"), queued.parts.single())
    }

    @Test
    fun `adaptive preference is valid and cannot clear a strict limit on approval`() {
        val adaptive = action(""""action":"policy","enabled":true,"triggerTokens":0,"keepRecentAgentSteps":3""") as ConversationAction.Policy
        assertEquals(0, adaptive.policy.triggerTokens)
        assertEquals(3, adaptive.policy.keepRecentAgentSteps)
        assertTrue(adaptive.preserveStrict)
        val current = adaptive.policy.copy(strictInputTokens = 60_000, triggerTokens = 42_000)
        assertEquals(60_000, adaptive.applyTo(current).strictInputTokens)
        val oldWeb = ConversationAction.Policy(adaptive.policy.copy(enabled = false), setOf("enabled"))
        assertEquals(current.copy(enabled = false), oldWeb.applyTo(current))
        assertNull(ConversationAction.Policy(adaptive.policy, setOf("strictInputTokens")).applyTo(current).strictInputTokens)
    }

    @Test fun `web and authorized diagnostic patches share ranges without changing a local-only policy`() = runTest {
        val original = ConversationContextPolicy(
            enabled = true, allowHandoff = false, strictInputTokens = 67_000, keepRecentAgentSteps = 60,
            targetPercent = 95, expansionPercent = 66,
        )
        val source = chat.copy(contextState = chat.contextState.copy(policy = original))
        val store = FakeConversationStore(source)
        val session = ConversationSession(source.id, source, backgroundScope, store, {})
        session.initialize(load = { source })
        fun web(fields: String) = ConversationAction.Policy.decode(JsonInstant.parseToJsonElement(fields).jsonObject)
        suspend fun submit(patch: ConversationAction.Policy) = session.writeContext {
            it.copy(contextState = it.contextState.copy(policy = patch.applyTo(it.contextState.policy)))
        }
        val change = action(""""action":"policy","triggerTokens":42000""") as ConversationAction.Policy
        assertEquals(web("""{"triggerTokens":42000}"""), change)
        submit(change)
        submit(web("""{"enabled":false}"""))
        submit(web("""{"enabled":true}"""))
        val actual = checkNotNull(store.persisted).contextState.policy
        assertEquals(original.copy(triggerTokens = 42_000), actual)
        assertFalse(actual.canHandoff)
        for (bad in listOf("\"triggerTokens\":999", "\"keepRecentAgentSteps\":1001", "\"enabled\":null")) {
            assertTrue(runCatching { web("{$bad}") }.isFailure)
            assertTrue(runCatching { action(""""action":"policy",$bad""") }.isFailure)
        }
        assertTrue(runCatching { action(""""action":"policy","allowHandoff":true""") }.isFailure)
        assertTrue(runCatching { action(""""action":"policy","strictInputTokens":null""") }.isFailure)
    }

    @Test fun `explicit policy fields survive reopening and old toggles cannot grant paid access`() {
        val legacy = JsonInstant.decodeFromString<ConversationContextPolicy>("""{"enabled":true,"keepRecentAgentSteps":17}""")
        assertTrue(legacy.canHandoff)
        assertEquals(75, legacy.targetPercent)
        assertEquals(8, JsonInstant.decodeFromString<ConversationContextPolicy>("{}").keepRecentAgentSteps)
        val local = legacy.copy(allowHandoff = false, strictInputTokens = 90_000)
        val patch = action(""""action":"policy","targetPercent":95,"expansionPercent":66""") as ConversationAction.Policy
        val next = patch.applyTo(local)
        val reopened = JsonInstant.decodeFromString<ConversationContextPolicy>(JsonInstant.encodeToString(next))
        assertEquals(local.copy(targetPercent = 95, expansionPercent = 66), reopened)
        val enable = action(""""action":"policy","enabled":true""") as ConversationAction.Policy
        assertFalse(enable.applyTo(reopened.copy(enabled = false)).canHandoff)
        assertEquals(0, patch.applyTo(local.copy(keepRecentAgentSteps = 0)).keepRecentAgentSteps)
        for (args in listOf("\"targetPercent\":76", "\"expansionPercent\":20", "\"allowHandoff\":true", "\"strictInputTokens\":null")) {
            assertTrue(runCatching { action(""""action":"policy",$args""") }.isFailure)
        }
    }

    @Test
    fun `invalid inputs never become commands`() {
        listOf(
            """"action":"send","text":"hello","approved":true""",
            """"action":"send","text":"hello","answer":"false"""",
            """"action":"send","text":"hello","url":"file:///other"""",
            """"action":"send","attachments":[{"messageId":"${Uuid.random()}","index":1}]""",
            """"action":"send","attachments":[{"messageId":"${message.id}","index":0}]""",
            """"action":"select","nodeId":"${node.id}","index":2""",
            """"action":"configure","modelId":"${Uuid.random()}"""",
            """"action":"approve_tool"""",
            """"action":"policy","enabled":true,"triggerTokens":-1,"keepRecentAgentSteps":1""",
            """"action":"delete","messageId":"${Uuid.random()}"""",
        ).forEach { fields -> assertTrue(fields, runCatching { action(fields) }.isFailure) }
    }

    @Test
    fun `debug diagnostics expose excluded status but not body or part names`() = runTest {
        val secret = "hidden-debug-body-and-private.png"
        val hidden = message.copy(parts = listOf(UIMessagePart.Text(secret), image))
        val excluded = chat.copy(
            messageNodes = listOf(MessageNode(messages = listOf(hidden, alternative))),
            contextState = ConversationContext(excludedMessages = setOf(hidden.id)),
        )
        val view = read(""""view":"messages","limit":2""", excluded)
        val encoded = view.toString()
        assertTrue(encoded.contains(hidden.id.toString()))
        assertTrue(encoded.contains("EXCLUDED") || encoded.contains("excluded"))
        assertFalse(encoded.contains(secret))
        assertFalse(encoded.contains("private.png"))
        assertTrue(runCatching { read(""""view":"message","messageId":"${hidden.id}""", excluded) }.isFailure)
    }

    @Test
    fun `read versions drive real context commands and stale approvals fail`() = runTest {
        val view = read(""""view":"messages","limit":1""")
        val row = view.getValue("messages").jsonArray.single().jsonObject
        assertEquals("1", view.getValue("nextOffset").jsonPrimitive.content)
        assertEquals(message.id.toString(), row.getValue("messageId").jsonPrimitive.content)
        val version = row.getValue("context").jsonObject.getValue("version").jsonPrimitive.content
        val pin = action(""""action":"context","messageId":"${message.id}","command":"pin_body","version":"$version"""") as ConversationAction.Context
        val pinned = chat.copy(contextState = ContextHistory(chat).applyCommand(pin.command, null).state)
        assertTrue(ContextHistory(pinned).statusFor(message.id)!!.bodyPinned)
        val shape = StepRequest(listOf(message), TextGenerationParams(model = model))
            .debugShape("turn", RequestBudget(500, 900, 6000L, 8000L), ContextHistory(pinned))
        assertTrue(shape.toString().contains("ORIGINAL:PINNED"))
        assertNotEquals(chat.debugApprovalKey(model, "pin"), pinned.debugApprovalKey(model, "pin"))
        assertTrue(runCatching { ContextHistory(pinned).applyCommand(pin.command, null) }.isFailure)
        val after = read(""""view":"messages","limit":1""", pinned)
        assertTrue(after.toString().contains("\"bodyPinned\":true"))
        val alt = read(""""view":"messages","offset":1""")
        assertTrue(alt.toString().contains(alternative.id.toString()))
        assertEquals(1000, read(""""view":"message","messageId":"${alternative.id}","offset":8000""").getValue("text").jsonPrimitive.content.length)
    }

    @Test
    fun `stop follows one job and queue actions follow the exact item`() {
        val job = Uuid.random()
        val stop = action(""""action":"stop"""")
        val item = QueuedMessage(parts = message.parts)
        val remove = action(""""action":"remove_queued","itemId":"${item.id}"""")
        fun version(action: ConversationAction, token: Uuid, row: QueuedMessage = item) =
            action.approvalVersion(chat, InboxState(listOf(row)), token, settings.localTarget(chat), "scope", "x")
        assertNotEquals(version(stop, job), version(stop, Uuid.random()))
        assertEquals(version(remove, job), version(remove, Uuid.random()))
        assertNotEquals(version(remove, job), version(remove, job, item.copy(parts = alternative.parts)))
        assertTrue(deleteAction().blocked(chat, true, null))
        assertFalse(remove.blocked(chat, true, null))
    }

    @Test
    fun `request evidence detects equal length rewrites without exposing prompt or source text`() {
        val user = UIMessage.user("```\n{{user}} private-code\n```")
        val history = ContextHistory(listOf(user), ConversationContext())
        val system = UIMessage.system("expanded-private\nother").copy(isSynthetic = true)
        fun evidence(input: UIMessage, expected: String?) = StepRequest(listOf(system, input), TextGenerationParams(model))
            .debugShape("turn", RequestBudget(1, 2, 3, 4), history, expected)
        val good = evidence(user, "expanded-private")
        assertEquals("true", good.getValue("systemExpansionMatches").toString())
        assertEquals("true", good.getValue("messages").jsonArray.last().jsonObject.getValue("sourceTextExact").toString())
        val changed = evidence(user.copy(parts = listOf(UIMessagePart.Text(user.toText().replace("user", "USER")))), "expanded")
        assertEquals("false", changed.getValue("systemExpansionMatches").toString())
        assertEquals("false", changed.getValue("messages").jsonArray.last().jsonObject.getValue("sourceTextExact").toString())
        assertFalse("systemExpansionMatches" in evidence(user, null))
        assertFalse((good.toString() + changed).contains("private"))
    }

    @Test
    fun `input shape includes actual budget and no text or provider configuration`() = runTest {
        val observer = Uuid.random()
        val d = ChatDiagnostics(this) { File("unused") }
        val shape = StepRequest(listOf(message), TextGenerationParams(model = model))
            .debugShape("turn", RequestBudget(500, 900, 6000L, 8000L))
        assertFalse(shape.toString().contains("first"))
        assertFalse(shape.toString().contains("private.png"))
        assertEquals("500", shape.getValue("estimatedInputTokens").jsonPrimitive.content)
        val measured = StepRequest(listOf(UIMessage.user("private-message")),
            TextGenerationParams(model.copy(providerContextLength = 8192)))
            .measure(settings.providers.first(), strictInputTokens = 2000, trackPrefix = true, meter = me.rerere.rikkahub.data.ai.AppRequestMeter)
        val budget = measured.step.debugShape("turn", measured.budget)
        assertEquals("PROVIDER", budget.getValue("windowSource").jsonPrimitive.content)
        assertEquals("2000", budget.getValue("inputLimit").jsonPrimitive.content)
        assertTrue("body" in budget.getValue("localInputCosts").jsonObject)
        assertFalse(budget.toString().contains("private-message"))
        assertFalse(budget.toString().contains("never-expose-this"))
        assertFalse(budget.toString().contains(measured.budget.prefix!!.protocol))
        assertFalse(read(""""view":"config"""").toString().contains("never-expose-this"))
        d.publishShape(chat.id, shape)
        d.authorize(observer, chat.id, DebugTargetSnapshot(chat.id, ""))
        assertNull(d.shapeFor(observer, "d1"))
        d.publishShape(chat.id, shape)
        assertEquals(shape, d.shapeFor(observer, "d1"))
        assertNull(d.shapeFor(Uuid.random(), "d1"))
        d.revoke(observer, chat.id)
        d.authorize(observer, chat.id, DebugTargetSnapshot(chat.id, ""))
        assertNull(d.shapeFor(observer, "d2"))
    }

    @Test
    fun `messages view exposes committedPartCount and supports lightweight includeText false mode`() = runTest {
        val interrupted = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("thought"), UIMessagePart.Text("partial visible answer")),
            committedPartCount = 0,
            stopReason = me.rerere.ai.ui.AssistantStopReason.ERROR,
        )
        val summarized = UIMessage.assistant("long original body text")
        val baseHistory = ContextHistory(listOf(message, interrupted, summarized), ConversationContext())
        val withSummary = baseHistory.applyCommand(
            me.rerere.rikkahub.data.ai.context.ContextCommand(
                messageId = summarized.id,
                version = baseHistory.statusFor(summarized.id)!!.version,
                action = me.rerere.rikkahub.data.ai.context.ContextAction.SUMMARY,
                text = "custom summary body",
            ),
            null,
        )
        val targetChat = chat.copy(
            messageNodes = listOf(
                MessageNode(messages = listOf(message)),
                MessageNode(messages = listOf(interrupted)),
                MessageNode(messages = listOf(summarized)),
            ),
            contextState = withSummary.state,
        )
        val metaOnly = read(""" "view":"messages","limit":3,"includeText":false """, targetChat)
        val rows = metaOnly.getValue("messages").jsonArray
        val summarizedRow = rows[0].jsonObject
        val interruptedRow = rows[1].jsonObject

        assertFalse("text" in summarizedRow)
        assertFalse("truncated" in summarizedRow)
        assertEquals(22, interruptedRow.getValue("textChars").jsonPrimitive.content.toInt())
        assertEquals(2, interruptedRow.getValue("partCount").jsonPrimitive.content.toInt())
        assertEquals(0, interruptedRow.getValue("committedPartCount").jsonPrimitive.content.toInt())
        assertFalse(metaOnly.toString().contains("partial visible answer"))
        assertFalse(metaOnly.toString().contains("custom summary body"))
        assertTrue(summarizedRow.getValue("context").jsonObject.containsKey("summaryTokens"))
    }

    @Test
    fun `revoking an observer leaves other observers and its own inbound grants alone`() = runTest {
        val a = Uuid.random()
        val b = Uuid.random()
        val d = ChatDiagnostics(this) { File("unused") }
        d.authorize(a, b, DebugTargetSnapshot(b, ""))
        d.authorize(b, a, DebugTargetSnapshot(a, ""))
        d.authorize(chat.id, b, DebugTargetSnapshot(b, ""))
        d.revokeObserver(a)
        assertFalse(d.isAuthorized(a, b))
        assertTrue(d.isAuthorized(b, a))
        assertTrue(d.isAuthorized(chat.id, b))
    }

    @Test
    fun `diagnostic edit of normal and delegated queued messages enforces separate grant scope observer and single use`() = runTest {
        val observerA = Uuid.random()
        val observerB = Uuid.random()
        val d = ChatDiagnostics(this) { File("unused") }
        val snap = DebugTargetSnapshot(chat.id, "")
        val shortA = checkNotNull(d.authorize(observerA, chat.id, snap))
        val shortB = checkNotNull(d.authorize(observerB, chat.id, snap))

        fun enqueueSend(observer: Uuid, short: String, call: String, scope: String): String {
            val proposal = d.ensureProposal(observer, call, short, "send", "", "v", ConversationAction.Send(message.parts), scope)
            d.consumeProposal(observer, call, true, proposal.requestId)
            assertTrue(d.schedule(proposal, scope, null) {
                d.updateRequest(proposal.requestId, DebugRequestStatus.ACCEPTED, proposal.requestId)
                d.progress(proposal.requestId, "queued")
            })
            return proposal.requestId
        }
        fun acceptEdit(observer: Uuid, short: String, call: String, itemId: Uuid, scope: String): String {
            val editAction = ConversationAction.EditQueued(itemId, listOf(UIMessagePart.Text("edited")))
            val proposal = d.ensureProposal(observer, call, short, "edit", "", "v", editAction, scope)
            d.consumeProposal(observer, call, true, proposal.requestId)
            assertTrue(d.schedule(proposal, scope, null) {
                d.updateRequest(proposal.requestId, DebugRequestStatus.ACCEPTED, proposal.requestId)
            })
            return proposal.requestId
        }

        // 1. Normal user-queued message edited by diagnostic request `second` (debugRequestId == null, editedBy == second).
        val inbox = ConversationInbox()
        inbox.enqueue(listOf(UIMessagePart.Text("user normal")), answer = true)
        val normalId = inbox.state.value.messages.single().id
        val editNormal = acceptEdit(observerA, shortA, "edit-normal", normalId, "scope-1")
        inbox.finishEdit(normalId, listOf(UIMessagePart.Text("edited")), editor = editNormal)
        val editedNormal = (inbox.takeNext() as InboxTurn.Message).message
        assertNull(editedNormal.debugRequestId)
        assertEquals(editNormal, editedNormal.editedBy)
        assertTrue(editedNormal.isDelegated)
        assertEquals(InputOrigin.Delegated(editNormal), editedNormal.asHistoryInput().origin)
        assertTrue(editedNormal.asUserMessage().let { it.isDebugDelegated && !it.personalInput })
        // Scope change fails closed; matching scope passes once and cannot be replayed.
        assertFalse(d.beginQueued(editedNormal.copy(id = Uuid.random()), chat.id, "scope-1"))
        assertFalse(d.beginQueued(editedNormal, chat.id, "scope-2"))
        assertTrue(d.beginQueued(editedNormal, chat.id, "scope-1"))
        assertTrue(d.isQueuedAuthorized(null, editNormal, chat.id, "scope-1"))
        assertFalse(d.isQueuedAuthorized(null, editNormal, chat.id, "scope-2"))
        assertFalse(d.beginQueued(editedNormal, chat.id, "scope-1"))

        // 2. Delegated queued message `first` edited by another observer `observerB` -> rejected!
        val firstSend = enqueueSend(observerA, shortA, "send-1", "scope-1")
        inbox.enqueue(listOf(UIMessagePart.Text("from A")), answer = true, diagnostic = DiagnosticDispatch(firstSend))
        val delId = inbox.state.value.messages.single().id
        val crossObserverEdit = acceptEdit(observerB, shortB, "edit-by-B", delId, "scope-1")
        inbox.finishEdit(delId, listOf(UIMessagePart.Text("hijacked by B")), editor = crossObserverEdit)
        val crossEdited = (inbox.takeNext() as InboxTurn.Message).message
        assertFalse(d.beginQueued(crossEdited, chat.id, "scope-1"))

        // 3. Delegated queued message `first2` edited by SAME observer `edit2`: scope change or revoke+regrant rejects!
        val firstSend2 = enqueueSend(observerA, shortA, "send-2", "scope-1")
        inbox.enqueue(message.parts, diagnostic = DiagnosticDispatch(firstSend2))
        val same = inbox.state.value.messages.single()
        val sameObserverEdit = acceptEdit(observerA, shortA, "edit-by-A", same.id, "scope-1")
        inbox.finishEdit(same.id, listOf(UIMessagePart.Text("edited")), sameObserverEdit)
        inbox.pause()
        assertNull(inbox.takeNext())
        inbox.resume()
        val resumed = (inbox.takeNext() as InboxTurn.Message).message
        assertFalse(d.beginQueued(resumed, chat.id, "scope-changed"))
        d.revoke(observerA, chat.id)
        d.authorize(observerA, chat.id, snap)
        assertFalse(d.beginQueued(resumed, chat.id, "scope-1"))

        // 4. EditQueued approvalVersion binds scope, answer, debugRequestId and editedBy.
        inbox.enqueue(listOf(UIMessagePart.Text("queued")), answer = true)
        val qItem = inbox.state.value.messages.single()
        val editCmd = ConversationAction.EditQueued(qItem.id, listOf(UIMessagePart.Text("new")))
        val v1 = editCmd.approvalVersion(chat, inbox.state.value, null, null, "scope-a", "new")
        val v2 = editCmd.approvalVersion(chat, inbox.state.value, null, null, "scope-b", "new")
        assertNotEquals(v1, v2)

        // 5. v2 InputOrigin.Delegated (including attachment-only) sets MessageContextStatus.delegated & excludes personalInput.
        val delegatedInput = HistoryInput(InputOrigin.Delegated("req-99"), listOf(image))
        val v2DelegatedChat = chat.copy(messageNodes = listOf(MessageNode(candidates = listOf(HistoryCandidate.input(delegatedInput)))))
        val status = checkNotNull(ContextHistory(v2DelegatedChat).statusFor(delegatedInput.id))
        assertTrue(status.delegated)
        assertTrue(v2DelegatedChat.toDto().messages.single().contextStatus?.delegated == true)
        assertFalse(ContextHistory(v2DelegatedChat).branch.single().personalInput)
    }
    @Test fun `diagnostic activity follows injected information advice without changing explicit marks`() = runTest {
        val sample = me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads
            .readOnlyInvestigationInterruptedFixture(withWorkingNotes = true)
        val current = sample.conversation.bindConfig(sample.settings)
        suspend fun inspect(active: Boolean) = debugReadView(args("\"view\":\"messages\""), current, InboxState(),
            sample.settings.localOptions(current), null, information = me.rerere.rikkahub.data.ai.context.InformationPolicy {
                if (active) me.rerere.rikkahub.data.ai.context.MaterialUse.ACTIVE else me.rerere.rikkahub.data.ai.context.MaterialUse.ORDINARY
            }, meter = AppRequestMeter) { error("must not read archives") }
        val off = inspect(false)
        val on = inspect(true)
        assertEquals("0", off.getValue("automaticActiveParts").toString())
        assertTrue(on.getValue("automaticActiveParts").toString().toInt() > 0)
        assertEquals(off.getValue("explicitActiveRefs"), on.getValue("explicitActiveRefs"))
    }

}
