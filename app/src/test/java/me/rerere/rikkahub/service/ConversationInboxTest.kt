package me.rerere.rikkahub.service

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.rikkahub.data.ai.chatInputs
import me.rerere.rikkahub.data.ai.resolve
import me.rerere.rikkahub.data.datastore.putSettings
import me.rerere.rikkahub.data.datastore.validatedSettings
import me.rerere.rikkahub.data.model.newChatChoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.FirstChatModel
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** 只关心用户输入的测试用：下一轮是发送用户输入时返回它 */
internal fun ConversationInbox.nextMessage(): QueuedMessage? = (takeNext() as? InboxTurn.Message)?.message

internal fun ConversationInbox.removeMessage(id: Uuid): QueuedMessage? = remove(id) as QueuedMessage?

class ConversationInboxTest {
    private fun text(value: String) = listOf(UIMessagePart.Text(value))

    private fun notice(name: String) = UIMessagePart.Notice(title = name, text = "<notice>$name</notice>")

    @Test fun `only the first successfully bound send consumes the draft preference even after a failed setup and reload`() = runTest {
        val route = ProviderSetting.Claude()
        val a = Model("same")
        val b = Model("same", providerOverwrite = route)
        val role = Assistant(presetMessages = listOf(UIMessage.user("starter")))
        val other = Assistant()
        val settings = Settings(assistants = listOf(role, other), chatModelId = a.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(a, b))))
        val draft = settings.newConversation(Uuid.random(), role.id, null)
        val store = FakeConversationStore(draft)
        suspend fun open(): ConversationSession {
            val row = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(checkNotNull(store.persisted)))
            return ConversationSession(row.id, row, backgroundScope, store, {}).also { it.initialize(load = { row }) }
        }
        var session = open()
        session.inbox.enqueue(text("note"), answer = false)
        assertFalse(session.commitQueuedMessage(session.inbox.nextMessage()!!))
        session = open()
        session.inbox.post("done", notice("done"))
        session.inbox.enqueue(text("question"), answer = true)
        session.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(b.id)) }
        val approved = session.committed.value.let { it.debugScopeKey(settings.chatInputs(it).resources) }
        assertTrue(settings.firstChatModels.isEmpty())
        assertTrue(session.commitQueuedMessage(session.inbox.nextMessage()!!))
        // Initial flush succeeded but the channel disappeared before createContext could bind it.
        val failed = session.committed.value
        val missing = settings.copy(providers = emptyList())
        assertTrue(runCatching { missing.chatInputs(failed).resources.bind(failed) }.isFailure)
        session = open()
        assertEquals("question", session.committed.value.currentMessages.last().toText())
        session.inbox.enqueue(text("send after repair"), answer = true)
        assertTrue(session.commitQueuedMessage(session.inbox.nextMessage()!!))
        val first = session.committed.value
        val resources = settings.chatInputs(first).resources
        assertEquals(approved, first.debugScopeKey(resources))
        val bound = resources.bind(first)
        session.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(a.id)) }
        val switched = session.committed.value
        assertFalse(approved == switched.debugScopeKey(settings.chatInputs(switched).resources))
        val remembered = settings.rememberFirstSend(first.assistantId, bound.target)
        session.confirmFirstSend(first.assistantId)
        assertEquals(mapOf(role.id to FirstChatModel(b.id, route.id)), remembered.firstChatModels)
        assertEquals(settings.copy(firstChatModels = remembered.firstChatModels), remembered)
        assertEquals(b.id, remembered.newConversation(Uuid.random(), role.id, null).config?.modelId)
        assertEquals(a.id, remembered.newConversation(Uuid.random(), other.id, null).config?.modelId)
        session.flush()
        session = open()
        session.inbox.enqueue(text("again"), answer = true)
        assertFalse(session.commitQueuedMessage(session.inbox.nextMessage()!!))
        assertEquals(a.id, session.committed.value.config?.modelId)
    }

    @Test
    fun `first sends survive settings reload per preset and abandoned choices do not replace them`() = runTest {
        val a = Model("same", providerOverwrite = ProviderSetting.Claude())
        val b = Model("same")
        val c = Model("same")
        val d = Model("same")
        val first = Assistant(chatModelId = b.id)
        val second = Assistant(chatModelId = a.id)
        val owner = ProviderSetting.OpenAI(models = listOf(a, b, c, d))
        var settings = Settings(assistantId = first.id, assistants = listOf(first, second),
            chatModelId = b.id, providers = listOf(owner))
        fun draft(role: Assistant) = settings.newConversation(Uuid.random(), role.id, null)
        fun selected(role: Assistant, model: Model) = draft(role).choose(SettingsCatalog(settings), ConversationAction.Configure(model.id))
        suspend fun send(chat: Conversation, selectDuringReply: Model? = null): Conversation {
            val store = FakeConversationStore(chat)
            val session = ConversationSession(chat.id, chat, backgroundScope, store, {})
            session.initialize(load = { chat })
            session.inbox.enqueue(text("first"), answer = true)
            assertTrue(session.commitQueuedMessage(session.inbox.nextMessage()!!))
            val started = session.committed.value
            val bound = settings.chatInputs(started).resources.bind(started)
            selectDuringReply?.let { next -> session.update { it.choose(SettingsCatalog(settings), ConversationAction.Configure(next.id)) } }
            settings = settings.rememberFirstSend(started.assistantId, bound.target)
            session.confirmFirstSend(started.assistantId)
            return JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(checkNotNull(store.persisted)))
        }
        fun reloadAndCheck(expected: Model) {
            settings = mutablePreferencesOf().apply { putSettings(settings) }.validatedSettings()
            for ((role, model) in listOf(first to expected, second to c)) {
                val target = checkNotNull(settings.resolve(settings.newChatChoice(role.id)))
                assertEquals(model.id, target.model.id)
                assertEquals(model.providerOverwrite?.id ?: owner.id, target.setting.id)
                assertEquals(model.id, draft(role).config?.modelId)
            }
            assertEquals(b.id, settings.chatModelId)
        }
        val old = send(selected(first, a), selectDuringReply = b)
        send(selected(second, c))
        reloadAndCheck(a)
        assertEquals(b.id, old.config?.modelId)
        assertFalse(old.config!!.pendingFirstSend)
        assertEquals(d.id, selected(first, d).config?.modelId)
        reloadAndCheck(a)
        send(selected(first, d))
        reloadAndCheck(d)
    }

    @Test
    fun `editing a voice message preserves its reply observer and queue position`() {
        val queue = ConversationInbox()
        val reply = CompletableDeferred<String?>()
        val grant = Uuid.random()
        queue.enqueue(text("original"), reply = reply, submittedGrant = grant)
        queue.enqueue(text("later"))
        val id = queue.state.value.messages.first().id
        queue.beginEdit(id)
        assertNull(queue.nextMessage())
        queue.finishEdit(id, text("edited"))
        val dispatched = queue.nextMessage()!!
        assertEquals(text("edited"), dispatched.parts)
        assertTrue(dispatched.reply === reply)
        assertEquals(grant, dispatched.submittedGrant)
        assertFalse(reply.isCompleted)
        assertEquals(text("later"), queue.nextMessage()!!.parts)
    }

    @Test
    fun `pausing resolves voice observers but retains queued content for manual resume`() = runBlocking {
        val queue = ConversationInbox()
        val reply = CompletableDeferred<String?>()
        queue.enqueue(text("keep me"), reply = reply)
        queue.pause()
        assertTrue(reply.isCompleted)
        assertTrue(runCatching { reply.await() }.exceptionOrNull() is IllegalStateException)
        assertEquals(text("keep me"), queue.state.value.messages.single().parts)
        queue.resume()
        assertEquals(text("keep me"), queue.nextMessage()!!.parts)
    }

    @Test
    fun `tool approval can release reply observers without removing or resuming messages`() = runBlocking {
        val queue = ConversationInbox()
        val reply = CompletableDeferred<String?>()
        queue.enqueue(text("pending"), reply = reply)
        queue.failReplyWaiters("approval required")
        assertEquals("approval required", runCatching { reply.await() }.exceptionOrNull()?.message)
        assertEquals(1, queue.state.value.messages.size)
        assertFalse(queue.state.value.paused)
    }

    @Test
    fun `dispatches in submission order and preserves send without answer`() {
        val queue = ConversationInbox()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"), answer = false)

        assertEquals(text("first"), queue.nextMessage()!!.parts)
        val second = queue.nextMessage()!!
        assertEquals(text("second"), second.parts)
        assertFalse(second.answer)
        assertNull(queue.nextMessage())
    }

    @Test
    fun `editing the head blocks later messages and keeps its position`() {
        val queue = ConversationInbox()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        val id = queue.state.value.messages.first().id

        queue.beginEdit(id)
        assertNull(queue.nextMessage())
        queue.finishEdit(id, text("edited"))

        val first = queue.nextMessage()!!
        assertEquals(id, first.id)
        assertEquals(text("edited"), first.parts)
        assertEquals(text("second"), queue.nextMessage()!!.parts)
    }

    @Test
    fun `editing a later message does not block earlier messages`() {
        val queue = ConversationInbox()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        queue.beginEdit(queue.state.value.messages.last().id)

        assertEquals(text("first"), queue.nextMessage()!!.parts)
        assertNull(queue.nextMessage())
    }

    @Test
    fun `cancelling an edit restores the original input and attachments`() {
        val queue = ConversationInbox()
        val parts = text("question") + UIMessagePart.Image("file:///test.png")
        queue.enqueue(parts)
        val id = queue.state.value.messages.single().id
        queue.beginEdit(id)
        queue.finishEdit(id)

        assertEquals(parts, queue.nextMessage()!!.parts)
    }

    @Test
    fun `removing a message skips it without changing following input`() {
        val queue = ConversationInbox()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        queue.removeMessage(queue.state.value.messages.first().id)

        assertEquals(text("second"), queue.nextMessage()!!.parts)
        assertNull(queue.nextMessage())
    }

    @Test
    fun `new input and edits cannot silently resume a paused queue`() {
        val queue = ConversationInbox()
        queue.enqueue(text("first"))
        queue.pause()
        queue.enqueue(text("second"))
        val id = queue.state.value.messages.first().id
        queue.beginEdit(id)
        queue.finishEdit(id, text("edited"))

        assertTrue(queue.state.value.paused)
        assertNull(queue.nextMessage())
        queue.resume()
        assertEquals(text("edited"), queue.nextMessage()!!.parts)
        assertEquals(text("second"), queue.nextMessage()!!.parts)
    }

    @Test
    fun `late edit cannot recreate a removed or dispatched message`() {
        val queue = ConversationInbox()
        queue.enqueue(text("first"))
        val id = queue.nextMessage()!!.id

        assertNull(queue.beginEdit(id))
        queue.finishEdit(id, text("late"))
        assertTrue(queue.state.value.messages.isEmpty())
    }

    @Test
    fun `rejects empty input but accepts attachment only input`() {
        val queue = ConversationInbox()
        queue.enqueue(text("  "))
        queue.enqueue(emptyList())
        assertNull(queue.nextMessage())

        val parts = listOf(UIMessagePart.Image("file:///test.png"))
        queue.enqueue(parts)
        assertEquals(parts, queue.nextMessage()!!.parts)
    }

    @Test
    fun `submission snapshots caller owned list`() {
        val queue = ConversationInbox()
        val parts = mutableListOf<UIMessagePart>(UIMessagePart.Text("original"))
        queue.enqueue(parts)
        parts.clear()

        assertEquals(text("original"), queue.nextMessage()!!.parts)
    }

    @Test
    fun `queues are isolated per conversation`() {
        val first = ConversationInbox()
        val second = ConversationInbox()
        first.enqueue(text("first"))
        second.enqueue(text("second"))
        first.pause()

        assertNull(first.nextMessage())
        assertEquals(text("second"), second.nextMessage()!!.parts)
    }

    @Test
    fun `notices start a turn only when no user input is waiting`() {
        val inbox = ConversationInbox()
        inbox.post("a", notice("a"))
        inbox.enqueue(text("question"))

        assertEquals(text("question"), (inbox.takeNext() as InboxTurn.Message).message.parts)
        assertEquals(InboxTurn.Notices, inbox.takeNext())
        // 开始一轮不会取走通知，由那一轮自己取
        assertEquals(listOf(notice("a")), inbox.takeNotices())
        assertNull(inbox.takeNext())
    }

    @Test
    fun `pausing holds back notice turns but a running turn can still take them`() {
        val inbox = ConversationInbox()
        inbox.post("a", notice("a"))
        inbox.pause()

        assertNull(inbox.takeNext())
        assertEquals(listOf(notice("a")), inbox.takeNotices())
        assertTrue(inbox.state.value.items.isEmpty())
    }

    @Test
    fun `an edited head blocks later input but not notices`() {
        val inbox = ConversationInbox()
        inbox.enqueue(text("first"))
        inbox.beginEdit(inbox.state.value.messages.single().id)
        inbox.post("a", notice("a"))

        assertEquals(InboxTurn.Notices, inbox.takeNext())
    }

    @Test
    fun `withdrawing removes only the unsent notice with that key`() {
        val inbox = ConversationInbox()
        inbox.post("a", notice("a"))
        inbox.post("b", notice("b"))
        inbox.withdraw("a")
        inbox.withdraw("missing")

        assertEquals(listOf(notice("b")), inbox.takeNotices())
    }

    @Test
    fun `posting the same key again replaces the notice in place`() {
        val inbox = ConversationInbox()
        inbox.post("a", notice("old"))
        inbox.enqueue(text("question"))
        inbox.post("a", notice("new"))

        assertEquals(listOf("a", null), inbox.state.value.items.map { (it as? QueuedNotice)?.key })
        assertEquals(listOf(notice("new")), inbox.takeNotices())
    }

    @Test
    fun `removing a notice drops it`() {
        val inbox = ConversationInbox()
        inbox.post("a", notice("a"))
        val removed = inbox.remove(inbox.state.value.items.single().id)

        assertTrue(removed is QueuedNotice)
        assertTrue(inbox.takeNotices().isEmpty())
    }
}
