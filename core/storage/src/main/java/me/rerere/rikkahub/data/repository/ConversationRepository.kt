package me.rerere.rikkahub.data.repository

import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.LightConversationEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.model.BindingProblem
import me.rerere.rikkahub.data.model.PresetDefaults
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.ai.context.readContext
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.computePreview
import me.rerere.rikkahub.data.model.forEachStoredParts
import me.rerere.rikkahub.service.toolArchiveIds
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

private const val TAG = "ConversationRepository"

class ConversationRepository internal constructor(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val originals: OriginalHistory,
    private val messageFtsManager: MessageFtsManager?,
    private val toolOutputStore: ToolOutputStore,
    private val transactionRunner: suspend (suspend () -> Any?) -> Any?,
) : me.rerere.rikkahub.service.ConversationDirectory {

    constructor(
        conversationDAO: ConversationDAO,
        messageNodeDAO: MessageNodeDAO,
        favoriteDAO: FavoriteDAO,
        database: AppDatabase,
        messageFtsManager: MessageFtsManager,
        toolOutputStore: ToolOutputStore,
    ) : this(
        conversationDAO = conversationDAO,
        messageNodeDAO = messageNodeDAO,
        favoriteDAO = favoriteDAO,
        originals = OriginalHistory(database = { database.openHelper.writableDatabase }),
        messageFtsManager = messageFtsManager,
        toolOutputStore = toolOutputStore,
        transactionRunner = { block -> database.withTransaction { block() } },
    )

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> runTransaction(block: suspend () -> T): T =
        transactionRunner { block() } as T

    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    override suspend fun assignmentReceipts(calls: Set<Uuid>) = runTransaction { originals.assignments(calls) }

    override suspend fun reportReceipts(orders: Set<InputOrigin.Assignment>) =
        runTransaction { originals.reports(orders) }

    suspend fun readQueue(id: Uuid) = runTransaction { originals.queued(id.toString()) }

    suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?) =
        runTransaction { originals.changeQueue(id.toString(), previous, next) }

    suspend fun hasFileReference(fileUrl: String): Boolean =
        fileUrl in referencedUploads(setOf(fileUrl))

    internal suspend fun referencedUploads(urls: Set<String>): Set<String> =
        if (urls.isEmpty()) emptySet() else runTransaction { originals.referencedUploads(urls) }

    suspend fun hasArchiveReference(conversationId: Uuid, archiveId: String): Boolean =
        runTransaction {
            val id = conversationId.toString()
            if (originals.contains(archiveId, id)) return@runTransaction true
            for (node in loadMessageNodesInTransaction(id, forIndex = true)) {
                node.forEachStoredParts { if (archiveId in it.toolArchiveIds()) return@runTransaction true }
            }
            false
        }

    internal suspend fun deleteToolArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean =
        toolOutputStore.deleteArchives(conversationId, archiveIds)

    internal suspend fun listToolArchiveIds(conversationId: Uuid): Set<String>? =
        toolOutputStore.listArchiveIds(conversationId)

    internal suspend fun deleteConversationToolArchives(conversationId: Uuid): Boolean =
        toolOutputStore.deleteConversation(conversationId)

    suspend fun hasCompleteReadableNodes(conversationId: Uuid): Boolean =
        runTransaction {
            loadMessageNodesInTransaction(conversationId.toString(), forIndex = true)
            true
        }

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        ).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    // Deliberately exclude nodes, previews, custom prompts and suggestions from this picker.
    override suspend fun diagnosticCandidates(observer: Uuid): List<Conversation> = withContext(Dispatchers.Default) {
        conversationDAO.diagnosticCandidates(observer.toString()).map { row ->
            Conversation(
                id = Uuid.parse(row.id), assistantId = Uuid.parse(row.assistantId), title = row.title,
                updateAt = Instant.ofEpochMilli(row.updateAt), messageNodes = emptyList(),
                config = storedConfig(row.config),
            )
        }
    }

    suspend fun getRecentConversations(limit: Int = 40): List<Conversation> =
        conversationDAO.getRecentConversations(limit).map { entity ->
            conversationEntityToConversation(entity, emptyList())
        }

    suspend fun getTitlesOfAssistant(assistantId: Uuid): Set<String> =
        conversationDAO.getTitlesOfAssistant(assistantId.toString()).toSet()

    override fun observeDirectory(): Flow<List<ConversationSummary>> = conversationDAO.observeDirectory()
        .map { rows -> rows.map { it.toSummary() } }

    fun directoryPaging(
        filter: ConversationFilter,
        sortOrder: ConversationSortOrder,
    ): Flow<PagingData<ConversationSummary>> = directoryPages {
        conversationDAO.directoryPaging(
            filter.folderKey, filter.assistantId?.toString(), "", sortOrder == ConversationSortOrder.CREATE_TIME,
        )
    }

    fun archivedPaging() = directoryPages(conversationDAO::archivedPaging)

    private fun directoryPages(
        source: () -> PagingSource<Int, LightConversationEntity>,
    ): Flow<PagingData<ConversationSummary>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false,
        ),
        pagingSourceFactory = source,
    ).flow.map { page -> page.map { it.toSummary() } }

    override suspend fun setArchived(id: Uuid, archived: Boolean) {
        if (archived) conversationDAO.archive(id.toString(), System.currentTimeMillis())
        else conversationDAO.restore(id.toString())
    }

    override suspend fun isArchived(id: Uuid) = conversationDAO.isArchived(id.toString())

    suspend fun directoryPage(
        filter: ConversationFilter,
        query: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.directoryPaging(filter.folderKey, filter.assistantId?.toString(), query, false),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { it.toSummary() },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getConversationById(uuid: Uuid): Conversation? = runTransaction {
        val entity = conversationDAO.getConversationById(uuid.toString()) ?: return@runTransaction null
        conversationEntityToConversation(entity, loadMessageNodesInTransaction(entity.id))
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun countConversationsByAssistant(): Map<Uuid, Int> {
        return conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { it to row.count }
        }.toMap()
    }

    suspend fun insertFork(sourceId: Uuid, fork: Conversation): Conversation {
        val archiveIds = fork.toolArchiveIds()
        toolOutputStore.copyReferenced(sourceId, fork.id, archiveIds)
        return try {
            insertConversation(fork)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                if (!runCatching { existsConversationById(fork.id) }.getOrDefault(true)) {
                    try {
                        toolOutputStore.deleteConversation(fork.id)
                    } catch (_: Exception) {
                    }
                }
            }
            throw e
        }
    }

    suspend fun insertConversation(conversation: Conversation): Conversation {
        val persisted = commitConversation(null, conversation).conversation
        reconcilePendingIndex(persisted.id.toString())
        return persisted
    }

    /** Only the session's committed snapshot (or its load-time recovery source) can authorize removal. */
    suspend fun commitConversation(
        previous: Conversation?,
        current: Conversation,
        rewriteKnown: Boolean = false,
        handoff: QueuedInput? = null,
    ): ConversationCommit = runTransaction {
        // Re-validate folder membership inside the SQLite write transaction so a concurrent
        // folder deletion cannot be undone by an in-flight flush, recovery write, or fork insert.
        val effectiveFolderId = current.folderId?.takeIf { conversationDAO.folderExists(it.toString()) }
        val persisted = if (effectiveFolderId == current.folderId) current else current.copy(folderId = effectiveFolderId)
        val id = persisted.id.toString()
        val header = conversationToConversationEntity(persisted)
        if (previous == null) {
            // Never promote an unexpected existing row to a trusted baseline or replace its children.
            conversationDAO.insert(header)
        } else {
            check(conversationDAO.update(header) == 1) { "Conversation disappeared before commit" }
        }
        // A changed directory requires a full baseline check before modifying any children.
        val full = rewriteKnown || previous != null &&
            (messageNodeDAO.lastPosition(id) ?: -1) != previous.messageNodes.lastIndex
        val writes = planNodeWrites(previous, persisted, rewriteKnown = full)
        if (previous != null) originals.validateDirectoryAndRemoveCandidates(previous, persisted, writes)
        writes.applyTo(messageNodeDAO, id) { removed ->
            favoriteDAO.deleteByRefKeys(removed.map { nodeFavoriteKey(id, it.toString()) })
        }
        val appended = originals.write(previous, persisted)
        if (handoff != null) {
            check(persisted.messageNodes.last().selectedId == handoff.id &&
                previous?.messageNodes?.none { it.selectedId == handoff.id } != false)
            originals.changeQueue(id, handoff, null, handoff = true)
        }
        val result = ConversationCommit(
            committedNodeIds = (writes.inserts.asSequence() + writes.updates.asSequence())
                .mapTo(appended.toMutableSet()) { Uuid.parse(it.id) },
            removedNodeIds = writes.removedNodeIds,
            conversation = persisted,
        )
        if (result.nodesChanged) messageFtsManager?.markPending(id)
        result
    }

    suspend fun hasPendingIndex(conversationId: String): Boolean =
        withContext(Dispatchers.IO) { messageFtsManager?.hasPendingIndex(conversationId) ?: false }

    /** Index the readable rows of one committed snapshot, never a stale session or an incomplete page scan. */
    suspend fun reconcilePendingIndex(id: String): Boolean = try {
        val fts = messageFtsManager ?: return true
        if (hasPendingIndex(id)) {
            runTransaction {
                // Another search, a subsequent commit or deletion may have won the writer lock.
                if (fts.hasPendingIndex(id)) {
                    val nodes = loadMessageNodesInTransaction(id, forIndex = true)
                    fts.indexConversationInTransaction(id, nodes)
                    fts.acknowledgeIndex(id)
                }
            }
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Search excludes pending conversations, so even failed removals cannot leak stale text.
        Log.w(TAG, "Message index repair deferred: ${e.javaClass.simpleName}")
        false
    }

    private suspend fun reconcilePendingIndexes() {
        val fts = messageFtsManager ?: return
        val pending = withContext(Dispatchers.IO) { fts.pendingConversationIds() }
        pending.forEach { reconcilePendingIndex(it) }
    }

    suspend fun deleteConversationRecord(conversation: Conversation) {
        val conversationId = conversation.id.toString()
        runTransaction {
            messageFtsManager?.deleteConversationInTransaction(conversationId)
            // 收藏表和会话没有外键，要单独删
            favoriteDAO.deleteNodeFavoritesOfConversation(conversationId)
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(conversationToConversationEntity(conversation))
        }
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ): List<MessageSearchResult> {
        val fts = checkNotNull(messageFtsManager)
        reconcilePendingIndexes()
        return fts.search(keyword, sort, assistantId?.let { listOf(it.toString()) })
    }

    /** Search tool shared by normal requests and memory consolidation, never the user's search UI. */
    // Recheck access while a batch is running without reading all message bodies per step.
    suspend fun memorySourceCurrent(source: Conversation): Boolean {
        val row = conversationDAO.getConversationById(source.id.toString()) ?: return false
        return row.assistantId == source.assistantId.toString() && row.dataScopeId == row.assistantId &&
            row.updateAt == source.updateAt.toEpochMilli() &&
            readContext(row.contextState).excludedMessages == source.contextState.excludedMessages &&
            storedConfig(row.config, row.originalConfig)?.bindingProblem == null
    }

    suspend fun searchMessagesForModel(
        keyword: String, assistantIds: Set<Uuid>, conversationIds: Set<Uuid>? = null,
    ): List<MessageSearchResult> {
        val fts = checkNotNull(messageFtsManager)
        reconcilePendingIndexes()
        return fts.search(keyword, assistantIds = assistantIds.map { it.toString() }, forModel = true,
            conversationIds = conversationIds?.map { it.toString() })
    }

    /** Per-conversation failures stay pending. Report them without crashing the search screen. */
    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Boolean {
        val fts = checkNotNull(messageFtsManager)
        val pending = fts.scheduleRebuild()
        var complete = true
        pending.forEachIndexed { index, id ->
            if (!reconcilePendingIndex(id)) complete = false
            onProgress(index + 1, pending.size)
        }
        return complete
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]", // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            dataScopeId = conversation.dataScopeId?.toString(),
            originalConfig = conversation.originalConfigForStorage(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            // [FORK-MERGE-POLICY: HOST-SHELL] Persist the sole host selection inside config + upstream surrogate sanitization.
            config = conversation.storedConfig(),
            contextState = JsonInstant.encodeToString(conversation.contextState).replaceLoneSurrogates(),
            preview = conversation.computePreview().replaceLoneSurrogates(),
        )
    }

    override suspend fun updatePinStatus(conversationId: Uuid, isPinned: Boolean) {
        check(conversationDAO.updatePinStatus(conversationId.toString(), isPinned) == 1) {
            "Conversation disappeared before pin update"
        }
    }

    /** Text and activation are one edit, even when the text did not change. Do not write nodes. */
    override suspend fun updateConversationConfig(conversation: Conversation) {
        val count = conversationDAO.updateConfig(
            assistantId = conversation.assistantId.toString(),
            dataScopeId = conversation.dataScopeId?.toString(),
            originalConfig = conversation.originalConfigForStorage(),
            id = conversation.id.toString(),
            customSystemPrompt = conversation.customSystemPrompt.orEmpty(),
            config = conversation.storedConfig(),
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
        )
        check(count == 1) { "Conversation disappeared before configuration update" }
    }

    override suspend fun updateTitle(conversationId: Uuid, title: String) {
        check(conversationDAO.updateTitle(conversationId.toString(), title) == 1) {
            "Conversation disappeared before title update"
        }
    }

    suspend fun updateChatSuggestions(conversationId: Uuid, chatSuggestions: List<String>) {
        val encoded = JsonInstant.encodeToString(chatSuggestions).replaceLoneSurrogates()
        check(conversationDAO.updateChatSuggestions(conversationId.toString(), encoded) == 1) {
            "Conversation disappeared before suggestion update"
        }
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     * 目标文件夹不存在或会话不存在时返回 false，不写入失效归属。
     */
    override suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?): Boolean =
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        ) > 0

    override suspend fun folderExists(folderId: Uuid): Boolean =
        conversationDAO.folderExists(folderId.toString())

    suspend fun resolveLiveFolderId(conversationId: Uuid): Uuid? =
        conversationDAO.liveFolderId(conversationId.toString())
            ?.takeIf { it.isNotEmpty() }
            ?.let(Uuid::parse)

    private fun LightConversationEntity.toSummary() = ConversationSummary(
        id = Uuid.parse(id),
        assistantId = Uuid.parse(assistantId),
        title = title,
        isPinned = isPinned,
        createAt = Instant.ofEpochMilli(createAt),
        updateAt = Instant.ofEpochMilli(updateAt),
        folderId = folderId.takeIf { it.isNotEmpty() }?.let(Uuid::parse),
        preview = preview,
    )

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> =
        runTransaction { loadMessageNodesInTransaction(conversationId) }

    private suspend fun loadMessageNodesInTransaction(
        conversationId: String,
        forIndex: Boolean = false,
    ): List<MessageNode> {
        val favoriteNodeIds = if (forIndex) emptySet() else favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()
        return readConversationNodes(favoriteNodeIds, originals.read(conversationId)) { limit, offset ->
            messageNodeDAO.getNodesOfConversationPaged(conversationId, limit, offset)
        }
    }
}

