package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ConversationRepositoryTransactionTest : ConversationRepositoryFixture() {
    private val a = MessageNode.of(UIMessage.user("a"))
    private val b = MessageNode.of(UIMessage.assistant("b"))
    private val original = Conversation.ofId(Uuid.random(), messages = listOf(a, b))
    private val id = original.id.toString()
    private val ref = NodeFavoriteAdapter.buildRefKey(id, a.id.toString())

    @Test
    fun onlyChangedRowsAreWrittenAndRemovedFavoritesCommitWithTheHeader() = runBlocking {
        repository.insertConversation(original)
        database.favoriteDao().upsert(FavoriteEntity(ref, "node", ref, "{}", "{}", null, 0, 0))
        val db = database.openHelper.writableDatabase
        db.execSQL("CREATE TABLE writes(op TEXT, node TEXT)")
        for (op in listOf("UPDATE", "DELETE", "INSERT")) {
            val row = if (op == "DELETE") "old" else "new"
            db.execSQL("CREATE TRIGGER count_$op AFTER $op ON message_node BEGIN " +
                "INSERT INTO writes VALUES('$op', $row.id); END")
        }
        val changed = original.upsertMessage(b.id, b.currentMessage.copy(stepCount = 2))
        repository.commitConversation(original, changed)
        val renamed = changed.copy(title = "new title")
        repository.commitConversation(changed, renamed)
        db.query("SELECT op, node FROM writes").use {
            assertEquals(1, it.count)
            assertTrue(it.moveToFirst())
            assertEquals("UPDATE", it.getString(0))
            assertEquals(b.id.toString(), it.getString(1))
        }
        val shorter = renamed.copy(messageNodes = renamed.messageNodes.drop(1))
        repository.commitConversation(renamed, shorter)
        val loaded = checkNotNull(repository.getConversationById(original.id))
        assertEquals(shorter.messageNodes, loaded.messageNodes)
        assertEquals(shorter.title, loaded.title)
        assertEquals(0, database.messageNodeDao().getNodesOfConversation(id).single().nodeIndex)
        assertEquals(null, database.favoriteDao().getByRefKey(ref))
    }

    @Test
    fun favoriteFailureRollsBackHeaderAndNodeChanges() = runBlocking {
        repository.insertConversation(original)
        database.favoriteDao().upsert(FavoriteEntity(ref, "node", ref, "{}", "{}", null, 0, 0))
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_delete BEFORE DELETE ON favorites BEGIN SELECT RAISE(ABORT,'blocked'); END"
        )
        val shorter = original.copy(title = "changed", messageNodes = listOf(b))
        assertTrue(runCatching { repository.commitConversation(original, shorter) }.isFailure)
        assertTrue(database.favoriteDao().existsByRefKey(ref))
        assertEquals(original.title, database.conversationDao().getConversationById(id)!!.title)
        assertEquals(listOf(a, b).map { it.id.toString() }, database.messageNodeDao().getNodesOfConversation(id).map { it.id })
    }

    @Test
    fun collisionCannotMoveAnotherConversationsNode() = runBlocking {
        repository.insertConversation(original)
        val other = Conversation.ofId(Uuid.random(), messages = listOf(a))
        assertTrue(runCatching { repository.insertConversation(other) }.isFailure)
        assertEquals(null, repository.getConversationById(other.id))
        assertEquals(original.messageNodes, repository.getConversationById(original.id)!!.messageNodes)
    }

    @Test
    fun legacyIndexGapDoesNotMoveAppendedMessageAheadOfTheOldTail() = runBlocking {
        repository.insertConversation(original)
        database.openHelper.writableDatabase.execSQL(
            "UPDATE message_node SET node_index = 7 WHERE id = ?", arrayOf(b.id.toString())
        )
        val before = checkNotNull(repository.getConversationById(original.id))
        val after = before.copy(messageNodes = before.messageNodes + MessageNode.of(UIMessage.user("last")))
        repository.commitConversation(before, after)
        assertEquals(after.messageNodes, repository.getConversationById(original.id)!!.messageNodes)
        assertEquals(listOf(0, 1, 2), database.messageNodeDao().getNodesOfConversation(id).map { it.nodeIndex })
    }

    @Test
    fun aSkippedBrokenRowIsNeverTreatedAsADeletion() = runBlocking {
        repository.insertConversation(original)
        val broken = MessageNodeEntity(Uuid.random().toString(), id, 2, "not json", 0)
        database.messageNodeDao().insertAll(listOf(broken))
        val loaded = checkNotNull(repository.getConversationById(original.id))
        assertEquals(2, loaded.messageNodes.size)
        val changed = loaded.upsertMessage(b.id, b.currentMessage.copy(stepCount = 2))
        repository.commitConversation(loaded, changed)
        assertEquals(broken, database.messageNodeDao().getNodesOfConversation(id).single { it.id == broken.id })
    }
}
