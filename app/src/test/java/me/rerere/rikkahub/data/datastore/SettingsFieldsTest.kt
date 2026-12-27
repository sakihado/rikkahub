package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.elementNames
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ProviderSetting
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.uuid.Uuid

class SettingsFieldsTest {
    @Test
    fun `unrecognizable assistant objects cannot create a new implicit assistant`() {
        for (input in listOf("[{}]", """[{"unrelated":true}]""")) {
            val prefs = mutablePreferencesOf(SettingsStore.ASSISTANTS to input)
            assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings(ConversationReferences {}) }
        }
    }

    @Test
    fun `partial provider recovery rejects a lost identity or an untrustworthy model list`() {
        val provider = id(11)
        val other = id(12)
        val good = """{"id":"$provider","type":"google"}"""
        for (bad in listOf(
            "null", """{"type":"unknown","id":"bad"}""",
            """{"id":"$other","type":"unknown","models":{}}""",
            """{"id":"$other","type":"unknown","models":[null]}""",
            """{"id":"$other","type":"unknown","models":[{"id":"bad"}]}""",
        )) {
            val prefs = mutablePreferencesOf(SettingsStore.PROVIDERS to "[$good,$bad]")
            assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings(ConversationReferences {}) }
        }
    }

    @Test
    fun `older chats cannot inherit the current assistant or rebind a damaged pinned model`() {
        val current = id(1)
        val model = id(2)
        val other = id(3)
        val pinned = id(4)
        val prefs = mutablePreferencesOf(
            SettingsStore.SELECT_ASSISTANT to current.toString(),
            SettingsStore.SELECT_MODEL to model.toString(),
            SettingsStore.ASSISTANTS to """[{"id":"$current"},{"id":"$other","localTools":null}]""",
            SettingsStore.PROVIDERS to """[{"type":"openai","id":"${id(5)}","models":[{"id":"$model"}]},
                {"type":"future","id":"${id(6)}","models":[{"id":"$pinned"}]}]""",
        )
        fun load(assistantId: Uuid, config: String) = prefs.validatedSettings(
            ConversationReferences { visit -> visit(assistantId.toString(), config) },
        )
        assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings() }
        val old = Conversation.ofId(id(7), other)
        val bound = old.copy(assistantId = current, config = ConversationConfig(chatModelId = pinned))
        assertThrows(UnsafeServiceList::class.java) { load(old.assistantId, "") }
        assertThrows(UnsafeServiceList::class.java) { load(current, JsonInstant.encodeToString(bound.config)) }
        assertThrows(UnsafeServiceList::class.java) { load(current, "{") }
        assertThrows(CancellationException::class.java) {
            prefs.validatedSettings(ConversationReferences { throw CancellationException() })
        }
        val healthy = bound.copy(config = ConversationConfig(chatModelId = model))
        val settings = load(current, JsonInstant.encodeToString(healthy.config))
        assertEquals(model, healthy.bindConfig(settings).config?.modelId)
        assertEquals(model, settings.getChatModelOf(healthy)!!.id)
        // A healthy document has no reason to open the conversation database.
        val clean = mutablePreferencesOf().apply { putSettings(settings) }
        assertEquals(settings, clean.validatedSettings(ConversationReferences { error("unexpected database read") }))
    }

    @Test
    fun `mixed assistants and providers preserve healthy identities and bindings in order`() {
        val first = id(1)
        val current = id(2)
        val model = id(3)
        val server = id(4)
        val p = id(5)
        val q = id(6)
        val prefs = mutablePreferencesOf(
            SettingsStore.SELECT_ASSISTANT to current.toString(),
            SettingsStore.SELECT_MODEL to model.toString(),
            SettingsStore.ASSISTANTS to """[{"id":"$first"},{"id":"${id(7)}","localTools":null},
                {"id":"$current","localTools":[],"mcpServers":["$server"],"chatModelId":"$model","future":1}]""",
            SettingsStore.MCP_SERVERS to """[{"type":"sse","id":"$server"}]""",
            SettingsStore.PROVIDERS to """[{"type":"openai","id":"$p","models":[{"id":"$model","modelId":"one"}]},
                {"type":"future","id":"${id(8)}","models":[{"id":"${id(9)}"}],"apiKey":"synthetic-secret"},
                {"type":"google","id":"$q"}]""",
            SettingsStore.FAVORITE_MODELS to """["$model","${id(9)}"]""",
        )
        val notices = mutableListOf<String>()
        val settings = prefs.validatedSettings(ConversationReferences {}) { notices.add(it) }
        assertEquals(listOf("已隔离损坏配置：助手 1 项、服务商 1 项"), notices)
        assertEquals(listOf(first, current), settings.assistants.map { it.id })
        assertEquals(listOf(p, q), settings.providers.take(2).map { it.id })
        assertEquals(current, settings.getCurrentAssistant().id)
        assertEquals(emptyList<LocalToolOption>(), settings.getCurrentAssistant().localTools)
        assertEquals(setOf(server), settings.getCurrentAssistant().mcpServers)
        assertEquals(model, settings.getCurrentAssistant().chatModelId)
        val legacy = Conversation.ofId(id(10), current).bindConfig(settings)
        assertEquals(p, settings.getChatModelOf(legacy)!!.findProvider(settings.providers)!!.id)
        assertEquals(listOf(model), settings.favoriteModels)
        prefs.putSettings(settings)
        assertEquals(settings, prefs.validatedSettings())
    }

    @Test
    fun `ambiguous assistant and provider data cannot trigger automatic replacements`() {
        val current = id(1)
        val missing = id(2)
        val model = id(3)
        val good = """{"type":"openai","id":"${id(4)}","models":[{"id":"$model"}]}"""
        val bad = """{"type":"future","id":"${id(5)}","models":[{"id":"$missing"}]}"""
        val prefs = mutablePreferencesOf(SettingsStore.SELECT_ASSISTANT to current.toString())
        for (input in listOf(
            "null", "{}", "[null,1]", """[{"localTools":null}]""",
            """[{"id":"$missing"},{"id":"$current","localTools":null}]""",
            """[{"id":"$current"},{"id":"$current","chatModelId":"bad"}]""",
        )) {
            prefs[SettingsStore.ASSISTANTS] = input
            assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings(ConversationReferences {}) }
        }
        prefs[SettingsStore.ASSISTANTS] = """[{"id":"$current"}]"""
        for (input in listOf(
            "null", "{}", "[null,1]", "[$bad]",
            "[$good,${bad.replace(id(5).toString(), SEAN_AI_PROVIDER_ID.toString())}]",
            "[$good,${bad.replace(id(5).toString(), id(4).toString())}]",
            "[$good,${bad.replace(missing.toString(), model.toString())}]",
        )) {
            prefs[SettingsStore.PROVIDERS] = input
            assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings(ConversationReferences {}) }
        }
        prefs[SettingsStore.PROVIDERS] = "[$good,$bad]"
        for (key in listOf(
            SettingsStore.SELECT_MODEL, SettingsStore.FAST_MODEL, SettingsStore.MEMORY_MODEL,
            SettingsStore.TRANSLATE_MODEL, SettingsStore.OCR_MODEL, SettingsStore.IMAGE_GENERATION_MODEL,
        )) {
            prefs[key] = missing.toString()
            assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings(ConversationReferences {}) }
            prefs.remove(key)
        }
        prefs[SettingsStore.ASSISTANTS] = """[{"id":"$current"},{"id":"${id(6)}","chatModelId":"$missing"}]"""
        assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings(ConversationReferences {}) }
    }

    @Test
    fun `a damaged MCP server cannot pass grants to a duplicate UUID`() {
        val id = Uuid.random()
        val prefs = mutablePreferencesOf(
            SettingsStore.MCP_SERVERS to """[{"id":"$id","type":"future"},{"id":"$id","type":"sse"}]""",
            SettingsStore.ASSISTANTS to """[{"mcpServers":["$id"]}]""",
        )
        assertThrows(UnsafeServiceList::class.java) { prefs.validatedSettings() }
    }

    @Test
    fun `mixed search and MCP keep the selected service and only healthy grants`() {
        val first = Uuid.random()
        val selected = Uuid.random()
        val server = Uuid.random()
        val broken = Uuid.random()
        val prefs = mutablePreferencesOf(
            SettingsStore.SEARCH_SERVICES to """[null,{"type":"bing_local","id":"$first"},
                {"type":"future"},{"type":"zhipu","id":"$selected","future":true},{"type":"bing_local"}]""",
            SettingsStore.SEARCH_SELECTED to 3,
            SettingsStore.MCP_SERVERS to """[{"type":"sse","id":"invalid"},{"type":"future","id":"$broken"},
                {"type":"streamable_http","id":"$server"}]""",
            SettingsStore.ASSISTANTS to """[{"mcpServers":["$server","$broken"]}]""",
        )
        val loaded = prefs.validatedSettings()
        assertEquals(3, loaded.searchServices.size)
        assertEquals(first, loaded.searchServices.first().id)
        assertEquals(1, loaded.searchServiceSelected)
        assertEquals(selected, loaded.searchServices[loaded.searchServiceSelected].id)
        assertEquals(server, loaded.mcpServers.single().id)
        assertEquals(setOf(server), loaded.assistants.single().mcpServers)
        prefs.putSettings(loaded)
        assertEquals(loaded, prefs.validatedSettings())
    }

    @Test
    fun `bad selection all bad and malformed lists never become defaults`() {
        val mixed = """[{"type":"bing_local"},{"type":"future"}]"""
        for (index in listOf(1, 2, -1)) {
            val prefs = mutablePreferencesOf(SettingsStore.SEARCH_SERVICES to mixed, SettingsStore.SEARCH_SELECTED to index)
            assertThrows(IllegalArgumentException::class.java) { prefs.validatedSettings() }
        }
        for (key in listOf(SettingsStore.SEARCH_SERVICES, SettingsStore.MCP_SERVERS)) {
            for (value in listOf("null", "{}", "[", "[null,1]", """[{"type":"future"}]""")) {
                assertThrows(IllegalArgumentException::class.java) {
                    mutablePreferencesOf(key to value).validatedSettings()
                }
            }
        }
        val empty = mutablePreferencesOf(SettingsStore.SEARCH_SERVICES to "[]", SettingsStore.MCP_SERVERS to "[]")
        assertEquals(emptyList<SearchServiceOptions>(), empty.validatedSettings().searchServices)
        assertEquals(emptyList<McpServerConfig>(), empty.validatedSettings().mcpServers)
    }

    @Test
    fun `retired tools are skipped without changing assistant identity or retained tool order`() {
        val id = Uuid.random()
        val raw = """{"id":"$id","name":"legacy","localTools":[
            {"type":"javascript_engine"},{"type":"clipboard"},{"type":"screen_time"},
            {"type":"ask_user"},{"type":"calendar"},{"type":"time_info"}
        ]}"""
        val assistant = JsonInstant.decodeFromString<Assistant>(raw)
        val expected = listOf(LocalToolOption.Clipboard, LocalToolOption.AskUser, LocalToolOption.TimeInfo)
        assertEquals(id, assistant.id)
        assertEquals("legacy", assistant.name)
        assertEquals(expected, assistant.localTools)
        val encoded = JsonInstant.encodeToString(assistant)
        for (type in listOf("javascript_engine", "screen_time", "calendar")) {
            assertFalse(encoded.contains("\"$type\""))
        }
        assertEquals(expected, JsonInstant.decodeFromString<Assistant>(encoded).localTools)
    }

    @Test
    fun `unknown local tools do not discard assistant or authorize new tools`() {
        val id = Uuid.random()
        val raw = """[{"id":"$id","future":1,"localTools":[
            {"type":"clipboard","future":true},{"type":"future_tool"},{"type":"javascript_engine"},
            {"type":"screen_time"},null,{},42,{"type":[]},{"type":"calendar"},{"type":"tts"}
        ]}]"""
        val expected = listOf(LocalToolOption.Clipboard, LocalToolOption.Tts)
        val prefs = mutablePreferencesOf(SettingsStore.ASSISTANTS to raw, SettingsStore.SELECT_ASSISTANT to id.toString())
        val loaded = prefs.validatedSettings()
        assertEquals(id, loaded.assistantId)
        assertEquals(id, loaded.assistants.single().id)
        assertEquals(expected, loaded.assistants.single().localTools)
        prefs.putSettings(loaded)
        assertEquals(expected, prefs.validatedSettings().assistants.single().localTools)
    }

    @Test
    fun `backup migration and staging never turn unsupported tools into defaults`() {
        val migrated = SettingsJsonMigrator.migrate(
            """{"assistants":[{"localTools":[{"type":"future_tool"}]},{"localTools":[]},{},
                {"localTools":[{"type":"calendar"},{"type":"javascript_engine"},{"type":"screen_time"}]},
                {"localTools":[{"type":"calendar"},{"type":"future_tool"},{"type":"ask_user"}]}]}"""
        )
        val staged = JsonInstant.encodeToString(JsonInstant.decodeFromString<Settings>(migrated))
        val restored = JsonInstant.decodeFromString<Settings>(staged)
        assertEquals(
            listOf(emptyList(), emptyList(), listOf(LocalToolOption.TimeInfo), emptyList(), listOf(LocalToolOption.AskUser)),
            restored.assistants.map { it.localTools },
        )
    }

    @Test
    fun `invalid local tool container is not an empty or default list`() {
        for (value in listOf("null", "{}", "true")) {
            assertThrows(IllegalArgumentException::class.java) {
                val decoded = JsonInstant.decodeFromString<Assistant>("""{"localTools":$value}""")
                throw AssertionError("Accepted $value as ${decoded.localTools}")
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `every settings property has exactly one field`() {
        val properties = Settings.serializer().descriptor.elementNames.sorted()

        assertEquals(properties, SETTINGS_FIELDS.map { it.property.name }.sorted())
    }

    @Test
    fun `settings survive a round trip through preferences`() {
        // 样本里和默认值相同的字段测不出读写是否对得上
        val defaults = emptyPreferences().toSettings()
        assertEquals(
            emptyList<String>(),
            SETTINGS_FIELDS.filterNot { it.changed(defaults, SAMPLE) }.map { it.property.name },
        )

        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }

        assertEquals(SAMPLE, preferences.toSettings())
    }

    // 这里的 key 名和取值就是用户盘上的格式，改动它们等于丢掉已有的设置
    @Test
    fun `stored format stays compatible with existing data`() {
        val stored = mutablePreferencesOf().apply { putSettings(SAMPLE) }.asMap().mapKeys { it.key.name }

        assertEquals(STORED_KEYS, stored.keys)
        assertEquals(false, stored["dynamic_color"])
        assertEquals(9090, stored["web_server_port"])
        assertEquals(1.5f, stored["default_tts_playback_speed"])
        assertFalse(stored.containsKey("enable_auto_compress"))
        assertFalse(stored.containsKey("auto_compress_threshold"))
        assertEquals("title", stored["title_prompt"])
        assertEquals("00000000-0000-0000-0000-000000000001", stored["chat_model"])
        assertEquals("LOW", stored["fast_model_reasoning_level"])
        assertEquals("""[{"id":"00000000-0000-0000-0000-000000000007","name":"tag"}]""", stored["assistant_tags"])
        assertEquals("""{"resultSize":3}""", stored["search_common"])
    }

    @Test
    fun `missing keys read as first launch values`() {
        val settings = emptyPreferences().toSettings()

        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.chatModelId)
        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.fastModelId)
        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.translateModeId)
        assertEquals(DEFAULT_MODE_INJECTIONS, settings.modeInjections)
        assertEquals(DEFAULT_ASSISTANT_ID, settings.assistantId)
        assertEquals(DEFAULT_SYSTEM_TTS_ID, settings.selectedTTSProviderId)
        assertEquals(null, settings.selectedASRProviderId)
        assertEquals(null, settings.memoryModelId)
        assertEquals(true, settings.dynamicColor)
        assertEquals(8080, settings.webServerPort)
    }

    @Test
    fun `unknown reasoning level reads as auto`() {
        val preferences = mutablePreferencesOf(SettingsStore.FAST_MODEL_REASONING_LEVEL to "REMOVED_LEVEL")

        assertEquals(ReasoningLevel.AUTO, preferences.toSettings().fastModelReasoningLevel)
    }

    @Test
    fun `clearing the asr provider removes its key`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }

        preferences.putSettings(SAMPLE.copy(selectedASRProviderId = null), persisted = SAMPLE)

        assertFalse(SettingsStore.SELECTED_ASR_PROVIDER in preferences)
        assertEquals(null, preferences.toSettings().selectedASRProviderId)
    }

    @Test
    fun `only changed fields are written`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }
        // 盘上的值故意和已落盘的那份不一致：没变的字段如果也被重写，它就会变回去
        preferences[SettingsStore.TITLE_PROMPT] = "on disk"

        preferences.putSettings(SAMPLE.copy(themeId = "changed"), persisted = SAMPLE)

        assertEquals("changed", preferences[SettingsStore.THEME_ID])
        assertEquals("on disk", preferences[SettingsStore.TITLE_PROMPT])
    }
}

