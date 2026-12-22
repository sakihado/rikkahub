package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ConversationRepositoryLoneSurrogateTest : ConversationRepositoryFixture() {
    private fun text(message: UIMessage) = (message.parts.single() as UIMessagePart.Text).text

    @Test
    fun sqliteSwallowsCharacterAfterLoneSurrogate() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        val raw = JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" [action: click]")))
        database.messageNodeDao().insertAll(
            listOf(MessageNodeEntity(Uuid.random().toString(), conversation.id.toString(), 0, raw, 0))
        )

        val stored = database.messageNodeDao().getNodesOfConversationPaged(conversation.id.toString(), 10, 0)
            .single().messages
        assertTrue(stored, stored.contains("👜\" [action: click]"))
    }

    @Test
    fun loneSurrogateSurvivesSaving() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.assistant("word \"\uD83D\" [action: click]"))),
        )
        repository.insertConversation(conversation)

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals("word \"�\" [action: click]", text(loaded.messageNodes.single().currentMessage))
    }

    @Test
    fun brokenNodesAreRepairedOrSkipped() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        val id = conversation.id.toString()
        fun node(index: Int, messages: String) =
            MessageNodeEntity(Uuid.random().toString(), id, index, messages, 0)
        database.messageNodeDao().insertAll(
            listOf(
                node(0, JsonInstant.encodeToString(listOf(UIMessage.user("hello")))),
                // 旧版本直接写入的落单代理字符，存进去后已经是坏 JSON
                node(1, JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" end")))),
                node(2, "not json"),
                node(3, JsonInstant.encodeToString(listOf(UIMessage.user("bye 👜")))),
            )
        )

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(
            listOf("hello", "word \"�\" end", "bye 👜"),
            loaded.messageNodes.map { text(it.currentMessage) },
        )
    }

    @Test
    fun chatSuggestionsWithLoneSurrogateStillLoad() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        repository.updateChatSuggestions(conversation.id, listOf("ask \uD83D", "next"))

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(listOf("ask \uFFFD", "next"), loaded.chatSuggestions)
    }

    @Test
    fun unchangedMessageWithLoneSurrogateIsNotReindexed() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("a\uD83Db"))),
        )
        repository.insertConversation(conversation)
        val before = indexedRowids()
        repository.commitConversation(conversation, conversation)
        repository.reconcilePendingIndex(conversation.id.toString())

        assertEquals(before, indexedRowids())
    }

    private fun indexedRowids(): List<Long> =
        database.openHelper.readableDatabase.query("SELECT fts_rowid FROM message_fts_rowid ORDER BY fts_rowid").use {
            buildList { while (it.moveToNext()) add(it.getLong(0)) }
        }
}
