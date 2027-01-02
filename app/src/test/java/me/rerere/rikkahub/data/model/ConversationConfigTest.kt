package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.service.SettingsCatalog
import me.rerere.rikkahub.data.ai.tools.local.buildAndroidShellTool
import me.rerere.rikkahub.hostshell.HostShellResult
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.data.ai.localOptions
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.retryPolicy
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.rikkahub.data.ai.context.usageSummary
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.FirstChatModel
import me.rerere.rikkahub.service.withCustomPrompt
import me.rerere.rikkahub.service.withSupplementalPrompt
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.chatParams
import me.rerere.rikkahub.data.ai.androidPrompt
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.tools.searchTools
import me.rerere.rikkahub.data.repository.conversationEntityToConversation
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.service.options
import me.rerere.rikkahub.service.revocations
import me.rerere.rikkahub.service.Revocation
import me.rerere.rikkahub.service.ToolEnvironment
import me.rerere.rikkahub.service.ConversationOptions
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.tools.boundTo
import me.rerere.rikkahub.data.ai.consolidationModel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.SearchDefault
import me.rerere.rikkahub.data.ai.PromptCompiler
import me.rerere.rikkahub.data.ai.TurnAttachments
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.service.PresetPreview
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.service.preview
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.HostAccess
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationConfigTest {
    private val modelA = Model(modelId = "model-a", displayName = "Model A", tools = setOf(BuiltInTools.Search))
    private val modelB = Model(modelId = "model-b", displayName = "Model B")
    private val mcpServer = Uuid.random()
    private val workspace = Uuid.random()
    private val injection = Uuid.random()
    private val lorebook = Uuid.random()

    private val assistant = Assistant(
        chatModelId = modelA.id,
        reasoningLevel = ReasoningLevel.HIGH,
        enableWebSearch = true,
        mcpServers = setOf(mcpServer),
        workspaceId = workspace,
        enabledSkills = setOf("skill"),
        modeInjectionIds = setOf(injection),
        lorebookIds = setOf(lorebook),
    )

    private fun settings(assistant: Assistant = this.assistant) = Settings(
        assistantId = assistant.id,
        assistants = listOf(assistant),
        chatModelId = modelB.id,
        providers = listOf(ProviderSetting.OpenAI(models = listOf(modelA, modelB))),
        mcpServers = listOf(McpServerConfig.StreamableHTTPServer(id = mcpServer)),
        modeInjections = listOf(PromptInjection.ModeInjection(id = injection)),
        lorebooks = listOf(Lorebook(id = lorebook)),
    )

    private fun conversation(assistant: Assistant = this.assistant) = Conversation(
        assistantId = assistant.id,
        messageNodes = emptyList(),
    )

    @Test
    fun `only new drafts read the first-send channel and explicit selection wins even when equal`() {
        val preset = assistant.copy(presetMessages = listOf(UIMessage.assistant("welcome")))
        val independent = ProviderSetting.Claude()
        val twin = modelA.copy(id = Uuid.random(), providerOverwrite = independent)
        val other = Assistant()
        val s = settings(preset).copy(
            assistants = listOf(preset, other),
            providers = listOf(ProviderSetting.OpenAI(models = listOf(modelA, modelB, twin))),
            firstChatModels = mapOf(preset.id to FirstChatModel(twin.id, independent.id)),
        )
        val chat = s.newConversation(Uuid.random(), preset.id, null)
        assertEquals(independent.id, s.localTarget(chat, false)?.setting?.id)
        assertNull(chat.config!!.overrides.model)
        assertEquals(modelB.id, s.newConversation(Uuid.random(), other.id, null).config?.modelId)
        assertEquals(modelB.id, s.copy(firstChatModels = emptyMap()).newConversation(Uuid.random(), preset.id, null).config?.modelId)
        assertEquals(modelA.id, conversation(preset).bindConfig(s).config?.modelId)
        assertEquals(modelA.id, s.newConversation(Uuid.random(), preset.id, null, modelA.id).config?.modelId)
        assertEquals(twin.id, s.newConversation(Uuid.random(), preset.id, null, twin.id).config?.overrides?.model)
        val switched = s.copy(firstChatModels = emptyMap())
        val reloaded = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(chat)).bindConfig(switched)
        val fork = checkNotNull(reloaded.fork(reloaded.currentMessages.single().id, emptySet()) { it })
        assertEquals(chat.config?.copy(pendingFirstSend = false), fork.bindConfig(switched).config)
        val different = s.copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(modelA, twin.copy(providerOverwrite = null)))))
        for (source in listOf(fork, different.newConversation(Uuid.random(), preset.id, null))) {
            assertNull(different.localTarget(source, true))
            assertEquals(twin.id, source.config?.modelId)
            assertFalse(source.options(different.localOptions(source), true, ToolEnvironment()).canGenerate)
        }
    }

    @Test
    fun `custom request data stays out of history apart from bounded numeric sampling preferences`() {
        val role = assistant.copy(
            systemPrompt = "private-role {{cur_date}}",
            customHeaders = listOf(CustomHeader("X-Preference", "private-header")),
            customBodies = listOf(
                CustomBody("top_p", JsonPrimitive(0.75)), CustomBody("top_p", JsonPrimitive("private-token")),
                CustomBody("model", JsonPrimitive("private-target")), CustomBody("temperature", JsonPrimitive(99)),
                CustomBody("temperature", JsonPrimitive(0.3)), CustomBody("nested", JsonObject(mapOf("key" to JsonPrimitive("private-key")))),
            ),
        )
        val chat = settings(role).newConversation(Uuid.random(), null, null)
        val captured = checkNotNull(chat.config?.role)
        assertTrue(captured.requiresConnectionParameters)
        assertEquals(listOf(SamplingParameter("top_p", JsonPrimitive(0.75)), SamplingParameter("temperature", JsonPrimitive(0.3))), captured.sampling)
        val record = JsonInstant.encodeToString(chat)
        for (marker in listOf("private-header", "private-token", "private-target", "private-key", "X-Preference")) {
            assertFalse(marker in record)
        }
        assertEquals(role.systemPrompt, JsonInstant.decodeFromString<Conversation>(record).config?.role?.systemPrompt)
        assertFalse("private-role" in JsonInstant.encodeToString(chat.toDto()))
    }

    @Test
    fun `tool defaults do not change stored role or active prompt and applying a role does not enable hidden text`() {
        val first = assistant.copy(name = "old", systemPrompt = "{{char}}", temperature = 0.5f, allowConversationSystemPrompt = true)
        val s = settings(first)
        val manual = s.newConversation(Uuid.random(), first.id, null).withCustomPrompt(SettingsCatalog(s), first.systemPrompt)
        val second = first.copy(name = "new", systemPrompt = "updated", temperature = 0.1f, streamOutput = false,
            topP = 0.7f, maxTokens = 256, localTools = listOf(LocalToolOption.Clipboard), enableTimeReminder = true)
        val edited = settings(second)
        val tools = manual.choose(SettingsCatalog(edited), Choice.ReapplyTools)
        assertEquals(second.localTools, tools.config?.localTools)
        assertEquals(first.conversationRole(), tools.config?.role)
        assertEquals(first.systemPrompt, tools.activeCustomSystemPrompt)
        val applied = tools.preview(SettingsCatalog(edited), first.id).commit(SettingsCatalog(edited), tools)
        assertEquals(second.conversationRole(), applied.config?.role)
        assertEquals(first.systemPrompt, applied.activeCustomSystemPrompt)
        assertNull(applied.withCustomPrompt(SettingsCatalog(edited), null).config?.overrides?.systemPrompt)
        val hidden = conversation().copy(customSystemPrompt = "hidden").bindConfig(settings())
        val switched = hidden.preview(SettingsCatalog(edited), second.id).commit(SettingsCatalog(edited), hidden)
        assertEquals("hidden", switched.customSystemPrompt)
        assertEquals(false, switched.config?.overrides?.systemPrompt)
        assertNull(switched.activeCustomSystemPrompt)
        assertEquals("hidden", switched.withCustomPrompt(SettingsCatalog(edited), "hidden").activeCustomSystemPrompt)
    }

    @Test
    fun `preview and compiled next input agree on manual template and previously suppressed prompts`() = runTest {
        val original = assistant.copy(systemPrompt = "original", presetMessages = listOf(UIMessage.assistant("welcome")))
        val next = Assistant(
            name = "Second", systemPrompt = "template {{char}}", temperature = 0.3f, topP = 0.6f, maxTokens = 321,
            presetMessages = listOf(UIMessage.assistant("must not be inserted")), workspaceId = Uuid.random(),
            localTools = listOf(LocalToolOption.AndroidShell), enableMemory = true, enableRecentChatsReference = true,
        )
        val owner = ProviderSetting.OpenAI(models = listOf(modelA, modelB.copy(abilities = listOf(ModelAbility.TOOL))))
        val s = settings(original).copy(
            assistants = listOf(original, next), providers = listOf(owner),
            firstChatModels = mapOf(next.id to FirstChatModel(modelA.id, owner.id)),
        )
        val folder = Project(name = "existing")
        fun draft() = s.newConversation(Uuid.random(), original.id, folder).let {
            it.copy(
                config = checkNotNull(it.config).copy(projectPrompt = "project"),
                workspaceCwd = "/workspace/here",
                contextState = it.contextState.copy(
                    policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 3),
                ),
            )
        }
        suspend fun input(chat: Conversation): String {
            val scope = LocalTurnScope(s.localResources(chat), chat)
            val compiler = PromptCompiler(scope.run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) }, null, null, TurnAttachments(
                scope.binding.target.capabilities, render = { _, _, _, _ -> error("no documents") }, ocr = { error("no images") },
                mediaRevision = AppRequestMeter.files::mediaRevision,
            ))
            val request = compiler.compile(ContextProjection(ContextHistory(chat)), scope.binding.params(), null)
            assertEquals(0.3f, request.params.temperature)
            assertEquals(0.6f, request.params.topP)
            assertEquals(321, request.params.maxTokens)
            assertEquals(modelB.id, request.params.model.id)
            assertEquals(original.reasoningLevel, request.params.reasoningLevel)
            return request.messages.first().toText()
        }
        val manual = draft().withCustomPrompt(SettingsCatalog(s), "mine {{model_name}}")
        val inherited = draft().let { it.copy(config = it.config!!.copy(acp = AcpConfig())) }
        val hidden = conversation(original).copy(customSystemPrompt = "archived").bindConfig(s)
        for ((chat, outcome) in listOf(
            manual to PresetPreview.Prompt.KEEP_OVERRIDE,
            inherited to PresetPreview.Prompt.USE_TEMPLATE,
            hidden to PresetPreview.Prompt.KEEP_INACTIVE,
        )) {
            val plan = chat.preview(SettingsCatalog(s), next.id)
            assertEquals(outcome, plan.prompt)
            assertTrue(runCatching { plan.commit(SettingsCatalog(s), chat.withCustomPrompt(SettingsCatalog(s), "changed")) }.isFailure)
            val switched = plan.commit(SettingsCatalog(s), chat)
            assertEquals(chat.messageNodes, switched.messageNodes)
            assertEquals(chat.folderId, switched.folderId)
            assertEquals(chat.contextState, switched.contextState)
            assertEquals(chat.workspaceCwd, switched.workspaceCwd)
            assertEquals(workspace, switched.config?.workspaceId)
            assertNull(switched.config?.acp)
            assertFalse(switched.workspaceHostAccess)
            assertFalse(LocalToolOption.AndroidShell in plan.tools)
            val options = switched.options(s.localOptions(switched), true, ToolEnvironment())
            assertFalse(options.exposed.memory || options.exposed.history)
            assertNull(switched.dataScopeId)
            if (chat === hidden) {
                assertEquals("archived", switched.customSystemPrompt)
                assertEquals("template Second", LocalTurnScope(s.localResources(switched), switched).run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) })
                val enabled = switched.withCustomPrompt(SettingsCatalog(s), "archived")
                assertEquals("archived", LocalTurnScope(s.localResources(enabled), enabled).run { systemPrompt(androidPrompt(binding.role, binding.target.model, "Kai")) })
            } else {
                val expected = if (chat === manual) "mine Model B" else "template Second"
                assertEquals("$expected\n\nproject", input(switched))
                assertEquals("template Second\n\nproject", input(switched.withCustomPrompt(SettingsCatalog(s), null)))
                assertEquals(expected, input(switched.withSupplementalPrompt(SettingsCatalog(s), null)))
            }
        }
    }

    @Test
    fun `migration preview reports the same separate data grants as the next local turn`() {
        val legacy = assistant.copy(customHeaders = listOf(CustomHeader("X-Legacy", "private")))
        val other = Assistant(enableMemory = true, enableRecentChatsReference = true)
        val entry = modelB.copy(abilities = listOf(ModelAbility.TOOL))
        val before = settings(legacy).copy(providers = listOf(ProviderSetting.Claude(models = listOf(entry))))
        val pending = before.newConversation(Uuid.random(), legacy.id, null)
        assertNull(before.localTarget(pending))
        for (memory in listOf(false, true)) for (history in listOf(false, true)) {
            val fixed = legacy.copy(customHeaders = emptyList(), enableMemory = memory, enableRecentChatsReference = history)
            val s = before.copy(assistants = listOf(fixed, other))
            fun apply(chat: Conversation, preset: Assistant, expectMemory: Boolean, expectHistory: Boolean) {
                val plan = chat.preview(SettingsCatalog(s), preset.id)
                assertEquals(expectMemory, plan.impact.memoryAuthorized)
                assertEquals(expectHistory, plan.impact.historyAuthorized)
                val updated = plan.commit(SettingsCatalog(s), chat)
                val scope = LocalTurnScope(s.localResources(updated), updated)
                val exposed = updated.options(s.localOptions(updated), true, ToolEnvironment()).exposed
                assertEquals(expectMemory, scope.memoryId != null)
                assertEquals(expectHistory, scope.historyScope != null)
                assertEquals(expectMemory, exposed.memory)
                assertEquals(expectHistory, exposed.history)
            }
            apply(pending, fixed, memory, history)
            apply(pending.copy(dataScopeId = null), fixed, false, false)
            apply(pending, other, false, false)
        }
    }

    @Test
    fun `only changing the selected model search default invalidates confirmation and changes real declarations`() {
        val model = modelB.copy(abilities = listOf(ModelAbility.TOOL))
        val owner = ProviderSetting.Claude(models = listOf(model))
        val target = Assistant(enableWebSearch = true)
        val base = settings().copy(assistants = listOf(assistant, target), providers = listOf(owner))
        fun settingsFor(default: SearchDefault) = base.copy(providers = listOf(owner.copy(
            models = listOf(model.copy(searchDefault = default)),
        )))
        val native = settingsFor(SearchDefault.BUILT_IN)
        val external = settingsFor(SearchDefault.EXTERNAL)
        val chat = native.newConversation(Uuid.random(), assistant.id, null)
        assertNull(chat.config?.overrides?.web)
        assertNull(chat.config?.overrides?.builtIn)
        val stale = chat.preview(SettingsCatalog(native), target.id)
        assertEquals(SearchMode.BUILT_IN, stale.search)
        assertTrue(runCatching { stale.commit(SettingsCatalog(external), chat) }.isFailure)
        val missing = external.copy(searchServices = emptyList())
        assertTrue(runCatching { chat.preview(SettingsCatalog(external), target.id).commit(SettingsCatalog(missing), chat) }.isFailure)
        for ((s, expected) in listOf(native to SearchMode.BUILT_IN, external to SearchMode.EXTERNAL,
            settingsFor(SearchDefault.OFF) to SearchMode.OFF, missing to SearchMode.EXTERNAL)) {
            val plan = chat.preview(SettingsCatalog(s), target.id)
            assertEquals(expected, plan.search)
            assertEquals(s === missing, plan.searchUnavailable != null)
            val applied = plan.commit(SettingsCatalog(s), chat)
            assertSearchRequest(s, applied, if (s === missing) SearchMode.OFF else expected, plan.searchUnavailable)
        }
    }

    private fun assertSearchRequest(s: Settings, chat: Conversation, expected: SearchMode, unavailable: String? = null) {
        val resources = s.localResources(chat)
        val options = chat.options(s.localOptions(chat), true, ToolEnvironment())
        assertEquals(unavailable, options.exposed.searchUnavailable)
        val tools = options.searchTools(resources).toList()
        val turn = ChatTurnContext(s.retryPolicy(), chat, null, LocalTurnScope(resources, chat), { true }, tools, options, meter = AppRequestMeter)
        val params = turn.chatParams(turn.tools)
        assertEquals(expected == SearchMode.BUILT_IN, BuiltInTools.Search in params.builtInTools)
        assertEquals(expected == SearchMode.EXTERNAL, params.tools.any { it.name == "search_web" })
    }

    @Test
    fun `accepting a replacement channel for the same entry refreshes the fallback but keeps explicit search`() {
        val select = ConversationAction.Configure(modelId = modelB.id)
        for ((default, expected) in listOf(
            SearchDefault.OFF to SearchMode.OFF, SearchDefault.BUILT_IN to SearchMode.BUILT_IN,
            SearchDefault.EXTERNAL to SearchMode.EXTERNAL,
        )) {
            val preset = assistant.copy(enableWebSearch = default == SearchDefault.OFF)
            val entry = modelB.copy(searchDefault = default, abilities = listOf(ModelAbility.TOOL))
            val owner = ProviderSetting.Claude(models = listOf(entry))
            val s = settings(preset).copy(providers = listOf(owner), firstChatModels = mapOf(
                preset.id to FirstChatModel(entry.id, Uuid.random()), // deleted independent connection
            ))
            val draft = s.newConversation(Uuid.random(), preset.id, null)
            assertNull(s.localTarget(draft))
            assertEquals(preset.enableWebSearch, draft.config!!.web)
            val repaired = draft.choose(SettingsCatalog(s), select)
            assertEquals(owner.id, s.localTarget(repaired)?.setting?.id)
            assertSearchRequest(s, repaired, expected)

            val manual = draft.choose(SettingsCatalog(s), ConversationAction.Search(false, true)).choose(SettingsCatalog(s), select)
            assertSearchRequest(s, manual, SearchMode.BUILT_IN)
            assertSearchRequest(s, manual.choose(SettingsCatalog(s), Choice.Restore(Choice.Field.SEARCH)), expected)
            assertSearchRequest(s, draft.choose(SettingsCatalog(s), select.copy(web = false, builtIn = false)), SearchMode.OFF)
        }
    }

    @Test
    fun `reselecting a valid route does not silently refresh its baseline or clear manual search`() {
        val entry = modelB.copy(searchDefault = SearchDefault.OFF, abilities = listOf(ModelAbility.TOOL))
        val owner = ProviderSetting.Claude(models = listOf(entry))
        val s = settings().copy(providers = listOf(owner), firstChatModels = mapOf(assistant.id to FirstChatModel(entry.id, owner.id)))
        val draft = s.newConversation(Uuid.random(), assistant.id, null)
        val changed = s.copy(providers = listOf(owner.copy(models = listOf(entry.copy(searchDefault = SearchDefault.EXTERNAL)))))
        val select = ConversationAction.Configure(modelId = entry.id)
        assertSearchRequest(changed, draft.choose(SettingsCatalog(changed), select), SearchMode.OFF)
        val manual = draft.choose(SettingsCatalog(s), ConversationAction.Search(false, true)).choose(SettingsCatalog(changed), select)
        assertSearchRequest(changed, manual, SearchMode.BUILT_IN)
        assertSearchRequest(changed, manual.choose(SettingsCatalog(changed), Choice.Restore(Choice.Field.SEARCH)), SearchMode.OFF)
    }

    @Test
    fun `old saved damage placeholder never gets a role or permissions on rebind or fork`() {
        val raw = "{unreadable"
        val placeholder = ConversationConfig(defaults = PresetDefaults(emptyList()))
        val row = ConversationEntity(Uuid.random().toString(), assistant.id.toString(), "old", "[]", 0, 0, "[]", false,
            config = JsonInstant.encodeToString(placeholder), originalConfig = raw)
        val message = UIMessage.user("still readable")
        val loaded = conversationEntityToConversation(row, listOf(message.toMessageNode())).bindConfig(settings())
        assertEquals(raw, loaded.originalConfigForStorage())
        val fork = checkNotNull(loaded.fork(message.id, emptySet()) { it })
        for (chat in listOf(loaded, fork, JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(loaded)))) {
            val bound = chat.bindConfig(settings())
            assertEquals(BindingProblem.DAMAGED_CONFIG, bound.config?.bindingProblem)
            assertNull(bound.config?.role)
            assertNull(bound.config?.modelId)
            assertFalse(bound.options(settings().localOptions(bound), true, ToolEnvironment()).canGenerate)
            assertNull(settings().localResources(bound).child)
            assertEquals("still readable", bound.currentMessages.single().toText())
        }
    }

    @Test
    fun `capturing role fields does not attribute old output or last usage to the selected model`() {
        val source = ProviderSetting.OpenAI(name = "old route").executionSource(modelA)
        val reply = UIMessage.assistant("kept").copy(
            executionSegments = listOf(ExecutionSegment(0, 1, source)), stepCount = 2,
            usage = TokenUsage(500, 18), lastUsage = TokenUsage(170, 7),
        )
        val partial = ConversationConfig(chatModelId = modelB.id, defaults = PresetDefaults(emptyList()))
        val row = ConversationEntity(Uuid.random().toString(), assistant.id.toString(), "old", "[]", 0, 0, "[]", false,
            config = JsonInstant.encodeToString(partial))
        val bound = conversationEntityToConversation(row, listOf(reply.toMessageNode())).bindConfig(settings())
        assertEquals(modelB.id, bound.config?.modelId)
        assertEquals(source, bound.currentMessages.single().lastRequestSource)
        val usage = bound.usageSummary(null)
        assertEquals(170, usage.lastRequest?.promptTokens)
        assertEquals(500, usage.turn?.promptTokens)
        assertTrue(usage.lastSource!!.contains("old route"))
    }

    @Test
    fun `a damaged binding never redirects history or discards the original`() {
        val raw = "{broken"
        val row = ConversationEntity(Uuid.random().toString(), assistant.id.toString(), "old", "[]", 0, 0, "[]", false,
            config = raw, dataScopeId = assistant.id.toString())
        val messages = listOf(me.rerere.ai.ui.UIMessage.user("old branch").toMessageNode())
        val loaded = conversationEntityToConversation(row, messages).bindConfig(settings())
        assertEquals(raw, loaded.originalConfigForStorage())
        assertEquals(messages, loaded.messageNodes)
        assertNull(loaded.dataScopeId)
        assertNull(settings().localTarget(loaded, true))
        assertEquals(emptyList<LocalToolOption>(), loaded.config?.localTools)
        val repair = loaded.choose(SettingsCatalog(settings()), ConversationAction.Configure(modelB.id))
        val reopened = conversationEntityToConversation(row.copy(config = JsonInstant.encodeToString(repair.config),
            originalConfig = repair.originalConfigForStorage()), messages).bindConfig(settings())
        assertEquals(modelB.id, reopened.config?.modelId)
        assertEquals(BindingProblem.DAMAGED_CONFIG, reopened.config?.bindingProblem)
        assertNull(settings().localTarget(reopened))
        assertEquals(raw, reopened.originalConfigForStorage())
        assertNull(reopened.dataScopeId)
        assertEquals(repair.rebind(SettingsCatalog(settings()), assistant.projectPreset(settings())).config, reopened.rebind(SettingsCatalog(settings()), assistant.projectPreset(settings())).config)
        assertEquals(modelB.id, reopened.rebind(SettingsCatalog(settings()), assistant.projectPreset(settings())).config?.modelId)
    }

    @Test
    fun `request uses frozen role and selections without the template`() {
        val s = settings().copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(
            modelA.copy(abilities = listOf(ModelAbility.TOOL)), modelB,
        ))))
        val chat = conversation().bindConfig(s).choose(SettingsCatalog(s), ConversationAction.Configure(reasoning = ReasoningLevel.LOW))
            .choose(SettingsCatalog(s), ConversationAction.Search(true, false))
        val role = assistant.copy(systemPrompt = "current", localTools = listOf(LocalToolOption.Clipboard))
        val latest = s.copy(assistants = listOf(role))
        val scope = LocalTurnScope(latest.localResources(chat), chat)
        val tools = chat.options(latest.localOptions(chat), false, ToolEnvironment()).searchTools(latest.localResources(chat)).toList()
        val turn = ChatTurnContext(latest.retryPolicy(), chat, compiler = null, scope = scope, bindingIsCurrent = { true }, tools = tools, meter = AppRequestMeter)
        val params = turn.chatParams(turn.tools)
        assertEquals(assistant.systemPrompt, turn.role.systemPrompt)
        assertEquals(assistant.localTools, scope.choices.localTools)
        assertTrue(params.tools.any { it.name == "search_web" })
        assertFalse(BuiltInTools.Search in params.builtInTools)
        assertEquals(ReasoningLevel.LOW, params.reasoningLevel)
        val changed = chat.choose(SettingsCatalog(s), ConversationAction.Configure(reasoning = ReasoningLevel.HIGH))
        assertTrue(scope.searchCurrent(latest.localResources(chat = chat), changed))
        assertFalse(scope.searchCurrent(latest.localResources(chat = chat), changed.choose(SettingsCatalog(s), ConversationAction.Search(false, null))))
        assertTrue(scope.isCurrent(latest.copy(assistants = emptyList()).localResources(chat), chat))
        assertEquals(ReasoningLevel.LOW, turn.chatParams(tools).reasoningLevel)
        val options = changed.options(s.localOptions(changed), false, me.rerere.rikkahub.service.ToolEnvironment())
        assertFalse(options.canSwitch)
        assertTrue(options.unavailable.isNotEmpty())
        assertTrue(Choice.Restore(Choice.Field.REASONING) in options.restore)
        val removed = s.copy(searchServices = emptyList())
        val unavailable = chat.options(removed.localOptions(chat), false, ToolEnvironment())
        assertTrue(unavailable.searchTools(removed.localResources(chat)).isEmpty())
        assertTrue(unavailable.exposed.searchUnavailable != null)
    }

    @Test
    fun `legacy uninitialized display may use its own assistant`() {
        val conversation = conversation()

        assertSame(assistant, settings().getAssistantOf(conversation))
        assertEquals(modelA, settings().getChatModelOf(conversation))
    }

    @Test
    fun `binding snapshots the assistant configuration`() {
        val bound = conversation().bindConfig(settings())

        assertEquals(
            ConversationConfig(
                chatModelId = modelA.id,
                reasoningLevel = ReasoningLevel.HIGH,
                builtInSearch = true,
                mcpServers = setOf(mcpServer),
                workspaceId = workspace,
                enabledSkills = setOf("skill"),
                defaults = PresetDefaults(assistant.localTools, web = true),
                role = assistant.conversationRole(),
                defaultSearchService = settings().searchServices.first().id,
            ),
            bound.config,
        )
        assertEquals(setOf(injection), bound.modeInjectionIds)
        assertEquals(setOf(lorebook), bound.lorebookIds)
        assertSame(bound, bound.bindConfig(settings(assistant.copy(reasoningLevel = ReasoningLevel.OFF))))
    }

    @Test
    fun `binding resolves the global default model`() {
        val assistant = assistant.copy(chatModelId = null)

        val bound = conversation(assistant).bindConfig(settings(assistant))

        assertEquals(modelB.id, bound.config?.chatModelId)
        assertEquals(false, bound.config?.builtInSearch)
    }

    @Test
    fun `bound conversation ignores later assistant changes`() {
        val bound = conversation().bindConfig(settings())
        val changed = assistant.copy(
            chatModelId = modelB.id,
            reasoningLevel = ReasoningLevel.OFF,
            enableWebSearch = false,
            mcpServers = emptySet(),
            workspaceId = null,
            enabledSkills = emptySet(),
            modeInjectionIds = emptySet(),
            lorebookIds = emptySet(),
            systemPrompt = "changed",
        )

        val resolved = settings(changed).getAssistantOf(bound)

        assertEquals(assistant.copy(systemPrompt = "changed", enableWebSearch = false), resolved)
        assertEquals(modelA, settings(changed).getChatModelOf(bound))
    }

    @Test
    fun `legacy choices survive reopen and switching uses the captured preset not a later edit`() {
        val config = JsonInstant.decodeFromString<ConversationConfig>(
            """{"chatModelId":"${modelA.id}","enableWebSearch":true,"overrides":{"builtIn":false}}""",
        )
        val s = settings(assistant.copy(enableWebSearch = false))
        val loaded = conversation().copy(config = config).bindConfig(s)
        assertEquals(SearchMode.EXTERNAL, loaded.config?.searchMode)
        val changed = loaded.choose(SettingsCatalog(s), ConversationAction.Configure(modelB.id))
        assertEquals(SearchMode.EXTERNAL, changed.config?.searchMode)
        val combined = changed.choose(SettingsCatalog(s), ConversationAction.Configure(modelA.id, web = true))
        assertEquals(SearchMode.EXTERNAL, combined.config?.searchMode)
        assertEquals(SearchMode.BUILT_IN, combined.choose(SettingsCatalog(s), Choice.Restore(Choice.Field.SEARCH)).config?.searchMode)
        assertEquals(modelA, s.getChatModelOf(combined))
    }

    @Test
    fun `removed model stays selected without silently sending to another provider`() {
        val bound = conversation().bindConfig(settings())
        val changed = settings(assistant.copy(chatModelId = null)).copy(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(modelB))),
        )
        assertNull(changed.getChatModelOf(bound))
        assertSame(bound, bound.bindConfig(changed))
    }

    @Test
    fun `bound conversation drops references to removed items`() {
        val bound = conversation().bindConfig(settings())
        val emptied = settings().copy(mcpServers = emptyList(), modeInjections = emptyList(), lorebooks = emptyList())

        val resolved = emptied.getAssistantOf(bound)

        assertEquals(emptySet<Uuid>(), resolved.mcpServers)
        assertEquals(emptySet<Uuid>(), resolved.modeInjectionIds)
        assertEquals(emptySet<Uuid>(), resolved.lorebookIds)
    }

    @Test
    fun `local changes are independent even when equal to defaults and preview cannot overwrite edits`() {
        val a = assistant.copy(localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.Subagents(modelA.id)))
        val b = Assistant(localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.Clipboard, LocalToolOption.Subagents(modelB.id)))
        val settings = settings(a).copy(assistants = listOf(a, b))
        val chat = settings.newConversation(Uuid.random(), null, null)
            .choose(SettingsCatalog(settings), Choice.Local(LocalToolOption.TimeInfo, false))
            .choose(SettingsCatalog(settings), Choice.Local(LocalToolOption.AskUser, false))
            .choose(SettingsCatalog(settings), Choice.Target(null))
            .choose(SettingsCatalog(settings), Choice.Skill("skill", true))
            .choose(SettingsCatalog(settings), ConversationAction.Configure(modelB.id, ReasoningLevel.LOW))
            .choose(SettingsCatalog(settings), Choice.Shield(HostAccess.SHELL, workspace))
        val plan = chat.preview(SettingsCatalog(settings), b.id)
        assertTrue(runCatching { plan.commit(SettingsCatalog(settings), chat.copy(title = "other")) }.isFailure)
        val changedSource = settings.copy(assistants = listOf(a.copy(name = "edited"), b))
        val changedTarget = settings.copy(assistants = listOf(a, b.copy(systemPrompt = "edited")))
        assertTrue(runCatching { plan.commit(SettingsCatalog(changedSource), chat) }.isFailure)
        assertTrue(runCatching { plan.commit(SettingsCatalog(changedTarget), chat) }.isFailure)
        val switched = plan.commit(SettingsCatalog(settings), chat)
        assertNull(switched.dataScopeId)
        assertFalse(switched.workspaceHostAccess)
        val selectedConfig = requireNotNull(switched.config)
        assertEquals(modelB.id, selectedConfig.modelId)
        assertEquals(ReasoningLevel.LOW, selectedConfig.reasoning)
        assertEquals(setOf("skill"), selectedConfig.skills)
        assertEquals(listOf(LocalToolOption.Clipboard, LocalToolOption.Subagents()), plan.tools)
        assertEquals(plan.tools, selectedConfig.localTools)
        val restarted = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(switched))
        assertEquals(switched.config, restarted.config)
        assertNull(restarted.dataScopeId)
        val restored = restarted.choose(SettingsCatalog(settings), Choice.Local(LocalToolOption.TimeInfo, null))
        assertTrue(LocalToolOption.TimeInfo in restored.config!!.localTools)
        val latest = settings(b.copy(localTools = listOf(LocalToolOption.Tts)))
        assertEquals(plan.tools, restarted.bindConfig(latest).config!!.localTools)
        val reapplied = restarted.choose(SettingsCatalog(latest), Choice.ReapplyTools)
        assertEquals(listOf(LocalToolOption.Tts), reapplied.config!!.localTools)
        assertEquals(modelB.id, reapplied.config!!.modelId)
    }

    @Test
    fun `workspace and fork revoke both shell and storage`() {
        val bound = conversation().copy(workspaceCwd = "/workspace/project").bindConfig(settings())
            .choose(SettingsCatalog(settings()), Choice.Shield(HostAccess.SHELL, workspace))
        val sameWorkspace = bound.choose(SettingsCatalog(settings()), ConversationAction.Configure(reasoning = ReasoningLevel.LOW))
        val otherWorkspace = bound.choose(SettingsCatalog(settings()), Choice.Workspace(null))
        assertEquals("/workspace/project", sameWorkspace.workspaceCwd)
        assertTrue(sameWorkspace.workspaceHostAccess)
        assertNull(otherWorkspace.workspaceCwd)
        assertFalse(otherWorkspace.workspaceHostAccess)
        val msg = me.rerere.ai.ui.UIMessage.user("hello")
        val fork = bound.copy(messageNodes = listOf(msg.toMessageNode())).fork(msg.id, emptySet()) { it }!!
        assertFalse(fork.workspaceHostAccess)
        assertFalse(fork.config!!.androidShell)
    }

    @Test
    fun `conversation bound before per-conversation config keeps its own injections`() {
        val conversationInjection = Uuid.random()
        val conversation = conversation().copy(modeInjectionIds = setOf(conversationInjection))

        val bound = conversation.bindConfig(settings())

        // 会话自己绑定过的保留，没绑定过的继承助手
        assertEquals(setOf(conversationInjection), bound.modeInjectionIds)
        assertEquals(setOf(lorebook), bound.lorebookIds)
    }

    @Test
    fun `two chats and an unsent draft survive edits first send and preset removal independently`() {
        val initial = settings()
        val first = initial.newConversation(Uuid.random(), null, null).bindConfig(initial)
        val second = initial.newConversation(Uuid.random(), null, null).bindConfig(initial)
        val draft = initial.newConversation(Uuid.random(), null, null)
        val edited = draft.choose(SettingsCatalog(initial), Choice.Local(LocalToolOption.TimeInfo, false))
        val sent = edited.bindConfig(initial)
        assertEquals(emptyList<LocalToolOption>(), initial.getAssistantOf(sent).localTools)
        assertEquals(assistant.localTools, initial.getAssistantOf(first).localTools)
        assertEquals(assistant.localTools, initial.getAssistantOf(second).localTools)
        val deleted = settings(Assistant(systemPrompt = "unrelated"))
        assertEquals(assistant.id, deleted.getAssistantOf(sent).id)
        val persisted = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(sent))
        assertEquals(assistant.conversationRole(), LocalTurnScope(deleted.localResources(persisted), persisted).binding.role)
        val recovered = persisted.preview(SettingsCatalog(deleted), deleted.assistants.single().id).commit(SettingsCatalog(deleted), persisted)
        assertNull(recovered.dataScopeId)
        assertEquals(emptyList<LocalToolOption>(), recovered.config?.localTools)
        assertEquals("", deleted.getAssistantOf(first).systemPrompt)
        assertEquals(sent.config, sent.bindConfig(deleted).config)
    }

    @Test
    fun `old role deletion plus real column roundtrip never grants another role a branch or data scope`() {
        val remaining = Assistant(name = "other", enableMemory = true, enableRecentChatsReference = true)
        val after = settings(remaining)
        val node = MessageNode(messages = listOf(me.rerere.ai.ui.UIMessage.user("a"), me.rerere.ai.ui.UIMessage.user("b")), selectIndex = 1)
        val row = ConversationEntity(Uuid.random().toString(), assistant.id.toString(), "title", "[]", 0, 0, "[]", false,
            customSystemPrompt = " original prompt ", dataScopeId = assistant.id.toString(), config = "{}", originalConfig = "{}")
        val loaded = conversationEntityToConversation(row, listOf(node)).bindConfig(after)
        assertNull(loaded.config!!.modelId)
        assertFalse(loaded.options(after.localOptions(loaded), true, ToolEnvironment()).canGenerate)
        val switched = loaded.preview(SettingsCatalog(after), remaining.id).commit(SettingsCatalog(after), loaded)
        val restarted = conversationEntityToConversation(row.copy(assistantId = switched.assistantId.toString(),
            dataScopeId = switched.dataScopeId?.toString(), config = JsonInstant.encodeToString(switched.config)), listOf(node)).bindConfig(after)
        assertEquals("{}", restarted.originalConfigForStorage())
        assertNull(restarted.dataScopeId)
        assertNull(after.localResources(restarted).access.historyScope)
        assertNull(after.localResources(restarted).access.memoryId)
        assertEquals(" original prompt ", restarted.customSystemPrompt)
        assertSame(node, restarted.messageNodes.single())
        assertEquals(1, restarted.messageNodes.single().selectIndex)
    }

    @Test
    fun `revoking one function between planning and dispatch does not disable its siblings`() = runTest {
        val preset = assistant.copy(localTools = listOf(LocalToolOption.Clipboard, LocalToolOption.TimeInfo,
            LocalToolOption.SessionDiagnostics))
        val server = McpServerConfig.StreamableHTTPServer(id = mcpServer, commonOptions = McpCommonOptions(
            name = "demo", tools = listOf(McpTool(name = "a"), McpTool(name = "b")),
        ))
        val s = settings(preset).copy(mcpServers = listOf(server))
        val chat = conversation(preset).bindConfig(s).choose(SettingsCatalog(s), Choice.Shield(HostAccess.SHELL, workspace))
        val scope = LocalTurnScope(s.localResources(chat), chat)
        var active = chat
        val dispatched = mutableListOf<String>()
        fun tool(name: String, option: LocalToolOption) = Tool(name = name, description = "", execute = {
            dispatched += name
            emptyList()
        }).boundTo(scope.toolBinding(name)) { scope.localCurrent(s.localResources(active), active, option) }
        val clipboard = tool("clipboard", LocalToolOption.Clipboard)
        val clock = tool("clock", LocalToolOption.TimeInfo)
        val input = JsonObject(emptyMap())
        assertEquals(Requirement.Allow, clipboard.approvalPolicy?.invoke(input))
        active = chat.choose(SettingsCatalog(s), Choice.Local(LocalToolOption.Clipboard, false))
        assertTrue(chat.revocations(active).isEmpty())
        assertTrue(runCatching { clipboard.execute(input) }.isFailure)
        assertTrue(clipboard.approvalPolicy?.invoke(input) is Requirement.Reject)
        assertTrue(clock.execute(input).isEmpty())
        assertEquals(listOf("clock"), dispatched)
        assertEquals(clock.executionScope, LocalTurnScope(s.localResources(active), active).toolBinding("clock"))
        val changed = s.copy(mcpServers = listOf(server.copy(commonOptions = server.commonOptions.copy(
            tools = listOf(McpTool(name = "a", enable = false), McpTool(name = "b")),
        ))))
        assertFalse(scope.serverCurrent(changed.localResources(active), active, mcpServer, "a"))
        assertTrue(scope.serverCurrent(changed.localResources(active), active, mcpServer, "b"))
        assertEquals(setOf(Revocation.DIAGNOSTICS), chat.revocations(active.choose(SettingsCatalog(s), Choice.Local(LocalToolOption.SessionDiagnostics, false))))
        assertEquals(setOf(Revocation.SHELL), chat.revocations(active.choose(SettingsCatalog(s), Choice.Shield(HostAccess.PROBE, workspace))))
        assertEquals(setOf(Revocation.WORKSPACE), chat.revocations(active.choose(SettingsCatalog(s), Choice.Workspace(null))))
    }

    @Test fun `only the shell choice exposes command execution and revocation prevents dispatch`() = runTest {
        val model = modelA.copy(abilities = listOf(ModelAbility.TOOL))
        val s = settings().copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(model))))
        val chat = conversation().bindConfig(s).choose(SettingsCatalog(s), Choice.Target(null))
        var ready = true
        fun access(mode: HostAccess): me.rerere.rikkahub.service.Exposure {
            val chosen = chat.choose(SettingsCatalog(s), Choice.Shield(mode, workspace))
            val env = ToolEnvironment(workspaceReady = true, localWorkspace = true, hostSupported = true, hostReady = ready)
            return chosen.options(s.localOptions(chosen), false, env).exposed
        }
        val shell = LocalToolOption.AndroidShell
        assertFalse(access(HostAccess.OFF).host)
        assertFalse(shell in access(HostAccess.OFF).local)
        assertTrue(access(HostAccess.PROBE).host)
        assertFalse(shell in access(HostAccess.PROBE).local)
        assertTrue(shell in access(HostAccess.SHELL).local)
        val identities = mutableListOf<Boolean>()
        val tool = buildAndroidShellTool(ShellApprovalStore(), chat.id, { me.rerere.ai.ui.UIMessagePart.Text(it.stdout) },
            allowed = { shell in access(HostAccess.SHELL).local }) { _, root, _ ->
            identities.add(root)
            HostShellResult(0, byteArrayOf(), byteArrayOf())
        }
        val query = kotlinx.serialization.json.Json.parseToJsonElement("""{"command":"getprop"}""")
        val root = kotlinx.serialization.json.Json.parseToJsonElement("""{"command":"getprop","root":true}""")
        assertEquals(Requirement.Allow, tool.approvalPolicy!!(query))
        assertEquals(Requirement.Confirm, tool.approvalPolicy!!(root))
        tool.execute(query)
        ready = false
        assertFalse(access(HostAccess.PROBE).host)
        assertFalse(shell in access(HostAccess.SHELL).local)
        assertTrue(runCatching { tool.execute(query) }.isFailure)
        assertEquals(listOf(false), identities)
    }

    @Test
    fun `query separates selected values from exposure and environment without granting root`() {
        val model = modelA.copy(abilities = listOf(ModelAbility.TOOL))
        val google = ProviderSetting.Google(models = listOf(model), builtInToolCompatMode =
            me.rerere.ai.provider.GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS)
        val s = settings().copy(providers = listOf(google), searchServices = listOf(me.rerere.search.SearchServiceOptions.BingLocalOptions()),
            mcpServers = listOf(McpServerConfig.StreamableHTTPServer(id = mcpServer,
                commonOptions = McpCommonOptions(name = "valid", tools = listOf(McpTool(name = "test"))))))
        val chat = conversation().bindConfig(s).choose(SettingsCatalog(s), Choice.Local(LocalToolOption.PhoneUse, true))
            .choose(SettingsCatalog(s), Choice.Target(null)).choose(SettingsCatalog(s), Choice.Shield(HostAccess.SHELL, workspace))
        val env = ToolEnvironment(workspaceReady = true, localWorkspace = true, hostSupported = true,
            hostReady = true, rootAvailable = false, connectedServers = setOf(mcpServer))
        val available = chat.options(s.localOptions(chat), false, env)
        assertEquals(ConversationOptions.Source.OVERRIDE, available.source(Choice.Restore(Choice.Field.TARGET)))
        assertEquals(ConversationOptions.Source.BASELINE, available.source(Choice.Restore(Choice.Field.MODEL)))
        assertTrue(available.selected.builtIn)
        assertEquals(SearchMode.OFF, available.exposed.search)
        assertTrue(available.exposed.searchUnavailable != null)
        assertEquals(setOf("test"), available.exposed.servers[mcpServer])
        assertTrue(LocalToolOption.PhoneUse in available.selected.localTools)
        assertFalse(LocalToolOption.PhoneUse in available.exposed.local)
        assertTrue(LocalToolOption.AndroidShell in available.exposed.local)
        assertTrue(available.exposed.skills.isEmpty())
        assertFalse(available.environment.rootAvailable)
        assertFalse(available.canEnableAcp)
        assertFalse(available.canSwitch)
        val disabled = chat.options(s.copy(providers = listOf(google.copy(enabled = false))).localOptions(chat), true, env)
        assertFalse(disabled.canGenerate)
        assertTrue(disabled.exposed.local.isEmpty())
        assertTrue(disabled.exposed.servers.isEmpty())
        assertEquals(SearchMode.OFF, disabled.exposed.search)
        assertEquals(available.selected, disabled.selected)
    }

    @Test fun `memory fallback respects the pinned channel without changing dedicated and fast priorities`() {
        val independent = ProviderSetting.Claude()
        val entry = modelA.copy(abilities = listOf(ModelAbility.TOOL), providerOverwrite = independent)
        val memory = modelB.copy(abilities = entry.abilities)
        val owner = ProviderSetting.OpenAI(models = listOf(entry, memory))
        val initial = settings().copy(providers = listOf(owner), firstChatModels = mapOf(
            assistant.id to FirstChatModel(entry.id, independent.id)))
        val chat = initial.newConversation(Uuid.random(), null, null)
        assertEquals(independent.id, initial.consolidationModel(chat)?.first?.setting?.id)
        val removed = initial.copy(providers = listOf(owner.copy(models = listOf(entry.copy(providerOverwrite = null), memory))))
        assertNull(removed.localTarget(chat))
        assertNull(removed.consolidationModel(chat))
        val fast = removed.copy(fastModelId = memory.id, fastModelReasoningLevel = ReasoningLevel.LOW)
        assertEquals(ReasoningLevel.LOW, fast.consolidationModel(chat)?.second)
        assertEquals(ReasoningLevel.HIGH, fast.copy(memoryModelId = memory.id,
            memoryModelReasoningLevel = ReasoningLevel.HIGH).consolidationModel(chat)?.second)
    }

    @Test
    fun `memory fallback uses bound model and reasoning not edited preset`() {
        val s = settings().copy(providers = listOf(ProviderSetting.OpenAI(models = listOf(
            modelA, modelB.copy(abilities = listOf(ModelAbility.TOOL)),
        ))))
        val chat = conversation().bindConfig(s).choose(SettingsCatalog(s), ConversationAction.Configure(modelB.id, ReasoningLevel.LOW))
        val selected = s.consolidationModel(chat)
        assertEquals(modelB.id, selected?.first?.model?.id)
        assertEquals(ReasoningLevel.LOW, selected?.second)
        assertTrue(selected!!.first.model.tools.isEmpty())
    }
}