private fun id(n: Int) = Uuid.parse("00000000-0000-0000-0000-%012d".format(n))

// 每个字段都取了和默认值不同的值
private val SAMPLE = Settings(
    dynamicColor = false,
    themeId = "custom",
    customThemes = listOf(CustomTheme(id = "theme", name = "Theme")),
    developerMode = true,
    displaySetting = DisplaySetting(userNickname = "me"),
    networkSetting = NetworkSetting(userAgent = "agent"),
    favoriteModels = listOf(id(30)),
    chatModelId = id(1),
    firstChatModels = mapOf(id(2) to FirstChatModel(id(1), id(4))),
    fastModelId = id(2),
    fastModelReasoningLevel = ReasoningLevel.LOW,
    memoryModelId = id(6),
    memoryModelReasoningLevel = ReasoningLevel.HIGH,
    imageGenerationModelId = id(3),
    enableAutoTitle = false,
    titlePrompt = "title",
    translateModeId = id(4),
    translatePrompt = "translate",
    translateThinkingBudget = 1024,
    translateTargetLanguage = "ja",
    enableSuggestion = false,
    suggestionPrompt = "suggestion",
    ocrModelId = id(5),
    ocrPrompt = "ocr",
    assistantId = id(20),
    providers = listOf(ProviderSetting.OpenAI(id = id(31), name = "Provider")),
    assistants = listOf(Assistant(id = id(20), name = "Assistant")),
    assistantTags = listOf(Tag(id = id(7), name = "tag")),
    searchServices = listOf(
        SearchServiceOptions.BingLocalOptions(id = id(21)),
        SearchServiceOptions.BingLocalOptions(id = id(22)),
    ),
    searchCommonOptions = SearchCommonOptions(resultSize = 3),
    searchServiceSelected = 1,
    mcpServers = listOf(McpServerConfig.SseTransportServer(id = id(8), url = "https://example.com/sse")),
    webDavConfig = WebDavConfig(url = "https://dav.example.com"),
    s3Config = S3Config(bucket = "backup"),
    uploadS3Config = S3Config(bucket = "upload"),
    mediaGenerationProviders = listOf(MediaGenerationProviderSetting.OpenAI(id = id(9))),
    ttsProviders = DEFAULT_TTS_PROVIDERS + TTSProviderSetting.OpenAI(id = id(23), name = "TTS"),
    selectedTTSProviderId = id(10),
    defaultTTSPlaybackSpeed = 1.5f,
    asrProviders = listOf(ASRProviderSetting.OpenAIRealtime(id = id(11))),
    selectedASRProviderId = id(11),
    modeInjections = listOf(PromptInjection.ModeInjection(id = id(14), name = "mode")),
    lorebooks = listOf(Lorebook(id = id(12), name = "lorebook")),
    quickMessages = listOf(QuickMessage(id = id(13), title = "hi")),
    webServerEnabled = true,
    webServerPort = 9090,
    webServerJwtEnabled = true,
    webServerAccessPassword = "secret",
    webServerLocalhostOnly = true,
    backupReminderConfig = BackupReminderConfig(enabled = true),
    sponsorAlertDismissedAt = 7,
)

