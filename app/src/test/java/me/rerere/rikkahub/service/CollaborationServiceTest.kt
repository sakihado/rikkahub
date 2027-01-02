package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.usageStorage
import android.app.Application
import android.content.Intent
import android.util.Log
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.prefixKey
import me.rerere.rikkahub.data.model.addCandidate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ClientCompatRegistry
import me.rerere.ai.provider.withToolOptions
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.ai.SearchDelivery
import me.rerere.rikkahub.ui.pages.chat.ChatSendController
import me.rerere.rikkahub.ui.pages.chat.ChatSendDecision
import me.rerere.rikkahub.ui.pages.chat.ChatSubmitMode
import io.ktor.http.HttpStatusCode
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.routes.webToolApprovalStatus
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.routes.sendAction
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatRequestHost
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.FakeUsageRecordDAO
import me.rerere.rikkahub.data.ai.GeneratedMediaSaver
import me.rerere.rikkahub.data.ai.HistoryActionScopes
import me.rerere.rikkahub.data.ai.LiveTurn
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.createSettingsDataStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.execution
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.repository.HistoryDatabase
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito

/** No page, diagnostic grant or live provider. Drive the production inbox, approvals,
 * turn/post-turn hosts, shell manager and file-backed SQLite through ChatService. */
class CollaborationServiceTest {
    private val a = Uuid.random()
    private val b = Uuid.random()
    private val c = Uuid.random()
    private val models = listOf("alpha", "beta", "gamma").map { Model(it, abilities = listOf(ModelAbility.TOOL)) }
    private val main = ProviderSetting.OpenAI(apiKey = "test", baseUrl = "https://main.invalid/v1", models = models)
    private val fast = Model("secretary")
    private val other = ProviderSetting.OpenAI(apiKey = "test", baseUrl = "https://other.invalid/v1", models = listOf(fast))
    private val shell = ControlledShell(readFirst = false)
    private val dir = Files.createTempDirectory("collaboration").toFile()
    private val product = dir.resolve("product")
    private val writes = mutableListOf<Uuid>()
    private var onInspect: suspend (Uuid) -> Unit = {}
    private val reads = mutableListOf<Pair<Uuid, String>>()
    private lateinit var parent: Job
    private lateinit var residents: Set<Job>
    private lateinit var store: SettingsStore
    private lateinit var drafts: ChatDraftManager
    private lateinit var service: ChatService
    private lateinit var db: HistoryDatabase
    private val port get() = service.collaboration
    private data class Request(val model: String, val host: String, val body: String, val tools: Set<String>)
    private val sent = CopyOnWriteArrayList<Request>()
    private val auxiliary get() = sent.filter { it.tools.isEmpty() }
    private fun turns(name: String) = sent.filter { it.tools.isNotEmpty() && it.model == name }
    private fun text(value: String) = listOf(UIMessagePart.Text(value))
    private fun assign(name: String, task: String = "order-from-director") =
        ASSIGN_SESSION to """{"target":"$name","task":"$task","deliverable":"evidence"}"""
    private var pairedApproval = false
    private val write = "write" to "{}"
    private val inspect = "inspect" to "{}"
    private val close = END_COLLABORATION to """{"conclusion":"checked"}"""
    private val start = "workspace_shell" to "{}"
    private val wait get() = WAIT_BACKGROUND to """{"task_id":"${shell.id}","version":"sha-v1 run 73"}"""
    private val read get() = "workspace_shell_output" to """{"task_id":"${shell.id}"}"""
    private var script: (String, Int) -> Pair<String, String>? = { model, n ->
        if (model == "alpha" && n == 1) assign("B") else null
    }
    private var answer: (String, Int) -> String = { name, _ -> "$name-final-result" }

    private val google = ProviderSetting.Google(apiKey = "fixture", baseUrl = "https://google.invalid/v1beta",
        clientCompat = ClientCompatProfile.DSH)
    private val agents = CopyOnWriteArrayList<String?>()
    private val packets = CopyOnWriteArrayList<JsonObject>()
    private val usageDao = FakeUsageRecordDAO()
    private data class Reply(
        val parts: String = """{"text":"ok"}""", val web: String? = null,
        val status: Int = 200, val complete: Boolean = true, val split: Boolean = false,
    )
    private var respond: (Int) -> Reply = { Reply() }
    private fun call(name: String, args: String = "{}") = Reply(
        """{"functionCall":{"name":"$name","args":$args,"id":"same-id"},"thoughtSignature":"main-signature"}""",
    )
    private val lookup = call("model_search", """{"query":"library public API"}""")
    private val evidence = Reply(
        """{"text":"private-reasoning","thought":true},{"text":"dependency-v2","thoughtSignature":"search-private"}""",
        web = """{"title":"Manual","uri":"https://docs.invalid/v2"}""",
    )
    private fun JsonObject.nativeSearch() = "googleSearch" in this["tools"].toString()

    private var awaitAuxiliary: () -> Unit = {}
    private var credential: suspend () -> OAuthCredential = { error("no account") }

