package me.rerere.rikkahub.web

import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.service.SettingsCatalog
import me.rerere.rikkahub.data.ai.localOptions
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.ai.provider.OAuthCredential
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkahub.data.ai.SearchDelivery
import me.rerere.rikkahub.service.preview
import me.rerere.rikkahub.service.searchPlan
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.service.RunningExecution
import me.rerere.rikkahub.service.debugReadView
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.selectedSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.MaintenanceRecord
import me.rerere.rikkahub.service.manualPlan
import me.rerere.rikkahub.web.dto.MaintainRequest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.rikkahub.service.withTestResponse
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.TurnFailure
import me.rerere.rikkahub.service.ExecutionFailure
import me.rerere.rikkahub.service.ConversationSessionManager
import me.rerere.rikkahub.service.checkpoint
import me.rerere.rikkahub.service.commitReply
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.observeStream
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.ToolEnvironment
import me.rerere.rikkahub.service.options
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.MessagePreviewEvent
import me.rerere.rikkahub.web.dto.NodeCommitEvent
import me.rerere.rikkahub.web.dto.PreviewTarget
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.ReplyActionEvent
import me.rerere.rikkahub.web.dto.OptionsChangedEvent
import me.rerere.rikkahub.web.dto.toWebSettings
import me.rerere.rikkahub.web.dto.webOptions
import me.rerere.rikkahub.web.routes.EventPayload
import me.rerere.rikkahub.web.routes.conversationEvents
import me.rerere.rikkahub.web.routes.conversationStopRoute
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.routes.sendAction
import me.rerere.rikkahub.web.routes.webSendStatus
import me.rerere.rikkahub.service.QueueReceipt
import me.rerere.rikkahub.web.routes.conversationStreamRoute
import me.rerere.rikkahub.web.routes.streamHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.uuid.Uuid

class ConversationStreamTest {
    private val user = MessageNode.of(UIMessage.user("old history must not stream"))
    private val source = Conversation.ofId(Uuid.random(), messages = listOf(user))
    private val reply = UIMessage.assistant("final")
    private val nodeId = Uuid.random()
    private val store = FakeConversationStore(source)
    private val errors = MutableStateFlow(emptyList<ChatError>())

    private fun manager(scope: CoroutineScope) = ConversationSessionManager(
        scope, store, { Conversation.ofId(it) }, { _, _ -> },
    )

    private fun ConversationSessionManager.stream() = observeStream(source.id, errors) { session ->
        session.initialize(load = { store.persisted })
    }

    private inline fun <reified T> EventPayload.decode(): T = JsonInstant.decodeFromString(json)

    @Test
    fun `connected Web sees only a revision bound action when a pending endpoint is edited`() = runTest {
        val model = Model(modelId = "same")
        val role = Assistant(chatModelId = model.id)
        val provider = ProviderSetting.OpenAI(models = listOf(model))
        val settings = MutableStateFlow(Settings(assistants = listOf(role), chatModelId = model.id, providers = listOf(provider)))
        val chat = settings.value.newConversation(source.id, role.id, null)
        val waiting = chat.withTestResponse(checkNotNull(settings.value.selectedSource(chat)),
            listOf(ResponseBlock.Call("id", "write", "{}", true)), question = user.currentMessage.parts)
        store.persisted = waiting
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        var conversions = 0
        val reader = launch {
            manager.observeStream(source.id, errors, settings) { it.initialize(load = { store.persisted }) }
                .conversationEvents(hints = { settings.value.streamHints(it) }) { current, generating ->
                    conversions++
                    current.toDto(generating)
                }.toList(frames)
        }
        runCurrent()
        val snapshot = frames.single().decode<ConversationSnapshotEvent>()
        assertEquals("APPROVAL", snapshot.conversation.replyAction)
        assertEquals(waiting.messageNodes.last().selectedId.toString(), snapshot.conversation.replyMessageId)
        settings.value = settings.value.copy(providers = listOf(provider.copy(name = "renamed")))
        runCurrent()
        assertEquals(1, frames.size)
        settings.value = settings.value.copy(providers = listOf(provider.copy(baseUrl = "https://other.invalid")))
        runCurrent()
        assertEquals("reply_action", frames.last().event)
        assertEquals(ReplyActionEvent(snapshot.incarnation, snapshot.commitSeq, "HANDOVER"), frames.last().decode<ReplyActionEvent>())
        assertFalse(frames.last().json.contains("old history") || frames.last().json.contains("other.invalid"))
        settings.value = settings.value.copy(providers = listOf(provider))
        runCurrent()
        assertEquals("APPROVAL", frames.last().decode<ReplyActionEvent>().replyAction)
        assertEquals(3, frames.size)
        assertEquals(1, conversions)
        reader.cancelAndJoin()
    }

