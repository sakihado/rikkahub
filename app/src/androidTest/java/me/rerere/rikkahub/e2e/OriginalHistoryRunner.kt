package me.rerere.rikkahub.e2e

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.runner.AndroidJUnitRunner
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.RikkaHubApp
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.createOriginalHistoryTables
import me.rerere.rikkahub.data.db.fts.createMessageFtsTables
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.OriginalHistory
import org.koin.dsl.module

/** Only in the test APK. Install the database and its repository before any service is resolved. */
class OriginalHistoryRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application {
        check(Build.HARDWARE.startsWith("ranchu") && context.packageName == "me.rerere.rikkahub.debug")
        return super.newApplication(cl, OriginalHistoryApp::class.java.name, context)
    }
}

class OriginalHistoryApp : RikkaHubApp() {
    override fun hostOverrides() = listOf(module {
        single {
            val name = "instrumentation-originals.db"
            val create = !getDatabasePath(name).exists()
            val room = Room.databaseBuilder(this@OriginalHistoryApp, AppDatabase::class.java, name)
                .openHelperFactory(SQLiteConfiguration.openHelperFactory(this@OriginalHistoryApp)).build()
            runBlocking {
                room.withTransaction {
                    val db = room.openHelper.writableDatabase
                    if (create) db.createOriginalHistoryTables()
                    createMessageFtsTables(db)
                }
            }
            room
        }
        single {
            val room = get<AppDatabase>()
            ConversationRepository(
                room.conversationDao(), room.messageNodeDao(), room.favoriteDao(),
                originals = OriginalHistory(database = { room.openHelper.writableDatabase }),
                filesManager = get(), messageFtsManager = get(), toolOutputStore = get(),
                transactionRunner = { block -> room.withTransaction { block() } },
            )
        }
    })
}