    private fun transport(): ProviderManager {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val json = JsonInstant.parseToJsonElement(body).jsonObject
            if (chain.request().url.host == "google.invalid") {
                val stream = chain.request().url.encodedPath.endsWith(":streamGenerateContent")
                val method = if (stream) "streamGenerateContent" else "generateContent"
                check(chain.request().url.encodedPath == "/v1beta/models/alpha:$method")
                check(chain.request().header("Authorization") == "Bearer route")
                check(chain.request().header("x-goog-api-key") == "fixture")
                agents += chain.request().header("User-Agent")
                packets += json
                val reply = respond(packets.size)
                val sources = reply.web?.let { """, "groundingMetadata":{"groundingChunks":[{"web":$it}]}""" }.orEmpty()
                val usage = if (json.nativeSearch()) 777 else 110
                val finish = if (reply.complete) """, "finishReason":"STOP"""" else ""
                val content = """"content":{"role":"model","parts":[${reply.parts}]}"""
                val candidate = if (reply.split) """"index":0""" else content
                val data = """{"candidates":[{$candidate$finish$sources}],
                    "usageMetadata":{"promptTokenCount":$usage,"candidatesTokenCount":5}}""".replace("\n", "")
                val bodyText = when {
                    reply.status != 200 -> """{"error":{"message":"secret-error-body"}}"""
                    stream && reply.split -> "data: {\"candidates\":[{\"index\":0,$content}]}\n\ndata: $data\n\n"
                    stream -> "data: $data\n\n"
                    else -> data
                }
                val type = if (stream) "text/event-stream" else "application/json"
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(reply.status).message("fixture")
                    .body(bodyText.toResponseBody(type.toMediaType())).build()
            }
            val name = json.getValue("model").jsonPrimitive.content
            val tools = json["tools"]?.jsonArray.orEmpty().mapTo(mutableSetOf()) {
                it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
            }
            sent += Request(name, chain.request().url.host, body, tools)
            if (tools.isEmpty()) awaitAuxiliary()
            if (chain.request().url.host == "claude.invalid") {
                val reason = if (auxiliary.size == 1) "pause_turn" else "end_turn"
                val data = """{"id":"test","model":"$name","stop_reason":"$reason","content":[{"type":"text","text":"part"}]}"""
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body(data.toResponseBody("application/json".toMediaType())).build()
            }
            val n = turns(name).size
            val call = if (tools.isEmpty()) null else script(name, n)?.takeIf { it.first in tools }
            val output = if (call == null) {
                val value = if (tools.isEmpty()) "metadata" else answer(name, n)
                "\"content\":${JsonInstant.encodeToString(value)}"
            } else {
                val args = JsonInstant.encodeToString(call.second)
                fun declaration(id: String) =
                    """{"id":"$id","type":"function","function":{"name":"${call.first}","arguments":$args}}"""
                val extra = if (pairedApproval) "," + declaration("$name-extra-$n") else ""
                """"tool_calls":[${declaration("$name-$n")}$extra]"""
            }
            val reason = if (call == null) "stop" else "tool_calls"
            val response = """{"id":"test","choices":[{"index":0,"message":{"role":"assistant",$output},"finish_reason":"$reason"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return ProviderManager(client, null) { _, _ -> credential() }
    }

    private val host = object : ChatRequestHost {
        override fun prompt(binding: me.rerere.rikkahub.data.ai.LocalTurnBinding, nickname: String) =
            me.rerere.rikkahub.data.ai.SystemPromptVariables(binding.role.name, binding.target.model.displayName,
                "today", "test", "UTC", "offline", "none", nickname)
        override fun invalidSummary() = "invalid summary"
        override fun render(document: UIMessagePart.Document, file: java.io.File,
            spec: me.rerere.rikkahub.data.ai.transformers.VisualBookSpec, progress: (String) -> Unit) = error("no book")
        override val media = GeneratedMediaSaver { error("no images") }
        override suspend fun memory(id: String) = error("no memory")
        override suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean) =
            chat.options(inputs, switchable, if (chat.config?.workspaceId == localId)
                ToolEnvironment(workspaceReady = true, localWorkspace = true) else ToolEnvironment())
        override suspend fun tools(
            resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions, conversationId: Uuid,
            live: LiveTurn, currentHandoff: suspend () -> JsonObject, currentHistory: () -> Pair<ContextHistory, Uuid?>,
        ) = shell.tools(conversationId) + listOf(
            Tool("write", "write product", needsApproval = { true }) { args ->
                writes += conversationId
                product.writeText(args.jsonObject["dependency"]?.jsonPrimitive?.content ?: "artifact-v${writes.size}")
                text("ok")
            },
            Tool("inspect", "read product") {
                onInspect(conversationId)
                val actual = product.readText()
                reads += conversationId to actual
                text(actual)
            },
        )
    }

    private inline fun <reified T> mock(): T = Mockito.mock(T::class.java)

    // Static mocks are thread local. The backend moves the collector to Dispatchers.IO.
    private object AndroidLog : ThreadContextElement<MockedStatic<Log>?>,
        AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<AndroidLog>
        override fun updateThreadContext(context: CoroutineContext): MockedStatic<Log>? =
            if (Mockito.mockingDetails(Log::class.java).isMock) null else Mockito.mockStatic(Log::class.java)
        override fun restoreThreadContext(context: CoroutineContext, oldState: MockedStatic<Log>?) {
            oldState?.close()
        }
    }

    private val localId = Uuid.random()
    private var local: me.rerere.rikkahub.data.repository.WorkspaceRepository? = null

    @Test fun `one chat chooses client then native new and load then client through normal sends`() {
        val workspace = me.rerere.rikkahub.data.db.entity.WorkspaceEntity(
            localId.toString(), "fixture", "/fixture", "READY", 1, 1,
        )
        local = mock()
        val first = AgentPipe("A6-reject") { it.replace("\"loadSession\":false", "\"loadSession\":true") }
        val resume = AgentPipe("A2-message") { frame ->
            if ("\"sessionId\":\"s-1\"" in frame && "\"id\":1" in frame) {
                """{"jsonrpc":"2.0","id":1,"result":{}}"""
            } else frame.replace("\"loadSession\":false", "\"loadSession\":true")
                .replace("\"text\":\"Tw\"", "\"text\":\"visible-from-\"")
                .replace("\"text\":\"o\"", "\"text\":\"B\"")
        }
        script = { _, index -> if (index == 1) write else null }
        fixture {
            val repo = checkNotNull(local)
            Mockito.`when`(repo.getById(localId.toString())).thenReturn(workspace)
            Mockito.`when`(repo.openAgent(workspace, "/workspace")).thenReturn(first, resume)
            service.initialize(a)
            suspend fun options() = checkNotNull(service.perform(a, ConversationAction.Options).options)
            suspend fun prompt(value: String) { service.perform(a, ConversationAction.Send(text(value))) }
            send()
            val old = chat(a).pendingToolCalls.single().approvalId
            approve(a)
            assertEquals(listOf(a), writes)
            val original = chat(a).messageNodes
            service.perform(a, Choice.Workspace(localId))
            assertTrue(options().canEnableAcp)
            service.configureAcp(a, true, localId)
            assertTrue(options().canGenerate)
            assertFalse(options().exposed.functions)
            assertFalse(service.handleToolApproval(a, old, true).await())
            prompt("Count")
            val card = service.observeAcpPermission(a).filterNotNull().first()
            assertTrue(service.selectAcpPermission(a, card, card.options.last()))
            settle()
            val native = checkNotNull(db.repo.getConversationById(a))
            assertEquals("s-1", native.config?.acp?.binding?.remoteSessionId)
            assertEquals(original, native.messageNodes.take(original.size))
            assertEquals("session/new", first.sent[1]["method"]?.jsonPrimitive?.content)
            assertEquals(first.expected[2], first.sent[2])
            assertTrue(first.closed)
            assertEquals(2, turns("alpha").size)
            prompt("Count")
            settle()
            assertEquals("session/load", resume.sent[1]["method"]?.jsonPrimitive?.content)
            assertEquals(resume.expected.last(), resume.sent.last())
            assertTrue(resume.closed)
            val loaded = checkNotNull(db.repo.getConversationById(a))
            assertEquals("visible-from-B", loaded.currentMessages.last().toText())
            assertEquals(loaded.currentMessages.last().id, loaded.config?.acp?.binding?.tailMessageId)
            val observations = loaded.messageNodes.drop(original.size).filterIndexed { n, _ -> n % 2 == 1 }
            assertEquals(2, observations.size)
            for (node in observations) {
                val candidate = checkNotNull(node.candidates).single()
                assertTrue(candidate.originals.all { it is me.rerere.rikkahub.data.model.RemoteObservation })
                assertTrue(candidate.calls.isEmpty())
            }
            service.configureAcp(a, false, localId)
            assertTrue(options().exposed.functions)
            assertFalse(service.selectAcpPermission(a, card, card.options.first()))
            assertFalse(service.handleToolApproval(a, old, true).await())
            prompt("client-again")
            settle()
            val last = turns("alpha").last().body
            assertTrue("client-again" in last && "visible-from-B" in last)
            assertFalse("t-1" in last || "s-1" in last || "choice-a" in last)
            assertEquals(listOf(a), writes)
            assertEquals(3, turns("alpha").size)
            val saved = checkNotNull(db.repo.getConversationById(a))
            assertTrue(saved.config?.acp == null)
            assertEquals(loaded.messageNodes, saved.messageNodes.take(loaded.messageNodes.size))
            assertTrue(db.repo.readQueue(a).isEmpty())
        }
    }

    private var grantHost: suspend (Uuid) -> Unit = { error("unexpected permission request") }

    @Test fun `no device privilege still allows a regular workspace read and reply`() = fixture {
        service.perform(a, Choice.Workspace(localId))
        grantHost = { error("no device privilege") }
        assertTrue(runCatching { service.perform(a, Choice.Shield(HostAccess.SHELL, localId)) }.isFailure)
        assertEquals(HostAccess.OFF, chat(a).hostAccess)
        product.writeText("unprivileged evidence")
        script = { _, n -> if (n == 1) inspect else null }
        send()
        assertEquals(listOf(a to "unprivileged evidence"), reads)
        assertEquals("alpha-final-result", chat(a).currentMessages.last().toText())
        assertEquals(HostAccess.OFF, db.repo.getConversationById(a)?.hostAccess)
        assertTrue(turns("alpha").none { "android_shell" in it.tools })
    }

    @Test fun `delayed device grant cannot authorize another workspace`() = fixture {
        val first = Uuid.random()
        val second = Uuid.random()
        service.perform(a, Choice.Workspace(first))
        val waiting = CompletableDeferred<Uuid>()
        val release = CompletableDeferred<Unit>()
        grantHost = { waiting.complete(it); release.await() }
        coroutineScope {
            val result = async { runCatching { service.perform(a, Choice.Shield(HostAccess.SHELL, first)) } }
            assertEquals(first, waiting.await())
            service.perform(a, Choice.Workspace(second))
            release.complete(Unit)
            assertTrue(result.await().isFailure)
        }
        assertEquals(second, chat(a).config?.workspaceId)
        assertEquals(HostAccess.OFF, chat(a).hostAccess)
        assertEquals(HostAccess.OFF, db.repo.getConversationById(a)?.hostAccess)
    }

    private fun fixture(
        metadata: Boolean = false, policy: GoogleToolPolicy? = null, stream: Boolean = false,
        profile: ClientCompatProfile = ClientCompatProfile.DSH, block: suspend () -> Unit,
    ) = runBlocking {
        Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        val appContext = AppScope().coroutineContext + AndroidLog
        val scope = mock<AppScope>()
        Mockito.`when`(scope.coroutineContext).thenReturn(appContext)
        parent = checkNotNull(appContext[Job])
        db = HistoryDatabase()
        // Only Android's service lifetime, logging, resources and unused peripherals are mocked.
        try {
            Mockito.mockStatic(Log::class.java).use {
                Mockito.mockConstruction(Intent::class.java).use {
                    val app = mock<Application>()
                    Mockito.`when`(app.noBackupFilesDir).thenReturn(dir)
                    Mockito.`when`(app.filesDir).thenReturn(dir)
                    Mockito.`when`(app.getString(Mockito.anyInt())).thenReturn("test")
                    Mockito.`when`(app.getString(Mockito.anyInt(), Mockito.anyString(), Mockito.anyInt(), Mockito.anyInt()))
                        .thenReturn("retry")
                    db.create()
                    store = SettingsStore(createSettingsDataStore(dir.resolve("settings.preferences_pb"), scope), scope)
                    val roles = models.map { model -> Assistant(name = model.modelId, chatModelId = model.id, streamOutput = stream) }
                    val owner = if (policy == null) main else main.copy(models = models.mapIndexed { index, model ->
                        if (index != 0) model else model.copy(searchDefault = SearchDefault.BUILT_IN,
                            customHeaders = listOf(CustomHeader("Authorization", "Bearer route")),
                            customBodies = listOf(CustomBody("extra", JsonPrimitive("main-body-only"))),
                            providerOverwrite = google.copy(clientCompat = profile).withToolOptions(GoogleToolOptions(policy)))
                    })
                    store.update { settings -> settings.copy(
                        enableAutoTitle = metadata, enableSuggestion = metadata,
                        titlePrompt = "TITLE {content}", suggestionPrompt = "SUGGEST {content}",
                        providers = listOf(owner, other), assistants = roles, assistantId = roles.first().id,
                        chatModelId = models.first().id, fastModelId = models.first().id,
                    ) }
                    val transport = transport()
                    val usage = usageStorage(usageDao, scope)
                    drafts = ChatDraftManager(dir.resolve("drafts"), scope)
                    service = androidChatService(app, scope, AndroidGenerationHost(app, AppEventBus()), store, db.repo,
                        ChatRequestFactory(transport::getProviderByType, usage, AppRequestMeter, host),
                        MemoryConsolidationScheduler(scope, mock()), TranslationHandler(transport, usage),
                        ConversationMetaGenerator(app, transport, usage), mock(), mock(), mock(), shell.manager,
                        drafts, workspaceRepository = local, requestHost = { grantHost(it) }, diagnostics = ChatDiagnostics(scope) { dir })
                    for ((index, id) in listOf(a, b, c).withIndex()) {
                        val chat = store.awaitLoaded().newConversation(id, roles[index].id, null, models[index].id)
                        db.repo.insertConversation(chat)
                    }
                    residents = parent.children.toSet()
                    withTimeout(30000) { block() }
                }
            }
        } finally {
            shell.close()
            if (::service.isInitialized) service.cleanup()
            parent.cancelAndJoin()
            Dispatchers.resetMain()
            db.close()
            dir.deleteRecursively()
        }
    }

    private suspend fun allow(from: Uuid = a, name: String = "B", to: Uuid = b) =
        port.confirm(port.prepare(from, mapOf(name to to), "review and close", 3, 4))

    private suspend fun chat(id: Uuid) = checkNotNull(service.getConversation(id))
    private suspend fun send(id: Uuid = a) {
        service.perform(id, ConversationAction.Send(text("personal-start")))
        settle()
    }
    private suspend fun approve(id: Uuid, allowed: Boolean = true) {
        val card = chat(id).pendingToolCalls.single()
        assertTrue(service.handleToolApproval(id, card.approvalId, allowed).await())
        settle()
    }
    private suspend fun settle(expectError: Boolean = false) {
        // Work runs without a page. Take temporary references only at the assertion barrier
        // to exclude idle-eviction timers when joining post-turn and inbox children.
        yield()
        service.observeRunningIds().first { it.isEmpty() }
        val ids = listOf(a, b, c)
        ids.forEach(service::addConversationReference)
        try {
            while (true) {
                val pending = parent.children.filterNot { it in residents }.toList()
                if (pending.isEmpty()) break
                pending.joinAll()
            }
        } finally {
            ids.forEach(service::removeConversationReference)
        }
        check(service.errors.value.isNotEmpty() == expectError) { service.errors.value.joinToString { it.detail.toString() } }
    }

    @Test fun `G06 NONE MANUAL_EXCLUSIVE`() = tasks(ClientCompatProfile.NONE, GoogleToolPolicy.MANUAL_EXCLUSIVE)
    @Test fun `G06 NONE NATIVE_MIXED`() = tasks(ClientCompatProfile.NONE, GoogleToolPolicy.NATIVE_MIXED)
    @Test fun `G06 NONE SEPARATE_REQUEST`() = tasks(ClientCompatProfile.NONE, GoogleToolPolicy.SEPARATE_REQUEST)
    @Test fun `G06 ANTIGRAVITY MANUAL_EXCLUSIVE`() = tasks(ClientCompatProfile.ANTIGRAVITY, GoogleToolPolicy.MANUAL_EXCLUSIVE)
    @Test fun `G06 ANTIGRAVITY NATIVE_MIXED`() = tasks(ClientCompatProfile.ANTIGRAVITY, GoogleToolPolicy.NATIVE_MIXED)
    @Test fun `G06 ANTIGRAVITY SEPARATE_REQUEST`() = tasks(ClientCompatProfile.ANTIGRAVITY, GoogleToolPolicy.SEPARATE_REQUEST)
    @Test fun `G06 DSH MANUAL_EXCLUSIVE`() = tasks(ClientCompatProfile.DSH, GoogleToolPolicy.MANUAL_EXCLUSIVE)
    @Test fun `G06 DSH NATIVE_MIXED`() = tasks(ClientCompatProfile.DSH, GoogleToolPolicy.NATIVE_MIXED)
    @Test fun `G06 DSH SEPARATE_REQUEST`() = tasks(ClientCompatProfile.DSH, GoogleToolPolicy.SEPARATE_REQUEST)

    // Inspect the registered instance and drive the timer's final eviction step without
    // sleeping or making mutable sessions part of ChatControls.
    private val registry get() = ChatService::class.java.getDeclaredField("sessionManager").run {
        isAccessible = true
        get(service) as ConversationSessionManager
    }

    @Test fun normalApprovals() = approvalPair(fault = false, allowSecond = true)
    @Test fun failedApprovalSiblingAllowed() = approvalPair(fault = true, allowSecond = true)
    @Test fun failedApprovalSiblingDenied() = approvalPair(fault = true, allowSecond = false)

    private fun approvalPair(fault: Boolean, allowSecond: Boolean) = fixture {
        pairedApproval = true
        script = { _, n -> if (n == 1) write else null }
        send()
        val ids = chat(a).pendingToolCalls.map { it.approvalId }
        assertEquals(2, ids.size)
        assertEquals(2, ids.distinct().size)
        val (first, second) = ids
        suspend fun checkBatch(pending: List<String>, executions: Int = 0, requests: Int = 1) {
            val memory = chat(a)
            val saved = checkNotNull(db.repo.getConversationById(a))
            assertEquals(pending, memory.pendingToolCalls.map { it.approvalId })
            assertEquals(pending, saved.pendingToolCalls.map { it.approvalId })
            assertEquals(List(executions) { a }, writes)
            assertEquals(requests, turns("alpha").size)
        }
        if (fault) db.sql("""CREATE TRIGGER block_approval BEFORE INSERT ON history_original
            BEGIN SELECT RAISE(ABORT,'approval refused'); END""")
        lateinit var receipt: Deferred<Boolean>
        val status = webToolApprovalStatus(ToolApprovalRequest(first, true)) { id, allow, reason, answer ->
            service.handleToolApproval(a, id, allow, reason, answer).also { receipt = it }
        }
        assertEquals(!fault, receipt.await())
        assertEquals(if (fault) HttpStatusCode.Forbidden else HttpStatusCode.Accepted, status)
        settle(expectError = fault)
        checkBatch(if (fault) ids else listOf(second))
        if (fault) db.sql("DROP TRIGGER block_approval")
        assertTrue(service.handleToolApproval(a, second, allowSecond).await())
        settle(expectError = fault)
        if (fault) {
            checkBatch(listOf(first))
            val saved = checkNotNull(db.repo.getConversationById(a)).messageNodes.last().selectedCandidate!!
            assertEquals(null, saved.calls.getValue(Uuid.parse(first)).decision)
            assertTrue(saved.calls.getValue(Uuid.parse(second)).decision != null)
            assertTrue(saved.calls.values.all { it.dispatch == null && it.result == null })
            assertTrue(service.handleToolApproval(a, first, true).await())
            settle(expectError = true)
        }
        checkBatch(emptyList(), if (allowSecond) 2 else 1, requests = 2)
        val saved = checkNotNull(db.repo.getConversationById(a)).messageNodes.last().selectedCandidate!!
        val dispatched = saved.calls.filterValues { it.dispatch != null }.keys.map { it.toString() }.toSet()
        assertEquals(if (allowSecond) ids.toSet() else setOf(first), dispatched)
        assertEquals(if (allowSecond) LocalResult.Outcome.SUCCESS else LocalResult.Outcome.DENIED,
            saved.calls.getValue(Uuid.parse(second)).result?.outcome)
        assertFalse(service.handleToolApproval(a, first, true).await())
        settle(expectError = fault)
        checkBatch(emptyList(), if (allowSecond) 2 else 1, requests = 2)
    }

    @Test fun `retrying the same title acknowledges only SQL title before any flush`() = fixture {
        val input = HistoryInput(InputOrigin.User, text("source"))
        val before = chat(a)
        db.repo.commitConversation(before, before.addCandidate(Uuid.random(), HistoryCandidate.input(input)))
        registry.withSession(a) { session ->
            service.initialize(a, null, null)
            val revision = session.revisions.value
            val dirty = listOf("unsaved")
            session.update { it.copy(chatSuggestions = dirty) }
            db.sql("CREATE TRIGGER refuse BEFORE UPDATE OF title ON ConversationEntity BEGIN SELECT RAISE(ABORT,'busy'); END")
            val edit = ConversationAction.SetTitle("retry")
            assertTrue(runCatching { service.perform(a, edit) }.isFailure)
            assertEquals("retry", chat(a).title)
            assertEquals(revision, session.revisions.value)
            assertEquals(before.title, db.repo.getConversationById(a)!!.title)
            db.sql("DROP TRIGGER refuse")
            service.perform(a, edit)
            val disk = db.repo.getConversationById(a)!!
            val observed = service.observeStream(a).first().revision
            val source = session.forkSource(input.id, null)
            val fork = service.perform(a, ConversationAction.Fork(input.id, checkNotNull(disk.prefixKey(input.id)))).fork!!
            assertEquals(listOf("retry", "retry", "retry", "retry(1)"),
                listOf(disk.title, observed.conversation.title, source.title, db.repo.getConversationById(fork.id)!!.title))
            assertEquals(revision.commitSeq + 1, observed.commitSeq)
            assertEquals(dirty, chat(a).chatSuggestions)
            assertTrue(listOf(disk, observed.conversation, source).all { it.chatSuggestions.isEmpty() })
        }
    }

    @Test fun `an ignored SQLite update cannot confirm the optimistic title`() = fixture {
        registry.withSession(a) { session ->
            service.initialize(a, null, null)
            val before = session.revisions.value
            db.sql("CREATE TRIGGER ignore_title BEFORE UPDATE OF title ON ConversationEntity BEGIN SELECT RAISE(IGNORE); END")
            val failure = runCatching { service.perform(a, ConversationAction.SetTitle("ignored")) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(before, session.revisions.value)
            assertEquals(before.conversation.title, db.repo.getConversationById(a)!!.title)
            db.sql("DROP TRIGGER ignore_title")
            service.perform(a, ConversationAction.SetTitle("ignored"))
            assertEquals("ignored", session.revisions.value.conversation.title)
        }
    }

    @Test fun `idle callback during deletion cannot let a reopened page keep a second old session`() = fixture {
        coroutineScope {
            service.initialize(a, null, null)
            service.perform(a, ConversationAction.SetTitle("must disappear"))
            val original = checkNotNull(registry.get(a))
            val release = CompletableDeferred<Unit>()
            // A replaced worker can outlive the latest job. Deletion has to join both.
            val old = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { withContext(NonCancellable) { release.await() } }
            }
            original.setJob(old)
            original.setJob(Job().apply { complete() })
            val deleting = async(start = CoroutineStart.UNDISPATCHED) { service.deleteConversation(a) }
            try {
                assertFalse(deleting.isCompleted)
                original.flush()
                registry.removeIfIdle(original)
                registry.withSession(a) { reopened ->
                    service.initialize(a, null, null)
                    assertEquals("must disappear", reopened.committed.value.title)
                    release.complete(Unit)
                    deleting.await()
                    assertFalse(db.repo.existsConversationById(a))
                    assertTrue("stale title: ${reopened.committed.value.title}", reopened.deleted)
                    assertTrue(original === reopened)
                }
            } finally { release.complete(Unit) }
        }
    }

    @Test fun `delete between page precheck and binding rejects late local and external owners`() = fixture {
        for (external in listOf(false, true)) {
            val id = if (external) a else b
            service.addConversationReference(id)
            try {
                service.initialize(id, null, null)
                val key = DraftKey.Conversation(id)
                val owner = Uuid.random()
                val draft = ChatDraft("late")
                assertTrue(service.canAttachDraft(id))
                // The independent Web route can finish DELETE between the page check and owner install.
                withContext(Dispatchers.Default) { service.deleteConversation(id) }
                if (external) assertFalse(drafts.bindOwner(key, owner, draft, { draft }))
                else drafts.attachAndRestore(key, owner, { draft })
                drafts.update(key, owner, draft)
                drafts.detach(key, owner, draft)
                assertEquals(null, drafts.getDraft(key))
                assertFalse(db.repo.existsConversationById(id))
            } finally { service.removeConversationReference(id) }
        }
    }

    @Test fun `failed permanent deletion preserves the owner and successful retry rejects late draft callbacks`() = fixture {
        service.addConversationReference(a)
        try {
            service.initialize(a, null, null)
            val key = DraftKey.Conversation(a)
            val owner = Uuid.random()
            var discarded = 0
            val draft = ChatDraft("still here")
            drafts.bindOwner(key, owner, draft, { draft }) { discarded++ }
            db.sql("CREATE TRIGGER refuse BEFORE DELETE ON ConversationEntity BEGIN SELECT RAISE(ABORT,'busy'); END")
            assertTrue(runCatching { service.deleteConversation(a) }.isFailure)
            assertTrue(db.repo.existsConversationById(a))
            assertEquals(draft.text, drafts.getDraft(key)?.text)
            assertEquals(0, discarded)
            db.sql("DROP TRIGGER refuse")
            service.deleteConversation(a)
            assertEquals(1, discarded)
            drafts.detach(key, owner, draft)
            service.retainDraft(a)
            assertFalse(service.canAttachDraft(a))
            assertEquals(null, drafts.getDraft(key))
            assertFalse(db.repo.existsConversationById(a))
        } finally { service.removeConversationReference(a) }
    }

    private fun tasks(profile: ClientCompatProfile, policy: GoogleToolPolicy) = fixture(policy = policy, profile = profile) {
        val exclusive = policy == GoogleToolPolicy.MANUAL_EXCLUSIVE
        val separate = policy == GoogleToolPolicy.SEPARATE_REQUEST
        val next = when (policy) {
            GoogleToolPolicy.MANUAL_EXCLUSIVE -> SearchDelivery.KEEP_FUNCTIONS
            GoogleToolPolicy.NATIVE_MIXED -> SearchDelivery.MIXED
            GoogleToolPolicy.SEPARATE_REQUEST -> SearchDelivery.SEPARATE
        }
        suspend fun options(): PublicOptions {
            val result = service.perform(a, ConversationAction.Options)
            return checkNotNull(result.options).publicOptions(result.execution)
        }
        service.initialize(a)
        val preview = options()
        assertTrue(preview.selected.builtInSearch)
        assertEquals(next, preview.nextSearch.delivery)
        assertTrue(packets.isEmpty() && sent.isEmpty())
        val quick = Reply("""{"text":"fact"}""", web = """{"title":"Reference","uri":"https://docs.invalid/fact"}""")
        val mode = if (exclusive) ChatSubmitMode.SEARCH_ONLY else ChatSubmitMode.SEND
        val decision = ChatSendController.decide(mode, text("check one fact"), null, false, models.first(), null)
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        respond = { n ->
            if (n == 1) {
                reached.complete(Unit)
                runBlocking { withTimeout(20000) { release.await() } }
            }
            when {
                packets.last().nativeSearch() -> quick
                n == 1 && "model_search" in packets.last()["tools"].toString() -> lookup
                else -> Reply()
            }
        }
        try {
            service.perform(a, (decision as ChatSendDecision.SendMessage).action())
            reached.await()
            val active = options()
            assertEquals(if (exclusive) SearchDelivery.SEARCH_ONLY else next, active.runningSearch?.delivery)
            assertEquals(next, active.nextSearch.delivery)
        } finally {
            release.complete(Unit)
        }
        settle()
        assertEquals(if (separate) 3 else 1, packets.size)
        val direct = packets.single { it.nativeSearch() }
        assertEquals(policy == GoogleToolPolicy.NATIVE_MIXED, "functionDeclarations" in direct["tools"].toString())
        assertTrue(reads.isEmpty() && writes.isEmpty())
        val first = checkNotNull(db.repo.getConversationById(a)).messageNodes.last().currentMessage
        if (separate) {
            assertTrue("https://docs.invalid/fact" in first.parts.toString())
        } else {
            assertEquals("https://docs.invalid/fact", (first.annotations.single() as UIMessageAnnotation.UrlCitation).url)
        }
        assertEquals(preview, options())

        val offset = packets.size
        product.writeText("library-v1")
        val update = call("write", """{"dependency":"dependency-v2"}""")
        val native = Reply(listOf(
            """{"toolCall":{"toolType":"GOOGLE_SEARCH_WEB","args":{"queries":["library API"]},"id":"web-2"},"thoughtSignature":"sig-call"}""",
            """{"toolResponse":{"toolType":"GOOGLE_SEARCH_WEB","response":{"text":"dependency-v2"},"id":"web-2"},"thoughtSignature":"sig-result"}""",
            update.parts,
        ).joinToString(","), web = evidence.web)
        respond = { n ->
            val request = packets.last()
            val input = request["contents"].toString()
            when (n - offset) {
                1 -> call("inspect")
                2 -> when {
                    "library-v1" !in input -> Reply()
                    request.nativeSearch() -> native
                    "model_search" in request["tools"].toString() -> lookup
                    else -> Reply("""{"text":"cannot verify online"}""")
                }
                3 -> if (request.nativeSearch() && "library public API" in input) evidence else Reply()
                4 -> if ("dependency-v2" in input && "https://docs.invalid/v2" in input) update else Reply()
                else -> Reply()
            }
        }
        val web = """{"parts":[{"type":"text","text":"inspect dependency, check documentation and update file"}]}"""
        service.perform(a, JsonInstant.decodeFromString<SendMessageRequest>(web).sendAction())
        settle()
        assertEquals(listOf(a to "library-v1"), reads)
        assertEquals("library-v1", product.readText())
        assertTrue(writes.isEmpty())
        val mainTools = packets[offset].getValue("tools").toString()
        assertTrue("inspect" in mainTools && "write" in mainTools)
        assertEquals(separate, "model_search" in mainTools)
        if (!exclusive) approve(a)
        // reopen closes the connection owned by the original ChatService; no further sends after this point.
        val saved = db.reopen(a)
        val reopened = saved.messageNodes.single { it.selectedId == first.id }.currentMessage
        assertEquals(first.annotations, reopened.annotations)
        assertEquals(first.parts, reopened.parts)
        val last = saved.messageNodes.last().currentMessage
        val follow = packets.drop(offset)
        when (policy) {
            GoogleToolPolicy.MANUAL_EXCLUSIVE -> {
                assertTrue(follow.none { it.nativeSearch() })
                assertEquals(2, follow.size)
                assertTrue("cannot verify online" in last.parts.toString() && last.annotations.isEmpty())
            }
            GoogleToolPolicy.SEPARATE_REQUEST -> {
                assertEquals(listOf(false, false, true, false, false), follow.map { it.nativeSearch() })
                assertTrue("functionDeclarations" !in follow[2].toString() && "library-v1" !in follow[2].toString())
                assertTrue("https://docs.invalid/v2" in last.parts.toString())
            }
            GoogleToolPolicy.NATIVE_MIXED -> {
                assertEquals(3, follow.size)
                assertTrue(follow.all { it.nativeSearch() && "toolConfig" in it && "functionDeclarations" in it["tools"].toString() })
                assertEquals("https://docs.invalid/v2", (last.annotations.single() as UIMessageAnnotation.UrlCitation).url)
                val history = follow.last().getValue("contents").jsonArray
                val signed = history[history.lastIndex - 1].jsonObject.getValue("parts").jsonArray.map { it.jsonObject }
                assertEquals(listOf("sig-call", "sig-result", "main-signature"), signed.map { it.getValue("thoughtSignature").jsonPrimitive.content })
                assertEquals(JsonPrimitive("web-2"), signed[0].getValue("toolCall").jsonObject["id"])
                assertEquals(JsonPrimitive("web-2"), signed[1].getValue("toolResponse").jsonObject["id"])
                assertTrue("functionResponse" in history.last().toString())
            }
        }
        assertEquals(if (exclusive) emptyList() else listOf(a), writes)
        assertEquals(if (exclusive) "library-v1" else "dependency-v2", product.readText())
        assertEquals(listOf(exclusive, false), saved.messageNodes.mapNotNull {
            (it.selectedCandidate?.originals?.singleOrNull() as? HistoryInput)?.searchOnly
        })
        assertEquals(if (separate) 2 else 0, searches.size)
        assertEquals(packets.size - searches.size, usageDao.records.count { it.source == "CHAT" })
        assertTrue(agents.all { it == ClientCompatRegistry.userAgentFor(profile) })
        assertTrue(sent.isEmpty() && db.repo.readQueue(a).isEmpty())
    }

    @Test fun `search-only suppresses even granted director tools for this input only`() = fixture(
        policy = GoogleToolPolicy.MANUAL_EXCLUSIVE,
    ) {
        allow()
        service.perform(a, ConversationAction.Send(text("personal-start"), searchOnly = true))
        settle()
        assertEquals("googleSearch", packets.single().getValue("tools").jsonArray.single().jsonObject.keys.single())
        send()
        assertEquals(2, packets.size)
        val next = packets.last().getValue("tools").jsonArray.single().jsonObject
        assertTrue("functionDeclarations" in next && ASSIGN_SESSION in next.toString())
        assertTrue(sent.isEmpty() && writes.isEmpty())
        val saved = db.reopen(a)
        val openings = saved.messageNodes.mapNotNull { it.selectedCandidate?.originals?.singleOrNull() as? HistoryInput }
        assertEquals(listOf(true, false), openings.map { it.searchOnly })
        assertTrue(saved.turnAccess(regenerate = saved.messageNodes[1].id).searchOnly)
        assertFalse(saved.turnAccess(regenerate = saved.messageNodes.last().id).searchOnly)
    }

    @Test fun `an incompatible search-only opening stays paused across restart until explicitly resumed`() = fixture(
        policy = GoogleToolPolicy.MANUAL_EXCLUSIVE,
    ) {
        service.perform(a, ConversationAction.Search(false, false))
        service.perform(a, ConversationAction.Send(text("personal-start"), searchOnly = true))
        settle(expectError = true)
        val row = db.repo.readQueue(a).single()
        assertTrue(row.searchOnly && service.getInboxFlow(a).value.paused)
        assertTrue(packets.isEmpty() && sent.isEmpty() && chat(a).messageNodes.isEmpty())
        service.clearAllErrors()
        service.cleanup().getOrThrow()
        service.initialize(a)
        service.perform(a, ConversationAction.Search(false, true))
        settle()
        val restored = service.getInboxFlow(a).value
        assertTrue(restored.paused && restored.messages.single().searchOnly && packets.isEmpty())
        service.perform(a, ConversationAction.ResumeQueue)
        settle()
        assertEquals(row.id, chat(a).messageNodes.first().selectedId)
        assertTrue(db.repo.readQueue(a).isEmpty())
        assertEquals("googleSearch", packets.single().getValue("tools").jsonArray.single().jsonObject.keys.single())
    }

    @Test fun `a fabricated proxy call without a declared executor cannot send a search`() = fixture(
        policy = GoogleToolPolicy.MANUAL_EXCLUSIVE,
    ) {
        respond = { n -> if (n == 1) lookup else Reply() }
        send()
        assertTrue(packets.isNotEmpty() && packets.none { it.nativeSearch() || "model_search" in it["tools"].toString() })
        assertTrue(searches.isEmpty() && sent.isEmpty())
        assertEquals(LocalResult.Outcome.DENIED, answerCandidate().calls.values.single().result?.outcome)
    }

    private val searches get() = usageDao.records.filter { it.source == "MODEL_SEARCH" }
    private suspend fun answerCandidate() = checkNotNull(chat(a).messageNodes.last().selectedCandidate)

    @Test fun `read search and approved write use one isolated request without consuming supplements`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST,
    ) {
        product.writeText("private-file library-v1")
        service.perform(a, ConversationAction.SetPrompt("private-system"))
        service.perform(a, ConversationAction.Send(text("private-history"), answer = false))
        settle()
        respond = { n -> when (n) {
            1 -> call("inspect")
            2 -> if ("library-v1" in packets.last().toString()) lookup else Reply()
            3 -> evidence
            4 -> if ("dependency-v2" in packets.last().toString() && "https://docs.invalid/v2" in packets.last().toString()) {
                call("write", """{"dependency":"dependency-v2"}""")
            } else Reply()
            else -> Reply()
        } }
        onInspect = {
            val node = chat(a).messageNodes.last()
            val reply = checkNotNull(node.selectedCandidate)
            service.perform(a, ConversationAction.Supplement(
                SupplementTarget(node.id, reply.id, checkNotNull(reply.execution)), text("private-supplement"),
            ))
        }
        send()
        assertEquals(listOf(a to "private-file library-v1"), reads)
        assertTrue(writes.isEmpty())
        assertEquals(4, packets.size)
        approve(a)
        assertEquals(listOf(a), writes)
        assertEquals("dependency-v2", product.readText())
        assertEquals(listOf(false, false, true, false, false), packets.map { it.nativeSearch() })
        val search = packets[2]
        assertEquals("googleSearch", search.getValue("tools").jsonArray.single().jsonObject.keys.single())
        assertEquals(1, search.getValue("contents").jsonArray.size)
        assertTrue("library public API" in search.toString())
        for (marker in listOf("private-system", "private-history", "private-file", "private-supplement",
            "main-signature", "main-body-only", "personal-start", "model_search", "functionDeclarations")) {
            assertTrue(marker, marker in packets[1].toString())
            assertFalse(marker, marker in search.toString())
        }
        assertTrue(packets.filterNot { it.nativeSearch() }.all { "model_search" in it.getValue("tools").toString() })
        assertTrue(packets.none { "search-private" in it.toString() || "private-reasoning" in it.toString() })
        assertEquals(4, usageDao.records.count { it.source == "CHAT" && it.promptTokens == 110 })
        val usage = searches.single()
        assertEquals(777, usage.promptTokens)
        assertEquals(google.id.toString(), usage.providerId)
        assertEquals(models.first().id.toString(), usage.modelId)
        assertEquals(a.toString(), usage.conversationId)
        assertEquals(0L, usage.id)
        val saved = checkNotNull(db.reopen(a).messageNodes.last().selectedCandidate)
        assertEquals(listOf(110, 110, 110, 110), saved.originals.filterIsInstance<ModelResponse>().map { it.usage?.promptTokens })
        val receipt = saved.calls.values.single { it.declaration.name == "model_search" }
        assertEquals(LocalResult.Outcome.SUCCESS, receipt.result?.outcome)
        assertTrue("https://docs.invalid/v2" in receipt.result?.output.toString())
        assertTrue(sent.isEmpty())
    }

    @Test fun `no use no extra request and main retry never replays a completed lookup`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST,
    ) {
        send()
        assertTrue("model_search" in packets.single().toString() && searches.isEmpty())
        respond = { n -> when (n) {
            2 -> lookup
            3 -> evidence
            4 -> throw java.io.IOException("main interrupted")
            else -> Reply()
        } }
        send()
        assertEquals(5, packets.size)
        assertEquals(1, searches.size)
        assertEquals(1, packets.count { it.nativeSearch() })
        assertTrue(packets.takeLast(2).all { "https://docs.invalid/v2" in it.toString() })
    }

    private suspend fun groundedLookup(response: Reply) {
        respond = { n -> when (n) { 1 -> lookup; 2 -> response; else -> Reply() } }
        send()
        assertEquals(listOf(false, true, false), packets.map { it.nativeSearch() })
        val result = checkNotNull(answerCandidate().calls.values.single().result)
        assertEquals(result.output.toString(), LocalResult.Outcome.SUCCESS, result.outcome)
        for (value in listOf(result.output.toString(), packets.last().toString())) {
            assertTrue("dependency-v2" in value && "https://docs.invalid/v2" in value)
            assertFalse("private-reasoning" in value || "search-private" in value)
        }
        assertEquals(777, searches.single().promptTokens)
    }

    @Test fun `grounding in the same frame reaches the main follow-up`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST, stream = true,
    ) { groundedLookup(evidence) }

    @Test fun `grounding in a final candidate without content reaches the main follow-up`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST, stream = true,
    ) { groundedLookup(evidence.copy(split = true)) }

    @Test fun `streaming web URI does not require a title`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST, stream = true,
    ) { groundedLookup(evidence.copy(web = """{"uri":"https://docs.invalid/v2"}""")) }

    @Test fun `non-streaming web URI does not require a title`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST,
    ) { groundedLookup(evidence.copy(web = """{"uri":"https://docs.invalid/v2"}""")) }

    private suspend fun failedLookup(response: Reply, reason: String) {
        respond = { n -> when (n) { 1 -> lookup; 2 -> response; else -> Reply() } }
        send()
        assertEquals(listOf(false, true, false), packets.map { it.nativeSearch() })
        val result = checkNotNull(answerCandidate().calls.values.single().result)
        assertEquals(LocalResult.Outcome.FAILED, result.outcome)
        assertTrue(reason in result.output.toString())
        assertTrue(reason in packets.last().toString())
        assertFalse("secret-error-body" in packets.last().toString() || "dependency-v2" in packets.last().toString())
        assertEquals(if (response.status == 200) 1 else 0, searches.size)
        assertTrue(sent.isEmpty())
    }

    @Test fun `a plausible URL in prose is not evidence`() = fixture(policy = GoogleToolPolicy.SEPARATE_REQUEST) {
        failedLookup(Reply("""{"text":"dependency-v2 https://docs.invalid/v2"}"""), "Search unconfirmed")
    }

    @Test fun `a credentialed URI in the final candidate is not evidence`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST, stream = true,
    ) {
        failedLookup(evidence.copy(web = """{"uri":"https://secret@docs.invalid/v2"}""", split = true), "Search unconfirmed")
        assertFalse("secret@" in packets.last().toString())
    }

    @Test fun `HTTP rejection is not retried or echoed`() = fixture(policy = GoogleToolPolicy.SEPARATE_REQUEST) {
        failedLookup(Reply(status = 400), "Model search request failed")
    }

    @Test fun `a broken stream keeps reported usage but not partial evidence`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST, stream = true,
    ) {
        failedLookup(evidence.copy(complete = false, split = true), "Model search request failed")
    }

    @Test fun `independent response cannot invoke another tool`() = fixture(policy = GoogleToolPolicy.SEPARATE_REQUEST) {
        failedLookup(call("write").copy(web = evidence.web), "Invalid model search response")
        assertTrue(writes.isEmpty())
    }

    /** Hold the actual HTTP request before delivering its reply, not the turn after it settled. */
    private suspend fun holdPacket(at: Int, change: suspend () -> Unit) {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        respond = { n ->
            if (n == at) {
                reached.complete(Unit)
                runBlocking { withTimeout(20000) { release.await() } }
            }
            when (n) { 1 -> lookup; 2 -> evidence; else -> Reply() }
        }
        try {
            service.perform(a, ConversationAction.Send(text("public question")))
            reached.await()
            change()
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun `only the next main step takes a supplement already queued when search begins`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST,
    ) {
        holdPacket(1) {
            val node = chat(a).messageNodes.last()
            val reply = checkNotNull(node.selectedCandidate)
            service.perform(a, ConversationAction.Supplement(
                SupplementTarget(node.id, reply.id, checkNotNull(reply.execution)), text("pending-private"),
            ))
            assertEquals(1, answerCandidate().pending.size)
        }
        settle()
        assertEquals(listOf(false, true, false), packets.map { it.nativeSearch() })
        assertEquals(listOf(false, false, true), packets.map { "pending-private" in it.toString() })
        assertTrue(answerCandidate().pending.isEmpty())
    }

    @Test fun `explicit revocation before search dispatch denies the call`() = fixture(policy = GoogleToolPolicy.SEPARATE_REQUEST) {
        holdPacket(1) { service.perform(a, ConversationAction.Search(false, false)) }
        settle(expectError = true)
        assertEquals(1, packets.size)
        assertTrue(searches.isEmpty() && sent.isEmpty())
    }

    @Test fun `disabling the bound connection blocks search without fallback`() = fixture(policy = GoogleToolPolicy.SEPARATE_REQUEST) {
        holdPacket(1) { store.update { settings -> settings.copy(providers = settings.providers.map {
            if (it.id == main.id) it.copyProvider(enabled = false) else it
        }) } }
        settle(expectError = true)
        assertEquals(1, packets.size)
        assertTrue(searches.isEmpty() && sent.isEmpty())
    }

    @Test fun `revoked in flight discards result but preserves usage`() = fixture(policy = GoogleToolPolicy.SEPARATE_REQUEST) {
        holdPacket(2) { service.perform(a, ConversationAction.Search(false, false)) }
        settle(expectError = true)
        assertEquals(2, packets.size)
        assertEquals(777, searches.single().promptTokens)
        assertFalse("dependency-v2" in answerCandidate().originals.toString())
    }

    @Test fun `next model choice does not retarget an active search or its follow-up`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST,
    ) {
        holdPacket(1) { service.perform(a, ConversationAction.Configure(models[1].id)) }
        settle()
        assertEquals(listOf(false, true, false), packets.map { it.nativeSearch() })
        assertTrue("dependency-v2" in packets.last().toString())
        assertTrue(sent.isEmpty())
        send()
        assertEquals("beta", sent.single().model)
    }

    @Test fun `stop then a successor before late search response never adopts the old output`() = fixture(
        policy = GoogleToolPolicy.SEPARATE_REQUEST,
    ) {
        holdPacket(2) {
            service.perform(a, ConversationAction.Stop)
            service.perform(a, ConversationAction.Configure(models[1].id))
            send()
            assertEquals("beta", sent.single().model)
        }
        settle()
        assertEquals(2, packets.size)
        assertTrue("dependency-v2" !in db.reopen(a).messageNodes.toString())
    }

    private suspend fun excludeQuestion() {
        val before = chat(a)
        val id = before.messageNodes.first().selectedId
        val version = checkNotNull(ContextHistory(before).statusFor(id)).version
        service.perform(a, ConversationAction.Context(ContextCommand(id, version, ContextAction.EXCLUDE)))
        val disk = checkNotNull(db.repo.getConversationById(a))
        assertTrue(id in disk.contextState.excludedMessages)
        assertTrue(ContextHistory(disk).modelBranch.none { "private-example" in it.toText() })
        assertTrue(disk.title.isBlank() && disk.chatSuggestions.isEmpty())
    }

    /** Hold the real HTTP response(s), not the call that applies the result. */
    private suspend fun holdMetadata(count: Int, edit: suspend () -> Unit) {
        val paused = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        awaitAuxiliary = {
            if (auxiliary.size == count) paused.complete(Unit)
            check(release.await(12, TimeUnit.SECONDS))
        }
        try {
            service.perform(a, ConversationAction.Send(text("private-example")))
            paused.await()
            service.observeRunningIds().first { it.isEmpty() }
            assertEquals(count, auxiliary.size)
            assertTrue(auxiliary.all { "private-example" in it.body })
            edit()
        } finally {
            release.countDown()
        }
        settle()
        assertEquals(1, turns("alpha").size)
    }

    private suspend fun assertMetadata(title: String, suggestions: List<String>, excluded: Boolean) {
        val memory = chat(a)
        val loaded = db.reopen(a)
        for (snapshot in listOf(memory, loaded)) {
            assertEquals(excluded, snapshot.messageNodes.first().selectedId in snapshot.contextState.excludedMessages)
            assertEquals(title, snapshot.title)
            assertEquals(suggestions, snapshot.chatSuggestions)
        }
    }

    @Test fun `in-flight metadata is saved while its input remains visible`() = finishAfterEdit(false)
    @Test fun `excluding a message rejects both late responses in memory and after SQLite reopen`() = finishAfterEdit(true)

    private fun finishAfterEdit(exclude: Boolean) = fixture(metadata = true) {
        store.update { it.copy(fastModelId = fast.id) }
        script = { _, _ -> null }
        holdMetadata(2) {
            assertTrue(auxiliary.all { it.host == "other.invalid" && it.model == fast.modelId })
            assertEquals(1, auxiliary.count { "TITLE" in it.body })
            assertEquals(1, auxiliary.count { "SUGGEST" in it.body })
            val before = chat(a)
            assertTrue(before.title.isBlank() && before.chatSuggestions.isEmpty())
            if (exclude) excludeQuestion()
        }
        assertEquals(2, auxiliary.size)
        if (exclude) assertMetadata("", emptyList(), true) else assertMetadata("metadata", listOf("metadata"), false)
    }

    @Test fun `pause turn normally continues with the same input`() = continueMetadata(false)
    @Test fun `exclusion prevents provider pause turn from replaying the title prompt`() = continueMetadata(true)

    private fun continueMetadata(exclude: Boolean) = fixture(metadata = true) {
        val claude = ProviderSetting.Claude(models = listOf(fast), apiKey = "test", baseUrl = "https://claude.invalid/v1")
        store.update { it.copy(enableSuggestion = false, fastModelId = fast.id, providers = listOf(main, claude)) }
        script = { _, _ -> null }
        holdMetadata(1) {
            assertEquals("claude.invalid", auxiliary.single().host)
            if (exclude) excludeQuestion()
        }
        assertEquals(if (exclude) 1 else 2, auxiliary.size)
        if (!exclude) assertTrue("private-example" in auxiliary.last().body && "part" in auxiliary.last().body)
        assertMetadata(if (exclude) "" else "partpart", emptyList(), exclude)
    }

    @Test fun `exclusion while waiting for JSON account credentials prevents the first send`() = waitForCredentials(false)
    @Test fun `exclusion while waiting for SSE account credentials prevents the first send`() = waitForCredentials(true)

    private fun waitForCredentials(stream: Boolean) = fixture(metadata = true) {
        val fake = OAuthCredential("offline", accountId = "local")
        val account = if (stream) ProviderSetting.ChatGPT(models = listOf(fast), credential = fake)
            else ProviderSetting.Grok(models = listOf(fast), credential = fake)
        store.update { it.copy(enableSuggestion = false, fastModelId = fast.id, providers = listOf(main, account)) }
        script = { _, _ -> null }
        val waiting = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        credential = { waiting.complete(Unit); ready.await(); fake }
        try {
            service.perform(a, ConversationAction.Send(text("private-example")))
            waiting.await()
            service.observeRunningIds().first { it.isEmpty() }
            excludeQuestion()
        } finally {
            ready.complete(Unit)
        }
        settle()
        assertEquals(1, turns("alpha").size)
        assertTrue(auxiliary.isEmpty())
        assertMetadata("", emptyList(), true)
    }

    @Test fun `normal conversation still uses configured fast route`() = fixture(metadata = true) {
        store.update { it.copy(fastModelId = fast.id) }
        send()
        assertEquals(2, auxiliary.count { it.host == "other.invalid" && "personal-start" in it.body })
        assertTrue(turns("beta").isEmpty())
    }

    private suspend fun checkMetadata(beforeConfirmation: Boolean, rebind: Boolean = false) {
        if (rebind) store.update { it.copy(fastModelId = fast.id) }
        val proposal = port.prepare(a, mapOf("B" to b), "check scope", 1)
        if (!beforeConfirmation) port.confirm(proposal)
        store.update {
            if (rebind) it.copy(providers = listOf(main, other.copy(baseUrl = "https://changed.invalid/v1")))
            else it.copy(fastModelId = fast.id)
        }
        if (beforeConfirmation) port.confirm(proposal)
        send()
        val remote = auxiliary.filter { it.host != "main.invalid" }
        val counts = listOf("order-from-director", "beta-final-result", "Work report for receipt").map { mark ->
            remote.count { mark in it.body }
        }
        println("auxiliary ${remote.map { it.host }} order/result/report=$counts")
        assertEquals(1, turns("beta").size)
        assertEquals(1, db.reopen(a).collaborationHistory().reports.size)
        assertEquals(listOf(0, 0, 0), counts)
        assertTrue(remote.isEmpty())
    }

    @Test fun `fast override during preview cannot take materials`() = fixture(true) { checkMetadata(true) }
    @Test fun `fast override after confirmation cannot take materials`() = fixture(true) { checkMetadata(false) }
    @Test fun `same fast model id with replaced endpoint cannot take materials`() = fixture(true) { checkMetadata(false, true) }
    @Test fun `same confirmed route still generates suggestions and title`() = fixture(true) {
        allow()
        send()
        assertTrue(auxiliary.all { it.host == "main.invalid" })
        assertTrue(auxiliary.any { "TITLE" in it.body })
        assertTrue(auxiliary.any { "SUGGEST" in it.body && "Work report for receipt" in it.body })
    }

    @Test fun `worker metadata remains enabled for its exact main route only`() = fixture(true) {
        store.update { it.copy(fastModelId = models[1].id) }
        allow()
        send()
        assertEquals(2, auxiliary.size)
        assertTrue(auxiliary.all { it.model == "beta" && it.host == "main.invalid" &&
            "order-from-director" in it.body && "beta-final-result" in it.body })
        assertTrue(auxiliary.none { "Work report for receipt" in it.body })
        assertTrue(auxiliary.any { "TITLE" in it.body })
        assertTrue(auxiliary.any { "SUGGEST" in it.body })
    }

    @Test fun `a confirmation at a paused card is usable on the next personal send only`() = fixture {
        script = { name, step -> if (name == "alpha" && step == 1) write else null }
        send()
        val grant = allow()
        approve(a, false)
        assertTrue(turns("alpha").all { ASSIGN_SESSION !in it.tools })
        assertTrue(turns("beta").isEmpty())
        assertEquals(0, writes.size)
        script = { name, step -> if (name == "alpha" && step == 3) assign("B") else null }
        send()
        assertEquals(1, turns("beta").size)
        assertEquals(grant, db.reopen(a).collaborationHistory().reports.single().assignment.grantId)
    }

    private suspend fun approvalCase(prior: Boolean, grantAtCard: Boolean, accepted: Boolean) {
        if (prior) allow()
        script = { model, step -> when {
            model == "alpha" && step == 1 -> write
            model == "alpha" && step == 2 -> assign("B")
            else -> null
        } }
        send()
        assertEquals(prior, ASSIGN_SESSION in turns("alpha").single().tools)
        if (grantAtCard) allow()
        approve(a, accepted)
        val received = db.reopen(b).collaborationHistory().received.size
        val reports = db.reopen(a).collaborationHistory().reports.size
        val actual = listOf(writes.size, turns("beta").size, received, reports)
        println("approval prior=$prior atCard=$grantAtCard accepted=$accepted writes/B requests/receipts/reports=$actual")
        val dispatched = if (prior && !grantAtCard) 1 else 0
        assertEquals(listOf(if (accepted) 1 else 0, dispatched, dispatched, dispatched), actual)
        assertEquals(dispatched == 1, ASSIGN_SESSION in turns("alpha")[1].tools)
    }

    @Test fun `old approved card cannot start a new collaboration`() = fixture { approvalCase(false, true, true) }
    @Test fun `old denied card cannot start a new collaboration`() = fixture { approvalCase(false, true, false) }
    @Test fun `replacement scope cannot adopt a paused reply`() = fixture { approvalCase(true, true, true) }
    @Test fun `approval without grant stays local`() = fixture { approvalCase(false, false, true) }
    @Test fun `continuing an admitted approval keeps the grant`() = fixture { approvalCase(true, false, true) }

    private enum class GrantTiming { NONE, BEFORE, AFTER, REPLACED }

    /** The approval continuation and the input behind it are two different starts. */
    private fun queuedAtCard(
        timing: GrantTiming, approved: Boolean = false, edit: Boolean = false, restore: Boolean = false,
    ) = fixture {
        script = { model, step -> when {
            model == "alpha" && step == 1 -> write
            model == "alpha" && step == 3 -> assign("B", "queued-old-task")
            else -> null
        } }
        send()
        assertEquals(1, chat(a).pendingToolCalls.size)
        if (timing == GrantTiming.BEFORE || timing == GrantTiming.REPLACED) allow()
        val queued = service.perform(a, ConversationAction.Send(text("queued-before-card-decision")))
        settle()
        assertEquals(QueueReceipt.ACCEPTED, queued.queue)
        val id = db.repo.readQueue(a).single().id
        if (restore) {
            service.cleanup().getOrThrow()
            service.initialize(a)
            val restored = service.getInboxFlow(a).value
            assertTrue(restored.paused)
            assertEquals(id, restored.messages.single().id)
            assertFalse(port.observe(a).first().active)
        }
        if (timing == GrantTiming.AFTER || timing == GrantTiming.REPLACED) allow()
        val grant = port.observe(a).first().grant
        if (edit) {
            checkNotNull(service.beginEditQueuedMessage(a, id))
            service.perform(a, ConversationAction.EditQueued(id, text("edited-in-place")))
            assertEquals(id, db.repo.readQueue(a).single().id)
        }
        assertEquals(1, turns("alpha").size)
        assertTrue(turns("beta").isEmpty())
        approve(a, approved)
        if (restore) {
            assertEquals(2, turns("alpha").size)
            assertTrue(service.getInboxFlow(a).value.paused)
            service.perform(a, ConversationAction.ResumeQueue)
            settle()
        }
        val requests = turns("alpha")
        assertTrue(db.repo.readQueue(a).isEmpty())
        assertEquals(if (approved) listOf(a) else emptyList<Uuid>(), writes)
        assertFalse(ASSIGN_SESSION in requests[1].tools)
        assertTrue((if (edit) "edited-in-place" else "queued-before-card-decision") in requests[2].body)
        suspend fun counts() = listOf(turns("beta").size, chat(b).collaborationHistory().received.size,
            chat(a).collaborationHistory().reports.size)
        val old = counts()
        println("queue $timing approve=$approved edit=$edit restore=$restore tools=${requests.map { ASSIGN_SESSION in it.tools }} old=$old")
        val eligible = timing == GrantTiming.BEFORE
        assertEquals(List(3) { if (eligible) 1 else 0 }, old)
        assertEquals(eligible, ASSIGN_SESSION in requests[2].tools)
        if (!eligible && grant != null) {
            assertEquals(0, port.observe(a).first().grant?.dispatched)
            script = { model, step -> if (model == "alpha" && step == 4) assign("B", "fresh-task") else null }
            send()
            assertTrue("fresh-task" in turns("beta").single().body)
            println("queue $timing approve=$approved edit=$edit restore=$restore fresh=${counts()}")
            assertEquals(listOf(1, 1, 1), counts())
        }
        val orders = db.reopen(b).collaborationHistory().received
        val reports = db.reopen(a).collaborationHistory().reports
        assertEquals(listOfNotNull(grant?.id), orders.map { it.grantId })
        assertEquals(orders, reports.map { it.assignment })
    }

    @Test fun `queued before grant and old card approved`() = queuedAtCard(GrantTiming.AFTER, approved = true)
    @Test fun `queued before grant and old card denied`() = queuedAtCard(GrantTiming.AFTER)
    @Test fun `queued before replacement grant`() = queuedAtCard(GrantTiming.REPLACED)
    @Test fun `queued without grant stays local`() = queuedAtCard(GrantTiming.NONE)
    @Test fun `queued under unchanged grant can dispatch`() = queuedAtCard(GrantTiming.BEFORE)
    @Test fun `editing old queue item does not adopt a grant`() = queuedAtCard(GrantTiming.AFTER, edit = true)
    @Test fun `editing an admitted item preserves its own grant`() = queuedAtCard(GrantTiming.BEFORE, edit = true)
    @Test fun `restored queue resume cannot adopt replacement grant`() =
        queuedAtCard(GrantTiming.REPLACED, edit = true, restore = true)

    private enum class OrderChange { ORIGINAL, EDIT, REPLACE, DELETE, EDIT_AND_DELETE }

    /** No new personal turn: a runtime notice can cause metadata to sample earlier materials. */
    private fun noticeAfterOrder(
        change: OrderChange, reload: Boolean = false, fork: Boolean = false, sameRoute: Boolean = false,
    ) = fixture(metadata = true) {
        store.update { it.copy(fastModelId = fast.id) }
        val result = "result-for-first-order-only"
        answer = { model, n -> if (model == "beta" && n == 1) result else "not-sensitive" }
        val grant = allow()
        send()
        assertTrue(auxiliary.isEmpty())
        val order = chat(b).collaborationHistory().received.single()
        assertEquals(order, chat(a).collaborationHistory().reports.single().assignment)
        port.revoke(a, grant)
        val node = chat(b).messageNodes.first()
        suspend fun version(id: Uuid) = checkNotNull(ContextHistory(chat(b)).statusFor(id)?.version)
        if (change != OrderChange.ORIGINAL && change != OrderChange.DELETE) {
            val original = node.currentMessage.toText()
            val replacement = if (change == OrderChange.REPLACE) "other text" else "$original [reviewed]"
            service.perform(b, ConversationAction.Edit(order.call, text(replacement), version = version(order.call)))
            val revision = chat(b).messageNodes.first().selectedId
            assertFalse(ContextHistory(chat(b)).byId.getValue(revision).personalInput)
            if (change == OrderChange.EDIT_AND_DELETE) {
                service.perform(b, ConversationAction.Select(node.id, node.selectIndex, version(revision)))
            }
        }
        val removed = change == OrderChange.EDIT_AND_DELETE || change == OrderChange.DELETE
        if (removed) service.perform(b, ConversationAction.Delete(order.call, HistoryActionScopes(chat(b)).truncation))
        settle()
        val subject = if (fork) {
            val source = chat(b)
            val copy = checkNotNull(source.fork(source.messageNodes.last().selectedId, emptySet()) { it })
            db.repo.insertFork(b, copy.copy(title = ""))
            copy.id
        } else b
        if (reload) {
            service.cleanup().getOrThrow()
            service.initialize(subject)
        }
        assertFalse(port.observe(subject).first().active)
        assertTrue(auxiliary.isEmpty())
        if (sameRoute) store.update { it.copy(fastModelId = models[1].id) }
        service.postNotice(subject, "ordinary-task", UIMessagePart.Notice("ordinary", "unrelated-background-notice"))
        settle()
        val primary = turns("beta")
        assertEquals(2, primary.size)
        assertTrue("unrelated-background-notice" in primary.last().body)
        assertTrue(primary.all { it.host == "main.invalid" && ASSIGN_SESSION !in it.tools })
        val external = sent.filter { it.host == "other.invalid" }
        val hits = listOf("order-from-director", result).map { marker -> external.count { marker in it.body } }
        val records = db.repo.assignmentReceipts(setOf(order.call))
        val saved = db.reopen(subject)
        println("notice $change reload=$reload fork=$fork same=$sameRoute B=${primary.size} aux=${auxiliary.size} " +
            "external=${external.size} order/result=$hits receipts=${records.size} selected=${saved.collaborationHistory().received.size}")
        assertEquals(if (removed) emptyList() else listOf(order), records)
        assertEquals(if (change == OrderChange.ORIGINAL && !fork) 1 else 0, saved.collaborationHistory().received.size)
        assertEquals(1, saved.messageNodes.count { it.selectedCandidate?.inputOrigin == InputOrigin.Runtime })
        assertEquals(listOf(order), db.reopen(a).collaborationHistory().reports.map { it.assignment })
        assertEquals(listOf(0, 0), hits)
        assertTrue(external.isEmpty())
        assertEquals(if (sameRoute) 2 else 0, auxiliary.size)
        if (sameRoute) assertTrue(auxiliary.all { it.model == "beta" && result in it.body })
    }

    @Test fun `notice with original order`() = noticeAfterOrder(OrderChange.ORIGINAL)
    @Test fun `notice with revised order`() = noticeAfterOrder(OrderChange.EDIT)
    @Test fun `notice with unrelated replacement and retained answer`() = noticeAfterOrder(OrderChange.REPLACE)
    @Test fun `notice after deleting just the order`() = noticeAfterOrder(OrderChange.DELETE)
    @Test fun `notice with revision after deleting its original`() = noticeAfterOrder(OrderChange.EDIT_AND_DELETE)
    @Test fun `notice after reloading orphaned order answer`() = noticeAfterOrder(OrderChange.DELETE, reload = true)
    @Test fun `notice in reloaded fork with original and revision`() =
        noticeAfterOrder(OrderChange.EDIT, reload = true, fork = true)
    @Test fun `notice can still use same route for revised material`() =
        noticeAfterOrder(OrderChange.EDIT_AND_DELETE, reload = true, sameRoute = true)

    private suspend fun directorCase(interrupt: Boolean, background: Boolean = false) {
        allow(b, "C", c)
        allow()
        script = { model, step -> when {
            model == "beta" && step == 1 -> assign("C")
            model == "beta" && step == 3 -> close
            model == "gamma" && step == 1 -> if (background) start else write
            model == "gamma" && step == 2 && background -> wait
            model == "alpha" && step == 1 -> assign("B")
            else -> null
        } }
        send(b)
        val phase = port.observe(b).first().work.single().phase
        assertEquals(if (background) WorkPhase.WAITING else WorkPhase.APPROVAL, phase)
        if (interrupt) send()
        val used = port.observe(a).first().grant?.dispatched
        if (background) { shell.finish(); settle() } else approve(c)
        val original = chat(b).collaborationHistory()
        val actual = listOf(used, original.received.size, writes.size, original.reports.size, original.unresolved.size)
        println("director interrupt=$interrupt background=$background A charges/B orders/C writes/B reports/unresolved=$actual")
        assertEquals(listOf(0, 0, if (background) 0 else 1, 1, 0), actual)
        assertTrue(port.observe(b).first().grant == null)
        if (interrupt) {
            assertTrue(chat(a).collaborationHistory().outgoing.single().rejected)
            assertTrue("not accepted" in turns("alpha").last().body)
        } else {
            send()
            assertEquals(1, db.reopen(a).collaborationHistory().reports.size)
            assertEquals(1, db.reopen(b).collaborationHistory().received.size)
        }
    }

    @Test fun `director waiting for approval is not an idle receiver`() = fixture { directorCase(true) }
    @Test fun `director waiting for required exit is not an idle receiver`() = fixture { directorCase(true, true) }
    @Test fun `closed director can be reused as worker`() = fixture { directorCase(false) }

    private suspend fun revisionCase(id: Uuid) {
        allow()
        send()
        val order = chat(b).collaborationHistory().received.single()
        val node = chat(id).messageNodes.single { node ->
            val origin = node.selectedCandidate?.inputOrigin
            origin == order || origin is InputOrigin.Report
        }
        val input = node.selectedId
        suspend fun version(candidate: Uuid) = checkNotNull(ContextHistory(chat(id)).statusFor(candidate)?.version)
        suspend fun count() = if (id == a) db.repo.reportReceipts(setOf(order)).size
            else db.repo.assignmentReceipts(setOf(order.call)).size
        fun visible(chat: Conversation) = chat.collaborationHistory().let { it.received.size + it.reports.size }
        val fork = checkNotNull(chat(id).fork(input, emptySet()) { it })
        db.repo.insertFork(id, fork)
        assertTrue(fork.collaborationHistory().localInputs.isEmpty())
        assertFalse(port.observe(fork.id).first().active)
        val before = count()
        service.perform(id, ConversationAction.Edit(input, text("altered"), version = version(input)))
        val edited = chat(id)
        val revised = edited.messageNodes.single { it.id == node.id }
        val copy = revised.selectedId
        assertEquals(input, revised.selectedCandidate?.authored?.revised)
        assertFalse(edited.turnAccess().canDirect)
        assertTrue(edited.collaborationHistory().localInputs.isEmpty())
        val after = count()
        assertFalse(ContextHistory(edited).byId.getValue(copy).personalInput)
        service.perform(id, ConversationAction.Select(node.id, node.selectIndex, version(copy)))
        assertEquals(1, visible(chat(id)))
        assertEquals(input, chat(id).collaborationHistory().localInputs[order]?.id)
        service.perform(id, ConversationAction.Delete(input, HistoryActionScopes(chat(id)).truncation))
        settle()
        val reopened = db.reopen(id)
        val evidence = listOf(before, after, visible(edited), count(), visible(reopened))
        println("revisions report=${id == a} before/edited/selected/after delete/reopened=$evidence")
        assertFalse(ContextHistory(reopened).byId.getValue(copy).personalInput)
        assertEquals(listOf(1, 1, 0, 0, 0), evidence)
        assertEquals(input, reopened.messageNodes.single { it.id == node.id }.selectedCandidate?.authored?.revised)
        val peer = db.reopen(if (id == a) b else a).collaborationHistory()
        val query = peer.query(CollaborationSnapshot())
        val checked = query.resolve(db.repo.assignmentReceipts(setOf(order.call)), db.repo.reportReceipts(setOf(order)))
        if (id == a) assertEquals(WorkPhase.VERIFY, checked.single().phase)
        else assertTrue(checked.isEmpty())
        assertEquals(0, visible(db.reopen(fork.id)))
    }

    @Test fun `report edit does not mint or replace delivery evidence`() = fixture { revisionCase(a) }
    @Test fun `order edit does not mint or replace acceptance evidence`() = fixture { revisionCase(b) }

    private enum class Remove { NEITHER, PROGRESS, ORDER, BOTH }
    private enum class History { CACHED, RELOADED, FORK, LEGACY_FORK }

    private fun secondExit(
        remove: Remove, history: History = History.CACHED, sameRoute: Boolean = false,
    ) = fixture(metadata = true) {
        store.update { it.copy(fastModelId = fast.id) }
        val marker = "final-evidence-only-for-run-73"
        script = { name, step -> when {
            name == "alpha" && step == 1 -> assign("B")
            name == "alpha" && step == 3 -> close
            name == "beta" && step == 1 -> start
            name == "beta" && step == 2 -> wait
            name == "beta" && step == 4 -> read
            else -> null
        } }
        answer = { name, step -> when {
            name == "beta" && step == 3 -> "progress-not-final"
            name == "beta" && step == 5 -> marker
            else -> "unrelated"
        } }
        val fork = history == History.FORK || history == History.LEGACY_FORK
        if (!fork) shell.startOrdinary(b)
        allow()
        send()
        assertEquals(WorkPhase.WAITING, port.observe(a).first().work.single().phase)
        assertTrue(service.observeRunningIds().first().isEmpty())
        assertTrue(chat(a).collaborationHistory().reports.isEmpty())
        shell.finish()
        settle()
        val director = chat(a)
        val report = director.collaborationHistory().reports.single()
        val nodes = chat(b).messageNodes
        assertEquals(4, nodes.size)
        val (order, progress, exit, result) = nodes.map { it.selectedId }
        assertEquals(report.assignment.call, order)
        assertEquals(exit, report.result?.opening)
        assertEquals(result, report.result?.reply)
        assertEquals(InputOrigin.Runtime, nodes[2].selectedCandidate?.inputOrigin)
        assertEquals(exit, nodes[3].selectedCandidate?.questionId)
        assertEquals(5, turns("beta").size)
        assertTrue("exited with code 7" in turns("beta")[3].body)
        assertTrue("private-build-log" in turns("beta")[4].body)
        assertTrue(marker in turns("alpha").last().body)
        assertTrue(turns("alpha").none { "progress-not-final" in it.body || "private-build-log" in it.body })
        val closed = director.messageNodes.last().selectedCandidate!!.calls.values.single()
        assertEquals(END_COLLABORATION, closed.declaration.name)
        assertEquals(LocalResult.Outcome.SUCCESS, closed.result?.outcome)
        assertFalse(port.observe(a).first().active)

        suspend fun delete(id: Uuid) {
            service.perform(b, ConversationAction.Delete(id, HistoryActionScopes(chat(b)).truncation))
            settle()
        }
        if (remove == Remove.BOTH || remove == Remove.PROGRESS) delete(progress)
        if (remove == Remove.BOTH || remove == Remove.ORDER) delete(order)
        val subject = if (!fork) b else {
            val copy = checkNotNull(chat(b).fork(result, emptySet()) { it }).copy(title = "")
            // Rebuild only the test copy with the pre-fix input constructor. No sender
            // record ever points to this fork; the local branch must suffice.
            val branch = if (history != History.LEGACY_FORK) copy else copy.copy(messageNodes = copy.messageNodes.map { node ->
                if (node.selectedId != exit) node else {
                    val old = node.selectedCandidate!!.originals.single() as HistoryInput
                    val legacy = HistoryInput(InputOrigin.Runtime, old.parts, old.id, old.at)
                    node.copy(candidates = listOf(HistoryCandidate.input(legacy)))
                }
            })
            db.repo.insertFork(b, branch)
            shell.startOrdinary(branch.id)
            branch.id
        }
        if (history != History.CACHED) {
            service.cleanup().getOrThrow()
            service.initialize(subject)
        }
        val before = chat(subject)
        if (remove == Remove.BOTH) assertEquals(listOf(exit, result), before.messageNodes.map { it.selectedId })
        assertFalse(before.turnAccess().canDirect)
        assertFalse(ContextHistory(before).byId.getValue(exit).personalInput)
        assertFalse(port.observe(subject).first().active)
        assertTrue(auxiliary.isEmpty())
        if (sameRoute) store.update { it.copy(fastModelId = models[1].id) }
        shell.finishOrdinary()
        settle()
        assertEquals(4, turns("alpha").size)
        val worker = turns("beta")
        assertEquals(6, worker.size)
        assertTrue("ordinary-job" in worker.last().body && marker in worker.last().body)
        assertTrue(worker.all { it.host == "main.invalid" && ASSIGN_SESSION !in it.tools })
        assertTrue(turns("gamma").isEmpty())
        val saved = db.reopen(subject)
        assertEquals(2, saved.messageNodes.count { it.selectedCandidate?.inputOrigin == InputOrigin.Runtime })
        assertTrue(marker in saved.messageNodes.single { it.selectedId == result }.currentMessage.toText())
        val receipts = if (remove == Remove.ORDER || remove == Remove.BOTH) 0 else 1
        assertEquals(receipts, db.repo.assignmentReceipts(setOf(order)).size)
        val issued = db.reopen(a).collaborationHistory()
        assertEquals(1, issued.outgoing.size)
        assertEquals(report, issued.reports.single())
        val metadata = auxiliary.map { request ->
            val kind = when {
                "TITLE" in request.body -> "title"
                "SUGGEST" in request.body -> "suggest"
                else -> error("unexpected auxiliary request")
            }
            "$kind@${request.host}/${request.model}"
        }.sorted()
        val hits = auxiliary.count { marker in it.body }
        println("second-exit $remove $history same=$sameRoute A/B=4/6 metadata=$metadata hits=$hits " +
            "receipts=$receipts reports=${issued.reports.size} boundBefore=${before.requiresBoundMetadata()}")
        val expected = if (sameRoute) listOf("suggest@main.invalid/beta", "title@main.invalid/beta") else emptyList()
        assertEquals(expected, metadata)
        assertEquals(expected.size, hits)
        assertTrue(before.requiresBoundMetadata())
    }

    @Test fun `second exit with intact chain`() = secondExit(Remove.NEITHER)
    @Test fun `second exit after deleting progress`() = secondExit(Remove.PROGRESS)
    @Test fun `second exit after deleting order`() = secondExit(Remove.ORDER)
    @Test fun `second exit after deleting both`() = secondExit(Remove.BOTH)
    @Test fun `second exit after reloading retained result`() = secondExit(Remove.BOTH, History.RELOADED)
    @Test fun `second exit with same target permits metadata`() = secondExit(Remove.BOTH, History.RELOADED, true)
    @Test fun `second exit after forking retained result`() = secondExit(Remove.BOTH, History.FORK)
    @Test fun `second exit with legacy runtime opening`() = secondExit(Remove.BOTH, History.LEGACY_FORK)

    @Test fun `ordinary exit still uses the chosen fast provider`() = fixture(metadata = true) {
        store.update { it.copy(fastModelId = fast.id) }
        shell.startOrdinary(b)
        shell.finishOrdinary()
        settle()
        assertTrue("ordinary-job" in turns("beta").single().body)
        assertEquals(2, auxiliary.size)
        assertTrue(auxiliary.all { it.host == "other.invalid" && "beta-final-result" in it.body })
        assertFalse(db.reopen(b).requiresBoundMetadata())
    }

    private suspend fun integrated(withdraw: Boolean) {
        val grant = port.confirm(port.prepare(a, mapOf("B" to b, "C" to c), "verify once then repair and stop", 3, 4))
        var quota: Pair<Int, Int>? = null
        onInspect = { id -> if (id == a && writes.size == 2) {
            val view = checkNotNull(port.observe(a).first().grant)
            quota = view.dispatched to view.woken
        } }
        script = { model, n -> when (model) {
            "alpha" -> when (n) {
                1 -> assign("B", "build sha-v1")
                3, 8 -> inspect
                4 -> assign("C", "review artifact-v1 independently")
                6 -> assign("B", "repair blocker after run 73")
                9 -> close
                else -> null
            }
            "beta" -> when (n) {
                1, 7 -> write
                2 -> start
                3 -> wait
                5 -> read
                else -> null
            }
            else -> if (n == 1) inspect else null
        } }
        answer = { name, n -> when {
            name == "beta" && n == 4 -> "progress-private-awaiting-CI"
            name == "beta" && n == 6 -> "sha-v1 run 73 failed exit 7"
            name == "beta" -> "repair-complete"
            name == "gamma" -> "blocking-finding"
            n == 10 -> "verified and closed"
            else -> "yield"
        } }
        send()
        assertEquals(0, writes.size)
        assertEquals(2, turns("alpha").size)
        assertEquals(1, turns("beta").size)
        val oldCard = chat(b).pendingToolCalls.single().approvalId
        approve(b)
        assertEquals(listOf(b), writes)
        assertEquals(WorkPhase.WAITING, port.observe(a).first().work.single().phase)
        assertTrue(service.observeRunningIds().first().isEmpty())
        assertEquals(4, turns("beta").size)
        assertEquals(2, turns("alpha").size)
        assertTrue(turns("gamma").isEmpty())
        assertTrue(chat(a).collaborationHistory().reports.isEmpty())
        if (withdraw) port.revoke(a, grant)
        shell.finish()
        settle()
        if (withdraw) {
            assertFalse(service.handleToolApproval(b, oldCard, true).await())
            assertEquals(listOf(b), writes)
            assertEquals(4, turns("beta").size)
            assertEquals(2, turns("alpha").size)
            assertTrue(db.reopen(a).collaborationHistory().reports.isEmpty())
            return
        }
        assertEquals(7, turns("beta").size)
        assertTrue("sha-v1 run 73" in turns("beta")[4].body)
        assertTrue("private-build-log" in turns("beta")[5].body)
        assertTrue("sha-v1 run 73 failed exit 7" in turns("alpha")[2].body)
        assertTrue("artifact-v1" in turns("alpha")[3].body)
        assertTrue("artifact-v1" in turns("gamma")[1].body)
        assertTrue("blocking-finding" in turns("alpha")[5].body)
        assertTrue("repair blocker after run 73" in turns("beta")[6].body)
        assertFalse(service.handleToolApproval(b, oldCard, true).await())
        assertEquals(listOf(b), writes)
        approve(b)
        val director = turns("alpha")
        assertEquals(10, director.size)
        assertEquals(8, turns("beta").size)
        assertEquals(2, turns("gamma").size)
        assertTrue(sent.filter { it.model != "beta" }.none {
            "progress-private-awaiting-CI" in it.body || "private-build-log" in it.body
        })
        assertTrue(turns("beta").none { ASSIGN_SESSION in it.tools })
        assertTrue(turns("gamma").none { ASSIGN_SESSION in it.tools })
        assertTrue("repair-complete" in director[7].body && "artifact-v2" in director[8].body)
        assertEquals(listOf(b, b), writes)
        assertEquals(listOf(a to "artifact-v1", c to "artifact-v1", a to "artifact-v2"), reads)
        assertEquals(3 to 4, quota)
        assertFalse(port.observe(a).first().active)
        val saved = db.reopen(a)
        val calls = saved.messageNodes.last().selectedCandidate!!.calls.values
        assertEquals(listOf("inspect", END_COLLABORATION), calls.map { it.declaration.name })
        assertTrue(calls.all { it.result?.outcome == LocalResult.Outcome.SUCCESS })
        val history = saved.collaborationHistory()
        assertEquals(listOf(b, c, b), history.reports.map { it.assignment.receiver })
        assertEquals(3, history.outgoing.size)
        assertTrue(history.unresolved.isEmpty())
        assertEquals(1, db.reopen(b).messageNodes.count { it.selectedCandidate?.inputOrigin == InputOrigin.Runtime })
        println("workflow requests A/B/C=10/8/2, orders/wakes=$quota writes=${writes.size} reports=${history.reports.size}")
    }

    @Test fun `approval CI exit review repair and close on the real service`() = fixture { integrated(false) }
    @Test fun `revocation during CI rejects late exit and spent approval`() = fixture { integrated(true) }
}
