package me.rerere.rikkahub.data.repository

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.migrations.verifyHistory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.FolderMembershipConsistencyTest.SqliteFolderHarness
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.sql.Connection
import kotlin.uuid.Uuid

/** File, transactions and constraints are real SQLite. Bridge only Android's cursor and execSQL calls. */
internal class HistoryDatabase : AutoCloseable {
    private val directory = Files.createTempDirectory("history-originals").toFile()
    private val file = directory.resolve("isolated.sqlite")
    val encoded = mutableListOf<Uuid>()
    private lateinit var harness: SqliteFolderHarness
    val integrityScans get() = harness.integrityScans
    val connection get() = harness.connection
    val repo get() = harness.conversationRepo
    val store get() = harness.store
    val archives get() = harness.toolOutputStore

    private fun open() {
        harness = SqliteFolderHarness(directory.resolve("scratch"), file, encoded)
        support = harness.sqliteBridge()
    }

    private lateinit var support: SupportSQLiteDatabase

    suspend fun create() {
        open()
    }

    suspend fun migrateFrozen(before: String? = null) {
        java.util.zip.GZIPInputStream(java.io.File("src/test/resources/history-v1/source.sqlite.gz").inputStream()).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        open()
        before?.let { sql(it) }
        harness.runInTransaction {
            migrateFrozenHistory(support)
            support.verifyHistory()
            harness.installSchema(43, only = "conversation_queue")
        }
    }

    suspend fun reopen(id: Uuid): Conversation {
        harness.close()
        check(file.isFile && file.length() > 0)
        open()
        return checkNotNull(repo.getConversationById(id))
    }

    fun sql(statement: String) = connection.createStatement().use { it.execute(statement) }

    override fun close() {
        if (::harness.isInitialized) harness.close()
        directory.deleteRecursively()
    }
}

private inline fun <reified T> bridge(crossinline block: (String, Array<out Any?>) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        block(method.name, args.orEmpty())
    } as T

internal fun Connection.rows(sql: String) = createStatement().use { query ->
    query.executeQuery(sql).use { rows ->
        buildList {
            while (rows.next()) add((1..rows.metaData.columnCount).map { rows.getString(it) })
        }
    }
}

internal fun SqliteFolderHarness.sqliteBridge() = bridge<SupportSQLiteDatabase> { method, args ->
    when (method) {
        "inTransaction" -> inTransaction
        "query", "execSQL" -> {
            if (args[0] == "PRAGMA foreign_key_check") integrityScans++
            val statement = connection.prepareStatement(args[0] as String)
            (args.getOrNull(1) as? Array<*>)?.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
            if (method == "execSQL") statement.use { it.execute() } else {
                val rows = statement.executeQuery()
                bridge<Cursor> { name, params ->
                    when (name) {
                        "moveToFirst", "moveToNext" -> rows.next()
                        "getInt" -> rows.getInt((params[0] as Int) + 1)
                        "getString" -> rows.getString((params[0] as Int) + 1)
                        "close" -> statement.close()
                        else -> error(name)
                    }
                }
            }
        }
        else -> error(method)
    }
}
