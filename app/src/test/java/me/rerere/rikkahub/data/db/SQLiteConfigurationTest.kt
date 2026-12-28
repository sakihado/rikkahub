package me.rerere.rikkahub.data.db

import android.content.ContextWrapper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import kotlin.io.path.createTempDirectory

class SQLiteConfigurationTest {
    @Test fun `production factory decorates callback without changing normal delegates`() {
        val original = callback()
        var received: SupportSQLiteOpenHelper.Configuration? = null
        val baseFactory = SupportSQLiteOpenHelper.Factory { config ->
            received = config
            error("captured")
        }
        val factory = keepFilesOnCorruption(baseFactory)
        val context = ContextWrapper(null)
        val configuration = SupportSQLiteOpenHelper.Configuration(context, "test", original, false, false)
        assertThrows(IllegalStateException::class.java) { factory.create(configuration) }
        val wrapped = requireNotNull(received).callback
        val db = Proxy.newProxyInstance(SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, _ ->
            when (method.name) { "getPath" -> "/tmp/test-db"; else -> defaultValue(method.returnType) }
        } as SupportSQLiteDatabase
        wrapped.onConfigure(db)
        wrapped.onCreate(db)
        wrapped.onUpgrade(db, 1, 2)
        wrapped.onDowngrade(db, 2, 1)
        wrapped.onOpen(db)
        assertEquals(1, original.configures)
        assertEquals(1, original.creates)
        assertEquals(1, original.upgrades)
        assertEquals(1, original.downgrades)
        assertEquals(1, original.opens)
        assertSame(context, requireNotNull(received).context)
        assertEquals("test", requireNotNull(received).name)
    }

    @Test fun `corruption signal throws and preserves database and sidecars`() {
        val directory = createTempDirectory("sqlite-corruption-test-").toFile()
        try {
            val database = File(directory, "database").apply { writeText("original") }
            val wal = File(database.path + "-wal").apply { writeText("wal") }
            val shm = File(database.path + "-shm").apply { writeText("shm") }
            val wrapped = KeepFilesOnCorruptionCallback(callback())
            val db = Proxy.newProxyInstance(SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, _ ->
                if (method.name == "getPath") database.path else defaultValue(method.returnType)
            } as SupportSQLiteDatabase
            assertThrows(IllegalStateException::class.java) { wrapped.onCorruption(db) }
            assertEquals("original", database.readText())
            assertEquals("wal", wal.readText())
            assertEquals("shm", shm.readText())
        } finally { directory.deleteRecursively() }
    }

    private class Callback : SupportSQLiteOpenHelper.Callback(1) {
        var configures = 0; var creates = 0; var upgrades = 0; var downgrades = 0; var opens = 0
        override fun onConfigure(db: SupportSQLiteDatabase) { configures++ }
        override fun onCreate(db: SupportSQLiteDatabase) { creates++ }
        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) { upgrades++ }
        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) { downgrades++ }
        override fun onOpen(db: SupportSQLiteDatabase) { opens++ }
    }
    private fun callback() = Callback()
    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false; java.lang.Integer.TYPE -> 0; java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f; java.lang.Double.TYPE -> 0.0; else -> null
    }
}
