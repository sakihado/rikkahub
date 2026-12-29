package me.rerere.rikkahub.data.repository

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.createOriginalHistoryTables
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.createMessageFtsTables
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.ResponseBlock
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.appendOriginals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class OriginalHistoryRoomTest {
    @Test fun roomCheckpointAndReopenStayOutsidePublishedDatabaseAndRestore() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "isolated-history-").toFile()
        val name = directory.resolve("db").absolutePath
        val toolStore = ToolOutputStore.inDirectory(directory.resolve("archives"))
        suspend fun isolated(create: Boolean, block: suspend ConversationRepository.() -> Unit) {
            val room = Room.databaseBuilder(context, AppDatabase::class.java, name)
                .openHelperFactory(SQLiteConfiguration.openHelperFactory(context)).build()
            try {
                room.withTransaction {
                    val db = room.openHelper.writableDatabase
                    if (create) db.createOriginalHistoryTables()
                    createMessageFtsTables(db)
                }
                ConversationRepository(
                    room.conversationDao(), room.messageNodeDao(), room.favoriteDao(),
                    originals = OriginalHistory(database = { room.openHelper.writableDatabase }),
                    filesManager = null, messageFtsManager = MessageFtsManager(room), toolOutputStore = toolStore,
                    transactionRunner = { action -> room.withTransaction { action() } },
                ).block()
            } finally {
                room.close()
            }
        }
        try {
            val question = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("question")))
            val node = Uuid.random()
            val answer = HistoryCandidate.answer(question.id)
            val source = ExecutionSource(Uuid.random(), ModelSnapshot("demo", "A"), Uuid.random(), "demo", "chat", "test")
            val step = ModelStep(Uuid.random(), source)
            val call = ResponseBlock.Call("provider", "read", "{}", false)
            val before = Conversation.ofId(Uuid.random()).addCandidate(Uuid.random(), HistoryCandidate.input(question))
                .addCandidate(node, answer.append(step, ModelResponse(step.id, listOf(call))))
            val result = LocalResult(call.id, LocalResult.Outcome.SUCCESS, listOf(UIMessagePart.Text("read")))
            val next = before.appendOriginals(node, answer.id, result)
            isolated(true) {
                insertConversation(before)
                commitConversation(before, next)
            }
            val published = AppDatabaseFactory.create(context, name)
            try {
                assertTrue(runCatching { published.openHelper.writableDatabase }.isFailure)
            } finally {
                published.close()
            }
            isolated(false) {
                assertEquals(next.messageNodes, getConversationById(next.id)!!.messageNodes)
                assertTrue(hasPendingIndex(next.id.toString()))
                assertTrue(reconcilePendingIndex(next.id.toString()))
                val extra = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("isolatedsupplement")))
                val second = ModelStep(step.executionId, source, supplements = listOf(extra.id))
                val response = ModelResponse(second.id, listOf(ResponseBlock.Content(UIMessagePart.Text("isolatedconclusion"))))
                val adopted = next.appendOriginals(node, answer.id, extra, second, response)
                commitConversation(next, adopted)
                val roles = setOf(adopted.assistantId)
                assertEquals(extra.id.toString(), searchMessagesForModel("isolatedsupplement", roles).single().messageId)
                val limited = adopted.copy(contextState = adopted.contextState.copy(excludedMessages = setOf(extra.id)))
                commitConversation(adopted, limited)
                assertTrue(searchMessagesForModel("isolatedsupplement", roles).isEmpty())
                assertEquals(node.toString(), searchMessages("isolatedsupplement").single().nodeId)
                assertEquals(response.id.toString(), searchMessagesForModel("isolatedconclusion", roles).single().messageId)
                val hidden = limited.copy(contextState = limited.contextState.copy(excludedMessages = setOf(answer.id)))
                commitConversation(limited, hidden)
                assertTrue(searchMessagesForModel("isolatedconclusion", roles).isEmpty())
                assertTrue(searchMessagesForModel("isolatedsupplement", roles).isEmpty())
                val alternate = adopted.addCandidate(node, HistoryCandidate.answer(question.id))
                commitConversation(hidden, alternate)
                assertTrue(searchMessagesForModel("isolatedconclusion", roles).isEmpty())
                assertEquals(response.id.toString(), searchMessages("isolatedconclusion").single().messageId)
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
