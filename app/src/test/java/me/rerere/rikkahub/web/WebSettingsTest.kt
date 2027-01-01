package me.rerere.rikkahub.web

import me.rerere.rikkahub.data.ai.localOptions
import kotlin.uuid.Uuid
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationCustomHeader
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpOAuthState
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.FirstChatModel
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.service.ToolEnvironment
import me.rerere.rikkahub.service.options
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.webOptions
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.routes.eventStream
import me.rerere.rikkahub.web.routes.settingsRoutes
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class WebSettingsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val sentinel = "FAKE_01C_"
    private val headers = listOf(CustomHeader("Authorization", "${sentinel}header"))
    private val model = Model(
        modelId = "demo-chat", displayName = "Demo", abilities = listOf(ModelAbility.REASONING),
        customHeaders = headers, customBodies = listOf(CustomBody("extra", JsonPrimitive("${sentinel}body"))),
        providerOverwrite = ProviderSetting.Claude(apiKey = "${sentinel}override"),
    )
    private val assistant = Assistant(
        name = "Web test", systemPrompt = "${sentinel}prompt", customHeaders = headers,
        avatar = Avatar.Image("https://example.invalid/avatar?token=${sentinel}avatar"),
    )
    private val mcp = McpServerConfig.SseTransportServer(
        url = "https://example.invalid/${sentinel}endpoint",
        commonOptions = McpCommonOptions(
            name = "Test MCP", headers = listOf("Authorization" to "${sentinel}mcpHeader"),
            tools = listOf(McpTool(description = "${sentinel}schema")),
            oauth = McpOAuthState(
                clientSecret = "${sentinel}client", accessToken = "${sentinel}mcpAccess",
                refreshToken = "${sentinel}mcpRefresh",
            ),
        ),
    )
    private val sample = Settings(
        assistantId = assistant.id, assistants = listOf(assistant), chatModelId = model.id,
        providers = listOf(
            ProviderSetting.OpenAI(
                name = "Test provider", models = listOf(model), apiKey = "${sentinel}api",
                baseUrl = "https://example.invalid/${sentinel}url", customHeaders = headers,
            ),
            ProviderSetting.Google(vertexAI = true, useServiceAccount = true, privateKey = "${sentinel}vertex"),
            ProviderSetting.ChatGPT(credential = OAuthCredential("${sentinel}access", "${sentinel}refresh")),
        ),
        mcpServers = listOf(mcp),
        searchServices = listOf(
            SearchServiceOptions.TavilyOptions(apiKey = "${sentinel}search"),
            SearchServiceOptions.CustomJsOptions(searchScript = "${sentinel}script"),
        ),
        ttsProviders = listOf(TTSProviderSetting.OpenAI(apiKey = "${sentinel}tts")),
        asrProviders = listOf(ASRProviderSetting.OpenAIRealtime(apiKey = "${sentinel}asr")),
        mediaGenerationProviders = listOf(
            MediaGenerationProviderSetting.OpenAI(
                apiKey = "${sentinel}media",
                customHeaders = listOf(MediaGenerationCustomHeader("Authorization", "${sentinel}mediaHeader")),
            )
        ),
        webDavConfig = WebDavConfig(username = "${sentinel}user", password = "${sentinel}dav"),
        s3Config = S3Config(accessKeyId = "${sentinel}s3id", secretAccessKey = "${sentinel}s3"),
        uploadS3Config = S3Config(accessKeyId = "${sentinel}uploadId", secretAccessKey = "${sentinel}upload"),
        networkSetting = NetworkSetting(proxyPassword = "${sentinel}proxy"),
        webServerJwtEnabled = true, webServerAccessPassword = "${sentinel}web",
        modeInjections = listOf(PromptInjection.ModeInjection(content = "${sentinel}injection")),
        quickMessages = listOf(QuickMessage(title = "Greeting", content = "Hello")),
    )

    @Test
    fun `remote options contain only public selections and no local authorization or provider secrets`() {
        val chat = sample.newConversation(Uuid.random(), assistant.id, null)
        val choices = chat.options(sample.localOptions(chat), true, ToolEnvironment(rootAvailable = true, skills = setOf(sentinel))).webOptions()
        val body = me.rerere.rikkahub.utils.JsonInstant.encodeToString(choices)
        assertClean(body)
        assertEquals(model.id.toString(), choices.selected.chatModelId)
        assertEquals(false, choices.modelUnavailable) // Migration, not a missing model.
        assertEquals(setOf("selected", "manual", "canGenerate", "modelUnavailable", "requiresMigration", "supportsBuiltInSearch", "builtInSearch", "externalSearch",
            "searchUnavailable", "exposedServers", "availableModels", "nextReasoning", "runningReasoning", "nextSearch", "runningSearch"), kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject.keys)
    }

    @Test
    fun `draft handshake carries the first-send model but a matching catalogue entry cannot replace its channel`() {
        val global = Model(model.modelId)
        val preset = assistant.copy(chatModelId = Uuid.random(), customHeaders = emptyList())
        val owner = ProviderSetting.OpenAI(models = listOf(model, global))
        val base = sample.copy(assistants = listOf(preset), chatModelId = global.id, providers = listOf(owner))
        val route = checkNotNull(model.providerOverwrite).id
        val remembered = base.copy(firstChatModels = mapOf(preset.id to FirstChatModel(model.id, route)))
        val replaced = remembered.copy(providers = listOf(owner.copy(models = listOf(model.copy(providerOverwrite = null), global))))
        for (s in listOf(base, remembered, replaced)) {
            val draft = s.newConversation(Uuid.random(), preset.id, null)
            val snapshot = draft.toDto()
            val options = draft.options(s.localOptions(draft), true, ToolEnvironment()).webOptions()
            assertEquals(if (s === base) global.id.toString() else model.id.toString(), snapshot.config?.chatModelId)
            assertEquals(snapshot.config, options.selected)
            assertEquals(s !== replaced, options.canGenerate)
            assertEquals(s === replaced, options.modelUnavailable)
            assertEquals(false, JsonInstant.encodeToString(snapshot).contains(route.toString()))
        }
    }

    private fun assertClean(body: String) = assertEquals(0, Regex(sentinel).findAll(body).count())

    private fun BufferedReader.settingsFrame(): JsonObject {
        // Ktor can send a comment-only heartbeat before the initial settings event.
        val lines = mutableListOf<String>()
        while (true) {
            val line = checkNotNull(readLine()) { "SSE ended before a complete settings event" }
            assertClean(line)
            when {
                line.startsWith(':') -> continue
                line.isNotEmpty() -> lines.add(line)
                lines.isNotEmpty() -> break
            }
        }
        val events = lines.filter { it.startsWith("event:") }.map { it.substringAfter(':').trim() }
        assertEquals(listOf("settings"), events)
        val data = lines.filter { it.startsWith("data:") }
            .joinToString("\n") { it.substringAfter(':').removePrefix(" ") }
        assertClean(data)
        val snapshot = JsonInstant.parseToJsonElement(data).jsonObject
        assertEquals(
            setOf(
                "assistantId", "chatModelId", "favoriteModels", "assistants", "assistantTags", "providers",
                "mcpServers", "searchServices", "searchServiceSelected",
                "quickMessages", "displaySetting", "webServerJwtEnabled",
            ),
            snapshot.keys,
        )
        assertEquals(false, snapshot.getValue("assistants").jsonArray.any { "chatModelId" in it.jsonObject })
        return snapshot
    }

    @Test(timeout = 45000)
    fun `initial and updated SSE frames use the same allowlist`() = withServer { _, url ->
        val stream = connect("$url/events")
        try {
            stream.inputStream.bufferedReader().use { reader ->
                val first = reader.settingsFrame()
                assertEquals(assistant.id.toString(), first.getValue("assistantId").jsonPrimitive.content)
                assertEquals("true", first.getValue("webServerJwtEnabled").toString())
                val provider = first.getValue("providers").jsonArray.single {
                    it.jsonObject["id"]?.jsonPrimitive?.content == sample.providers.first().id.toString()
                }.jsonObject
                assertEquals(setOf("id", "name", "enabled", "models"), provider.keys)
                val chat = provider.getValue("models").jsonArray.single().jsonObject
                assertEquals(setOf("id", "modelId", "displayName", "type", "abilities", "tools", "channelName"), chat.keys)
                assertEquals(model.providerOverwrite?.name, chat.getValue("channelName").jsonPrimitive.content)
                assertEquals("demo-chat", chat.getValue("modelId").jsonPrimitive.content)
                val search = first.getValue("searchServices").jsonArray.first().jsonObject
                assertEquals(setOf("id", "type"), search.keys)
                assertEquals("tavily", search.getValue("type").jsonPrimitive.content)
                val server = first.getValue("mcpServers").jsonArray.single().jsonObject
                val options = server.getValue("commonOptions").jsonObject
                assertEquals(setOf("name", "enable", "tools"), options.keys)
                val quick = first.getValue("quickMessages").jsonArray.single().jsonObject
                assertEquals("Hello", quick.getValue("content").jsonPrimitive.content)
                post(url, "favorite-models", """{"modelIds":["${model.id}"]}""")
                assertEquals(model.id.toString(), reader.settingsFrame().getValue("favoriteModels").jsonArray.single().jsonPrimitive.content)
            }
        } finally {
            stream.disconnect()
        }
    }

    @Test(timeout = 45000)
    fun `all settings writes acknowledge only and preserve credential fields`() = withServer { store, url ->
        val before = markers(store.settingsFlow.value)
        assertEquals(31, before.distinct().size)
        val id = "\"assistantId\":\"${assistant.id}\""
        post(url, "assistant", """{$id,"providers":[],"webServerAccessPassword":""}""")
        val original = store.settingsFlow.value.assistants.single()
        for (retired in listOf("assistant/model", "assistant/thinking-budget", "assistant/mcp", "assistant/quick-messages",
            "search/enabled", "search/service", "model/built-in-tool")) post(url, retired, "{}", 404)
        post(url, "favorite-models", """{"modelIds":["${model.id}"]}""")
        val after = store.settingsFlow.value
        assertEquals(listOf(model.id), after.favoriteModels)
        assertEquals(original, after.assistants.single())
        assertEquals(before, markers(after))
        post(url, "assistant", """{"assistantId":"${sentinel}invalid""", 500)
    }

    private fun markers(settings: Settings) = Regex("$sentinel\\w+")
        .findAll(JsonInstant.encodeToString(settings)).map { it.value }.sorted().toList()

    private fun connect(url: String) = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
        connectTimeout = 5000
        readTimeout = 10000
    }

    private fun post(url: String, path: String, body: String, status: Int = 200) {
        val request = connect("$url/settings/$path")
        try {
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/json")
            request.outputStream.use { it.write(body.toByteArray()) }
            assertEquals(path, status, request.responseCode)
            val stream = if (status == 200) request.inputStream else request.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            assertClean(response)
            if (status == 200) assertEquals("""{"status":"ok"}""", response)
        } finally {
            request.disconnect()
        }
    }

    private fun withServer(check: (SettingsStore, String) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val disk = PreferenceDataStoreFactory.create(scope = scope) { File(temp.root, "web.preferences_pb") }
        val store = SettingsStore(disk, scope)
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(SSE)
            installWebResponses()
            routing {
                route("/api") {
                    eventStream(store.settingsFlow.take(2), emptyFlow())
                    settingsRoutes(store)
                }
            }
        }
        try {
            store.update { sample }
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().single().port
            check(store, "http://127.0.0.1:$port/api")
        } finally {
            server.stop(0, 1000)
            scope.coroutineContext.job.cancelAndJoin()
        }
    }
}