data class ConversationPageResult(
    val items: List<ConversationSummary>,
    val nextOffset: Int?,
)

fun Conversation.storedConfig() = config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() }.orEmpty()

// Older apps could already have rewritten a corrupt config into this empty, restricted snapshot.
private val damagedPlaceholder = ConversationConfig(defaults = PresetDefaults(emptyList()))
private val emptyConfig = ConversationConfig()
private val configFields = ConversationConfig.serializer().descriptor.elementNames.toSet()

fun storedConfig(raw: String, original: String? = null): ConversationConfig? {
    if (raw.isEmpty()) return null
    val decoded = try {
        JsonInstant.decodeFromString<ConversationConfig>(raw).takeUnless { config ->
            // An unrelated object also decodes successfully because all the fields have defaults.
            config == emptyConfig && JsonInstant.parseToJsonElement(raw).jsonObject.keys.none { it in configFields }
        }
    } catch (_: IllegalArgumentException) {
        null
    }
    val oldDamage = decoded == damagedPlaceholder && !original.isNullOrEmpty() &&
        storedConfig(original)?.bindingProblem == BindingProblem.DAMAGED_CONFIG
    if (decoded?.bindingProblem == BindingProblem.DAMAGED_CONFIG) {
        // Only a user's explicit model repair can survive this restricted state, never a grant.
        return damagedPlaceholder.copy(bindingProblem = BindingProblem.DAMAGED_CONFIG,
            overrides = damagedPlaceholder.overrides.copy(model = decoded.overrides.model, providerId = decoded.overrides.providerId))
    }
    if (decoded == null || oldDamage) {
        return damagedPlaceholder.copy(bindingProblem = BindingProblem.DAMAGED_CONFIG)
    }
    return decoded
}

fun conversationEntityToConversation(
    conversationEntity: ConversationEntity,
    messageNodes: List<MessageNode>
): Conversation {
    val raw = conversationEntity.config
    val parsedConfig = storedConfig(raw, conversationEntity.originalConfig)
    val damaged = parsedConfig?.bindingProblem == BindingProblem.DAMAGED_CONFIG
    return Conversation(
        id = Uuid.parse(conversationEntity.id),
        title = conversationEntity.title,
        messageNodes = messageNodes,
        createAt = Instant.ofEpochMilli(conversationEntity.createAt),
        updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
        assistantId = Uuid.parse(conversationEntity.assistantId),
        dataScopeId = conversationEntity.dataScopeId?.let(Uuid::parseOrNull)?.takeUnless { damaged },
        originalConfig = conversationEntity.originalConfig ?: raw.takeIf { parsedConfig?.role == null },
        chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
        isPinned = conversationEntity.isPinned,
        customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
        modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
        lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
        workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
        folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        // Keep the transcript readable but never redirect a malformed selection to a default model.
        config = parsedConfig,
        contextState = readContext(conversationEntity.contextState),
        preview = conversationEntity.preview,
    )
}