    @Test
    fun `private route changes refresh options on an open stream without publishing a channel or a credential`() = runTest {
        val account = ProviderSetting.ChatGPT(name = "same", credential = OAuthCredential("private-token"))
        val model = Model("entry", providerOverwrite = account)
        val owner = ProviderSetting.OpenAI(name = "same", models = listOf(model))
        val role = Assistant()
        val original = Settings(chatModelId = model.id, assistants = listOf(role), providers = listOf(owner))
        val settings = MutableStateFlow(original)
        val select = ConversationAction.Configure(modelId = model.id)
        val draft = original.newConversation(source.id, role.id, null).choose(SettingsCatalog(original), select)
        store.persisted = draft
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch {
            manager.observeStream(source.id, errors, settings) { it.initialize(load = { store.persisted }) }
                .conversationEvents(hints = { settings.value.streamHints(it) }).toList(frames)
        }
        runCurrent()
        val initial = frames.single().decode<ConversationSnapshotEvent>()
        val session = checkNotNull(manager.get(source.id))
        fun checkHint(seq: Long, available: Boolean) {
            val frame = frames.last()
            assertEquals("options_changed", frame.event)
            assertEquals(OptionsChangedEvent(initial.incarnation, seq), frame.decode<OptionsChangedEvent>())
            assertEquals(original.toWebSettings(), settings.value.toWebSettings())
            val current = session.committed.value
            val options = current.options(settings.value.localOptions(current), true, ToolEnvironment()).webOptions()
            assertEquals(initial.conversation.config, options.selected)
            assertEquals(available, options.canGenerate)
            assertEquals(!available, options.modelUnavailable)
        }
        fun change(connection: ProviderSetting?) {
            settings.value = original.copy(providers = listOf(owner.copy(models = listOf(model.copy(providerOverwrite = connection)))))
            runCurrent()
        }
        change(account.copy(credential = OAuthCredential("rotated-private-token")))
        assertEquals(1, frames.size) // Credentials changed, capabilities did not.
        change(account.copy(credential = null))
        checkHint(initial.commitSeq, false)
        change(account)
        checkHint(initial.commitSeq, true)
        change(null)
        checkHint(initial.commitSeq, false)
        assertEquals(4, frames.size)

        // Android accepts the owner. Only the private pin changes, not the visible model UUID.
        session.updateConfiguration({ it.choose(SettingsCatalog(settings.value), select) }, { store.persisted = it })
        runCurrent()
        assertEquals(listOf("node_commit", "options_changed"), frames.drop(4).map { it.event })
        checkHint(initial.commitSeq + 1, true)
        assertTrue(frames.none { "private-token" in it.json || account.id.toString() in it.json })
        reader.cancelAndJoin()
    }

    @Test fun `web search only is scoped to one new message and never accepts tool declarations`() {
        val parts = listOf(UIMessagePart.Text("query"))
        val old = """{"parts":[{"type":"text","text":"query"}]}"""
        val only = old.dropLast(1) + """, "searchOnly":true}"""
        assertEquals(ConversationAction.Send(parts, searchOnly = true), JsonInstant.decodeFromString<SendMessageRequest>(only).sendAction())
        assertEquals(ConversationAction.Send(parts), JsonInstant.decodeFromString<SendMessageRequest>(old).sendAction())
        val tool = UIMessagePart.Tool("call", "model_search", "{}")
        assertTrue(runCatching { SendMessageRequest(listOf(tool), searchOnly = true).sendAction() }.isFailure)
    }

