package me.rerere.rikkahub.service

import androidx.paging.PagingSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.createSettingsDataStore
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.ConversationDayCount
import me.rerere.rikkahub.data.db.dao.TEST_DELETE_FOLDER_QUERY as DELETE_FOLDER_QUERY
import me.rerere.rikkahub.data.db.dao.testFolderKey
import me.rerere.rikkahub.data.db.dao.TEST_DIRECTORY_QUERY as DIRECTORY_QUERY
import me.rerere.rikkahub.data.db.dao.DiagnosticCandidateRow
import me.rerere.rikkahub.data.db.dao.TEST_FOLDER_EXISTS_QUERY as FOLDER_EXISTS_QUERY
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.TEST_LIVE_FOLDER_ID_QUERY as LIVE_FOLDER_ID_QUERY
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.ProjectDAO
import me.rerere.rikkahub.data.db.dao.TEST_UNFILE_CONVERSATIONS_QUERY as UNFILE_CONVERSATIONS_QUERY
import me.rerere.rikkahub.data.db.dao.TEST_UPDATE_FOLDER_ID_QUERY as UPDATE_FOLDER_ID_QUERY
import me.rerere.rikkahub.data.db.dao.AssistantConversationCount
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.ProjectEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.db.entity.LightConversationEntity
import me.rerere.rikkahub.data.repository.sqliteRepository
import me.rerere.rikkahub.data.repository.sqliteBridge
import me.rerere.rikkahub.data.ai.context.encodedOriginal
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.uuid.Uuid

