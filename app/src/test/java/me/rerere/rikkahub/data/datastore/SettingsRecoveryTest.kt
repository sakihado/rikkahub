package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val live get() = File(temp.root, "settings.preferences_pb")
    private val root get() = File(temp.root, "settings-snapshots")
    private val recovery get() = SettingsRecovery(live, root)

    @Test fun `legacy tools survive migration and rewrite with original snapshot available`() = runBlocking {
        seed(assistants = """[{"localTools":[{"type":"future_tool"},{"type":"calendar"}]}]""")
        val original = live.readBytes()
        repeat(2) { pass ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = recovery.open(restore = {}) { SettingsStore(createSettingsDataStore(live, scope), scope) }
                val settings = store.awaitLoaded()
                assertEquals(listOf(LocalToolOption.Calendar), settings.assistants.single().localTools)
                if (pass == 0) {
                    store.update { it.copy(titlePrompt = "edited") }
                } else {
                    assertEquals("edited", settings.titlePrompt)
                }
                assertTrue(recovery.snapshots().any { original.contentEquals(it.readBytes()) })
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    private suspend fun seed(bad: Boolean = false, assistants: String? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            PreferenceDataStoreFactory.create(scope = scope) { live }.edit {
                it[SettingsStore.TITLE_PROMPT] = "synthetic-secret"
                it[SettingsStore.VERSION] = 2
                if (assistants != null) it[SettingsStore.ASSISTANTS] = assistants
                if (bad) it[SettingsStore.QUICK_MESSAGES] = "["
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private suspend fun restart(): String {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = recovery.open(restore = {}) { SettingsStore(createSettingsDataStore(live, scope), scope) }
            assertFalse(store.settingsFlow.value.init)
            return store.settingsFlow.value.titlePrompt
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun `startup gates restore and consumers on snapshot and successful load`() = runBlocking {
        seed()
        val original = live.readBytes()
        val events = mutableListOf<String>()
        suspend fun start() {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                recovery.open(restore = {
                    assertArrayEquals(original, recovery.snapshots().single().readBytes())
                    events.add("restore")
                    live.writeBytes(byteArrayOf(10, 127))
                }) {
                    events.add("open")
                    SettingsStore(createSettingsDataStore(live, scope), scope)
                }
                events.add("consumers")
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
        root.writeText("unavailable")
        assertTrue(runCatching { start() }.isFailure)
        assertTrue(events.isEmpty())
        root.delete()
        assertTrue(runCatching { start() }.isFailure)
        assertEquals(listOf("restore", "open"), events)
    }

    @Test fun `first launch and legacy migration preserve raw bytes before any write`() = runBlocking {
        recovery.prepare()
        assertFalse(live.exists())
        seed()
        val original = live.readBytes()
        assertEquals("synthetic-secret", restart())
        assertArrayEquals(original, recovery.snapshots().single().readBytes())
        val upgraded = live.readBytes()
        assertFalse(original.contentEquals(upgraded))
        assertEquals("synthetic-secret", restart())
        assertArrayEquals(upgraded, live.readBytes())
    }

    @Test fun `bad migration and failed snapshot leave the original untouched`() = runBlocking {
        seed(bad = true)
        val original = live.readBytes()
        root.writeText("not a directory")
        assertTrue(runCatching { restart() }.isFailure)
        assertArrayEquals(original, live.readBytes())
        root.delete()
        assertTrue(runCatching { restart() }.isFailure)
        assertArrayEquals(original, live.readBytes())
        assertArrayEquals(original, recovery.snapshots().single().readBytes())
    }

    @Test fun `corrupt protobuf stays intact until validated recovery on next startup`() = runBlocking {
        seed()
        restart()
        val good = recovery.snapshots().single()
        val broken = byteArrayOf(10, 127)
        live.writeBytes(broken)
        repeat(6) { assertTrue(runCatching { restart() }.isFailure) }
        val bad = recovery.snapshots().single { it != good }
        assertTrue(runCatching { recovery.stage(bad) }.isFailure)
        assertArrayEquals(broken, live.readBytes())
        recovery.stage(good)
        assertTrue(runCatching { recovery.stage(null) }.isFailure)
        assertArrayEquals(broken, live.readBytes())
        assertEquals("synthetic-secret", restart())
        assertEquals("synthetic-secret", restart())
    }

    @Test fun `empty live file never evicts prior backup and reset needs staging`() = runBlocking {
        seed()
        restart()
        val good = recovery.snapshots().single()
        live.writeBytes(byteArrayOf())
        assertTrue(runCatching { restart() }.isFailure)
        assertTrue(good.exists())
        recovery.stage(null)
        assertEquals(0L, live.length())
        assertFalse(restart() == "synthetic-secret")
        assertTrue(live.length() > 0)
    }

    @Test fun `tampered candidate cannot replace the original and another rescue is possible`() = runBlocking {
        seed()
        restart()
        val original = live.readBytes()
        val good = recovery.snapshots().single()
        recovery.stage(good)
        root.walk().single { it.extension == "pending" }.writeBytes(byteArrayOf(1, 2))
        assertTrue(runCatching { restart() }.isFailure)
        assertArrayEquals(original, live.readBytes())
        recovery.stage(good)
        assertEquals("synthetic-secret", restart())
    }

    @Test fun `invalid field JSON aborts before writing the migration`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            PreferenceDataStoreFactory.create(scope = scope) { live }.edit {
                it[SettingsStore.PROVIDERS] = "["
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        val original = live.readBytes()
        assertTrue(runCatching { restart() }.isFailure)
        assertArrayEquals(original, live.readBytes())
    }

    @Test fun `snapshot rotation is bounded and a read error is not first launch`() {
        repeat(8) { n ->
            live.writeText("synthetic-$n")
            recovery.prepare()
            assertTrue(recovery.snapshots().any { it.readText() == "synthetic-$n" })
        }
        assertEquals(4, recovery.snapshots().size)
        live.delete()
        live.mkdir()
        assertTrue(runCatching { recovery.prepare() }.isFailure)
        assertEquals(4, recovery.snapshots().size)
    }
}