    @Test fun `model override policy alone invalidates options and preset preview not running delivery`() = runTest {
        val endpoint = ProviderSetting.Google(apiKey = "private-key", clientCompat = ClientCompatProfile.DSH,
            baseUrl = "https://private-host.invalid/v1beta")
        val model = Model("same", abilities = listOf(ModelAbility.TOOL), providerOverwrite = endpoint)
        val owner = ProviderSetting.Google(models = listOf(model))
        val role = Assistant(chatModelId = model.id)
        val original = Settings(chatModelId = model.id, assistants = listOf(role), providers = listOf(owner))
        val settings = MutableStateFlow(original)
        val chat = original.newConversation(source.id, role.id, null).choose(SettingsCatalog(original), ConversationAction.Search(false, true))
        val plan = chat.preview(SettingsCatalog(original), role.id)
        assertEquals(SearchDelivery.KEEP_FUNCTIONS, plan.impact.plan.delivery)
        val bound = chat.options(original.localOptions(chat), true, ToolEnvironment())
        val running = RunningExecution(Uuid.random(), SessionActivity.Generating, search = bound.resolution.searchPlan())
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch {
            manager.observeStream(chat.id, errors, settings) { it.initialize(load = { chat }) }
                .conversationEvents(hints = { settings.value.streamHints(it) }).toList(frames)
        }
        runCurrent()
        val snapshot = frames.single().decode<ConversationSnapshotEvent>()
        val separate = endpoint.copy(dshTools = GoogleToolOptions(GoogleToolPolicy.SEPARATE_REQUEST))
        settings.value = original.copy(providers = listOf(owner.copy(models = listOf(model.copy(providerOverwrite = separate)))))
        runCurrent()
        assertEquals(listOf("snapshot", "options_changed"), frames.map { it.event })
        assertEquals(OptionsChangedEvent(snapshot.incarnation, snapshot.commitSeq), frames.last().decode<OptionsChangedEvent>())
        assertTrue(runCatching { plan.commit(SettingsCatalog(settings.value), chat) }.isFailure)
        val inputs = settings.value.localOptions(chat)
        val options = chat.options(inputs, true, ToolEnvironment()).webOptions(running)
        assertTrue(options.selected.builtInSearch && options.builtInSearch)
        assertEquals(SearchDelivery.SEPARATE, options.nextSearch.delivery)
        assertEquals(SearchDelivery.KEEP_FUNCTIONS, options.runningSearch?.delivery)
        val debug = debugReadView(JsonInstant.parseToJsonElement("""{"view":"config"}""").jsonObject,
            chat, me.rerere.rikkahub.service.InboxState(), inputs, null, running = true, execution = running,
            meter = AppRequestMeter,
        ) { error("preview cannot read history") }
        assertEquals(JsonInstant.encodeToJsonElement(options), debug["options"])
        for (hidden in listOf("private-", "dshTools", "clientCompat", endpoint.id.toString(), running.id.toString())) {
            assertTrue(hidden !in debug.toString() && frames.none { hidden in it.json })
        }
        reader.cancelAndJoin()
    }

