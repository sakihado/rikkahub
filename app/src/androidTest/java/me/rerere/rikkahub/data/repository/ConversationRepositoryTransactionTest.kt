package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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
        val commit = repository.commitConversation(original, changed)
        assertEquals(setOf(b.id), commit.committedNodeIds)
        assertTrue(commit.removedNodeIds.isEmpty())
        val renamed = changed.copy(title = "new title")
        assertTrue(!repository.commitConversation(changed, renamed).nodesChanged)
        db.query("SELECT op, node FROM writes").use {
            assertEquals(1, it.count)
            assertTrue(it.moveToFirst())
            assertEquals("UPDATE", it.getString(0))
            assertEquals(b.id.toString(), it.getString(1))
        }
        val shorter = renamed.copy(messageNodes = renamed.messageNodes.drop(1))
        assertEquals(setOf(a.id), repository.commitConversation(renamed, shorter).removedNodeIds)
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
        assertTrue(!repository.hasPendingIndex(id))
        assertEquals(original.title, database.conversationDao().getConversationById(id)!!.title)
        assertEquals(listOf(a, b).map { it.id.toString() }, database.messageNodeDao().getNodesOfConversation(id).map { it.id })
    }

    @Test
    fun pendingCheckpointIndexSurvivesRoomCloseAndIsRebuiltFromCommittedRows() = runBlocking {
        val message = UIMessage.assistant("oldbranchtoken").copy(stopReason = AssistantStopReason.COMPLETED)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(message)))
        repository.insertConversation(conversation)
        val changedMessage = message.copy(parts = UIMessage.assistant("newbranchtoken").parts)
        val changed = conversation.upsertMessage(conversation.messageNodes.single().id, changedMessage)
        repository.commitConversation(conversation, changed)
        assertTrue(repository.hasPendingIndex(changed.id.toString()))

        reopenDatabase()
        assertTrue(repository.hasPendingIndex(changed.id.toString()))
        // A passive read during a turn must not consume the checkpoint's pending work.
        assertEquals(changed.messageNodes, repository.getConversationById(changed.id)!!.messageNodes)
        assertTrue(repository.hasPendingIndex(changed.id.toString()))
        database.openHelper.readableDatabase.query("SELECT text FROM message_fts").use {
            assertTrue(it.moveToFirst())
            assertEquals("oldbranchtoken", it.getString(0))
        }
        val hits = repository.searchMessages("newbranchtoken")
        assertEquals(listOf(changedMessage.id.toString()), hits.map { it.messageId })
        assertTrue(repository.searchMessages("oldbranchtoken").isEmpty())
        assertTrue(!repository.hasPendingIndex(changed.id.toString()))
    }

    @Test
    fun failedIndexCommitHidesStaleMatchesAndRetriesTheLatestRevision() = runBlocking {
        val before = original.upsertMessage(a.id, a.currentMessage.copy(parts = UIMessage.user("obsoleteword").parts))
        repository.insertConversation(before)
        val next = before.upsertMessage(a.id, before.currentMessages.first().copy(parts = UIMessage.user("interimword").parts))
        repository.commitConversation(before, next)
        val db = database.openHelper.writableDatabase
        db.execSQL(
            "CREATE TRIGGER fail_index BEFORE DELETE ON message_fts_pending " +
                "BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )
        assertTrue(repository.searchMessages("obsoleteword").isEmpty())
        assertTrue(repository.searchMessagesForModel("obsoleteword", setOf(original.assistantId)).isEmpty())
        assertTrue(repository.hasPendingIndex(id))
        assertTrue(!repository.rebuildAllIndexes())
        assertTrue(repository.hasPendingIndex(id))
        val latest = next.upsertMessage(a.id, next.currentMessages.first().copy(parts = UIMessage.user("latestword").parts))
        repository.commitConversation(next, latest)
        db.execSQL("DROP TRIGGER fail_index")
        reopenDatabase()
        assertEquals(latest.messageNodes, repository.getConversationById(original.id)!!.messageNodes)
        assertTrue(repository.hasPendingIndex(id))
        assertEquals(id, repository.searchMessages("latestword").single().conversationId)
        assertTrue(!repository.hasPendingIndex(id))
        assertTrue(repository.searchMessages("interimword").isEmpty())
    }

    @Test
    fun interruptedRebuildCanResumeAndDeletionDoesNotResurrectAQueuedConversation() = runBlocking {
        repository.insertConversation(original)
        val other = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(UIMessage.user("keptword"))))
        repository.insertConversation(other)
        val stopped = runCatching { repository.rebuildAllIndexes { _, _ -> error("interrupt") } }
        assertTrue(stopped.isFailure)
        reopenDatabase()
        assertTrue(repository.hasPendingIndex(id) != repository.hasPendingIndex(other.id.toString()))
        repository.commitConversation(original, original.copy(messageNodes = listOf(b)))
        repository.deleteConversation(original)
        assertTrue(!repository.hasPendingIndex(id))
        assertEquals(other.id.toString(), repository.searchMessages("keptword").single().conversationId)
        assertTrue(repository.searchMessages("a").none { it.conversationId == id })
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
        val obsolete = MessageNode.of(UIMessage.user("brokenstaletoken"))
        val first = UIMessage.user("healthytoken")
        val alternative = UIMessage.user("alternativetoken")
        val shared = a.copy(messages = listOf(first, alternative))
        val before = original.copy(messageNodes = listOf(shared, obsolete, b))
        repository.insertConversation(before)
        assertEquals(1, repository.searchMessages("brokenstaletoken").size)
        val broken = MessageNodeEntity(obsolete.id.toString(), id, 1, "not json", 0)
        database.messageNodeDao().update(broken)
        val loaded = checkNotNull(repository.getConversationById(original.id))
        assertEquals(listOf(shared, b), loaded.messageNodes)
        val updated = b.currentMessage.copy(parts = UIMessage.assistant("freshword").parts)
        repository.commitConversation(loaded, loaded.upsertMessage(b.id, updated))
        assertTrue(repository.hasPendingIndex(id))
        reopenDatabase()
        assertEquals(updated.id.toString(), repository.searchMessages("freshword").single().messageId)
        assertTrue(!repository.hasPendingIndex(id))
        assertTrue(repository.searchMessages("brokenstaletoken").isEmpty())
        assertEquals(first.id.toString(), repository.searchMessages("healthytoken").single().messageId)
        val hits = repository.searchMessagesForModel("alternativetoken", setOf(original.assistantId))
        assertEquals(alternative.id.toString(), hits.single().messageId)
        assertTrue(repository.rebuildAllIndexes())
        assertTrue(!repository.hasPendingIndex(id))
        assertEquals(updated.id.toString(), repository.searchMessages("freshword").single().messageId)
        assertEquals(broken, database.messageNodeDao().getNodesOfConversation(id).single { it.id == broken.id })
        assertTrue(!repository.hasCompleteReadableNodes(original.id))
    }

    @Test
    fun archiveLookupScansBranchesAndFailedForkCleansUpCopiedArchives() = runBlocking {
        val archive = toolOutputStore.write(original.id, "large tool output")
        val toolMsg = UIMessage.assistant("").copy(
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "workspace_shell",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("preview", metadata = archive.metadata)),
                )
            )
        )
        val branched = original.copy(
            messageNodes = listOf(
                a.copy(messages = listOf(a.currentMessage, toolMsg), selectIndex = 0),
                b,
            )
        )
        repository.insertConversation(branched)
        assertTrue(repository.hasCompleteReadableNodes(branched.id))
        assertTrue(repository.hasArchiveReference(branched.id, archive.archiveId))
        assertTrue(!repository.hasArchiveReference(Uuid.random(), archive.archiveId))

        // Colliding node ID forces insertConversation(fork) to abort after copyReferenced ran.
        val collidingFork = Conversation.ofId(Uuid.random(), messages = branched.messageNodes)
        assertTrue(runCatching { repository.insertFork(branched.id, collidingFork) }.isFailure)
        assertEquals(emptySet<String>(), toolOutputStore.listArchiveIds(collidingFork.id))
        assertEquals(setOf(archive.archiveId), toolOutputStore.listArchiveIds(branched.id))
    }
}
