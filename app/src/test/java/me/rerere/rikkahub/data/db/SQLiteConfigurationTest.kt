package me.rerere.rikkahub.data.db

import android.content.ContextWrapper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy

class SQLiteConfigurationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `live requery handler forwards normal operations but not corruption or deletion`() {
        val files = listOf("database", "database-wal", "database-shm").map { name ->
            temporary.newFile(name).apply { writeText("original-$name") }
        }
        val calls = mutableListOf<String>()
        val original = object : SupportSQLiteOpenHelper.Callback(41) {
            override fun onConfigure(db: SupportSQLiteDatabase) { calls += "configure" }
            override fun onCreate(db: SupportSQLiteDatabase) { calls += "create" }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                calls += "$oldVersion->$newVersion"
            }
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                calls += "$oldVersion->$newVersion"
            }
            override fun onOpen(db: SupportSQLiteDatabase) { calls += "open" }
            override fun onCorruption(db: SupportSQLiteDatabase) { calls += "delete" }
        }
        val context = ContextWrapper(null)
        val name = files.first().path
        val helper = SQLiteConfiguration.openHelperFactory(context).create(
            SupportSQLiteOpenHelper.Configuration(context, name, original, false, false)
        )
        assertEquals(name, helper.databaseName)
        // Inspect the handler actually installed by requery, without opening native SQLite on the host JVM.
        val handler = helper.javaClass.superclass.getDeclaredField("mErrorHandler").apply {
            isAccessible = true
        }.get(helper)
        val callback = handler.javaClass.getDeclaredField("callback").apply {
            isAccessible = true
        }.get(handler) as SupportSQLiteOpenHelper.Callback
        val db = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, _ ->
            if (method.name != "getPath") throw AssertionError("Unexpected database call: $method")
            name
        } as SupportSQLiteDatabase
        assertEquals(41, callback.version)
        callback.onConfigure(db)
        callback.onCreate(db)
        callback.onUpgrade(db, 40, 41)
        callback.onDowngrade(db, 41, 40)
        callback.onOpen(db)
        assertThrows(IllegalStateException::class.java) { callback.onCorruption(db) }
        assertEquals(listOf("configure", "create", "40->41", "41->40", "open"), calls)
        files.forEach { assertEquals("original-${it.name}", it.readText()) }
    }
}