    @Test
    fun `the same selection refreshes on protocol change and diagnostics never substitute next for running`() = runTest {
        val model = Model("same", abilities = listOf(ModelAbility.REASONING), customBodies = listOf(
            CustomBody("private", JsonInstant.parseToJsonElement("""{"token":"secret-body"}""")),
        ))
        val owner = ProviderSetting.OpenAI(name = "same", models = listOf(model), baseUrl = "https://secret-url.invalid/v1",
            apiKey = "secret-header", useResponseApi = false)
        val role = Assistant()
        val original = Settings(chatModelId = model.id, assistants = listOf(role), providers = listOf(owner))
        val settings = MutableStateFlow(original)
        val chat = original.newConversation(source.id, role.id, null).choose(SettingsCatalog(original),
            ConversationAction.Configure(modelId = model.id, reasoning = ReasoningLevel.MAX))
        val current = chat.options(original.localOptions(chat), true, ToolEnvironment())
        val active = RunningExecution(Uuid.random(), SessionActivity.Generating, reasoning = current.reasoning)
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch {
            manager.observeStream(chat.id, errors, settings) { it.initialize(load = { chat }) }
                .conversationEvents(hints = { settings.value.streamHints(it) }).toList(frames)
        }
        runCurrent()
        settings.value = original.copy(providers = listOf(owner.copy(useResponseApi = true)))
        runCurrent()
        assertEquals(2, frames.size)
        assertEquals("options_changed", frames.last().event)
        val inputs = settings.value.localOptions(chat)
        val android = chat.options(inputs, true, ToolEnvironment())
        val options = android.webOptions(active)
        assertEquals(mapOf("reasoning_effort" to "max"), options.runningReasoning?.requested)
        assertEquals(mapOf("reasoning.effort" to "max"), options.nextReasoning?.requested)
        assertEquals(android.reasoning?.requested?.fields, options.nextReasoning?.requested)
        val debug = debugReadView(JsonInstant.parseToJsonElement("""{"view":"config"}""").jsonObject,
            chat, me.rerere.rikkahub.service.InboxState(), inputs, null, running = true, execution = active,
            meter = AppRequestMeter,
        ) { error("no history read for options") }
        val body = JsonInstant.encodeToJsonElement(options)
        assertEquals(body, debug["options"])
        for (field in listOf("nextReasoning", "runningReasoning")) {
            assertEquals(setOf("selected", "enabled", "declared", "choices", "requested", "equivalents", "overridden", "protected"),
                body.jsonObject.getValue(field).jsonObject.keys)
        }
        for (hidden in listOf("secret-", owner.id.toString(), active.id.toString(), "customBodies", "customHeaders")) {
            assertTrue(hidden !in body.toString() && hidden !in debug.toString() && frames.none { hidden in it.json })
        }
        reader.cancelAndJoin()
    }

    @Test
    fun `maintenance wire shape contains only the plan and reported counters`() = runTest {
        val options = MaintenanceOptions(focus = "not echoed")
        val (_, plan) = source.manualPlan(Settings().localTarget(source), options, MaintenanceOrigin.USER, meter = AppRequestMeter)
        val json = JsonInstant.encodeToString(plan)
        assertFalse(json.contains("old history"))
        assertFalse(json.contains("not echoed"))
        assertFalse(json.contains("contextState"))
        val request = MaintainRequest(options, plan.version)
        assertEquals(request, JsonInstant.decodeFromString<MaintainRequest>(JsonInstant.encodeToString(request)))
        val record = MaintenanceRecord(1L, "agent", "no_safe_range", 20, 20, 15, 5, 0, 2, 0, 5,
            attemptedSource = "private", estimatedNetTokens = 0)
        val chat = source.copy(contextState = source.contextState.copy(records = listOf(record)))
        assertNull(chat.toDto().maintenanceFollowUp?.cacheRead)
        val lookup = UIMessagePart.Tool("call", "conversation_history", "{}", output = listOf(UIMessagePart.Text("ok")),
            finishedAt = kotlin.time.Clock.System.now())
        val next = reply.copy(parts = listOf(lookup), finishedAt = reply.createdAt,
            lastUsage = TokenUsage(10, 1, details = TokenDetails(input = 10, cacheRead = 6)))
        val dto = chat.copy(messageNodes = listOf(user, MessageNode.of(next))).toDto()
        assertEquals(6, dto.maintenanceFollowUp?.cacheRead)
        assertEquals(1, dto.maintenanceFollowUp?.historyReads)
        assertFalse(JsonInstant.encodeToString(dto.maintenance).contains("private"))
        assertEquals("no_safe_range", dto.maintenance.single().result)
    }

