package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.PendingRestore
import me.rerere.rikkahub.data.sync.RestoreFailedException
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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

    @Test fun `lost rescue material cannot bypass binding recheck or install a partial archive`() = runBlocking {
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        File(staging, "settings.json").writeText("""{"assistants":[{"id":"$DEFAULT_ASSISTANT_ID"},null]}""")
        BackupManager.stageSettings(staging, JsonInstant, ConversationReferences {})
        assertTrue(File(staging, PendingRestore.ISOLATED_SERVICES).delete())
        restore.publish(staging)
        var writes = 0
        val failure = runCatching { restore.apply(references = ConversationReferences {}) { writes++ } }.exceptionOrNull()
        assertTrue(failure is RestoreFailedException)
        assertEquals(0, writes)
    }

    @Test fun `independent role with missing source permits isolation on startup and staged restore`() = runBlocking {
        val missing = "00000000-0000-0000-0000-000000000018"
        val entries = """[{"id":"$DEFAULT_ASSISTANT_ID"},{"id":"00000000-0000-0000-0000-000000000017","localTools":null}]"""
        val config = me.rerere.rikkahub.data.model.ConversationConfig(
            defaults = me.rerere.rikkahub.data.model.PresetDefaults(emptyList()),
            role = me.rerere.rikkahub.data.model.ConversationRole("kept", "private", null, null, null, false, false, 0),
        )
        val references = ConversationReferences { visit -> visit(missing, JsonInstant.encodeToString(config)) }
        seed(assistants = entries)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = SettingsRecovery(live, root, references).open(restore = {}) {
                SettingsStore(createSettingsDataStore(live, scope, references), scope, references)
            }
            assertEquals(DEFAULT_ASSISTANT_ID, store.awaitLoaded().assistantId)
            assertEquals("已隔离损坏配置：助手 1 项", store.isolationNotice)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        File(staging, "settings.json").writeText("""{"assistants":$entries}""")
        BackupManager.stageSettings(staging, JsonInstant, references)
        restore.publish(staging)
        assertTrue(restore.apply(references = references) {
            assertEquals(DEFAULT_ASSISTANT_ID, JsonInstant.decodeFromString<Settings>(it).assistants.single().id)
        })
        val legacy = ConversationReferences { visit -> visit(missing, JsonInstant.encodeToString(config.copy(role = null))) }
        val rejected = restore.createStagingDirectory()
        File(rejected, "settings.json").writeText("""{"assistants":$entries}""")
        assertTrue(runCatching { BackupManager.stageSettings(rejected, JsonInstant, legacy) }.isFailure)
    }

    @Test fun `legacy binding conflict blocks migration writes and candidate publication`() = runBlocking {
        val other = "00000000-0000-0000-0000-000000000017"
        val references = ConversationReferences { visit -> visit(other, "") }
        seed(assistants = """[{"id":"$DEFAULT_ASSISTANT_ID"},{"id":"$other","localTools":null}]""")
        val original = live.readBytes()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rescue = SettingsRecovery(live, root, references)
        try {
            val failure = runCatching {
                rescue.open(restore = {}) {
                    SettingsStore(createSettingsDataStore(live, scope, references), scope, references)
                }
            }.exceptionOrNull()
            assertTrue(failure is UnsafeServiceList)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        assertArrayEquals(original, live.readBytes())
        assertTrue(runCatching { rescue.stage(rescue.snapshots().single()) }.isFailure)
        assertFalse(root.listFiles()!!.any { it.extension == "pending" })
        assertArrayEquals(original, live.readBytes())
    }

    @Test fun `a new reference after staging aborts install before writing settings`() = runBlocking {
        val other = "00000000-0000-0000-0000-000000000017"
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        val file = File(staging, "settings.json")
        file.writeText("""{"assistants":[{"id":"$DEFAULT_ASSISTANT_ID"},{"id":"$other","localTools":null}]}""")
        BackupManager.stageSettings(staging, JsonInstant, ConversationReferences {})
        restore.publish(staging)
        var writes = 0
        val failure = runCatching {
            restore.apply(references = ConversationReferences { visit -> visit(other, "") }) { writes++ }
        }.exceptionOrNull()
        assertTrue(failure is RestoreFailedException && failure.cause is UnsafeServiceList)
        assertEquals(0, writes)
        assertTrue(root.listFiles()!!.any { it.name.startsWith("failed-") })
    }

    @Test fun `legacy damaged assistant cannot publish its quick messages or erase protected bytes`() = runBlocking {
        val damaged = """{"id":"00000000-0000-0000-0000-000000000017","localTools":null,
            "quickMessages":[{"content":"synthetic-rejected"}]}"""
        seed(
            assistants = """[$damaged,{"id":"$DEFAULT_ASSISTANT_ID","quickMessages":[{"content":"kept"}],
                "allowConversationPromptInjection":true,"modeInjectionIds":["unused-legacy-id"]}]"""
        )
        val original = live.readBytes()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val empty = ConversationReferences {}
            val store = recovery.open(restore = {}) { SettingsStore(createSettingsDataStore(live, scope, empty), scope, empty) }
            val settings = store.awaitLoaded()
            assertEquals("已隔离损坏配置：助手 1 项", store.isolationNotice)
            assertEquals("kept", settings.quickMessages.single().content)
            assertEquals(setOf(settings.quickMessages.single().id), settings.assistants.single().quickMessageIds)
            store.update { it.copy(titlePrompt = "modified") }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        assertEquals("modified", restart())
        assertTrue(recovery.snapshots().any { original.contentEquals(it.readBytes()) })
    }

    @Test fun `partial import isolates original assistants and providers before migration and survives retry`() = runBlocking {
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        val file = File(staging, "settings.json")
        val raw = """{"assistants":[{"id":"$DEFAULT_ASSISTANT_ID","localTools":[]},
            {"id":"00000000-0000-0000-0000-000000000017","localTools":null,
             "allowConversationPromptInjection":true,"quickMessages":[{"content":"synthetic-rejected"}]}],
            "providers":[{"id":"00000000-0000-0000-0000-000000000019","type":"future",
             "apiKey":"synthetic-secret","balanceOption":{},"models":[]},{"type":"google"}]}"""
        file.writeText(raw)
        BackupManager.stageSettings(staging, JsonInstant, ConversationReferences {})
        val staged = file.readText()
        assertFalse(staged.contains("synthetic-"))
        val settings = JsonInstant.decodeFromString<Settings>(staged)
        assertEquals(DEFAULT_ASSISTANT_ID, settings.assistants.single().id)
        val providerId = settings.providers.single().id
        restore.publish(staging)
        val cancelled = runCatching { restore.apply(references = ConversationReferences {}) { throw CancellationException() } }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        var notice: String? = null
        assertTrue(restore.apply(onIsolation = { notice = it }, references = ConversationReferences {}) {
            assertEquals(providerId, JsonInstant.decodeFromString<Settings>(it).providers.single().id)
        })
        assertEquals("已隔离损坏配置：助手 1 项、服务商 1 项", notice)
        val saved = File(root, PendingRestore.ISOLATED_SERVICES).readText()
        assertTrue(saved.contains("allowConversationPromptInjection"))
        assertTrue(saved.contains("balanceOption"))
        assertTrue(saved.contains("synthetic-rejected"))
        assertTrue(saved.contains("synthetic-secret"))
        assertFalse(saved.contains("google"))
    }

    @Test fun `healthy archive keeps services and defaults an absent count without quarantine`() {
        val staging = temp.newFolder("healthy")
        val file = File(staging, "settings.json")
        val settings = Settings(titlePrompt = "before", mcpServers = emptyList())
        file.writeText(JsonInstant.encodeToString(settings))
        BackupManager.stageSettings(staging, JsonInstant)
        val staged = file.readText()
        val loaded = JsonInstant.decodeFromString<Settings>(staged)
        assertEquals(settings.searchServices, loaded.searchServices)
        assertEquals(settings.titlePrompt, loaded.titlePrompt)
        assertEquals(settings.assistantId, loaded.assistantId)
        assertTrue(staged.contains("\"launchCount\":0"))
        assertEquals(1, staging.listFiles()!!.size)
    }

    @Test fun `backup staging fixes IDs and selection while isolating the rejected raw data`() = runBlocking {
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        val file = File(staging, "settings.json")
        val legacy = "me.rerere.rikkahub.data.mcp.McpServerConfig.SseTransportServer"
        val original = """{"launchCount":37,"searchServiceSelected":1,"unknown":true,
            "searchServices":[{"type":"future","apiKey":"synthetic-secret"},{"type":"zhipu"},{"type":"bing_local"}],
            "mcpServers":[null,{"type":"$legacy"},{"type":"$legacy","id":"invalid"}]}"""
        file.writeText(original)
        BackupManager.stageSettings(staging, JsonInstant)
        val staged = file.readText()
        val first = JsonInstant.decodeFromString<Settings>(staged)
        val retry = JsonInstant.decodeFromString<Settings>(staged)
        assertEquals(first.searchServices, retry.searchServices)
        assertEquals(first.mcpServers.single().id, retry.mcpServers.single().id)
        assertEquals(0, first.searchServiceSelected)
        assertEquals(2, first.searchServices.size)
        assertTrue(staged.contains("\"launchCount\":37"))
        assertFalse(staged.contains("synthetic-secret"))
        restore.publish(staging)
        var notice: String? = null
        assertTrue(restore.apply(onIsolation = { notice = it }) { assertEquals(staged, it) })
        assertEquals("已隔离损坏配置：搜索 1 项、MCP 2 项", notice)
        assertFalse(restore.apply { error("must not replay") })
        val isolated = File(root, "isolated-services.json").readText()
        assertTrue(isolated.contains("synthetic-secret"))
        assertFalse(isolated.contains("zhipu"))
        assertTrue(isolated.contains(legacy))
    }

    @Test fun `backup staging rejects invalid structures and ambiguous selection before publishing`() {
        val staging = temp.newFolder("staging")
        val file = File(staging, "settings.json")
        for (input in listOf(
            "[]", "null", "{", "{}", """{"unknown":true,"launchCount":7}""",
            """{"searchServices":[],"launchCount":"synthetic-secret"}""",
            """{"mcpServers":null}""",
            """{"mcpServers":[{"type":"unknown"}]}""",
            """{"searchServices":{}}""",
            """{"searchServices":[{"type":"future","apiKey":"synthetic-secret"},{"type":"bing_local"}]}""",
        )) {
            file.writeText(input)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                BackupManager.stageSettings(staging, JsonInstant)
            }
            assertFalse(failure.message.orEmpty().contains("synthetic-secret"))
            assertEquals(input, file.readText())
            assertEquals(1, staging.listFiles()!!.size)
        }
    }

    @Test fun `failed quarantine blocks installation and keeps source in failed restore`() = runBlocking {
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        File(staging, "settings.json").writeText("""{"mcpServers":[{"type":"sse"},{"type":"future"}]}""")
        BackupManager.stageSettings(staging, JsonInstant)
        restore.publish(staging)
        assertTrue(File(root, "isolated-services.json.tmp").mkdir())
        var writes = 0
        val error = runCatching { restore.apply { writes++ } }.exceptionOrNull()
        assertTrue(error is RestoreFailedException)
        assertEquals(0, writes)
        val failed = root.listFiles()!!.single { it.name.startsWith("failed-") }
        assertTrue(File(failed, "isolated-services.json").readText().contains("future"))
    }

    @Test fun `cancellation while applying a staged restore is not a failed import`() = runBlocking {
        val restore = PendingRestore(root, File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        File(staging, "settings.json").writeText("{}")
        restore.publish(staging)
        val failure = runCatching { restore.apply { throw CancellationException() } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(restore.apply { assertEquals("{}", it) })
    }

    @Test fun `legacy malformed MCP siblings do not block migration or change search selection`() = runBlocking {
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val legacy = "me.rerere.rikkahub.data.mcp.McpServerConfig.SseTransportServer"
        try {
            PreferenceDataStoreFactory.create(scope = seedScope) { live }.edit {
                it[SettingsStore.MCP_SERVERS] = """[null,{"type":[]},{"type":"$legacy"}]"""
                it[SettingsStore.SEARCH_SERVICES] = """[{"type":"future","apiKey":"synthetic-secret"},
                    {"type":"zhipu"},{"type":"bing_local"}]"""
                it[SettingsStore.SEARCH_SELECTED] = 1
            }
        } finally {
            seedScope.coroutineContext.job.cancelAndJoin()
        }
        val original = live.readBytes()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = recovery.open(restore = {}) { SettingsStore(createSettingsDataStore(live, scope), scope) }
            val loaded = store.awaitLoaded()
            assertEquals("已隔离损坏配置：搜索 1 项、MCP 2 项", store.isolationNotice)
            assertEquals(1, loaded.mcpServers.size)
            assertEquals(0, loaded.searchServiceSelected)
            store.update { it.copy(titlePrompt = "after salvage") }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        assertEquals("after salvage", restart())
        assertTrue(recovery.snapshots().any { original.contentEquals(it.readBytes()) })
    }

    @Test fun `supported tools survive retired entries and rewrite with original snapshot available`() = runBlocking {
        seed(
            assistants = """[{"localTools":[{"type":"future_tool"},{"type":"javascript_engine"},
                {"type":"clipboard"},{"type":"calendar"},{"type":"screen_time"},{"type":"ask_user"}]}]"""
        )
        val original = live.readBytes()
        repeat(2) { pass ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = recovery.open(restore = {}) { SettingsStore(createSettingsDataStore(live, scope), scope) }
                val settings = store.awaitLoaded()
                assertEquals(
                    listOf(LocalToolOption.Clipboard, LocalToolOption.AskUser),
                    settings.assistants.single().localTools,
                )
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