class FolderMembershipConsistencyTest {
    internal class SqliteFolderHarness(
        private val tempDir: File,
        private val file: File? = null,
        encoded: MutableList<Uuid>? = null,
    ) : AutoCloseable {
        val connection: Connection = DriverManager.getConnection("jdbc:sqlite:${file?.absolutePath ?: ":memory:"}")
        // The production service writes from multiple coroutines. Only the transaction's
        // own context may re-enter this one SQLite connection, not another IO worker.
        var integrityScans = 0
        private val transaction = ThreadLocal<Boolean>()
        val inTransaction get() = transaction.get() == true
        private val dbMutex = Mutex()
        private val projectsFlow = MutableStateFlow<List<ProjectEntity>>(emptyList())

        val toolOutputStore = ToolOutputStore.inDirectory(File(tempDir, "tool_outputs"))

        init {
            connection.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
            if (file == null || file.length() == 0L) installSchema(43)
        }

        internal fun installSchema(version: Int, only: String? = null) {
            val schema = File("../core/storage/schemas/me.rerere.rikkahub.data.db.AppDatabase/$version.json")
            val db = JsonInstant.parseToJsonElement(schema.readText()).jsonObject.getValue("database").jsonObject
            connection.createStatement().use { statement ->
                for (entity in db.getValue("entities").jsonArray) {
                    val table = entity.jsonObject.getValue("tableName").jsonPrimitive.content
                    if (only != null && only != table) continue
                    for (part in listOf(entity) + entity.jsonObject["indices"]?.jsonArray.orEmpty()) {
                        val sql = part.jsonObject.getValue("createSql").jsonPrimitive.content
                        statement.execute(sql.replace("\${TABLE_NAME}", table))
                    }
                }
                statement.execute("PRAGMA user_version = $version")
            }
        }

        suspend fun <T> runInTransaction(block: suspend () -> T): T {
            if (inTransaction) return block()
            return dbMutex.withLock {
                connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                try {
                    val result = kotlinx.coroutines.withContext(transaction.asContextElement(true)) { block() }
                    connection.createStatement().use { it.execute("COMMIT") }
                    result
                } catch (e: Throwable) {
                    try {
                        connection.createStatement().use { it.execute("ROLLBACK") }
                    } catch (_: Exception) {
                    }
                    throw e
                }
            }
        }

        private suspend fun <T> runSql(block: () -> T): T =
            if (inTransaction) block() else dbMutex.withLock { block() }

        private fun queryProjectsLocked(): List<ProjectEntity> =
            connection.prepareStatement(
                "SELECT id, name, sort_index, create_at, workspace_id, default_assistant_id, system_prompt " +
                    "FROM conversation_folder ORDER BY sort_index, create_at, id"
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                ProjectEntity(
                                    id = rs.getString("id"),
                                    name = rs.getString("name"),
                                    sortIndex = rs.getInt("sort_index"),
                                    createAt = rs.getLong("create_at"),
                                    workspaceId = rs.getString("workspace_id"),
                                    defaultAssistantId = rs.getString("default_assistant_id"),
                                    systemPrompt = rs.getString("system_prompt"),
                                )
                            )
                        }
                    }
                }
            }

        private fun readConversationLocked(id: String): ConversationEntity? =
            connection.prepareStatement("SELECT * FROM ConversationEntity WHERE id = ?").use { stmt ->
                stmt.setString(1, id)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    ConversationEntity(
                        id = rs.getString("id"),
                        assistantId = rs.getString("assistant_id"),
                        title = rs.getString("title"),
                        nodes = rs.getString("nodes"),
                        createAt = rs.getLong("create_at"),
                        updateAt = rs.getLong("update_at"),
                        chatSuggestions = rs.getString("suggestions"),
                        isPinned = rs.getInt("is_pinned") != 0,
                        customSystemPrompt = rs.getString("custom_system_prompt"),
                        modeInjectionIds = rs.getString("mode_injection_ids"),
                        lorebookIds = rs.getString("lorebook_ids"),
                        workspaceCwd = rs.getString("workspace_cwd"),
                        folderId = rs.getString("folder_id"),
                        config = rs.getString("config"),
                        contextState = rs.getString("context_state"),
                        preview = rs.getString("preview"),
                        dataScopeId = rs.getString("data_scope_id"),
                        originalConfig = rs.getString("original_config"),
                    )
                }
            }

        val projectDao = object : ProjectDAO {
            override fun observeAll(): Flow<List<ProjectEntity>> = projectsFlow

            override suspend fun getById(id: String): ProjectEntity? = runSql {
                queryProjectsLocked().firstOrNull { it.id == id }
            }

            override suspend fun insert(project: ProjectEntity) {
                runSql {
                    connection.prepareStatement(
                        "INSERT INTO conversation_folder(id, name, sort_index, create_at, workspace_id, default_assistant_id, system_prompt) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?)"
                    ).use { stmt ->
                        stmt.setString(1, project.id)
                        stmt.setString(2, project.name)
                        stmt.setInt(3, project.sortIndex)
                        stmt.setLong(4, project.createAt)
                        stmt.setString(5, project.workspaceId)
                        stmt.setString(6, project.defaultAssistantId)
                        stmt.setString(7, project.systemPrompt)
                        stmt.executeUpdate()
                    }
                    projectsFlow.value = queryProjectsLocked()
                }
            }

            override suspend fun rename(id: String, name: String): Int = runSql {
                val updated = connection.prepareStatement("UPDATE conversation_folder SET name = ? WHERE id = ?").use { stmt ->
                    stmt.setString(1, name)
                    stmt.setString(2, id)
                    stmt.executeUpdate()
                }
                projectsFlow.value = queryProjectsLocked()
                updated
            }

            override suspend fun unfileConversations(id: String) {
                runSql {
                    val sql = UNFILE_CONVERSATIONS_QUERY.replace(":id", "?")
                    connection.prepareStatement(sql).use { stmt ->
                        stmt.setString(1, id)
                        stmt.executeUpdate()
                    }
                }
            }

            override suspend fun deleteById(id: String) {
                runSql {
                    val sql = DELETE_FOLDER_QUERY.replace(":id", "?")
                    connection.prepareStatement(sql).use { stmt ->
                        stmt.setString(1, id)
                        stmt.executeUpdate()
                    }
                }
            }

            override suspend fun delete(id: String) {
                runInTransaction {
                    unfileConversations(id)
                    deleteById(id)
                }
                runSql { projectsFlow.value = queryProjectsLocked() }
            }
        }

        val conversationDao = object : ConversationDAO {
            override suspend fun getConversationById(id: String): ConversationEntity? = runSql {
                readConversationLocked(id)
            }

            override suspend fun existsById(id: String): Boolean = runSql {
                readConversationLocked(id) != null
            }

            override suspend fun folderExists(folderId: String): Boolean = runSql {
                val sql = FOLDER_EXISTS_QUERY.replace(":folderId", "?")
                connection.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, folderId)
                    stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) != 0 }
                }
            }

            override suspend fun liveFolderId(id: String): String? = runSql {
                val sql = LIVE_FOLDER_ID_QUERY.replace(":id", "?")
                connection.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, id)
                    stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
            }

            override suspend fun insert(conversation: ConversationEntity) {
                runSql {
                    connection.prepareStatement(
                        """INSERT INTO ConversationEntity(
                            id, assistant_id, title, nodes, create_at, update_at, suggestions,
                            is_pinned, custom_system_prompt, mode_injection_ids, lorebook_ids,
                            workspace_cwd, folder_id, config, context_state, preview, data_scope_id, original_config
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
                    ).use { stmt ->
                        stmt.setString(1, conversation.id)
                        stmt.setString(2, conversation.assistantId)
                        stmt.setString(3, conversation.title)
                        stmt.setString(4, conversation.nodes)
                        stmt.setLong(5, conversation.createAt)
                        stmt.setLong(6, conversation.updateAt)
                        stmt.setString(7, conversation.chatSuggestions)
                        stmt.setInt(8, if (conversation.isPinned) 1 else 0)
                        stmt.setString(9, conversation.customSystemPrompt)
                        stmt.setString(10, conversation.modeInjectionIds)
                        stmt.setString(11, conversation.lorebookIds)
                        stmt.setString(12, conversation.workspaceCwd)
                        stmt.setString(13, conversation.folderId)
                        stmt.setString(14, conversation.config)
                        stmt.setString(15, conversation.contextState)
                        stmt.setString(16, conversation.preview)
                        stmt.setString(17, conversation.dataScopeId)
                        stmt.setString(18, conversation.originalConfig)
                        stmt.executeUpdate()
                    }
                }
            }

            override suspend fun update(conversation: ConversationEntity): Int = runSql {
                connection.prepareStatement(
                    """UPDATE ConversationEntity SET
                        assistant_id = ?, title = ?, nodes = ?, create_at = ?, update_at = ?,
                        suggestions = ?, is_pinned = ?, custom_system_prompt = ?, mode_injection_ids = ?,
                        lorebook_ids = ?, workspace_cwd = ?, folder_id = ?, config = ?,
                        context_state = ?, preview = ?, data_scope_id = ?, original_config = ?
                       WHERE id = ?"""
                ).use { stmt ->
                    stmt.setString(1, conversation.assistantId)
                    stmt.setString(2, conversation.title)
                    stmt.setString(3, conversation.nodes)
                    stmt.setLong(4, conversation.createAt)
                    stmt.setLong(5, conversation.updateAt)
                    stmt.setString(6, conversation.chatSuggestions)
                    stmt.setInt(7, if (conversation.isPinned) 1 else 0)
                    stmt.setString(8, conversation.customSystemPrompt)
                    stmt.setString(9, conversation.modeInjectionIds)
                    stmt.setString(10, conversation.lorebookIds)
                    stmt.setString(11, conversation.workspaceCwd)
                    stmt.setString(12, conversation.folderId)
                    stmt.setString(13, conversation.config)
                    stmt.setString(14, conversation.contextState)
                    stmt.setString(15, conversation.preview)
                    stmt.setString(16, conversation.dataScopeId)
                    stmt.setString(17, conversation.originalConfig)
                    stmt.setString(18, conversation.id)
                    stmt.executeUpdate()
                }
            }

            override suspend fun updateFolderId(id: String, folderId: String): Int = runSql {
                val sql = UPDATE_FOLDER_ID_QUERY
                    .replace(":folderId", "?")
                    .replace(":id", "?")
                connection.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, folderId)
                    stmt.setString(2, id)
                    stmt.setString(3, folderId)
                    stmt.setString(4, folderId)
                    stmt.executeUpdate()
                }
            }

            override suspend fun getTitlesOfAssistant(assistantId: String): List<String> = runSql {
                connection.prepareStatement("SELECT title FROM ConversationEntity WHERE assistant_id = ?").use { stmt ->
                    stmt.setString(1, assistantId)
                    stmt.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1)) }
                    }
                }
            }

            override suspend fun delete(conversation: ConversationEntity) {
                runSql {
                    connection.prepareStatement("DELETE FROM ConversationEntity WHERE id = ?").use {
                        it.setString(1, conversation.id)
                        check(it.executeUpdate() == 1)
                    }
                }
            }
            override suspend fun diagnosticCandidates(observer: String): List<DiagnosticCandidateRow> = error("unused")
            override suspend fun archive(id: String, archivedAt: Long) = error("unused")
            override suspend fun restore(id: String) = error("unused")
            override suspend fun isArchived(id: String): Boolean = false
            override fun archivedPaging(): PagingSource<Int, LightConversationEntity> = error("unused")
            override fun observeDirectory(): Flow<List<LightConversationEntity>> = error("unused")
            override fun directoryPaging(folderId: String?, assistantId: String?, query: String, sortByCreateTime: Boolean): PagingSource<Int, LightConversationEntity> = error("unused")
            override suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int): List<ConversationEntity> = error("unused")
            override suspend fun getRecentConversations(limit: Int): List<ConversationEntity> = error("unused")
            override fun getConversationFlowById(id: String): Flow<ConversationEntity?> = error("unused")
            override suspend fun getAllIds(): List<String> = error("unused")
            override suspend fun resetConversationNodes(id: String) = error("unused")
            override suspend fun deleteById(id: String) = error("unused")
            override suspend fun deleteAll() = error("unused")
            override suspend fun updatePinStatus(id: String, isPinned: Boolean) =
                updateMetadata("is_pinned", id, if (isPinned) "1" else "0")
            override suspend fun updateTitle(id: String, title: String) = updateMetadata("title", id, title)
            override suspend fun updateChatSuggestions(id: String, chatSuggestions: String) =
                updateMetadata("suggestions", id, chatSuggestions)

            private suspend fun updateMetadata(column: String, id: String, value: String) = runSql {
                connection.prepareStatement("UPDATE ConversationEntity SET $column = ? WHERE id = ?").use {
                    it.setString(1, value)
                    it.setString(2, id)
                    it.executeUpdate()
                }
            }
            override suspend fun updateConfig(
                assistantId: String, dataScopeId: String?, originalConfig: String?, id: String, config: String,
                customSystemPrompt: String, modeInjectionIds: String, lorebookIds: String, workspaceCwd: String,
            ): Int = runSql {
                connection.prepareStatement(
                    """UPDATE ConversationEntity SET assistant_id = ?, data_scope_id = ?,
                       original_config = COALESCE(original_config, ?), config = ?, custom_system_prompt = ?,
                       mode_injection_ids = ?, lorebook_ids = ?, workspace_cwd = ? WHERE id = ?"""
                ).use { stmt ->
                    listOf(assistantId, dataScopeId, originalConfig, config, customSystemPrompt,
                        modeInjectionIds, lorebookIds, workspaceCwd, id).forEachIndexed { i, value ->
                        stmt.setString(i + 1, value)
                    }
                    stmt.executeUpdate()
                }
            }
            override suspend fun countAll(): Int = error("unused")
            override suspend fun countByAssistant(): List<AssistantConversationCount> = error("unused")
            override suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount> = error("unused")
        }

        val messageNodeDao = object : MessageNodeDAO {
            override suspend fun getNodesOfConversationPaged(
                conversationId: String,
                limit: Int,
                offset: Int,
            ): List<MessageNodeEntity> = runSql {
                connection.prepareStatement(
                    "SELECT id, conversation_id, node_index, messages, select_index FROM message_node " +
                        "WHERE conversation_id = ? ORDER BY node_index ASC LIMIT ? OFFSET ?"
                ).use { stmt ->
                    stmt.setString(1, conversationId)
                    stmt.setInt(2, limit)
                    stmt.setInt(3, offset)
                    stmt.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    MessageNodeEntity(
                                        id = rs.getString("id"),
                                        conversationId = rs.getString("conversation_id"),
                                        nodeIndex = rs.getInt("node_index"),
                                        messages = rs.getString("messages"),
                                        selectIndex = rs.getInt("select_index"),
                                    )
                                )
                            }
                        }
                    }
                }
            }

            override suspend fun insertAll(nodes: List<MessageNodeEntity>) {
                runSql {
                    connection.prepareStatement(
                        "INSERT INTO message_node(id, conversation_id, node_index, messages, select_index) VALUES (?, ?, ?, ?, ?)"
                    ).use { stmt ->
                        for (node in nodes) {
                            stmt.setString(1, node.id)
                            stmt.setString(2, node.conversationId)
                            stmt.setInt(3, node.nodeIndex)
                            stmt.setString(4, node.messages)
                            stmt.setInt(5, node.selectIndex)
                            stmt.executeUpdate()
                        }
                    }
                }
            }

            override suspend fun updateInConversation(
                conversationId: String,
                id: String,
                position: Int,
                messages: String,
                selection: Int,
            ): Int = runSql {
                connection.prepareStatement(
                    "UPDATE message_node SET node_index = ?, messages = ?, select_index = ? " +
                        "WHERE id = ? AND conversation_id = ?"
                ).use { stmt ->
                    stmt.setInt(1, position)
                    stmt.setString(2, messages)
                    stmt.setInt(3, selection)
                    stmt.setString(4, id)
                    stmt.setString(5, conversationId)
                    stmt.executeUpdate()
                }
            }

            override suspend fun deleteInConversation(conversationId: String, ids: List<String>): Int = runSql {
                if (ids.isEmpty()) return@runSql 0
                val placeholders = ids.joinToString(",") { "?" }
                connection.prepareStatement(
                    "DELETE FROM message_node WHERE conversation_id = ? AND id IN ($placeholders)"
                ).use { stmt ->
                    stmt.setString(1, conversationId)
                    ids.forEachIndexed { idx, value -> stmt.setString(idx + 2, value) }
                    stmt.executeUpdate()
                }
            }

            override suspend fun lastPosition(conversationId: String): Int? = runSql {
                connection.prepareStatement("SELECT MAX(node_index) FROM message_node WHERE conversation_id = ?").use { stmt ->
                    stmt.setString(1, conversationId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            val value = rs.getInt(1)
                            if (rs.wasNull()) null else value
                        } else null
                    }
                }
            }

            override suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity> = error("unused")
            override suspend fun insert(node: MessageNodeEntity) = error("unused")
            override suspend fun update(node: MessageNodeEntity) = error("unused")
            override suspend fun deleteByConversation(conversationId: String) = error("unused")
            override suspend fun deleteById(nodeId: String) = error("unused")
            override suspend fun countAll(): Int = error("unused")
        }

        val favoriteDao = object : FavoriteDAO {
            override suspend fun ownsNode(conversationId: String, nodeId: String): Boolean = runSql {
                connection.prepareStatement("SELECT 1 FROM message_node WHERE conversation_id = ? AND id = ?").use {
                    it.setString(1, conversationId)
                    it.setString(2, nodeId)
                    it.executeQuery().use { rows -> rows.next() }
                }
            }
            override suspend fun upsert(favorite: FavoriteEntity) {}
            override fun listAll(): Flow<List<FavoriteEntity>> = error("unused")
            override fun listByType(type: String): Flow<List<FavoriteEntity>> = error("unused")
            override suspend fun getRefKeysByType(type: String): List<String> = emptyList()
            override suspend fun getFavoriteNodeIdsOfConversation(conversationId: String): List<String> = emptyList()
            override suspend fun deleteNodeFavoritesOfConversation(conversationId: String): Int = 0
            override suspend fun deleteByRefKeys(refKeys: List<String>): Int = 0
            override suspend fun getByRefKey(refKey: String): FavoriteEntity? = null
            override suspend fun existsByRefKey(refKey: String): Boolean = false
            override suspend fun deleteByRefKey(refKey: String): Int = 0
            override suspend fun deleteById(id: String): Int = 0
        }

        val projectRepo = ProjectRepository(projectDao)
        val conversationRepo = sqliteRepository(
            conversationDAO = conversationDao,
            messageNodeDAO = messageNodeDao,
            favoriteDAO = favoriteDao,
            database = { sqliteBridge() },
            encode = {
                encoded?.add(it.id)
                it.encodedOriginal()
            },
            toolOutputStore = toolOutputStore,
            transactionRunner = { block -> runInTransaction { block() } },
        )

        val store = object : ConversationStore {

            override suspend fun read(id: Uuid) = conversationRepo.getConversationById(id)
            override suspend fun saveConfiguration(current: Conversation) = conversationRepo.updateConversationConfig(current)

            override suspend fun reconcileFolder(conversation: Conversation, existsInDatabase: Boolean): Uuid? =
                if (existsInDatabase) {
                    conversationRepo.resolveLiveFolderId(conversation.id)
                } else {
                    conversation.folderId?.takeIf { conversationRepo.folderExists(it) }
                }

            override suspend fun readQueue(id: Uuid) = conversationRepo.readQueue(id)

            override suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?) =
                conversationRepo.changeQueue(id, previous, next)

            override suspend fun write(request: ConversationWrite): Conversation {
                request.beforeCommit?.invoke()
                return conversationRepo.commitConversation(request.previous, request.current,
                    rewriteKnown = request.reason == ConversationWriteReason.RECOVERY, handoff = request.handoff).conversation
            }

            override suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences) = true
        }

        suspend fun directoryIds(filter: ConversationFilter): List<String> = runSql {
            val sql = DIRECTORY_QUERY
                .replace(":folderId", "?")
                .replace(":assistantId", "?")
                .replace(":query", "?")
                .replace(":sortByCreateTime", "?")
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, filter.testFolderKey)
                stmt.setString(2, filter.testFolderKey)
                stmt.setString(3, filter.assistantId?.toString())
                stmt.setString(4, filter.assistantId?.toString())
                stmt.setString(5, "")
                stmt.setString(6, "")
                stmt.setBoolean(7, false)
                stmt.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString("id")) }
                }
            }
        }

        suspend fun rawFolderId(conversationId: Uuid): String? = runSql {
            readConversationLocked(conversationId.toString())?.folderId
        }

        suspend fun execSql(sql: String) = runSql {
            connection.createStatement().use { it.execute(sql) }
        }

        override fun close() {
            connection.close()
            if (file == null) tempDir.deleteRecursively()
        }
    }

    private fun inputNode(message: UIMessage) = MessageNode(candidates = listOf(
        HistoryCandidate.input(HistoryInput(InputOrigin.User, message.parts, id = message.id)),
    ))

    private fun newHarness(): SqliteFolderHarness =
        SqliteFolderHarness(Files.createTempDirectory("folder-consistency").toFile())

    @Test
    fun `deleteFolder concurrent with conversation load does not block and prevents stale folderId write-back`() = runTest {
        newHarness().use { harness ->
            val settings = SettingsStore(
                createSettingsDataStore(File(Files.createTempDirectory("settings").toFile(), "s.json"), backgroundScope),
                backgroundScope,
            )
            val folder = Project(name = "Work")
            harness.projectRepo.create(folder)
            val chatId = Uuid.random()
            val stored = Conversation.ofId(chatId, messages = listOf(inputNode(UIMessage.user("hello"))))
                .copy(title = "Chat", folderId = folder.id)
            harness.conversationRepo.insertConversation(stored)

            val sessionManager = ConversationSessionManager(
                scope = backgroundScope,
                store = harness.store,
                createInitialConversation = { Conversation.ofId(it) },
                onGenerationFinished = { _, _ -> },
            )
            val controller = ConversationMetadataController(
                catalog = SettingsSource(settings),
                conversationStore = harness.conversationRepo,
                deleteFolderRow = { harness.projectRepo.delete(it) },
                requestHost = { error("Unexpected host access") },
                revoke = { _, _ -> },
                sessionManager = sessionManager,
                withLoadedSession = { id, createIfMissing, block ->
                    sessionManager.withSession(id) { session ->
                        session.initialize(
                            load = { harness.conversationRepo.getConversationById(id) },
                            create = {
                                if (!createIfMissing) error("not found")
                                Conversation.ofId(id)
                            },
                        )
                        block(session)
                    }
                },
            )

            // Acquire session and begin initialize; pause after reading header (with folderId = folder.id).
            val headerLoaded = CompletableDeferred<Unit>()
            val resumeLoad = CompletableDeferred<Unit>()
            val session = sessionManager.acquire(chatId)
            val initJob = launch(start = CoroutineStart.UNDISPATCHED) {
                session.initialize(load = {
                    val snapshot = harness.conversationRepo.getConversationById(chatId)
                    assertEquals(folder.id, snapshot?.folderId)
                    headerLoaded.complete(Unit)
                    resumeLoad.await()
                    snapshot
                })
            }
            headerLoaded.await()

            // Deleting the folder while conversation load is in flight must complete without waiting on resumeLoad.
            controller.deleteFolder(folder.id)
            assertFalse(harness.conversationRepo.folderExists(folder.id))
            assertEquals("", harness.rawFolderId(chatId))

            // Finish initialization; session must reconcile the deleted folder before publishing.
            resumeLoad.complete(Unit)
            initJob.join()
            assertNull(session.committed.value.folderId)
            assertNull(session.revisions.value.conversation.folderId)

            // Subsequent full-row flush must NOT restore the deleted folderId into SQLite.
            session.update { it.copy(title = "Edited after folder delete") }
            session.flush()
            assertNull(session.committed.value.folderId)
            assertNull(session.revisions.value.conversation.folderId)
            assertEquals("", harness.rawFolderId(chatId))
            assertEquals(listOf(chatId.toString()), harness.directoryIds(ConversationFilter(ProjectScope.All)))
            assertEquals(listOf(chatId.toString()), harness.directoryIds(ConversationFilter(ProjectScope.Unfiled)))
            assertTrue(harness.directoryIds(ConversationFilter(ProjectScope.InProject(folder.id))).isEmpty())
            sessionManager.release(chatId)
        }
    }

    @Test
    fun `deleteFolder concurrent with draft initialization and first save keeps draft unfiled`() = runTest {
        newHarness().use { harness ->
            val settings = SettingsStore(
                createSettingsDataStore(File(Files.createTempDirectory("settings").toFile(), "s.json"), backgroundScope),
                backgroundScope,
            )
            val folder = Project(name = "DraftFolder")
            harness.projectRepo.create(folder)
            val sessionManager = ConversationSessionManager(
                scope = backgroundScope,
                store = harness.store,
                createInitialConversation = { Conversation.ofId(it) },
                onGenerationFinished = { _, _ -> },
            )
            val controller = ConversationMetadataController(
                catalog = SettingsSource(settings),
                conversationStore = harness.conversationRepo,
                deleteFolderRow = { harness.projectRepo.delete(it) },
                requestHost = { error("Unexpected host access") },
                revoke = { _, _ -> },
                sessionManager = sessionManager,
                withLoadedSession = { id, _, block ->
                    sessionManager.withSession(id) { block(it) }
                },
            )

            // Case 1: draft already initialized (not yet in DB) when folder is deleted.
            val draftAId = Uuid.random()
            val draftA = sessionManager.acquire(draftAId)
            draftA.initialize(
                load = { null },
                create = { Conversation.ofId(draftAId).copy(folderId = folder.id) },
            )
            assertEquals(folder.id, draftA.committed.value.folderId)
            val initialDraftSeq = draftA.revisions.value.commitSeq

            // Case 2: draft B took folder snapshot before initialize published, paused before completion.
            val draftBId = Uuid.random()
            val draftB = sessionManager.acquire(draftBId)
            val draftBCreated = CompletableDeferred<Unit>()
            val resumeDraftB = CompletableDeferred<Unit>()
            val initDraftB = launch(start = CoroutineStart.UNDISPATCHED) {
                draftB.initialize(
                    load = { null },
                    create = {
                        val candidate = Conversation.ofId(draftBId).copy(folderId = folder.id)
                        draftBCreated.complete(Unit)
                        resumeDraftB.await()
                        candidate
                    },
                )
            }
            draftBCreated.await()

            controller.deleteFolder(folder.id)

            // Unsaved draft A clears folderId in committed without falsely advancing DB commitSeq.
            assertNull(draftA.committed.value.folderId)
            assertEquals(initialDraftSeq, draftA.revisions.value.commitSeq)

            // First save of draft A writes unfiled row to SQLite.
            draftA.update { it.copy(title = "First save A") }
            draftA.flush()
            assertEquals("", harness.rawFolderId(draftAId))
            assertNull(draftA.revisions.value.conversation.folderId)

            // Draft B finishes initialize and saves as unfiled as well.
            resumeDraftB.complete(Unit)
            initDraftB.join()
            assertNull(draftB.committed.value.folderId)
            draftB.update { it.copy(title = "First save B") }
            draftB.flush()
            assertEquals("", harness.rawFolderId(draftBId))

            val unfiled = harness.directoryIds(ConversationFilter(ProjectScope.Unfiled)).toSet()
            assertEquals(setOf(draftAId.toString(), draftBId.toString()), unfiled)
            sessionManager.release(draftAId)
            sessionManager.release(draftBId)
        }
    }

    @Test
    fun `deleteFolder concurrent with fork file copy does not block and fork lands unfiled`() = runTest {
        newHarness().use { harness ->
            val settings = SettingsStore(
                createSettingsDataStore(File(Files.createTempDirectory("settings").toFile(), "s.json"), backgroundScope),
                backgroundScope,
            )
            val folder = Project(name = "ForkFolder")
            harness.projectRepo.create(folder)
            val sourceMsg = UIMessage.user("branch point")
            val sourceId = Uuid.random()
            val source = Conversation.ofId(sourceId, messages = listOf(inputNode(sourceMsg)))
                .copy(title = "Original", folderId = folder.id)
            harness.conversationRepo.insertConversation(source)

            val sessionManager = ConversationSessionManager(
                scope = backgroundScope,
                store = harness.store,
                createInitialConversation = { Conversation.ofId(it) },
                onGenerationFinished = { _, _ -> },
            )
            val controller = ConversationMetadataController(
                catalog = SettingsSource(settings),
                conversationStore = harness.conversationRepo,
                deleteFolderRow = { harness.projectRepo.delete(it) },
                requestHost = { error("Unexpected host access") },
                revoke = { _, _ -> },
                sessionManager = sessionManager,
                withLoadedSession = { id, _, block -> sessionManager.withSession(id) { block(it) } },
            )

            // Source session is loaded in folder.
            val sourceSession = sessionManager.acquire(sourceId)
            sourceSession.initialize(load = { harness.conversationRepo.getConversationById(sourceId) })
            assertEquals(folder.id, sourceSession.committed.value.folderId)

            // Fork takes source snapshot, then pauses during slow file/archive copy without holding global locks.
            val snapshotTaken = CompletableDeferred<Unit>()
            val resumeForkCopy = CompletableDeferred<Unit>()
            val forkDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                val snap = sourceSession.committed.value
                snapshotTaken.complete(Unit)
                resumeForkCopy.await()
                val candidate = checkNotNull(snap.fork(sourceMsg.id, existingTitles = setOf(snap.title), copyFile = { it }))
                assertEquals(folder.id, candidate.folderId)
                harness.conversationRepo.insertFork(snap.id, candidate)
            }
            snapshotTaken.await()

            // Deleting the folder must proceed immediately without waiting on fork copy.
            controller.deleteFolder(folder.id)
            assertNull(sourceSession.committed.value.folderId)
            assertEquals("", harness.rawFolderId(sourceId))

            // Resume fork insert; SQLite commit must drop the deleted folderId and return persisted snapshot.
            resumeForkCopy.complete(Unit)
            val persistedFork = forkDeferred.await()
            assertNull(persistedFork.folderId)
            assertEquals("", harness.rawFolderId(persistedFork.id))

            val unfiled = harness.directoryIds(ConversationFilter(ProjectScope.Unfiled)).toSet()
            assertEquals(setOf(sourceId.toString(), persistedFork.id.toString()), unfiled)
            assertTrue(harness.directoryIds(ConversationFilter(ProjectScope.InProject(folder.id))).isEmpty())
            sessionManager.release(sourceId)
        }
    }

    @Test
    fun `deleteFolder SQLite rollback leaves DB session committed and acknowledged revisions intact`() = runTest {
        newHarness().use { harness ->
            val settings = SettingsStore(
                createSettingsDataStore(File(Files.createTempDirectory("settings").toFile(), "s.json"), backgroundScope),
                backgroundScope,
            )
            val folder = Project(name = "Protected")
            harness.projectRepo.create(folder)
            val chatId = Uuid.random()
            val stored = Conversation.ofId(chatId, messages = listOf(inputNode(UIMessage.user("hi"))))
                .copy(title = "Keep me", folderId = folder.id)
            harness.conversationRepo.insertConversation(stored)

            val sessionManager = ConversationSessionManager(
                scope = backgroundScope,
                store = harness.store,
                createInitialConversation = { Conversation.ofId(it) },
                onGenerationFinished = { _, _ -> },
            )
            val controller = ConversationMetadataController(
                catalog = SettingsSource(settings),
                conversationStore = harness.conversationRepo,
                deleteFolderRow = { harness.projectRepo.delete(it) },
                requestHost = { error("Unexpected host access") },
                revoke = { _, _ -> },
                sessionManager = sessionManager,
                withLoadedSession = { id, _, block -> sessionManager.withSession(id) { block(it) } },
            )

            val session = sessionManager.acquire(chatId)
            session.initialize(load = { harness.conversationRepo.getConversationById(chatId) })
            val beforeSeq = session.revisions.value.commitSeq
            assertEquals(folder.id, session.committed.value.folderId)
            assertEquals(folder.id, session.revisions.value.conversation.folderId)

            // Inject a SQLite failure after UNFILE_CONVERSATIONS_QUERY when deleting the folder row.
            harness.execSql(
                """CREATE TRIGGER fail_delete_folder BEFORE DELETE ON conversation_folder
                   BEGIN SELECT RAISE(ABORT, 'injected_delete_failure'); END"""
            )

            val failure = runCatching { controller.deleteFolder(folder.id) }.exceptionOrNull()
            assertTrue("Expected SQLite failure, got $failure", failure is SQLException)

            // Transaction rolled back: DB, session committed, and acknowledged revisions must all stay in folder.
            assertTrue(harness.conversationRepo.folderExists(folder.id))
            assertEquals(folder.id.toString(), harness.rawFolderId(chatId))
            assertEquals(listOf(chatId.toString()), harness.directoryIds(ConversationFilter(ProjectScope.InProject(folder.id))))
            assertTrue(harness.directoryIds(ConversationFilter(ProjectScope.Unfiled)).isEmpty())
            assertEquals(folder.id, session.committed.value.folderId)
            assertEquals(folder.id, session.revisions.value.conversation.folderId)
            assertEquals(beforeSeq, session.revisions.value.commitSeq)

            // Now add a dirty uncommitted edit, remove the trigger, and delete the folder cleanly.
            val dirtyMsg = UIMessage.user("unsaved follow-up")
            session.update { it.copy(messageNodes = it.messageNodes + inputNode(dirtyMsg)) }
            harness.execSql("DROP TRIGGER fail_delete_folder")
            controller.deleteFolder(folder.id)

            // DB deleted folder & unfiled chat; session committed cleared folderId while preserving dirty message;
            // acknowledged revision advanced folderId to null WITHOUT prematurely acknowledging the dirty message.
            assertFalse(harness.conversationRepo.folderExists(folder.id))
            assertEquals("", harness.rawFolderId(chatId))
            assertNull(session.committed.value.folderId)
            assertEquals(2, session.committed.value.messageNodes.size)
            assertNull(session.revisions.value.conversation.folderId)
            assertEquals(1, session.revisions.value.conversation.messageNodes.size)
            assertEquals(beforeSeq + 1, session.revisions.value.commitSeq)

            // Next flush persists the dirty message with folder_id = '' and acknowledges it.
            session.flush()
            assertEquals("", harness.rawFolderId(chatId))
            assertEquals(2, session.revisions.value.conversation.messageNodes.size)
            assertNull(session.revisions.value.conversation.folderId)
            assertEquals(listOf(chatId.toString()), harness.directoryIds(ConversationFilter(ProjectScope.Unfiled)))
            sessionManager.release(chatId)
        }
    }

    @Test
    fun `moveConversationToFolder rejects deleted target folder and updates active session after DB commit`() = runTest {
        newHarness().use { harness ->
            val settings = SettingsStore(
                createSettingsDataStore(File(Files.createTempDirectory("settings").toFile(), "s.json"), backgroundScope),
                backgroundScope,
            )
            val folder = Project(name = "Target")
            harness.projectRepo.create(folder)
            val chatId = Uuid.random()
            val stored = Conversation.ofId(chatId, messages = listOf(inputNode(UIMessage.user("hi"))))
                .copy(title = "Movable")
            harness.conversationRepo.insertConversation(stored)

            val sessionManager = ConversationSessionManager(
                scope = backgroundScope,
                store = harness.store,
                createInitialConversation = { Conversation.ofId(it) },
                onGenerationFinished = { _, _ -> },
            )
            val controller = ConversationMetadataController(
                catalog = SettingsSource(settings),
                conversationStore = harness.conversationRepo,
                deleteFolderRow = { harness.projectRepo.delete(it) },
                requestHost = { error("Unexpected host access") },
                revoke = { _, _ -> },
                sessionManager = sessionManager,
                withLoadedSession = { id, createIfMissing, block ->
                    sessionManager.withSession(id) { session ->
                        session.initialize(
                            load = { harness.conversationRepo.getConversationById(id) },
                            create = {
                                if (!createIfMissing) error("not found")
                                Conversation.ofId(id)
                            },
                        )
                        block(session)
                    }
                },
            )

            // Moving to a non-existent folder must leave DB unfiled.
            val missingFolderId = Uuid.random()
            controller.moveConversationToFolder(chatId, missingFolderId)
            assertEquals("", harness.rawFolderId(chatId))

            // Moving with an active session updates DB, committed, and acknowledged revision.
            val session = sessionManager.acquire(chatId)
            session.initialize(load = { harness.conversationRepo.getConversationById(chatId) })
            val seqBefore = session.revisions.value.commitSeq
            controller.moveConversationToFolder(chatId, folder.id)
            assertEquals(folder.id.toString(), harness.rawFolderId(chatId))
            assertEquals(folder.id, session.committed.value.folderId)
            assertEquals(folder.id, session.revisions.value.conversation.folderId)
            assertEquals(seqBefore + 1, session.revisions.value.commitSeq)
            assertEquals(listOf(chatId.toString()), harness.directoryIds(ConversationFilter(ProjectScope.InProject(folder.id))))
            sessionManager.release(chatId)
        }
    }

    @Test
    fun `in-flight flush racing with deleteFolder persists unfiled row and reconciles committed without double ack`() = runTest {
        newHarness().use { harness ->
            val settings = SettingsStore(
                createSettingsDataStore(File(Files.createTempDirectory("settings").toFile(), "s.json"), backgroundScope),
                backgroundScope,
            )
            val folder = Project(name = "RacingFlush")
            harness.projectRepo.create(folder)
            val chatId = Uuid.random()
            val stored = Conversation.ofId(chatId, messages = listOf(inputNode(UIMessage.user("hi"))))
                .copy(title = "Before", folderId = folder.id)
            harness.conversationRepo.insertConversation(stored)

            val writeEntered = CompletableDeferred<Unit>()
            val resumeWrite = CompletableDeferred<Unit>()
            val gatedStore = object : ConversationStore by harness.store {
                override suspend fun write(request: ConversationWrite): Conversation {
                    writeEntered.complete(Unit)
                    resumeWrite.await()
                    return harness.store.write(request)
                }
            }
            val sessionManager = ConversationSessionManager(
                scope = backgroundScope,
                store = gatedStore,
                createInitialConversation = { Conversation.ofId(it) },
                onGenerationFinished = { _, _ -> },
            )
            val controller = ConversationMetadataController(
                catalog = SettingsSource(settings),
                conversationStore = harness.conversationRepo,
                deleteFolderRow = { harness.projectRepo.delete(it) },
                requestHost = { error("Unexpected host access") },
                revoke = { _, _ -> },
                sessionManager = sessionManager,
                withLoadedSession = { id, _, block -> sessionManager.withSession(id) { block(it) } },
            )

            val session = sessionManager.acquire(chatId)
            session.initialize(load = { harness.conversationRepo.getConversationById(chatId) })
            val seqBefore = session.revisions.value.commitSeq
            session.update { it.copy(title = "After") }

            // Start flush; it acquires writeMutex with current.folderId = folder.id and pauses before SQLite commit.
            val flushJob = launch(start = CoroutineStart.UNDISPATCHED) { session.flush() }
            writeEntered.await()

            // Concurrent deleteFolder commits SQLite deletion before flush writes, then waits on writeMutex to reconcile.
            val deleteJob = launch(start = CoroutineStart.UNDISPATCHED) { controller.deleteFolder(folder.id) }
            assertFalse(harness.conversationRepo.folderExists(folder.id))

            // Resume flush; commitConversation drops deleted folderId in SQLite and flush reconciles session.
            resumeWrite.complete(Unit)
            flushJob.join()
            deleteJob.join()

            assertEquals("", harness.rawFolderId(chatId))
            assertEquals("After", harness.conversationRepo.getConversationById(chatId)?.title)
            assertNull(session.committed.value.folderId)
            assertEquals("After", session.committed.value.title)
            assertNull(session.revisions.value.conversation.folderId)
            assertEquals("After", session.revisions.value.conversation.title)
            assertEquals(seqBefore + 1, session.revisions.value.commitSeq)
            assertEquals(listOf(chatId.toString()), harness.directoryIds(ConversationFilter(ProjectScope.Unfiled)))
            sessionManager.release(chatId)
        }
    }
}
