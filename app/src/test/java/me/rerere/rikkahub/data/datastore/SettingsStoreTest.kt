package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.GoogleToolEncoding
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.withToolOptions
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.PendingRestore
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.targetFor
import me.rerere.rikkahub.data.model.Lorebook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class SettingsStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 这些测试靠卡住读写来排时序，出问题时表现为一直挂着
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private var opened: OpenedStore? = null

    @After
    fun tearDown() {
        runBlocking { opened?.close() }
    }

    // 同一个文件同一时间只能有一个 DataStore，重新打开前先关掉上一个
    private suspend fun open(loadGate: CompletableDeferred<Unit>? = null): OpenedStore {
        opened?.close()
        return OpenedStore(File(temp.root, "settings.preferences_pb"), loadGate).also { opened = it }
    }

    private suspend fun reopened(): Settings = open().store.awaitLoaded()

    @Test
    fun `load failure releases waiters without running queued updates or count edits`() = runBlocking {
        for (failure in listOf(IOException(), IllegalArgumentException(), CancellationException())) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val gate = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            val writes = AtomicInteger()
            val disk = object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow {
                    gate.await()
                    reads.incrementAndGet()
                    throw failure
                }

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    writes.incrementAndGet()
                    error("unexpected write")
                }
            }
            try {
                val store = SettingsStore(disk, scope)
                var ran = false
                val queued = launch(start = CoroutineStart.UNDISPATCHED) {
                    assertTrue(runCatching { store.update { ran = true; it } }.isFailure)
                }
                gate.complete(Unit)
                val error = runCatching { store.awaitLoaded() }.exceptionOrNull()
                assertEquals(failure is CancellationException, error is CancellationException)
                assertTrue(error != null)
                queued.join()
                assertFalse(ran)
                assertTrue(runCatching { store.incrementLaunchCount() }.isFailure)
                assertTrue(runCatching { store.setLaunchCount(1) }.isFailure)
                assertEquals(0, writes.get())
                assertEquals(if (failure is IOException) 4 else 1, reads.get())
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    @Test
    fun `launch count writers wait for a successful load`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val opened = open(gate)
        val writers = listOf(
            launch(start = CoroutineStart.UNDISPATCHED) { opened.store.setLaunchCount(10) },
            launch(start = CoroutineStart.UNDISPATCHED) { opened.store.incrementLaunchCount() },
        )
        val premature = opened.disk.writes.get()
        gate.complete(Unit)
        writers.joinAll()
        assertEquals(0, premature)
        assertEquals(2, opened.disk.writes.get())
        opened.store.setLaunchCount(10)
        List(20) { launch(Dispatchers.Default) { opened.store.incrementLaunchCount() } }.joinAll()
        assertEquals(30, open().store.launchCountFlow.first())
    }

    @Test
    fun `typing faster than the disk can write loses no keystroke`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "") }
        opened.disk.writeDelayMillis = 20

        val typing = "hello world".map { char ->
            // 和输入框一样：在当前显示的值后面追加，不等上一次写盘
            val shown = store.settingsFlow.value.titlePrompt
            launch(start = CoroutineStart.UNDISPATCHED) {
                store.update { it.copy(titlePrompt = shown + char) }
            }.also { delay(5) }
        }
        typing.joinAll()

        assertEquals("hello world", store.settingsFlow.value.titlePrompt)
        assertEquals("hello world", reopened().titlePrompt)
    }

    @Test
    fun `resetting an oversized stored field shrinks it on disk and keeps the rest`() = runBlocking {
        val store = open().store
        val big = Lorebook(name = "big", description = "x".repeat(200_000))
        store.update { it.copy(lorebooks = listOf(big), titlePrompt = "kept") }
        val (key, chars) = store.largeStoredFieldsFlow(minChars = 100_000).first().single()
        assertEquals(SettingsStore.LOREBOOKS.name, key)
        assertTrue(chars >= 200_000)

        // 和安全模式一样：重启后的第一次写入就是清理
        val restarted = open().store
        restarted.resetStoredField(key)

        assertEquals(emptyList<Lorebook>(), restarted.settingsFlow.value.lorebooks)
        assertEquals(emptyList<Pair<String, Int>>(), restarted.largeStoredFieldsFlow(minChars = 100_000).first())
        val reloaded = reopened()
        assertEquals(emptyList<Lorebook>(), reloaded.lorebooks)
        assertEquals("kept", reloaded.titlePrompt)
    }

    @Test
    fun `concurrent updates are all applied`() = runBlocking {
        val store = open().store
        store.update { it.copy(webServerPort = 0) }

        (1..8).map {
            launch(Dispatchers.Default) {
                repeat(50) { store.update { it.copy(webServerPort = it.webServerPort + 1) } }
            }
        }.joinAll()

        assertEquals(400, store.settingsFlow.value.webServerPort)
        assertEquals(400, reopened().webServerPort)
    }

    @Test
    fun `changes made during a slow write are flushed in a single write`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        val first = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = 9001) } }
        while (opened.disk.writes.get() == 0) delay(1)
        val rest = (9002..9050).map { port ->
            launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = port) } }
        }
        gate.complete(Unit)
        (rest + first).joinAll()

        assertEquals(2, opened.disk.writes.get())
        assertEquals(9050, store.settingsFlow.value.webServerPort)
        assertEquals(9050, reopened().webServerPort)
    }

    @Test
    fun `fields that did not change are not rewritten`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "first") }
        // 绕过 store 直接改盘上的值：之后的写入如果把没变的字段也重写一遍，它就会被内存里的值盖回去
        opened.disk.edit { it[SettingsStore.OCR_PROMPT] = "on disk" }

        store.update { it.copy(titlePrompt = "second") }

        val stored = opened.disk.data.first()
        assertEquals("second", stored[SettingsStore.TITLE_PROMPT])
        assertEquals("on disk", stored[SettingsStore.OCR_PROMPT])
    }

    @Test
    fun `values repaired while loading are written back by the next update`() = runBlocking {
        // 盘上留着一个越界的下标，读盘时会被收回 0。它必须跟着下一次写入落盘，
        // 否则以后搜索服务变多、这个下标重新落在范围内时，重启后选中的服务会悄悄变掉
        open().disk.edit { it[SettingsStore.SEARCH_SELECTED] = 3 }
        val opened = open()
        val store = opened.store
        assertEquals(0, store.awaitLoaded().searchServiceSelected)

        store.update { it.copy(titlePrompt = "anything") }

        assertEquals(0, opened.disk.data.first()[SettingsStore.SEARCH_SELECTED])
    }

    @Test
    fun `objects that an update did not touch keep their identity`() = runBlocking {
        val store = open().store
        val before = store.awaitLoaded()

        store.update { it.copy(titlePrompt = "anything") }

        val after = store.settingsFlow.value
        assertSame(before.providers, after.providers)
        assertSame(before.assistants, after.assistants)
    }

    @Test
    fun `update issued before settings are loaded is applied on top of the stored settings`() = runBlocking {
        open().store.update { it.copy(titlePrompt = "custom") }

        val gate = CompletableDeferred<Unit>()
        val store = open(loadGate = gate).store
        val assistantId = DEFAULT_ASSISTANTS.last().id
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.selectAssistant(assistantId) }
        val loadedBeforeGate = !store.settingsFlow.value.init
        gate.complete(Unit)
        update.join()

        assertFalse(loadedBeforeGate)
        assertEquals("custom", store.settingsFlow.value.titlePrompt)
        assertEquals(assistantId, store.settingsFlow.value.assistantId)
        val stored = reopened()
        assertEquals("custom", stored.titlePrompt)
        assertEquals(assistantId, stored.assistantId)
    }

    @Test
    fun `first launch offers the built-in mode injection until the user removes it`() = runBlocking {
        val store = open().store
        assertEquals(DEFAULT_MODE_INJECTIONS, store.awaitLoaded().modeInjections)

        store.update { it.copy(modeInjections = emptyList()) }

        assertEquals(emptyList<Any>(), reopened().modeInjections)
    }

    @Test
    fun `a deleted built-in assistant stays deleted and the selection moves to a remaining one`() = runBlocking {
        val store = open().store
        val (removed, kept) = DEFAULT_ASSISTANTS
        store.awaitLoaded()
        store.selectAssistant(removed.id)

        store.update { settings -> settings.copy(assistants = settings.assistants.filter { it.id != removed.id }) }

        assertEquals(kept.id, store.settingsFlow.value.assistantId)
        val stored = reopened()
        assertEquals(listOf(kept.id), stored.assistants.map { it.id })
        assertEquals(kept.id, stored.assistantId)
    }

    @Test
    fun `removing every assistant brings back the built-in ones`() = runBlocking {
        val store = open().store
        store.awaitLoaded()

        store.update { it.copy(assistants = emptyList()) }

        assertEquals(DEFAULT_ASSISTANTS.map { it.id }, store.settingsFlow.value.assistants.map { it.id })
    }

    @Test fun `old google mode and explicit profile edits survive disk and staged backup restore`() = runBlocking {
        val old = """[{"type":"google","name":"legacy","gatewayCompatibility":true,"builtInToolCompatMode":"snake_case"}]"""
        val original = open()
        original.store.awaitLoaded()
        original.disk.edit { it[SettingsStore.PROVIDERS] = old }
        val legacy = reopened().providers.single() as ProviderSetting.Google
        assertEquals(ClientCompatProfile.ANTIGRAVITY, legacy.compatibility.profile)
        assertEquals(GoogleToolPolicy.MANUAL_EXCLUSIVE, legacy.compatibility.options.policy)
        val mixed = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED)
        val separate = GoogleToolOptions(GoogleToolPolicy.SEPARATE_REQUEST)
        val dsh = legacy.withToolOptions(mixed).copy(clientCompat = ClientCompatProfile.DSH, gatewayCompatibility = false)
        assertEquals(GoogleToolPolicy.MANUAL_EXCLUSIVE, dsh.compatibility.options.policy)
        val edited = dsh.withToolOptions(separate)
        val model = Model("wire", providerOverwrite = edited)
        val normal = edited.copy(clientCompat = null, models = listOf(model))
        open().store.update { it.copy(providers = listOf(normal)) }
        val saved = reopened()
        val restore = PendingRestore(temp.newFolder("staging"), File(temp.root, "db"), temp.root)
        val staging = restore.createStagingDirectory()
        File(staging, "settings.json").writeText(JsonInstant.encodeToString(saved))
        BackupManager.stageSettings(staging, JsonInstant)
        restore.publish(staging)
        val blank = open()
        blank.store.update { it.copy(providers = emptyList()) }
        assertTrue(restore.apply { raw ->
            blank.disk.edit { it.putSettings(JsonInstant.decodeFromString<Settings>(raw).normalized()) }
        })
        assertFalse(restore.apply { error("already restored") })
        for (read in listOf(saved, reopened())) {
            val owner = read.providers.single() as ProviderSetting.Google
            assertEquals(mixed.copy(encoding = GoogleToolEncoding.SNAKE_CASE), owner.compatibility.options)
            val actual = owner.models.single().providerOverwrite as ProviderSetting.Google
            assertEquals(separate, actual.compatibility.options)
            assertEquals(mixed, actual.copy(clientCompat = ClientCompatProfile.ANTIGRAVITY).compatibility.options)
            assertEquals(GoogleToolPolicy.MANUAL_EXCLUSIVE, actual.withToolOptions(null).compatibility.options.policy)
            assertEquals(owner.compatibility.options, actual.copy(clientCompat = null).compatibility.options)
        }
    }

    @Test
    fun `reopen preserves custom requests and account credentials on the selected providers`() = runBlocking {
        val model = Model(modelId = "example", customBodies = listOf(CustomBody("flag", JsonPrimitive(true))))
        val endpoint = ProviderSetting.OpenAI(
            models = listOf(model), baseUrl = "https://example.invalid/v2", apiKey = "fixture-key",
            customHeaders = listOf(CustomHeader("X-Test", "value")), chatCompletionsPath = "/custom/chat",
            useResponseApi = true, responsesPath = "/custom/responses",
        )
        val other = Model(modelId = "example")
        val account = ProviderSetting.ChatGPT(
            models = listOf(other), credential = OAuthCredential("fixture", "refresh", 12345, "account"),
        )
        val store = open().store
        store.update { it.copy(providers = listOf(endpoint, account)) }
        val settings = reopened()
        assertEquals(endpoint, model.findProvider(settings.providers))
        assertEquals(account, other.findProvider(settings.providers))
    }

    @Test
    fun `legacy model override survives ordinary edits and reopen while lookup strips nested models`() = runBlocking {
        val modelId = Uuid.parse("00000000-0000-4000-8000-000000000201")
        val parentId = Uuid.parse("00000000-0000-4000-8000-000000000202")
        val overrideId = Uuid.parse("00000000-0000-4000-8000-000000000203")
        val nested = Model(modelId = "legacy-nested")
        val override = ProviderSetting.OpenAI(
            id = overrideId,
            name = "Per-model gateway",
            apiKey = "model-secret",
            baseUrl = "https://model.example/v9",
            useResponseApi = true,
            models = listOf(nested),
        )
        val model = Model(id = modelId, modelId = "same-remote-name", displayName = "Before", providerOverwrite = override)
        val siblingId = Uuid.parse("00000000-0000-4000-8000-000000000205")
        val sibling = Model(id = siblingId, modelId = "same-remote-name", displayName = "Sibling")
        val parent = ProviderSetting.Claude(id = parentId, name = "Parent", models = listOf(model, sibling))
        val assistant = me.rerere.rikkahub.data.model.Assistant(
            id = Uuid.parse("00000000-0000-4000-8000-000000000204"), chatModelId = modelId,
        )
        val store = open().store
        store.update { it.copy(assistantId = assistant.id, assistants = listOf(assistant), providers = listOf(parent)) }

        val loaded = reopened()
        val loadedModel = loaded.providers.single().models.single { it.id == modelId }
        assertEquals(modelId, loadedModel.id)
        assertEquals("same-remote-name", loadedModel.modelId)
        assertEquals(override, loadedModel.providerOverwrite)
        assertEquals(modelId, loaded.assistants.single().chatModelId)
        assertTrue(loadedModel.findProvider(loaded.providers)!!.models.isEmpty())

        val editStore = open().store
        editStore.update { current ->
            val provider = current.providers.single()
            val edited = provider.models.single { it.id == modelId }.copy(displayName = "After")
            current.copy(providers = listOf(provider.editModel(edited)))
        }

        val restored = reopened()
        val restoredModel = restored.providers.single().models.single { it.id == modelId }
        val restoredSibling = restored.providers.single().models.single { it.id == siblingId }
        assertEquals(parentId, restored.providers.single().id)
        assertEquals(modelId, restoredModel.id)
        assertEquals("same-remote-name", restoredModel.modelId)
        assertEquals("After", restoredModel.displayName)
        assertEquals(overrideId, restoredModel.providerOverwrite?.id)
        assertEquals("model-secret", (restoredModel.providerOverwrite as ProviderSetting.OpenAI).apiKey)
        assertEquals("https://model.example/v9", (restoredModel.providerOverwrite as ProviderSetting.OpenAI).baseUrl)
        assertEquals(true, (restoredModel.providerOverwrite as ProviderSetting.OpenAI).useResponseApi)
        assertEquals(listOf(nested), restoredModel.providerOverwrite?.models)
        assertEquals(modelId, restored.assistants.single().chatModelId)
        assertEquals("same-remote-name", restoredSibling.modelId)
        assertEquals(null, restoredSibling.providerOverwrite)
        assertTrue(restoredModel.findProvider(restored.providers)!!.models.isEmpty())
        val overrideTarget = checkNotNull(restored.targetFor(restoredModel))
        assertEquals(overrideId, overrideTarget.setting.id)
        assertEquals("https://model.example/v9", (overrideTarget.setting as ProviderSetting.OpenAI).baseUrl)
        assertTrue(overrideTarget.setting.models.isEmpty())
        assertEquals(null, overrideTarget.model.providerOverwrite)
        val siblingTarget = checkNotNull(restored.targetFor(restoredSibling))
        assertEquals(parentId, siblingTarget.setting.id)
    }

    @Test
    fun `built-in providers are seeded only on first use and deletions survive reopen`() = runBlocking {
        val store = open().store
        store.awaitLoaded()
        val initial = DEFAULT_PROVIDERS.map { it.id }
        assertEquals(initial, store.settingsFlow.value.providers.map { it.id })
        val removed = DEFAULT_PROVIDERS.first { it.builtIn }
        store.update { settings -> settings.copy(providers = settings.providers.filterNot { it.id == removed.id }) }
        store.update { it.copy(titlePrompt = "unrelated edit") }
        assertEquals(initial - removed.id, store.settingsFlow.value.providers.map { it.id })
        assertEquals(initial - removed.id, reopened().providers.map { it.id })
    }

    @Test
    fun `settings are normalized as soon as they are updated`() = runBlocking {
        val store = open().store

        store.update {
            it.copy(providers = emptyList(), favoriteModels = listOf(Uuid.random()), searchServiceSelected = 5)
        }

        val settings = store.settingsFlow.value
        assertTrue(settings.providers.isEmpty())
        assertTrue(reopened().providers.isEmpty())
        assertEquals(emptyList<Uuid>(), settings.favoriteModels)
        assertEquals(0, settings.searchServiceSelected)
    }

    @Test
    fun `change is still written when its caller is cancelled`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        // 页面关闭时 viewModelScope 里还没写完的修改
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(titlePrompt = "kept") } }
        update.cancel()
        gate.complete(Unit)
        update.join()

        assertEquals("kept", reopened().titlePrompt)
    }
}

private class OpenedStore(file: File, loadGate: CompletableDeferred<Unit>?) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val disk = GatedDataStore(PreferenceDataStoreFactory.create(scope = scope) { file }, loadGate)
    val store = SettingsStore(disk, scope)

    suspend fun close() = scope.coroutineContext.job.cancelAndJoin()
}

// 可以卡住或拖慢读写的磁盘，用来确定地制造「内存已经改了、盘还没写完」的时刻
private class GatedDataStore(
    private val delegate: DataStore<Preferences>,
    private val loadGate: CompletableDeferred<Unit>?,
) : DataStore<Preferences> {
    val writes = AtomicInteger()

    @Volatile
    var writeGate: CompletableDeferred<Unit>? = null

    @Volatile
    var writeDelayMillis = 0L

    override val data: Flow<Preferences> = flow {
        loadGate?.await()
        emitAll(delegate.data)
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        writes.incrementAndGet()
        writeGate?.await()
        delay(writeDelayMillis)
        return delegate.updateData(transform)
    }
}