    @Test
    fun `30 chunks cost zero full conversions and neither checkpoint nor terminal waits for a tick`() = runTest {
        val manager = manager(backgroundScope)
        var conversions = 0
        val frames = mutableListOf<EventPayload>()
        val reader = launch {
            manager.stream().conversationEvents { conversation, generating ->
                conversions++
                conversation.toDto(generating)
            }.toList(frames)
        }
        runCurrent()
        val session = checkNotNull(manager.get(source.id))
        assertEquals(source.toDto(), frames.single().decode<ConversationSnapshotEvent>().conversation)
        assertEquals(1, conversions)
        conversions = 0
        frames.clear()
        val turn = session.beginReply("turn", source, nodeId, null)
        repeat(30) { i ->
            session.showPreview(turn, reply.copy(parts = listOf(UIMessagePart.Text("chunk $i"))))
            advanceTimeBy(5)
            runCurrent() // Run a due 40 ms sample before writing the next chunk at that instant.
        }
        assertEquals(0, conversions)
        assertEquals(List(3) { "message_preview" }, frames.map { it.event })
        assertEquals(listOf(7, 15, 23), frames.map { frame ->
            assertFalse(frame.json.contains("old history"))
            val preview = frame.decode<MessagePreviewEvent>()
            assertEquals(PreviewTarget.APPEND, preview.target)
            assertEquals(0L, preview.commitSeq)
            assertEquals(reply.id.toString(), preview.messageId)
            (preview.message.parts.single() as UIMessagePart.Text).text.removePrefix("chunk ").toInt()
        })
        val step = checkNotNull(session.preview.value).message
        session.checkpoint(turn, step)
        runCurrent()
        assertEquals("node_commit", frames.last().event)
        val first = frames.last().decode<NodeCommitEvent>()
        assertEquals(0L, first.prevCommitSeq)
        assertEquals(1L, first.commitSeq)
        assertFalse(first.keepPreview)
        assertEquals(step.toDto(), first.appended.single().messages.single())
        assertEquals(session.committed.value.toDto().messages.first().contextStatus, first.retainedContext.single())
        assertFalse(frames.last().json.contains("old history"))
        advanceTimeBy(50)
        assertEquals(4, frames.size)
        session.showPreview(turn, step.copy(generationTimeMs = 12))
        advanceTimeBy(41)
        assertEquals(PreviewTarget.REPLACE, frames.last().decode<MessagePreviewEvent>().target)
        session.showPreview(turn, step.copy(generationTimeMs = 13))
        runCurrent()
        session.commitReply(turn, reply)
        session.finishGeneration(turn)
        runCurrent()
        assertEquals("node_commit", frames.last().event)
        val end = frames.last().decode<NodeCommitEvent>()
        assertEquals(1L, end.prevCommitSeq)
        assertEquals(2L, end.commitSeq)
        assertEquals(reply.toDto(), end.delta.messages.single().messages.single())
        assertFalse(end.keepPreview)
        advanceTimeBy(200)
        assertEquals(6, frames.size)
        assertEquals(0, conversions)
        reader.cancelAndJoin()
    }

    @Test
    fun `only acknowledged data is visible and a reconnect shares the revision and live preview`() = runTest {
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch { manager.stream().conversationEvents().toList(frames) }
        runCurrent()
        val session = checkNotNull(manager.get(source.id))
        session.inbox.enqueue(listOf(UIMessagePart.Text("pending reconnect")))
        session.inbox.pause()
        val paused = session.inbox.state.value
        val turn = session.beginReply("turn", source, nodeId, null)
        session.showPreview(turn, reply)
        advanceTimeBy(41)
        session.update { it.copy(chatSuggestions = listOf("not saved")) }
        store.beforeWrite = { throw IOException("simulated") }
        assertTrue(runCatching { session.flush() }.exceptionOrNull() is IOException)
        session.setTitle("saved") { store.persisted = source.copy(title = it) }
        runCurrent()
        val metadata = frames.last().decode<NodeCommitEvent>()
        assertTrue(metadata.keepPreview)
        assertEquals(1L, metadata.commitSeq)
        assertTrue(metadata.delta.chatSuggestions.isEmpty())
        val current = manager.stream().conversationEvents().first().decode<ConversationSnapshotEvent>()
        assertEquals(store.persisted!!.toDto(), current.conversation)
        assertEquals(1L, current.commitSeq)
        assertEquals(1L, current.preview!!.commitSeq)
        assertEquals(reply.toDto(), current.preview.message)
        assertEquals(paused, session.inbox.state.value)
        assertNull(session.inbox.takeNext())
        assertTrue(session.isInUse)
        store.beforeWrite = {}
        session.flush()
        session.flush()
        runCurrent()
        assertEquals(2L, frames.last().decode<NodeCommitEvent>().commitSeq)
        assertEquals(listOf("not saved"), frames.last().decode<NodeCommitEvent>().delta.chatSuggestions)
        session.replace(source, true) {}
        runCurrent()
        val replaced = frames.last().decode<ConversationSnapshotEvent>()
        assertEquals(1, replaced.incarnation)
        assertNull(replaced.preview)
        assertEquals(source.toDto(), replaced.conversation)
        reader.cancelAndJoin()
        assertFalse(session.isInUse)
    }

