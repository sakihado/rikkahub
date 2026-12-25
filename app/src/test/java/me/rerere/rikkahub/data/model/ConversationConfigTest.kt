package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.chatParams
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.repository.conversationEntityToConversation
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.service.options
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
    fun `a damaged binding never redirects history or discards the original`() {
        val raw = "{broken"
        val row = ConversationEntity(Uuid.random().toString(), assistant.id.toString(), "old", "[]", 0, 0, "[]", false,
            config = raw, dataScopeId = assistant.id.toString())
        val messages = listOf(me.rerere.ai.ui.UIMessage.user("old branch").toMessageNode())
        val loaded = conversationEntityToConversation(row, messages).bindConfig(settings())
        assertEquals(raw, loaded.originalConfig)
        assertEquals(messages, loaded.messageNodes)
        assertNull(loaded.dataScopeId)
        assertNull(settings().localTarget(loaded, true))
        assertEquals(emptyList<LocalToolOption>(), loaded.config?.localTools)
    }

    @Test
    fun `request uses frozen selections and the role at turn start not the template tools`() {
        val s = settings()
        val chat = conversation().bindConfig(s).choose(s, ConversationAction.Configure(reasoning = ReasoningLevel.LOW))
            .choose(s, ConversationAction.Search(true, false))
        val role = assistant.copy(systemPrompt = "current", localTools = listOf(LocalToolOption.Clipboard))
        val latest = s.copy(assistants = listOf(role))
        val scope = LocalTurnScope(latest, chat)
        val target = checkNotNull(latest.localTarget(chat, false))
        val tools = createSearchTools(latest, scope.choices.searchService).toList()
        val turn = ChatTurnContext(latest, target, chat.id,
            me.rerere.ai.provider.ProviderCapabilities.resolve(target.setting, target.model), null, scope, { true }, tools)
        val params = turn.chatParams(turn.tools)
        assertEquals("current", turn.assistant.systemPrompt)
        assertEquals(assistant.localTools, scope.choices.localTools)
        assertTrue(params.tools.any { it.name == "search_web" })
        assertFalse(BuiltInTools.Search in params.model.tools)
        assertEquals(ReasoningLevel.LOW, params.reasoningLevel)
        val changed = chat.choose(s, ConversationAction.Configure(reasoning = ReasoningLevel.HIGH))
        assertTrue(scope.toolsCurrent(latest, changed))
        assertFalse(scope.toolsCurrent(latest, changed.choose(s, ConversationAction.Search(false, null))))
        assertFalse(scope.isCurrent(latest.copy(assistants = emptyList()), chat))
        assertEquals(ReasoningLevel.LOW, turn.chatParams(tools).reasoningLevel)
        val options = changed.options(s, false, false, false, false, emptySet())
        assertFalse(options.canSwitch)
        assertTrue(options.unavailable.isNotEmpty())
        assertTrue(Choice.Restore(Choice.Field.REASONING) in options.restore)
        assertTrue(createSearchTools(s, Uuid.random()).isEmpty())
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
                enableWebSearch = true,
                builtInSearch = true,
                mcpServers = setOf(mcpServer),
                workspaceId = workspace,
                enabledSkills = setOf("skill"),
                defaults = PresetDefaults(assistant.localTools),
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

        assertEquals(assistant.copy(systemPrompt = "changed"), resolved)
        assertEquals(modelA, settings(changed).getChatModelOf(bound))
    }

    @Test
    fun `bound built-in search overrides the model switch`() {
        val bound = conversation().bindConfig(settings())
        val disabled = bound.copy(config = bound.config?.copy(builtInSearch = false))
        val withoutModelSearch = settings().copy(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(modelA.copy(tools = emptySet()), modelB))),
        )

        assertFalse(BuiltInTools.Search in settings().getChatModelOf(disabled)!!.tools)
        assertTrue(BuiltInTools.Search in withoutModelSearch.getChatModelOf(bound)!!.tools)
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
            .choose(settings, Choice.Local(LocalToolOption.TimeInfo, false))
            .choose(settings, Choice.Local(LocalToolOption.AskUser, false))
            .choose(settings, Choice.Target(null))
            .choose(settings, Choice.Skill("skill", true))
            .choose(settings, ConversationAction.Configure(modelB.id, ReasoningLevel.LOW))
            .choose(settings, Choice.Shield(HostAccess.SHELL, workspace))
        val plan = chat.preview(settings, b.id)
        assertTrue(runCatching { plan.commit(settings, chat.copy(title = "other")) }.isFailure)
        assertTrue(runCatching { plan.commit(settings(b.copy(name = "edited")), chat) }.isFailure)
        val switched = plan.commit(settings, chat)
        assertNull(switched.dataScopeId)
        assertFalse(switched.workspaceHostAccess)
        assertEquals(modelB.id, switched.config!!.modelId)
        assertEquals(ReasoningLevel.LOW, switched.config.reasoning)
        assertEquals(setOf("skill"), switched.config.skills)
        assertEquals(listOf(LocalToolOption.Clipboard, LocalToolOption.Subagents()), plan.tools)
        assertEquals(plan.tools, switched.config.localTools)
        val restarted = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(switched))
        assertEquals(switched.config, restarted.config)
        assertNull(restarted.dataScopeId)
        val restored = restarted.choose(settings, Choice.Local(LocalToolOption.TimeInfo, null))
        assertTrue(LocalToolOption.TimeInfo in restored.config!!.localTools)
        val latest = settings(b.copy(localTools = listOf(LocalToolOption.Tts)))
        assertEquals(plan.tools, restarted.bindConfig(latest).config!!.localTools)
        val reapplied = restarted.choose(latest, Choice.ReapplyTools)
        assertEquals(listOf(LocalToolOption.Tts), reapplied.config!!.localTools)
        assertEquals(modelB.id, reapplied.config.modelId)
    }

    @Test
    fun `workspace and fork revoke both shell and storage`() {
        val bound = conversation().copy(workspaceCwd = "/workspace/project").bindConfig(settings())
            .choose(settings(), Choice.Shield(HostAccess.SHELL, workspace))
        val sameWorkspace = bound.choose(settings(), ConversationAction.Configure(reasoning = ReasoningLevel.LOW))
        val otherWorkspace = bound.choose(settings(), Choice.Workspace(null))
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
        val edited = draft.choose(initial, Choice.Local(LocalToolOption.TimeInfo, false))
        val sent = edited.bindConfig(initial)
        assertEquals(emptyList<LocalToolOption>(), initial.getAssistantOf(sent).localTools)
        assertEquals(assistant.localTools, initial.getAssistantOf(first).localTools)
        assertEquals(assistant.localTools, initial.getAssistantOf(second).localTools)
        val deleted = settings(Assistant(systemPrompt = "unrelated"))
        assertEquals(assistant.id, deleted.getAssistantOf(sent).id)
        val persisted = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(sent))
        assertTrue(runCatching { LocalTurnScope(deleted, persisted) }.isFailure)
        val recovered = persisted.preview(deleted, deleted.assistants.single().id).commit(deleted, persisted)
        assertNull(recovered.dataScopeId)
        assertEquals(emptyList<LocalToolOption>(), recovered.config?.localTools)
        assertEquals("", deleted.getAssistantOf(first).systemPrompt)
        assertEquals(sent.config, sent.bindConfig(deleted).config)
    }
}