private val STORED_KEYS = setOf(
    "dynamic_color",
    "theme_id",
    "custom_themes",
    "display_setting",
    "network_setting",
    "developer_mode",
    "favorite_models",
    "chat_model",
    "first_chat_models",
    "fast_model",
    "fast_model_reasoning_level",
    "memory_model",
    "memory_model_reasoning_level",
    "translate_model",
    "enable_suggestion",
    "enable_auto_title",
    "image_generation_model",
    "title_prompt",
    "translation_prompt",
    "translate_thinking_budget",
    "translate_target_language",
    "suggestion_prompt",
    "ocr_model",
    "ocr_prompt",
    "providers",
    "select_assistant",
    "assistants",
    "assistant_tags",
    "search_services",
    "search_common",
    "search_selected",
    "mcp_servers",
    "webdav_config",
    "s3_config",
    "upload_s3_config",
    "media_generation_providers",
    "tts_providers",
    "selected_tts_provider",
    "default_tts_playback_speed",
    "asr_providers",
    "selected_asr_provider",
    "web_server_enabled",
    "web_server_port",
    "web_server_jwt_enabled",
    "web_server_access_password",
    "web_server_localhost_only",
    "mode_injections",
    "lorebooks",
    "quick_messages",
    "backup_reminder_config",
    "sponsor_alert_dismissed_at",
)