    @Test
    fun `a blocked reader gets a snapshot on a gap and cancelling it releases the sampler and lease`() = runTest {
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val unblock = CompletableDeferred<Unit>()
        val reader = launch {
            manager.stream().conversationEvents().collect {
                frames += it
                if (frames.size == 2) unblock.await()
            }
        }
        runCurrent()
        val session = checkNotNull(manager.get(source.id))
        repeat(3) { i ->
            session.update { it.copy(title = "title $i") }
            session.flush()
            runCurrent()
        }
        assertEquals(1L, frames.last().decode<NodeCommitEvent>().commitSeq)
        unblock.complete(Unit)
        runCurrent()
        assertEquals(listOf("snapshot", "node_commit", "snapshot"), frames.map { it.event })
        val recovered = frames.last().decode<ConversationSnapshotEvent>()
        assertEquals(3L, recovered.commitSeq)
        assertEquals(store.persisted!!.toDto(), recovered.conversation)
        val turn = session.beginReply("late", session.committed.value, nodeId, null)
        session.showPreview(turn, reply)
        runCurrent()
        assertSame(session, manager.acquire(source.id))
        assertEquals(1, session.release())
        reader.cancelAndJoin()
        assertTrue(reader.children.none())
        assertEquals(1, session.acquire())
        assertEquals(0, session.release())
        advanceTimeBy(5001)
        assertEquals(3, frames.size)
        assertNull(manager.get(source.id))
    }

    @Test
    fun `replacing A with B without an idle frame refreshes the browser stop target`() = runTest {
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch { manager.stream().conversationEvents().toList(frames) }
        runCurrent()
        val session = checkNotNull(manager.get(source.id))
        val first = Job()
        session.setJob(first)
        runCurrent()
        val old = frames.last().decode<ConversationSnapshotEvent>().conversation.stopTarget
        assertEquals(session.jobToken.toString(), old)
        val second = Job()
        session.setJob(second)
        runCurrent()
        assertEquals(3, frames.size)
        val replacement = frames.last().decode<ConversationSnapshotEvent>()
        assertEquals(0L, replacement.commitSeq)
        assertEquals(session.jobToken.toString(), replacement.conversation.stopTarget)
        session.inbox.enqueue(listOf(UIMessagePart.Text("waiting")))
        assertTrue(first.isCancelled)
        assertTrue(second.isActive)
        assertFalse(session.inbox.state.value.paused)
        session.update { it.copy(title = "rename") }
        session.flush()
        runCurrent()
        val delta = frames.last().decode<NodeCommitEvent>().delta
        assertEquals(replacement.conversation.stopTarget, delta.stopTarget)
        session.stop(Uuid.parse(checkNotNull(delta.stopTarget)))
        runCurrent()
        assertTrue(second.isCancelled)
        assertTrue(session.inbox.state.value.paused)
        assertNull(frames.last().decode<ConversationSnapshotEvent>().conversation.stopTarget)
        assertEquals("queued_paused", QueueReceipt.PAUSED.webSendStatus())
        assertTrue(runCatching { QueueReceipt.TRANSIENT.webSendStatus() }.isFailure)
        reader.cancelAndJoin()
    }

