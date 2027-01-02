package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.service.SettingsCatalog
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.HostAccess
import me.rerere.rikkahub.service.ConversationAction
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.SystemPromptVariables
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.archiveRef
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.CoveredMessage
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class LocalTurnScopeTest {
    @get:Rule val temp = TemporaryFolder()
    private val original = Model("original")
    private val next = Model("next")
    private val preset = Assistant(
        workspaceId = Uuid.random(), chatModelId = original.id, systemPrompt = "base",
        localTools = listOf(LocalToolOption.Subagents()), allowConversationSystemPrompt = true,
    )
    private val other = Assistant(chatModelId = next.id)
    private val settings = Settings(
        assistants = listOf(other, preset), assistantId = other.id, chatModelId = original.id,
        providers = listOf(ProviderSetting.OpenAI(models = listOf(original, next))),
    )
    private val retainedWorkspace = Uuid.random()
    private val project = Project(name = "private project")
    private val goal = UIMessage.user("initial goal")
    private val answer = UIMessage.assistant("first answer")
    private val future = UIMessage.user("future question")
    private val chat = settings.newConversation(Uuid.random(), preset.id, project).let {
        it.copy(
            config = checkNotNull(it.config).copy(workspaceId = retainedWorkspace, projectPrompt = "private rule {{char}}"),
            customSystemPrompt = "custom", workspaceCwd = "/workspace/src",
            messageNodes = listOf(goal, answer, future).map { msg -> msg.toMessageNode() },
        )
    }
    private val layout = WorkspaceLayout("/workspace", listOf("/workspace"), unavailableRoots = listOf("/sdcard"))

    @Test fun `loss of a data grant stops an in-flight request but not the next independent turn`() {
        val shared = preset.copy(enableMemory = true, useGlobalMemory = true, enableRecentChatsReference = true)
        val start = settings.copy(assistants = listOf(shared))
        val scope = LocalTurnScope(start.localResources(chat), chat)
        assertEquals(preset.id, scope.historyScope)
        val deleted = settings.copy(assistants = listOf(other.copy(enableMemory = true, useGlobalMemory = true,
            enableRecentChatsReference = true)))
        val revoked = start.copy(assistants = listOf(shared.copy(enableRecentChatsReference = false)))
        assertFalse(scope.requestCurrent(revoked.localResources(chat), chat))
        assertFalse(scope.requestCurrent(deleted.localResources(chat), chat))
        val fresh = LocalTurnScope(deleted.localResources(chat), chat)
        assertTrue(fresh.requestCurrent(deleted.localResources(chat), chat))
        assertNull(fresh.memoryId)
        assertNull(fresh.historyScope)
        assertEquals(original.id, deleted.localResources(chat).child?.model?.id)
    }

    @Test
    fun `membership changes and preset edits do not rebind a project conversation or its fork`() = runTest {
        val scope = LocalTurnScope(settings.localResources(chat), chat)
        val changed = settings.copy(chatModelId = next.id, assistants = listOf(other, preset.copy(workspaceId = Uuid.random(), chatModelId = next.id)))
        val destination = project.copy(id = Uuid.random(), name = "other project")
        val moved = chat.copy(folderId = destination.id).bindConfig(changed)
        assertTrue(scope.isCurrent(changed.localResources(moved, scope.choices), moved))
        assertTrue(scope.isCurrent(changed.localResources(moved, scope.choices), moved.copy(folderId = null)))
        assertFalse(scope.requestCurrent(changed.localResources(moved, scope.choices), moved.copy(config = moved.config!!.copy(projectPrompt = null))))
        val fork = checkNotNull(moved.fork(answer.id, emptySet()) { error("no attachments") })
        assertFalse(scope.isCurrent(changed.localResources(fork, scope.choices), fork))
        assertEquals(moved.config?.copy(pendingFirstSend = false), fork.config)
        assertEquals(destination.id, fork.folderId)
        assertEquals(other.id, changed.assistantId)
        val forkScope = LocalTurnScope(changed.localResources(fork), fork)
        assertEquals(preset.id, fork.assistantId)
        assertEquals(retainedWorkspace, forkScope.choices.workspaceId)
        assertEquals(original.id, changed.localTarget(fork, true)?.model?.id)
        assertEquals(original.id, changed.localResources(fork).child?.model?.id)
        val variables = SystemPromptVariables("role", "m", "date", "en", "UTC", "phone", "os", "user")
        assertEquals("custom\n\nprivate rule role", variables.resolve(forkScope.binding.role, fork.customSystemPrompt, forkScope.projectPrompt))
        val snapshot = forkScope.handoff({ changed.localResources(fork) to fork }, null, { null }) { id, host ->
            assertEquals(retainedWorkspace, id)
            assertFalse(host)
            layout
        }.toString()
        assertTrue(snapshot.contains("initial goal") && snapshot.contains("first answer") && snapshot.contains("/workspace/src"))
        for (s in listOf("future question", "private rule", "custom", "other project", project.name, destination.id.toString())) {
            assertFalse(snapshot.contains(s))
        }
        assertFalse(Json.encodeToString(fork.toDto()).contains("private rule"))
        assertEquals(3, chat.messageNodes.size)
        val fresh = changed.newConversation(Uuid.random(), null, destination)
        assertEquals(destination.id, fresh.folderId)
        assertEquals(other.id, fresh.assistantId)
        assertEquals(other.workspaceId, fresh.config?.workspaceId)
        assertNull(fresh.config?.projectPrompt)
        assertEquals(next.id, changed.localTarget(fresh, true)?.model?.id)
        assertNotEquals(fork.config?.projectPrompt, fresh.config?.projectPrompt)
    }

    @Test
    fun `history tool consults latest branch after layout lookup without restoring either exclusion`() = runTest {
        val initial = chat.copy(contextState = chat.contextState.copy(excludedMessages = setOf(goal.id)))
        var live = initial
        val scope = LocalTurnScope(settings.localResources(initial), initial)
        val node = chat.messageNodes[1].id
        var reply: Uuid? = null
        fun latest() = settings.liveTurn(live, scope.choices)
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), chat.id) {
            scope.history(::latest, node, reply)
        }
        val tool = createConversationHistoryTool(reader) {
            scope.handoff(::latest, node, { reply }) { _, _ ->
                yield()
                live = chat
                reply = answer.id
                layout
            }
        }
        val result = (tool.execute(JsonObject(mapOf("action" to JsonPrimitive("handoff")))).single() as UIMessagePart.Text).text
        assertTrue(result.contains("first answer"))
        assertFalse(result.contains("future question") || result.contains("initial goal"))
        assertEquals(listOf(answer.id), scope.history(::latest, node, reply).map { it.id })
        live = chat.copy(contextState = chat.contextState.copy(excludedMessages = setOf(answer.id)))
        assertTrue(scope.history(::latest, node, reply).isEmpty())
        assertFalse(scope.handoff(::latest, node, { reply }) { _, _ -> layout }.toString().contains("first answer"))
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `a revoked archive and its legacy rolling handoff are hidden from model reads but still recoverable`() = runTest {
        for (global in listOf(false, true)) checkArchive(global)
    }

    private suspend fun checkArchive(global: Boolean) {
        val store = ToolOutputStore.inDirectory(temp.root)
        val saved = store.write(chat.id, "private original")
        val role = preset.copy(enableMemory = true, useGlobalMemory = global, enableRecentChatsReference = true)
        val initial = settings.copy(assistants = listOf(role))
        val old = LocalTurnScope(initial.localResources(chat), chat)
        val call = UIMessagePart.Tool("read", "memory_read", """{"path":"private path"}""",
            listOf(UIMessagePart.Text("preview", saved.metadata)), executionScope = old.toolBinding("memory_read", old.memoryId))
        val receipt = answer.copy(parts = listOf(call), executionSegments = listOf(ExecutionSegment(0, 1, old.binding.target.source)))
        val parent = ContextCheckpoint(parentId = null, covered = listOf(CoveredMessage(goal.id, 1), CoveredMessage(receipt.id, 1)),
            handoff = "private stage")
        val child = ContextCheckpoint(parentId = parent.id, covered = listOf(CoveredMessage(future.id, 1)), handoff = "private continuation")
        val source = chat.updateCurrentMessages(listOf(goal, receipt, future)).copy(
            contextState = chat.contextState.copy(checkpoints = listOf(parent, child)))
        for (grant in listOf(role.copy(enableMemory = false), role.copy(useGlobalMemory = !global), role)) {
            val sameStore = grant.enableMemory && grant.useGlobalMemory == global
            val live = settings.copy(assistants = listOf(grant))
            assertEquals(sameStore, old.requestCurrent(live.localResources(source), source))
            // The old route is still configured but no longer selected. Verify the recorded call-v2 binding.
            val selected = source.choose(SettingsCatalog(live), ConversationAction.Configure(next.id))
            val scope = LocalTurnScope(live.localResources(selected), selected)
            fun latest() = live.liveTurn(selected, scope.choices)
            val reader = ConversationHistoryReader(store, source.id) { scope.history(::latest, null, null) }
            for (ref in listOf(archiveRef(saved.archiveId), "history://archive/${saved.archiveId}", historyRef(receipt.id, call))) {
                val raw = runCatching { reader.read(ref).content }.getOrNull()
                if (sameStore) assertTrue(ref, raw?.contains("private original") == true) else assertNull(ref, raw)
            }
            assertEquals(sameStore, reader.search("private original").hits.isNotEmpty())
            assertEquals(sameStore, reader.search("private path").hits.isNotEmpty())
            val handoff = scope.handoff(::latest, null, { null }) { _, _ -> null }.toString()
            assertEquals(sameStore, "private continuation" in handoff)
            assertFalse("private stage" in handoff)
        }
        assertEquals(child, ContextHistory(source).baseline)
    }

    @Test
    fun `both ref formats and search obey regeneration alternatives and live exclusions even with archive on disk`() = runTest {
        val store = ToolOutputStore.inDirectory(temp.root)
        val saved = store.write(chat.id, "committed error")
        val call = UIMessagePart.Tool("call", "test", "{}", listOf(UIMessagePart.Text("preview", saved.metadata)))
        val original = answer.copy(parts = listOf(call))
        val node = chat.messageNodes[1].copy(messages = listOf(original, UIMessage.assistant("other")))
        val selected = chat.copy(messageNodes = listOf(chat.messageNodes.first(), node, chat.messageNodes.last()))
        var live = selected
        var replyId: Uuid? = original.id
        val scope = LocalTurnScope(settings.localResources(selected), selected)
        val reader = ConversationHistoryReader(store, chat.id) {
            scope.history({ settings.liveTurn(live, scope.choices) }, node.id, replyId)
        }
        val refs = listOf(archiveRef(saved.archiveId), "history://archive/${saved.archiveId}",
            historyRef(original.id, call), historyRef(original.id, call.toolCallId, 0))
        suspend fun assertHidden() {
            for (ref in refs) assertTrue(runCatching { reader.read(ref) }.isFailure)
            assertTrue(reader.search("committed error").hits.isEmpty())
        }
        for (ref in refs) assertTrue(reader.read(ref).content.endsWith("committed error"))
        assertTrue(reader.search("future question").hits.isEmpty())
        replyId = null
        assertHidden()
        replyId = node.messages.last().id
        live = selected.copy(messageNodes = listOf(chat.messageNodes.first(), node.copy(selectIndex = 1)))
        assertHidden()
        replyId = original.id
        live = selected.copy(contextState = selected.contextState.copy(excludedMessages = setOf(original.id)))
        assertHidden()
        assertEquals(setOf(saved.archiveId), store.listArchiveIds(chat.id))
    }

    @Test
    fun `changed environment or host revocation during suspended lookup rejects stale access`() = runTest {
        val granted = chat.choose(SettingsCatalog(settings), Choice.Shield(HostAccess.PROBE, retainedWorkspace))
        val scope = LocalTurnScope(settings.localResources(granted), granted)
        val rebound = granted.choose(SettingsCatalog(settings), Choice.Workspace(Uuid.random()))
        assertNull(rebound.workspaceCwd)
        assertFalse(rebound.workspaceHostAccess)
        assertEquals(chat.config?.projectPrompt, rebound.config?.projectPrompt)
        for (replacement in listOf(
            chat, rebound, granted.copy(id = Uuid.random()), granted.copy(assistantId = other.id),
            granted.copy(workspaceCwd = "/workspace/new"), granted.copy(config = granted.config?.copy(projectPrompt = "updated")),
        )) {
            var live = granted
            val error = runCatching {
                scope.handoff({ settings.liveTurn(live, scope.choices) }, null, { null }) { _, _ -> yield(); live = replacement; layout }
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertFalse(scope.isCurrent(settings.localResources(replacement, scope.choices), replacement))
            // Plain transcript recall needs no workspace, unlike the handoff's layout lookup.
            assertEquals(scope.requestCurrent(settings.localResources(live, scope.choices), live), runCatching { scope.history({ settings.liveTurn(live, scope.choices) }, null, null) }.isSuccess)
        }
    }

    @Test
    fun `unavailable and hidden directories are not exported or treated as file access`() = runTest {
        suspend fun export(source: Conversation, visible: WorkspaceLayout?) = LocalTurnScope(settings.localResources(source), source)
            .handoff({ settings.localResources(source) to source }, null, { null }) { _, _ -> visible }.toString()
        assertFalse(export(chat, null).contains("/workspace/src"))
        for (path in listOf("/sdcard/private", "/workspace/../sdcard/secret", "relative", "/../escape", "/workspace/a\nb")) {
            assertFalse(export(chat.copy(workspaceCwd = path), layout).contains("\"cwd\""))
        }
        val plain = settings.newConversation(Uuid.random(), null, null)
        assertTrue(plain.config != null)
        val scope = LocalTurnScope(settings.localResources(plain), plain)
        assertTrue(scope.isCurrent(settings.localResources(plain, scope.choices), plain.bindConfig(settings)))
        assertFalse(scope.handoff({ settings.localResources(plain) to plain }, null, { null }) { _, _ -> error("no workspace") }
            .toString().contains("\"kind\":\"project\""))
    }

    @Test
    fun `ordinary provider edits and parent model changes keep the captured route but a changed endpoint does not`() {
        val initial = LocalTurnScope(settings.localResources(chat), chat)
        val changed = chat.choose(SettingsCatalog(settings), ConversationAction.Configure(next.id))
        val captured = checkNotNull(settings.localTarget(chat, stream = false))
        val selectedForNextTurn = checkNotNull(settings.localTarget(changed, stream = false))
        assertEquals(original.id, captured.model.id)
        assertEquals(next.id, selectedForNextTurn.model.id)
        assertTrue(initial.requestCurrent(settings.localResources(chat), changed))
        val p = settings.providers.single() as ProviderSetting.OpenAI
        val latest = p.copy(name = "renamed", models = listOf(original.copy(displayName = "new"), next.copy(contextLength = 500)))
        assertTrue(initial.requestCurrent(settings.copy(providers = listOf(latest)).localResources(chat), changed))
        assertFalse(initial.requestCurrent(settings.copy(providers = listOf(latest.copy(enabled = false))).localResources(chat), changed))
        assertFalse(initial.requestCurrent(settings.copy(providers = listOf(latest.copy(baseUrl = "https://changed.invalid"))).localResources(chat), changed))
        assertFalse(initial.requestCurrent(settings.copy(providers = listOf(latest.copy(models = listOf(next)))).localResources(chat), changed))
    }
}
