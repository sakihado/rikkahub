package me.rerere.rikkahub.data.repository

import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import org.junit.After
import org.junit.Before
import java.io.File
import java.nio.file.Files

abstract class ConversationRepositoryFixture {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    protected lateinit var database: AppDatabase
    protected lateinit var repository: ConversationRepository
    protected lateinit var toolOutputStore: ToolOutputStore

    @Before
    fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "conversation-test-").toFile()
        openDatabase()
    }

    protected fun reopenDatabase() {
        database.close()
        openDatabase()
    }

    private fun openDatabase() {
        database = AppDatabaseFactory.create(context, File(directory, "db").path)
        toolOutputStore = ToolOutputStore.inDirectory(File(directory, "tool-archives"))
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), AppScope()),
            messageFtsManager = MessageFtsManager(database),
            toolOutputStore = toolOutputStore,
        )
    }

    @After
    fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }
}