    @Test
    fun `job transitions and scoped failures do not invent commits or expose exceptions`() = runTest {
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch { manager.stream().conversationEvents().toList(frames) }
        runCurrent()
        val session = checkNotNull(manager.get(source.id))
        val job = Job()
        session.setJob(job)
        runCurrent()
        assertTrue(frames.last().decode<ConversationSnapshotEvent>().conversation.isGenerating)
        errors.value += ChatError(error = IOException("FAKE_OTHER"), conversationId = Uuid.random())
        runCurrent()
        assertEquals(2, frames.size)
        errors.value += ChatError(error = IOException("FAKE_WARNING"), conversationId = source.id)
        runCurrent()
        assertEquals(2, frames.size)
        errors.value += ChatError(error = IOException("FAKE_PRIVATE"), conversationId = source.id,
            failure = TurnFailure("turn", "model", null, false))
        runCurrent()
        assertTrue(frames.last().decode<ConversationSnapshotEvent>().failed)
        job.complete()
        runCurrent()
        assertEquals(4, frames.size)
        assertFalse(frames.last().decode<ConversationSnapshotEvent>().conversation.isGenerating)
        assertFalse(frames.last().decode<ConversationSnapshotEvent>().failed)
        errors.value += ChatError(error = IOException("FAKE_WRITE"), conversationId = source.id,
            failure = ExecutionFailure.Operation)
        runCurrent()
        assertTrue(frames.last().decode<ConversationSnapshotEvent>().failed)
        assertNull(errors.value.last().terminal)
        for (frame in frames) {
            assertEquals("snapshot", frame.event)
            assertFalse(frame.json.contains("FAKE_"))
            assertEquals(0L, frame.decode<ConversationSnapshotEvent>().commitSeq)
        }
        reader.cancelAndJoin()
    }

