package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.selectedSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.storedConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationSessionTest {
    @Test
    fun `favorite writes use the latest committed node and never publish a failed or stale edit`() = runBlocking {
        val draft = Conversation.ofId(Uuid.random())
        val chat = draft.copy(messageNodes = listOf(me.rerere.rikkahub.data.model.MessageNode(
            messages = listOf(UIMessage.user("committed")),
        )))
        val store = FakeConversationStore(chat)
        val session = ConversationSession(chat.id, draft, this, store, {})
        session.initialize(load = { chat })
        val node = session.committed.value.messageNodes.single()
        session.changeFavorite(Uuid.random()) { error("missing node") }
        assertTrue(runCatching { session.changeFavorite(node.id) { error("write failed") } }.isFailure)
        assertFalse(session.committed.value.messageNodes.single().isFavorite)
        session.changeFavorite(node.id) { target ->
            assertEquals(node, checkNotNull(target).node)
            session.update { it.copy(title = "concurrent") }
            true
        }
        assertTrue(session.committed.value.messageNodes.single().isFavorite)
        assertEquals("concurrent", session.committed.value.title)
        assertEquals(chat.title, session.revisions.value.conversation.title)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `swipe and undo update the live flag without restoring a deleted node or overwriting a new favorite`() = runTest {
        val node = me.rerere.rikkahub.data.model.MessageNode(messages = listOf(UIMessage.user("saved")))
        val chat = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(node))
        val store = FakeConversationStore(chat)
        val manager = ConversationSessionManager(backgroundScope, store, { Conversation.ofId(it) }, { _, _ -> })
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            FolderMembershipConsistencyTest.SqliteFolderHarness(dir).use { h ->
                var row: me.rerere.rikkahub.data.db.entity.FavoriteEntity? = null
                var exists = true
                val dao = object : me.rerere.rikkahub.data.db.dao.FavoriteDAO by h.favoriteDao {
                    override suspend fun upsert(favorite: me.rerere.rikkahub.data.db.entity.FavoriteEntity) { row = favorite }
                    override suspend fun ownsNode(conversationId: String, nodeId: String) = exists
                    override suspend fun getByRefKey(refKey: String) = row?.takeIf { it.refKey == refKey }
                    override suspend fun existsByRefKey(refKey: String) = getByRefKey(refKey) != null
                    override suspend fun deleteByRefKey(refKey: String): Int {
                        if (!existsByRefKey(refKey)) return 0
                        row = null
                        return 1
                    }
                }
                val rows = me.rerere.rikkahub.data.repository.FavoriteRepository(dao)
                val changes = FavoriteChanges(manager)
                val actions = ConversationFavorites(changes, rows)
                val session = manager.acquire(chat.id)
                session.initialize(load = { chat })
                fun marked() = session.committed.value.messageNodes.single().isFavorite
                changes.changeFavorite(chat.id, node.id) { rows.toggle(checkNotNull(it)) }
                val first = checkNotNull(row)
                assertTrue(marked())
                assertTrue(actions.setListed(first, restore = false))
                assertFalse(marked())
                assertTrue(actions.setListed(first, restore = true))
                assertTrue(marked())
                assertEquals(first, row)
                assertTrue(actions.setListed(first, restore = false))
                changes.changeFavorite(chat.id, node.id) { rows.toggle(checkNotNull(it)) }
                val newer = checkNotNull(row).copy(updatedAt = first.updatedAt + 1)
                row = newer
                assertFalse(actions.setListed(first, restore = false))
                assertFalse(actions.setListed(first, restore = true))
                assertEquals(newer, row)
                assertTrue(marked())
                manager.release(chat.id)
                manager.removeIfIdle(session)
                assertTrue(actions.setListed(newer, restore = false))
                exists = false
                assertFalse(actions.setListed(newer, restore = true))
                assertNull(row)
                assertFalse(manager.get(chat.id)!!.isInitialized)
                assertTrue(store.writes.isEmpty())
            }
        } finally {
            manager.cleanup()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an edited unsent draft persists once and queued or active work prevents rebinding`() = runBlocking {
        val draft = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore()
        val session = ConversationSession(draft.id, draft, this, store, {})
        session.initialize(load = { null }, create = { draft })
        session.retainDraft()
        session.retainDraft()
        assertEquals(1, store.writes.size)
        assertEquals(draft.id, store.persisted?.id)
        session.requireSwitchable()
        val job = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        session.setJob(job)
        assertTrue(runCatching { session.requireSwitchable() }.isFailure)
        job.cancel()
        job.join()
        session.requireSwitchable()
        session.inbox.enqueue(listOf(UIMessagePart.Text("pending")))
        assertTrue(runCatching { session.requireSwitchable() }.isFailure)
    }

    @Test
    fun `only interrupted tail can claim resume slot and double tap never replaces first job`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val id = Uuid.random()
            val model = Model(modelId = "model", displayName = "Model")
            val assistant = Assistant(chatModelId = model.id)
            val settings = Settings(assistants = listOf(assistant), providers = listOf(ProviderSetting.OpenAI(models = listOf(model))))
            val chat = Conversation.ofId(id, assistantId = assistant.id).bindConfig(settings)
            val interrupted = chat.withTestResponse(checkNotNull(settings.selectedSource(chat)),
                listOf(ResponseBlock.Call("a", "read", "{}", false)), AssistantStopReason.ERROR)
            val reply = interrupted.currentMessages.last()
            val store = FakeConversationStore(interrupted)
            val session = ConversationSession(id, Conversation.ofId(id), scope, store, {})
            session.initialize(load = { store.persisted })
            assertFalse(session.startBreakpointJob(Uuid.random(), settings::selectedSource) { error("wrong target") })
            val job = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            assertTrue(session.startBreakpointJob(reply.id, settings::selectedSource) { job })
            assertFalse(session.startBreakpointJob(reply.id, settings::selectedSource) { error("second tap") })
            assertTrue(job.isActive)
        } finally {
            scope.cancel()
        }
    }

    @Test fun `same visible reply cannot authorize writes through a replacement slot`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(null), {})
        session.initialize(load = { Conversation.ofId(id) })
        session.setJob(backgroundScope.launch { awaitCancellation() })
        val turn = session.beginReply("old", session.committed.value, Uuid.random(), null)
        val reply = partialReply()
        session.showPreview(turn, reply)
        session.setJob(backgroundScope.launch { awaitCancellation() })
        assertTrue(runCatching { session.showPreview(turn, reply) }.isFailure)
        assertFalse(session.interruptReply(turn, AssistantStopReason.ERROR))
        session.cancelJobs()
    }

    @Test
    fun `metadata edits survive reopening and final generation save`() = runBlocking {
        val id = Uuid.random()
        val oldAssistant = Uuid.random()
        val targetAssistant = Uuid.random()
        val store =
            FakeConversationStore(Conversation.ofId(id, assistantId = oldAssistant).copy(folderId = Uuid.random()))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val turn = session.beginReply("stream", session.committed.value, Uuid.random(), null)
        val streaming = partialReply()
        session.showPreview(turn, streaming)

        session.togglePinned { store.persisted = store.persisted!!.copy(isPinned = it) }
        session.updateConfiguration(
            transform = { it.copy(assistantId = targetAssistant) },
            persist = { store.persisted = store.persisted!!.withSavedConfiguration(it) },
        )
        session.updateFolder(null, persist = { store.persisted = store.persisted!!.copy(folderId = null); true })

        session.initialize(load = { error("Returning to an active conversation must not reload its messages") })
        assertTrue(session.committed.value.isPinned)
        assertEquals(targetAssistant, session.committed.value.assistantId)
        assertNull(session.committed.value.folderId)
        assertTrue(session.committed.value.messageNodes.isEmpty())
        assertSame(streaming, session.preview.value!!.message)
        assertTrue(store.persisted!!.messageNodes.isEmpty())

        session.commitReply(turn, streaming)
        session.finishGeneration(turn)
        val persisted = store.persisted!!
        assertTrue(persisted.isPinned)
        assertEquals(targetAssistant, persisted.assistantId)
        assertNull(persisted.folderId)
        assertEquals(streaming.id, persisted.currentMessages.single().id)
    }

    @Test
    fun `folder moves use the same metadata path before and after first send and preserve the environment`() = runBlocking {
        val id = Uuid.random()
        val first = Uuid.random()
        val second = Uuid.random()
        val config = me.rerere.rikkahub.data.model.ConversationConfig(workspaceId = Uuid.random(), projectPrompt = "original")
        val draft = Conversation.ofId(id).copy(config = config, folderId = first)
        val store = FakeConversationStore()
        val session = ConversationSession(id, draft, this, store, {})
        session.initialize(load = { null }, create = { draft })
        suspend fun move(folder: Uuid?) = session.updateFolder(folder, persist = { exists ->
            if (exists) store.persisted = store.persisted!!.copy(folderId = folder)
            true
        })
        assertTrue(move(second))
        session.flush()
        assertTrue("Moving an untouched draft should not insert a row", store.writes.isEmpty())
        session.update { it.updateCurrentMessages(listOf(UIMessage.user("hello"))) }
        session.flush()
        assertEquals(second, store.persisted!!.folderId)
        assertTrue(move(first))
        assertEquals(first, store.persisted!!.folderId)
        assertEquals(config, session.committed.value.config)
        assertEquals(config, store.persisted!!.config)
        assertEquals(1, store.writes.size)

        // Unfiling on folder deletion leaves retained workspace and supplemental instructions intact.
        assertTrue(move(null))
        assertNull(session.committed.value.folderId)
        assertEquals(config, session.committed.value.config)

        // Editing and clearing supplemental instructions persist through the configuration column path.
        val settings = Settings()
        val withRole = session.committed.value.bindConfig(settings)
        assertTrue(session.updateConfiguration(
            transform = { withRole.withSupplementalPrompt(SettingsCatalog(settings), "edited") },
            persist = { store.persisted = store.persisted?.withSavedConfiguration(it) },
        ))
        assertEquals("edited", session.committed.value.config?.projectPrompt)
        assertEquals("edited", store.persisted?.config?.projectPrompt)
        assertEquals(config.workspaceId, store.persisted?.config?.workspaceId)
        assertTrue(session.updateConfiguration(
            transform = { it.withSupplementalPrompt(SettingsCatalog(settings), null) },
            persist = { store.persisted = store.persisted?.withSavedConfiguration(it) },
        ))
        assertNull(session.committed.value.config?.projectPrompt)
        assertNull(store.persisted?.config?.projectPrompt)
        assertEquals(config.workspaceId, store.persisted?.config?.workspaceId)
    }

    @Test
    fun `metadata edit loads history when the conversation has no initialized session`() = runBlocking {
        val id = Uuid.random()
        var persisted = Conversation.ofId(id, assistantId = Uuid.random())
            .updateCurrentMessages(listOf(UIMessage.user("existing history")))
        val session = ConversationSession(id, Conversation.ofId(id), this, FakeConversationStore(), {})
        session.initialize(load = { persisted })
        session.togglePinned { persisted = persisted.copy(isPinned = it) }
        session.initialize(load = { error("Must keep the initialized session") })
        assertEquals(persisted, session.committed.value)
        assertEquals("existing history", session.committed.value.currentMessages.single().toText())
    }

    @Test
    fun `concurrent pin toggles persist in order without replacing streamed messages`() = runBlocking {
        val id = Uuid.random()
        var persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, this, FakeConversationStore(), {})
        session.initialize(load = { persisted })
        val allowFirstSave = CompletableDeferred<Unit>()
        val writtenPins = mutableListOf<Boolean>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            session.togglePinned {
                allowFirstSave.await()
                persisted = persisted.copy(isPinned = it)
                writtenPins.add(it)
            }
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            session.togglePinned {
                persisted = persisted.copy(isPinned = it)
                writtenPins.add(it)
            }
        }
        // 第二次修改要等第一次落库完成，内存和数据库的先后始终一致
        assertTrue(session.committed.value.isPinned)
        assertFalse(second.isCompleted)
        val turn = session.beginReply("stream", session.committed.value, Uuid.random(), null)
        val streaming = partialReply()
        session.showPreview(turn, streaming)
        allowFirstSave.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf(true, false), writtenPins)
        assertFalse(persisted.isPinned)
        assertFalse(session.committed.value.isPinned)
        assertTrue(session.committed.value.messageNodes.isEmpty())
        assertSame(streaming, session.preview.value!!.message)
    }

    @Test
    fun `returning to a generating conversation retains reasoning and partial reply`() = runBlocking {
        val id = Uuid.random()
        val persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, this, FakeConversationStore(), {})
        session.initialize(load = { persisted })
        val turn = session.beginReply("stream", session.committed.value, Uuid.random(), null)
        val streaming = partialReply()
        session.showPreview(turn, streaming)

        val otherId = Uuid.random()
        val other = ConversationSession(otherId, Conversation.ofId(otherId), this, FakeConversationStore(), {})
        other.initialize(load = { Conversation.ofId(otherId, assistantId = Uuid.random()) })

        // Android 重新创建 ViewModel、Web 重连及再次发送都会调用初始化。
        repeat(3) { session.initialize(load = { error("Must not reload an active session") }) }
        assertSame(persisted, session.committed.value)
        assertSame(streaming, session.observeDisplay().first().nodes.single().currentMessage)
        assertNull(other.preview.value)
        assertTrue(other.committed.value.currentMessages.isEmpty())
    }

    @Test
    fun `concurrent initialization loads once without blocking another conversation`() = runBlocking {
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, this, FakeConversationStore(), {})
        val loaded = CompletableDeferred<Conversation>()
        var loads = 0
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = {
                loads++
                loaded.await()
            })
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = {
                loads++
                initial
            })
        }
        val otherId = Uuid.random()
        val other = ConversationSession(otherId, Conversation.ofId(otherId), this, FakeConversationStore(), {})
        other.initialize(load = { Conversation.ofId(otherId) })
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
        loaded.complete(persisted)
        first.join()
        second.join()
        assertEquals(1, loads)
        assertEquals(persisted, session.committed.value)
    }

    @Test
    fun `updates are rejected until the conversation is loaded`() = runBlocking {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), this, FakeConversationStore(), {})
        val loaded = CompletableDeferred<Conversation>()
        val loading = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = { loaded.await() })
        }
        // 在占位的空会话上修改再落库会覆盖掉数据库里的历史
        assertTrue(runCatching { session.update { it.updateCurrentMessages(listOf(partialReply())) } }
            .exceptionOrNull() is IllegalStateException)

        val persisted = Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("history")))
        loaded.complete(persisted)
        loading.join()
        assertEquals(persisted, session.committed.value)
        session.update { it.copy(title = "edited") }
        assertEquals("edited", session.committed.value.title)
    }

    @Test
    fun `cancelled initial load can be retried`() = runBlocking {
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, this, FakeConversationStore(), {})
        val loading = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = { awaitCancellation() })
        }
        loading.cancel()
        loading.join()
        val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
        session.initialize(load = { persisted })
        assertEquals(persisted, session.committed.value)
    }

    @Test
    fun `flush writes the latest state and skips when nothing changed`() = runBlocking {
        val id = Uuid.random()
        val stored = Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("history")))
        val store = FakeConversationStore(stored)
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })

        session.flush()
        assertTrue(store.writes.isEmpty())

        session.update { it.copy(title = "first") }
        session.update { it.copy(title = "second") }
        session.flush()
        session.flush()
        assertEquals(1, store.writes.size)
        val (previous, current) = store.writes.single()
        // 文件回收按上次落库的状态和这次的差集计算
        assertSame(stored, previous)
        assertEquals("second", current.title)
    }

    @Test
    fun `failed write keeps the previous baseline for retry with newer edits`() = runTest {
        val original = Conversation.ofId(Uuid.random()).copy(title = "stored")
        val store = FakeConversationStore(original)
        val session = ConversationSession(original.id, Conversation.ofId(original.id), this, store, {})
        session.initialize(load = { store.persisted })
        session.update { it.updateCurrentMessages(listOf(UIMessage.user("pending"))) }
        val failure = java.io.IOException("disk full")
        store.beforeWrite = { throw failure }

        assertSame(failure, runCatching { session.flush() }.exceptionOrNull())
        assertSame(original, store.persisted)
        assertNull(session.lastFlushedAt)
        assertTrue(store.writes.isEmpty())

        store.beforeWrite = {}
        session.update { it.copy(title = "edited after failure") }
        session.flush()
        session.flush()
        val (previous, written) = store.writes.single()
        assertSame(original, previous)
        assertEquals("edited after failure", written.title)
        assertEquals("pending", written.currentMessages.single().toText())
        assertSame(written, store.persisted)
    }

    @Test
    fun `failed indexing does not rewind the baseline when the user reverts an edit`() = runTest {
        val original = Conversation.ofId(Uuid.random()).updateCurrentMessages(listOf(UIMessage.user("a")))
        val store = FakeConversationStore(original)
        val session = ConversationSession(original.id, Conversation.ofId(original.id), this, store, {})
        session.initialize(load = { original })
        val changed = session.update { it.copy(messageNodes = emptyList(), title = "changed") }
        val failure = java.io.IOException("index failed after commit")
        store.afterCommit = { throw failure }
        assertEquals(session.committed.value, session.flush())
        assertSame(changed, store.persisted)
        assertNotNull(session.lastFlushedAt)
        store.afterCommit = {}
        session.update { original }
        session.flush()
        assertSame(changed, store.writes.last().first)
        assertSame(original, store.persisted)
    }

    @Test
    fun `after commit retry runs maintenance without inserting a new chat twice`() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore()
        val session = ConversationSession(initial.id, initial, this, store, {})
        session.initialize(load = { null }, create = { initial })
        session.update { it.copy(title = "new chat") }
        var attempts = 0
        val failure = java.io.IOException("index failed after insert")
        store.afterCommit = { if (++attempts == 1) throw failure }
        assertEquals(session.committed.value, session.flush())
        assertTrue(session.existsInDatabase)
        session.flush()
        session.flush()
        assertEquals(2, attempts)
        assertEquals(1, store.writes.size)
    }

    @Test
    fun `cancellation while committing acknowledges the transaction before retrying maintenance`() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, this, store, {})
        session.initialize(load = { initial })
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var maintained = 0
        store.beforeWrite = { started.complete(Unit); release.await() }
        store.afterCommit = { maintained++ }
        val committed = session.update { it.copy(title = "first") }
        val writer = launch { session.flush() }
        started.await()
        writer.cancel()
        release.complete(Unit)
        writer.join()
        assertTrue(writer.isCancelled)
        assertSame(committed, store.persisted)
        assertEquals(0, maintained)
        session.flush()
        assertEquals(1, maintained)
        assertEquals(1, store.writes.size)
    }

    @Test
    fun `replace drops a failed maintenance request for the previous incarnation`() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore(initial)
        val session = ConversationSession(initial.id, initial, this, store, {})
        session.initialize(load = { initial })
        session.update { it.copy(title = "old chat") }
        val failure = java.io.IOException("maintenance failed")
        store.afterCommit = { throw failure }
        assertEquals(session.committed.value, session.flush())
        session.replace(Conversation.ofId(initial.id), false) { store.persisted = null }
        session.flush()
        assertNull(store.persisted)
        assertEquals(1, store.writes.size)
    }

    @Test
    fun `a flush waiting for an earlier write still persists the newest state`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val allowWrite = CompletableDeferred<Unit>()
        store.beforeWrite = { allowWrite.await() }

        session.update { it.copy(title = "first") }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { session.flush() }
        session.update { it.copy(title = "second") }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { session.flush() }
        allowWrite.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf("first", "second"), store.writes.map { it.second.title })
        assertEquals("second", store.persisted?.title)
    }

    @Test
    fun `prompt and activation commit together without acknowledging a pending reply`() = runBlocking {
        val preset = Assistant()
        val old = Settings(assistants = listOf(preset))
        // An explicit enable, edit and clear must all work after deleting the original preset.
        val current = old.copy(assistants = emptyList())
        val chat = Conversation.ofId(Uuid.random(), preset.id).copy(customSystemPrompt = "hidden").bindConfig(old)
        val store = FakeConversationStore(chat)
        val session = ConversationSession(chat.id, chat, this, store, {})
        session.initialize(load = { store.persisted })
        session.update { it.updateCurrentMessages(listOf(UIMessage.assistant("new reply"))) }
        suspend fun edit(text: String?) = session.updateConfiguration(
            transform = { it.withCustomPrompt(SettingsCatalog(current), text) },
            persist = { updated -> store.persisted = store.persisted!!.copy(
                config = storedConfig(updated.storedConfig()), customSystemPrompt = updated.customSystemPrompt,
            ) },
        )
        assertNull(session.revisions.value.conversation.activeCustomSystemPrompt)
        edit("hidden")
        assertEquals("hidden", session.revisions.value.conversation.activeCustomSystemPrompt)
        assertTrue(session.revisions.value.conversation.messageNodes.isEmpty())
        assertTrue(store.persisted!!.messageNodes.isEmpty())
        assertEquals("hidden", store.persisted!!.activeCustomSystemPrompt)
        assertTrue(runCatching {
            session.updateConfiguration({ it.withCustomPrompt(SettingsCatalog(current), "new prompt") }, { error("write failed") })
        }.isFailure)
        assertEquals("hidden", session.revisions.value.conversation.activeCustomSystemPrompt)
        session.updateConfiguration(
            transform = { it.choose(SettingsCatalog(current), ConversationAction.Search(false, false)) },
            persist = { store.persisted = store.persisted!!.withSavedConfiguration(it) },
        )
        assertEquals("new prompt", session.revisions.value.conversation.activeCustomSystemPrompt)
        assertTrue(session.revisions.value.conversation.messageNodes.isEmpty())
        assertEquals("new prompt", store.persisted!!.activeCustomSystemPrompt)
        session.flush()
        assertEquals("new reply", store.persisted!!.currentMessages.single().toText())
        assertEquals("new prompt", store.persisted!!.activeCustomSystemPrompt)
        edit(null)
        assertNull(store.persisted!!.customSystemPrompt)
        assertNull(store.persisted!!.config?.overrides?.systemPrompt)
        session.flush()
        assertEquals(1, store.writes.size)
    }

    @Test fun `suggestion retry acknowledges the exact list without replaying a pin toggle or a later edit`() = runTest {
        val row = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore(row)
        val session = ConversationSession(row.id, row, backgroundScope, store, {})
        session.initialize()
        val suggestions = listOf("retry")
        assertTrue(runCatching { session.setSuggestions(suggestions) { error("busy") } }.isFailure)
        session.update { it.copy(title = "dirty") }
        session.togglePinned { store.persisted = row.copy(isPinned = it) }
        assertEquals(store.persisted, session.revisions.value.conversation)
        session.setSuggestions(suggestions) { values ->
            session.update { it.copy(chatSuggestions = listOf("newer")) }
            store.persisted = store.persisted!!.copy(chatSuggestions = values)
        }
        assertEquals(row.copy(isPinned = true, chatSuggestions = suggestions), session.revisions.value.conversation)
        assertEquals(store.persisted, session.revisions.value.conversation)
        session.flush()
        assertEquals("dirty", store.persisted!!.title)
        assertEquals(listOf("newer"), store.persisted!!.chatSuggestions)
    }

    @Test
    fun `column updates on a clean session do not leave a full write behind`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })

        session.setTitle("generated") {}
        session.flush()
        assertTrue(store.writes.isEmpty())

        // 有只改了内存的内容时，按列落库不能把它标记成已写入
        session.update { it.copy(chatSuggestions = listOf("next")) }
        session.togglePinned {}
        session.flush()
        assertEquals(listOf("next"), store.writes.single().second.chatSuggestions)
    }

    @Test
    fun `new conversation is not written until it has content`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore()
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { null }, create = { Conversation.ofId(id, newConversation = true) })

        session.flush()
        assertTrue(store.writes.isEmpty())

        session.update { it.updateCurrentMessages(listOf(UIMessage.user("hello"))) }
        session.flush()
        assertNull(store.writes.single().first)
        session.update { it.copy(title = "named") }
        session.flush()
        assertEquals("hello", store.writes.last().first?.currentMessages?.single()?.toText())
    }

    @Test
    fun `replace waits for jobs and in-flight writes before swapping in a fresh conversation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val stored = Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a")))
        val store = FakeConversationStore(stored)
        val session = ConversationSession(id, Conversation.ofId(id), scope, store, {})
        try {
            session.initialize(load = { store.persisted })
            val generation = scope.launch(start = CoroutineStart.LAZY) {
                val turn = session.beginReply("delete", stored, Uuid.random(), null)
                try {
                    session.showPreview(turn, partialReply())
                    awaitCancellation()
                } finally {
                    session.interruptBaseline(turn, AssistantStopReason.CANCELLED)
                    session.finishGeneration(turn)
                }
            }
            session.setJob(generation)
            val incarnation = session.incarnation
            val deletedSnapshots = mutableListOf<Conversation?>()

            session.replace(Conversation.ofId(id, newConversation = true), existsInDatabase = false) { previous ->
                deletedSnapshots.add(previous)
                store.persisted = null
            }

            assertTrue(generation.isCompleted)
            // 删库拿到的是生成收尾之后的内容，附件可以一起清理
            assertEquals(2, deletedSnapshots.single()?.currentMessages?.size)
            assertTrue(session.committed.value.messageNodes.isEmpty())
            assertFalse(session.existsInDatabase)
            assertEquals(incarnation + 1, session.incarnation)

            session.update { it.updateCurrentMessages(listOf(UIMessage.user("fresh"))) }
            session.flush()
            assertNull(store.writes.last().first)
            assertEquals("fresh", store.persisted?.currentMessages?.single()?.toText())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `metadata from before a replace is dropped even if it was waiting for the write lock`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val incarnation = session.incarnation
        val deleting = CompletableDeferred<Unit>()
        val allowDelete = CompletableDeferred<Unit>()

        val replacing = launch(start = CoroutineStart.UNDISPATCHED) {
            session.replace(Conversation.ofId(id), existsInDatabase = false) {
                deleting.complete(Unit)
                allowDelete.await()
                store.persisted = null
            }
        }
        deleting.await()
        // 删库还没完成时代次没变，锁外检查会放行；等锁之后必须在锁内发现会话已经换掉
        assertEquals(incarnation, session.incarnation)
        var written = true
        val titling = launch(start = CoroutineStart.UNDISPATCHED) {
            written = session.setTitle("stale title", incarnation) { error("Must not persist into a deleted conversation") }
        }
        allowDelete.complete(Unit)
        replacing.join()
        titling.join()

        assertFalse(written)
        assertEquals("", session.committed.value.title)
        session.flush()
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `replace waits for a load in progress so the old row cannot come back`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore()
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        val loaded = CompletableDeferred<Conversation>()
        val loading = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = { loaded.await() })
        }
        val replacing = launch(start = CoroutineStart.UNDISPATCHED) {
            session.replace(Conversation.ofId(id), existsInDatabase = false) {}
        }
        assertFalse(replacing.isCompleted)
        loaded.complete(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("deleted history"))))
        loading.join()
        replacing.join()
        assertTrue(session.committed.value.messageNodes.isEmpty())
        assertFalse(session.existsInDatabase)
    }

    @Test
    fun `idle eviction persists memory-only edits of a stored conversation`() = runTest {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        var evicted = false
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, store, { evicted = true })
        session.initialize(load = { store.persisted })
        session.update { it.copy(title = "translated") }
        session.acquire()
        session.release()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(evicted)
        assertEquals("translated", store.persisted?.title)
    }

    @Test
    fun `idle eviction does not create a conversation that was only opened`() = runTest {
        val id = Uuid.random()
        val store = FakeConversationStore()
        var evicted = false
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, store, { evicted = true })
        session.initialize(
            load = { null },
            create = { Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.assistant("preset greeting"))) },
        )
        session.update { it.copy(workspaceCwd = "/workspace/project") }
        session.acquire()
        session.release()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(evicted)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `failed stream persists partial content for a recreated session`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val failure = IllegalStateException("connection lost")
        val turn = session.beginReply("failed", session.committed.value, Uuid.random(), null)
        // A completed tool result belongs to a real checkpoint, not to a streamed fragment.
        val step = partialReply().copy(committedPartCount = 3)
        session.showPreview(turn, step)
        session.checkpoint(turn, step)
        val result = runCatching {
            flow {
                emit(step.copy(parts = step.parts + UIMessagePart.Text("next step")))
                throw failure
            }.onCompletion {
                session.interruptBaseline(turn, AssistantStopReason.ERROR)
                session.finishGeneration(turn)
            }.collect { message ->
                session.showPreview(turn, message)
            }
        }
        assertSame(failure, result.exceptionOrNull())
        val reopened = ConversationSession(id, Conversation.ofId(id), this, FakeConversationStore(), {})
        reopened.initialize(load = { store.persisted })
        val parts = reopened.committed.value.currentMessages.single().parts
        assertEquals("thinking so far", (parts[0] as UIMessagePart.Reasoning).reasoning)
        assertNotNull((parts[0] as UIMessagePart.Reasoning).finishedAt)
        assertEquals(UIMessagePart.Text("partial reply"), parts[1])
        val tool = parts[2] as UIMessagePart.Tool
        assertEquals("edit_file", tool.toolName)
        assertEquals(listOf(UIMessagePart.Text("file updated")), tool.output)
        assertEquals(UIMessagePart.Text("next step"), parts[3])
    }

    @Test
    fun `cancelled generation waits for partial content to be persisted`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val saving = CompletableDeferred<Unit>()
        val allowSave = CompletableDeferred<Unit>()
        store.beforeWrite = {
            saving.complete(Unit)
            allowSave.await()
        }
        val previewed = CompletableDeferred<Unit>()
        val generation = launch(start = CoroutineStart.LAZY) {
            val turn = session.beginReply("cancel", session.committed.value, Uuid.random(), null)
            flow {
                emit(partialReply())
                awaitCancellation()
            }.onCompletion {
                session.interruptBaseline(turn, AssistantStopReason.CANCELLED)
                session.finishGeneration(turn)
            }.collect { message ->
                session.showPreview(turn, message)
                previewed.complete(Unit)
            }
        }
        session.setJob(generation)
        previewed.await()
        generation.cancel()
        saving.await()
        assertFalse(generation.isCompleted)
        assertTrue(session.isInUse)
        allowSave.complete(Unit)
        generation.join()
        assertNull(session.getJob())
        val persisted = store.persisted!!
        assertEquals(session.committed.value, persisted)
        assertEquals("partial reply", (persisted.currentMessages.single().parts[1] as UIMessagePart.Text).text)
        session.cleanup()
    }

    private fun partialReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Reasoning("thinking so far", finishedAt = null),
            UIMessagePart.Text("partial reply"),
            UIMessagePart.Tool(
                toolCallId = "edit-1",
                toolName = "edit_file",
                input = "{}",
                output = listOf(UIMessagePart.Text("file updated")),
            ),
        ),
    )

    @Test fun `approval waits for release without replacing the slot of an unconfirmed save`() = runTest {
        val id = Uuid.random()
        var released = 0
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {}, { _, _ -> released++ })
        session.initialize(load = { Conversation.ofId(id) })
        val entered = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        val first = checkNotNull(session.start(Opening.INBOX) {
            backgroundScope.launch(start = CoroutineStart.LAZY) {
                entered.complete(Unit)
                saved.await()
            }
        })
        entered.await()
        val original = session.jobToken
        val second = session.decide(Opening.APPROVAL, { backgroundScope.launch(start = CoroutineStart.LAZY) { it() } }) {
            assertTrue(first.isCompleted)
            assertTrue(session.jobToken != null && session.jobToken != original)
            assertTrue(session.stop(original).isEmpty())
            assertEquals(0, released)
        }
        assertEquals(original, session.jobToken)
        assertFalse(second.isCompleted)
        assertNull(session.start(Opening.ASSIGNMENT) { error("direct claim stole slot") })
        assertNull(session.start(Opening.INBOX) { error("dequeue stole slot") })
        saved.complete(Unit)
        second.join()
        assertEquals(1, released)
        assertNull(session.jobToken)
    }

    private fun ConversationSession.approval(scope: CoroutineScope, block: suspend () -> Unit) =
        decide(Opening.APPROVAL, { body -> scope.launch(start = CoroutineStart.LAZY) { body() } }, block)

    @Test
    fun `stop does not resume queued approval when predecessor cancels immediately`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            var saved = false
            val first = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(first)
            val second = session.approval(scope) { saved = true }
            session.cancelJobs().forEach { it.join() }
            assertFalse(saved)
            assertTrue(first.isCancelled)
            assertTrue(second.isCancelled)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `queued approvals preserve a decision while its save is suspended`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val completions = mutableListOf<Throwable?>()
        val session = ConversationSession(
            id,
            Conversation.ofId(id),
            scope,
            FakeConversationStore(),
            {},
            { _, cause -> completions.add(cause) }
        )
        try {
            val save = CompletableDeferred<Unit>()
            val decisions = mutableListOf<String>()
            val first = session.approval(scope) {
                save.await()
                decisions.add("A")
            }
            val second = session.approval(scope) { decisions.add("B") }
            assertTrue(first.isActive)
            assertTrue(decisions.isEmpty())
            save.complete(Unit)
            second.join()
            assertEquals(listOf("A", "B"), decisions)
            assertEquals(listOf<Throwable?>(null), completions)
            assertNull(session.getJob())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `stopping queued approvals waits for all predecessors to stop`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            val cleanup = CompletableDeferred<Unit>()
            val first = session.approval(scope) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { cleanup.await() }
                }
            }
            val second = session.approval(scope) { error("Must not execute") }
            val third = session.approval(scope) { error("Must not execute") }
            val stopped = scope.launch { session.cancelJobs().forEach { it.join() } }
            assertTrue(first.isCancelled)
            assertTrue(second.isCancelled)
            assertTrue(third.isCancelled)
            assertFalse(stopped.isCompleted)
            assertSame(first, session.getJob())
            cleanup.complete(Unit)
            stopped.join()
            assertTrue(third.isCompleted)
            assertTrue(first.isCompleted)
            assertTrue(second.isCompleted)
            assertNull(session.getJob())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `replaced job finishing late cannot clear successor or advance queue`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val completions = mutableListOf<Throwable?>()
        val id = Uuid.random()
        val session = ConversationSession(
            id,
            Conversation.ofId(id),
            scope,
            FakeConversationStore(),
            {},
            { _, cause -> completions.add(cause) }
        )
        try {
            val releaseOld = CompletableDeferred<Unit>()
            val releaseNew = CompletableDeferred<Unit>()
            val old = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { releaseOld.await() }
                }
            }
            session.setJob(old)
            val successor = scope.launch(start = CoroutineStart.LAZY) { releaseNew.await() }
            session.setJob(successor)

            releaseOld.complete(Unit)
            old.join()
            assertSame(successor, session.getJob())
            assertTrue(completions.isEmpty())

            releaseNew.complete(Unit)
            successor.join()
            assertNull(session.getJob())
            assertEquals(listOf<Throwable?>(null), completions)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `instant completion does not leave a stale generation job`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            session.setJob(scope.launch(start = CoroutineStart.LAZY) {})
            assertNull(session.getJob())
            assertFalse(session.isGenerating)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `slot clears failure before starting and late reports cannot overwrite a successor`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            var old: Uuid? = null
            session.setJob(scope.launch(start = CoroutineStart.LAZY) {
                old = session.jobToken
                session.recordFailure(old, ExecutionFailure.Operation)
            })
            assertNotNull(old)
            assertEquals(ExecutionFailure.Operation, session.generationFailure.value)
            var atStart: ExecutionFailure? = ExecutionFailure.Operation
            session.setJob(scope.launch(start = CoroutineStart.LAZY) {
                session.recordFailure(old, ExecutionFailure.Operation)
                atStart = session.generationFailure.value
            })
            assertNull(atStart)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `pending messages retain session even when queue is paused and page has no references`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            assertFalse(session.isInUse)
            session.inbox.enqueue(listOf(UIMessagePart.Text("next")))
            session.inbox.pause()
            assertTrue(session.isInUse)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }
}
