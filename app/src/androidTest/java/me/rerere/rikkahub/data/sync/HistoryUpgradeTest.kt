package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.ai.context.bodySource
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.ai.settle
import me.rerere.rikkahub.data.ai.startOriginalTurn
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.OriginalHistory
import me.rerere.rikkahub.service.CHAT_DRAFTS_FILE
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class HistoryUpgradeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val assets = instrumentation.context.assets
    private val design = Uuid.parse("a32405f8-c819-4b0b-9a1c-1139d8f482c1")
    private val work = Uuid.parse("605d4b22-142b-471d-bb4e-0f50d0f2d25c")
    private val archiveId = "dc48794b-8fbb-46bd-970b-73a5462c8fdd"
    private lateinit var root: File
    private lateinit var context: Context
    private val file get() = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
    private val restoreRoot get() = context.noBackupFilesDir.resolve("backup-restore")
    private lateinit var backup: File

    @Before fun setUp() {
        root = Files.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(), "migration").toFile()
        context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root.resolve("files").apply { mkdirs() }
            override fun getCacheDir() = root.resolve("cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = root.resolve("private").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = if (File(name).isAbsolute) File(name)
                else root.resolve("databases/$name").also { it.parentFile!!.mkdirs() }
        }
        backup = root.resolve("old.zip")
        assets.open("backup.zip").use { source -> backup.outputStream().use { source.copyTo(it) } }
    }

    @After fun clean() { root.deleteRecursively() }

    private fun source() {
        GZIPInputStream(assets.open("history-source.bin")).use { input -> file.outputStream().use { input.copyTo(it) } }
        ZipFile(backup).use { zip ->
            for (entry in zip.entries()) {
                if (entry.name in setOf("settings.json", DatabaseBackup.ARCHIVE_DATABASE)) continue
                val target = context.filesDir.resolve(entry.name)
                target.parentFile!!.mkdirs()
                zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
            }
        }
    }

    private suspend fun <T> opened(block: suspend (AppDatabase, ConversationRepository) -> T): T {
        val room = AppDatabaseFactory.create(context)
        try {
            val repository = ConversationRepository(
                room.conversationDao(), room.messageNodeDao(), room.favoriteDao(),
                originals = OriginalHistory(database = { room.openHelper.writableDatabase }),
                filesManager = null, messageFtsManager = MessageFtsManager(room), toolOutputStore = ToolOutputStore(context),
                transactionRunner = { action -> room.withTransaction { action() } },
            )
            return block(room, repository)
        } finally {
            room.close()
        }
    }

    private fun manager(room: AppDatabase) = BackupManager(context, room, GlobalContext.get().get<SettingsStore>(), JsonInstant)

    private suspend fun verifyBatch() = opened { room, repository ->
        val db = room.openHelper.writableDatabase
        assertEquals(43, db.version)
        for ((table, count) in mapOf("ConversationEntity" to 2, "message_node" to 5, "history_candidate" to 6,
            "history_original" to 6, "usage_record" to 1, "favorites" to 1, "conversation_archive" to 1)) {
            db.query("SELECT COUNT(*) FROM $table").use { assertTrue(it.moveToFirst()); assertEquals(table, count, it.getInt(0)) }
        }
        val chat = repository.getConversationById(design)!!
        assertEquals("只读调查", chat.config?.role?.systemPrompt)
        assertEquals(listOf("备选正文", "选中正文"), chat.messageNodes.last().messages.map { it.toText() })
        assertEquals(1, chat.messageNodes.last().selectIndex)
        assertTrue(chat.messageNodes.any { it.isFavorite })
        assertTrue(chat.folderId != null && chat.isPinned)
        for (url in chat.storedFileUrls()) {
            val referenced = File(java.net.URI(url))
            assertEquals(context.filesDir.resolve("upload"), referenced.parentFile)
            assertTrue(referenced.isFile)
        }
        val request = ContextProjection(ContextHistory(chat)).render().joinToString { it.toText() }
        assertTrue("原文" in request && "选中正文" in request && "这段必须排除" !in request && "前缀" !in request)
        assertEquals(1, repository.searchMessages("选中正文").size)
        assertEquals(1, repository.searchMessages("备选正文").size)
        assertTrue(repository.searchMessagesForModel("备选正文", setOf(chat.assistantId)).isEmpty())
        assertTrue(repository.searchMessagesForModel("这段必须排除", setOf(chat.assistantId)).isEmpty())
        val construction = repository.getConversationById(work)!!
        assertFalse(construction.isAwaitingToolApproval)
        assertTrue(construction.currentMessages.last().getTools().any { it.retired && it.outcomeUnknown })
        assertTrue(context.filesDir.resolve(CHAT_DRAFTS_FILE).readText().contains("未发送的想法"))
        val reader = ConversationHistoryReader(ToolOutputStore(context), design) { ContextHistory(chat).modelBranch }
        val result = reader.read("history://archive/$archiveId", limit = 100)
        assertEquals(ToolOutputStore(context).read(design, archiveId, limit = 100), result.content)
        assertEquals(100, result.content.length)
        ZipFile(backup).use { zip ->
            for (name in listOf("spec.txt", "other.txt", "draft.txt")) {
                val path = "upload/$name"
                assertArrayEquals(zip.getInputStream(zip.getEntry(path)).use { it.readBytes() }, context.filesDir.resolve(path).readBytes())
            }
        }
    }

    @Test fun frozenDatabaseUpgradesOnceAndRetainsOriginalBatch() = runBlocking {
        source()
        context.upgradeHistory()
        verifyBatch()
        context.upgradeHistory()
        verifyBatch()
        val rescue = context.noBackupFilesDir.resolve("history-upgrade").listFiles()!!.single { it.name.startsWith("v1-") }
        assertEquals(41, SQLiteConfiguration.openReadOnly(context, rescue.resolve(file.name)).use { it.version })
        assertTrue(rescue.resolve(CHAT_DRAFTS_FILE).isFile && rescue.resolve("upload/spec.txt").isFile)
        assertTrue(rescue.resolve("${ToolOutputStore.DIRECTORY}/$design/$archiveId.txt").isFile)
    }

    @Test fun staleContextCoordinatesDoNotBlockUpgradeOrReviveHiddenMaterial() = runBlocking {
        source()
        legacyWriter(file).use { db ->
            val state = db.query("SELECT context_state FROM ConversationEntity WHERE id=?", arrayOf(design.toString())).use {
                check(it.moveToFirst())
                JsonInstant.decodeFromString<ConversationContext>(it.getString(0))
            }
            val pin = state.pins.single()
            val deleted = pin.copy(messageId = Uuid.random())
            val stale = pin.copy(index = 1, version = "replaced")
            val dirty = state.copy(
                excludedMessages = state.excludedMessages + deleted.messageId,
                pins = state.pins + deleted + stale + pin.copy(index = 99),
                omitted = setOf(OmittedBlock(deleted.copy(index = 0), 1), OmittedBlock(stale, 2)),
            )
            db.execSQL("UPDATE ConversationEntity SET context_state=? WHERE id=?",
                arrayOf(JsonInstant.encodeToString(dirty), design.toString()))
        }
        context.upgradeHistory()
        verifyBatch()
        opened { room, repository ->
            val chat = repository.getConversationById(design)!!
            val state = chat.contextState
            assertEquals(setOf(chat.messageNodes.first().selectedId), state.excludedMessages)
            val question = chat.messageNodes[1].selectedCandidate!!.originalRows().single()
            assertEquals(setOf(question.bodySource()), state.pins)
            assertTrue(state.omitted.isEmpty())
            // A v36 empty default is readable. A broken visibility declaration is not.
            for ((raw, expected) in listOf("" to 1, "{" to 0)) {
                room.openHelper.writableDatabase.execSQL("UPDATE ConversationEntity SET context_state=? WHERE id=?",
                    arrayOf(raw, design.toString()))
                assertEquals(expected, repository.searchMessagesForModel("选中正文", setOf(chat.assistantId)).size)
                assertEquals(1, repository.searchMessages("选中正文").size)
            }
        }
    }

    @Test fun regeneratedImportPreservesEditsSupplementsAndApprovalAcrossForkAndRestore() = runBlocking {
        source()
        context.upgradeHistory()
        val (updated, fork) = opened { room, repository ->
            val chat = repository.getConversationById(design)!!
            val answer = chat.messageNodes.last()
            val question = chat.messageNodes[1].currentMessage
            val before = checkNotNull(chat.regenerateScope(answer.selectedId))
            val edited = chat.editMessage(question.id, listOf(UIMessagePart.Text("revised")) + question.parts.drop(1))
            assertNotEquals(before, edited.regenerateScope(answer.selectedId))
            assertTrue(ContextHistory(edited).byId.getValue(edited.messageNodes[1].selectedId).personalInput)
            val destination = answer.currentMessage.executionSegments.single().source
            val (started, target) = edited.startOriginalTurn(answer.id, null, destination, approval = false, breakpoint = false)
            val input = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("new limit")))
            val step = ModelStep(target.run.id, destination, listOf(input.id))
            val attempt = ModelAttempt(step.id)
            val call = ResponseBlock.Call("proposal", "write", "{}", requiresDecision = true)
            val response = ModelResponse(step.id, listOf(ResponseBlock.Content(UIMessagePart.Text("new reply")), call),
                attemptId = attempt.id)
            val pending = PendingSupplement(HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("waiting"))), target.run.id)
            val waiting = started.changeCandidate(answer.id) {
                it.append(input, step, attempt, response).copy(pending = listOf(pending)).settle(AssistantStopReason.AWAITING_APPROVAL)
            }
            assertTrue(waiting.isAwaitingToolApproval)
            repository.commitConversation(chat, waiting)
            val copies = waiting.storedFileUrls().associateWith { url ->
                val original = File(java.net.URI(url))
                android.net.Uri.fromFile(original.copyTo(File(original.parentFile, "fork-${original.name}"))).toString()
            }
            val branch = checkNotNull(waiting.fork(target.replyId, emptySet(), copyFile = copies::getValue))
            repository.insertFork(design, branch)
            val service = manager(room)
            val zip = service.createBackup(true, true)
            repository.commitConversation(waiting, chat)
            service.stageRestore(zip, true, true)
            waiting to branch
        }
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        context.upgradeHistory()
        opened { _, repository ->
            val restored = repository.getConversationById(design)!!
            assertEquals(updated.messageNodes, restored.messageNodes)
            assertTrue(restored.isAwaitingToolApproval)
            val answer = restored.messageNodes.last().selectedCandidate!!
            assertEquals(restored.messageNodes[1].selectedId, answer.questionId)
            assertEquals("new limit", answer.originalRows().single { it.originalSite?.supplement == true }.toText())
            assertEquals(listOf(UIMessagePart.Text("waiting")), answer.pending.single().input.parts)
            val copied = repository.getConversationById(fork.id)!!
            assertEquals(fork.messageNodes, copied.messageNodes)
            assertTrue(copied.messageNodes.none { it.isFavorite })
            assertEquals(answer.copy(pending = emptyList()), copied.messageNodes.last().selectedCandidate)
            assertFalse(copied.isAwaitingToolApproval)
            assertTrue(copied.storedFileUrls().all { File(java.net.URI(it)).isFile })
        }
    }

    @Test fun restoreResumesAfterMovesAndV2BackupKeepsNewHistory() = runBlocking {
        opened { room, _ -> manager(room).stageRestore(backup, true, true) }
        val journal = PendingRestore(restoreRoot, file, context.filesDir)
        val failure = runCatching { journal.apply(prepareConversations = { throw CancellationException("interrupt") }) {} }
        assertTrue(failure.exceptionOrNull() is CancellationException)
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        context.upgradeHistory()
        verifyBatch()
        val next = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("post-upgrade")))
        val pending = me.rerere.rikkahub.data.model.QueuedInput(Uuid.random(), next.parts, false)
        val updated = opened { room, repository ->
            val chat = repository.getConversationById(work)!!
            val appended = chat.addCandidate(Uuid.random(), HistoryCandidate.input(next))
            repository.commitConversation(chat, appended)
            repository.changeQueue(work, null, pending)
            val service = manager(room)
            val zip = service.createBackup(true, true)
            repository.changeQueue(work, pending, null)
            repository.commitConversation(appended, chat)
            service.stageRestore(zip, true, true)
            appended
        }
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        context.upgradeHistory()
        opened { _, repository ->
            assertEquals(updated.messageNodes, repository.getConversationById(work)!!.messageNodes)
            assertEquals(listOf(pending), repository.readQueue(work))
        }
        assertFalse(BackupManager.applyPendingRestore(context, JsonInstant))
    }

    @Test fun partialRestoreCannotSubstituteUnrelatedLocalFiles() = runBlocking {
        val collision = context.filesDir.resolve("upload/spec.txt").apply { parentFile!!.mkdirs(); writeText("local") }
        opened { room, _ ->
            val service = manager(room)
            assertTrue(runCatching { service.stageRestore(backup, true, false) }.isFailure)
            assertFalse(restoreRoot.resolve("pending").exists())
            service.stageRestore(backup, false, false)
        }
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        assertEquals("local", collision.readText())
        opened { _, repository -> assertEquals(0, repository.countConversations()) }
        assertFalse(context.filesDir.resolve(CHAT_DRAFTS_FILE).exists())
    }

    @Test fun missingFilesAreRecheckedAtRestartBeforeAnyLiveMove() = runBlocking {
        opened { room, _ -> manager(room).stageRestore(backup, true, false) }
        val late = context.filesDir.resolve("upload/draft.txt").apply { parentFile!!.mkdirs(); writeText("different") }
        val error = runCatching { BackupManager.applyPendingRestore(context, JsonInstant) }.exceptionOrNull()
        assertTrue(error is RestoreFailedException)
        assertEquals("different", late.readText())
        assertFalse(context.filesDir.resolve(CHAT_DRAFTS_FILE).exists())
        opened { _, repository -> assertEquals(0, repository.countConversations()) }
    }

    private fun legacyWriter(path: File): io.requery.android.database.sqlite.SQLiteDatabase {
        val config = io.requery.android.database.sqlite.SQLiteDatabaseConfiguration(path.path,
            io.requery.android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
        return io.requery.android.database.sqlite.SQLiteDatabase.openDatabase(SQLiteConfiguration.configure(context, config), null) {
            error("corrupt")
        }
    }

    @Test fun sourceWalSurvivesInterruptedExportAndRejectedTarget() = runBlocking {
        source()
        // Copy the main file and committed WAL before closing the writer, then use that stopped copy.
        val db = root.resolve("source.db")
        file.renameTo(db).also { check(it) }
        legacyWriter(db).use { writer ->
            writer.enableWriteAheadLogging()
            DatabaseBackup.checkpoint(writer)
            writer.execSQL("UPDATE ConversationEntity SET title='wal-marker' WHERE id=?", arrayOf(design.toString()))
            db.copyTo(file)
            File(db.path + "-wal").copyTo(File(file.path + "-wal"))
        }
        val aborted = context.noBackupFilesDir.resolve("history-upgrade/preparing-aborted/payload/database/rikka_hub")
        aborted.parentFile!!.mkdirs()
        aborted.writeText("incomplete export")
        context.upgradeHistory()
        assertFalse(aborted.exists())
        opened { room, repository ->
            assertEquals("wal-marker", repository.getConversationById(design)!!.title)
            manager(room).stageRestore(backup, true, true)
        }
        val target = restoreRoot.resolve("pending/payload/database/rikka_hub")
        target.writeText("corrupt target")
        val failure = runCatching { BackupManager.applyPendingRestore(context, JsonInstant) }.exceptionOrNull()
        assertTrue(failure is RestoreFailedException)
        opened { _, repository -> assertEquals("wal-marker", repository.getConversationById(design)!!.title) }
        verifyBatch()
    }

    @Test fun brokenRowRejectsWholeCopyBeforePublication() = runBlocking {
        source()
        legacyWriter(file).use { db ->
            db.execSQL(assets.open("broken-row.sql").bufferedReader().use { it.readText().substringAfter('\n') })
        }
        assertTrue(runCatching { context.upgradeHistory() }.isFailure)
        assertFalse(context.noBackupFilesDir.resolve("history-upgrade/pending").exists())
        SQLiteConfiguration.openReadOnly(context, file).use { db ->
            assertEquals(41, db.version)
            db.query("SELECT COUNT(*) FROM message_node").use { assertTrue(it.moveToFirst()); assertEquals(6, it.getInt(0)) }
        }
    }
}