    @Test(timeout = 30000)
    fun `Ktor stop rejects a stale browser without cancelling the successor or pausing its queue`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = manager(scope)
        val session = manager.acquire(source.id)
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            installWebResponses()
            routing {
                route("/api/conversations") {
                    conversationStopRoute { id, target -> manager.get(id)?.stop(target)?.isNotEmpty() == true }
                }
            }
        }
        try {
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            fun stop(target: String?, id: Uuid = source.id): Int {
                val query = target?.let { "?target=$it" }.orEmpty()
                val url = "http://127.0.0.1:$port/api/conversations/$id/stop$query"
                val http = URI(url).toURL().openConnection() as HttpURLConnection
                http.requestMethod = "POST"
                http.connectTimeout = 5000
                http.readTimeout = 5000
                return try { http.responseCode } finally { http.disconnect() }
            }
            session.setJob(Job())
            val stale = session.jobToken.toString()
            val current = Job()
            session.setJob(current)
            val target = session.jobToken.toString()
            session.inbox.enqueue(listOf(UIMessagePart.Text("pending")))
            assertEquals(400, stop(null))
            assertEquals(400, stop("invalid"))
            assertEquals(409, stop(stale))
            assertEquals(409, stop(target, Uuid.random()))
            assertTrue(current.isActive)
            assertFalse(session.inbox.state.value.paused)
            assertEquals(200, stop(target))
            assertTrue(current.isCancelled)
            assertTrue(session.inbox.state.value.paused)
            session.inbox.resume()
            assertEquals(409, stop(target))
            assertFalse(session.inbox.state.value.paused)
        } finally {
            manager.release(source.id)
            manager.cleanup()
            server.stop(0, 1000)
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test(timeout = 30000)
    fun `Ktor disconnect closes the route collection and releases its last reference`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = manager(scope)
        val disconnected = CompletableDeferred<Unit>()
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(SSE)
            routing {
                route("/api/conversations") {
                    conversationStreamRoute { id ->
                        check(id == source.id)
                        manager.stream().onCompletion { disconnected.complete(Unit) }
                    }
                }
            }
        }
        try {
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            val url = "http://127.0.0.1:$port/api/conversations/${source.id}/stream?reconnect=true"
            val http = URI(url).toURL().openConnection() as HttpURLConnection
            http.readTimeout = 5000
            http.connectTimeout = 5000
            val session = try {
                http.inputStream.bufferedReader().use { reader ->
                    val lines = reader.lineSequence().iterator()
                    fun nextData() = lines.asSequence().first { it.startsWith("data:") }.substringAfter(':').trim()
                    assertEquals(source.toDto(), JsonInstant.decodeFromString<ConversationSnapshotEvent>(nextData()).conversation)
                    val active = checkNotNull(manager.get(source.id))
                    assertTrue(active.isInUse)
                    active.showPreview(active.beginReply("wire", source, nodeId, null), reply)
                    assertEquals(reply.toDto(), JsonInstant.decodeFromString<MessagePreviewEvent>(nextData()).message)
                    active
                }
            } finally {
                http.disconnect()
            }
            withTimeout(10000) { disconnected.await() }
            assertEquals(1, session.acquire())
            assertEquals(0, session.release())
        } finally {
            server.stop(0, 1000)
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun `web DTO exposes selectionStateVersion prefixVersion regenerateScope delegated and falls back to snapshot on non-tail edit or delete`() = runTest {
        val q1 = me.rerere.rikkahub.data.model.HistoryCandidate.input(
            me.rerere.rikkahub.data.model.HistoryInput(
                me.rerere.rikkahub.data.model.InputOrigin.Delegated("req-web"),
                listOf(UIMessagePart.Text("delegated Q1")),
            )
        )
        val a1 = me.rerere.rikkahub.data.model.HistoryCandidate.answer(q1.id)
        val q2 = me.rerere.rikkahub.data.model.HistoryCandidate.input(
            me.rerere.rikkahub.data.model.HistoryInput(
                me.rerere.rikkahub.data.model.InputOrigin.User,
                listOf(UIMessagePart.Text("Q2")),
            )
        )
        val a2 = me.rerere.rikkahub.data.model.HistoryCandidate.answer(q2.id)
        val chat = Conversation.ofId(
            source.id,
            messages = listOf(
                MessageNode(candidates = listOf(q1)),
                MessageNode(candidates = listOf(a1)),
                MessageNode(candidates = listOf(q2)),
                MessageNode(candidates = listOf(a2)),
            ),
        )
        val dto = chat.toDto()
        assertTrue(dto.selectionStateVersion.isNotBlank())
        assertTrue(dto.messages[0].contextStatus?.delegated == true)
        assertTrue(dto.messages[0].prefixVersion.isNotBlank())
        assertTrue(dto.messages[0].regenerateScope != null)
        assertTrue(dto.messages[3].regenerateScope != null)

        // Deleting Q1 makes A1 an orphan first-node assistant -> regenerateScope MUST be null!
        val deletedQ1 = checkNotNull(chat.deleteMessage(q1.id))
        val orphanDto = deletedQ1.toDto()
        assertNull(orphanDto.messages[0].regenerateScope)
        assertTrue(orphanDto.messages[2].regenerateScope != null)

        // Non-tail deletion or edit changes downstream prefixVersion/regenerateScope -> stream emits snapshot (not partial node_commit).
        store.persisted = chat
        val manager = manager(backgroundScope)
        val frames = mutableListOf<EventPayload>()
        val reader = launch {
            manager.stream().conversationEvents { current, generating -> current.toDto(generating) }.toList(frames)
        }
        runCurrent()
        assertEquals("snapshot", frames.single().event)
        val session = checkNotNull(manager.get(source.id))
        session.update { checkNotNull(it.deleteMessage(q1.id)) }
        session.flush()
        runCurrent()
        assertEquals("snapshot", frames.last().event)
        assertNull(frames.last().decode<ConversationSnapshotEvent>().conversation.messages[0].regenerateScope)
        reader.cancelAndJoin()
    }
}
