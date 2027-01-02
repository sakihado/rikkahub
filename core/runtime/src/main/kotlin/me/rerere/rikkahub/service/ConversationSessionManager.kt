package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.subagent.SubagentOwnership
import me.rerere.rikkahub.data.ai.subagent.SubagentTask
import me.rerere.rikkahub.data.ai.subagent.subagentTask
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

/** Owns runtime sessions; loading and message dispatch belong to ChatService, persistence goes through [ConversationStore]. */
internal class ConversationSessionManager(
    private val scope: CoroutineScope,
    private val store: ConversationStore,
    private val createInitialConversation: (Uuid) -> Conversation,
    private val onGenerationFinished: (ConversationSession, Throwable?) -> Unit,
    // 会话没有页面引用也不在生成，被回收了
    private val onSessionRemoved: (Uuid) -> Unit = {},
    private val onHistoryChange: (Conversation, Conversation?) -> Unit = { _, _ -> },
    private val configuration: ConversationConfigurationSource = ConversationConfigurationSource { { it } },
) {
    private val lock = Any()
    private val sessions = MutableStateFlow<Map<Uuid, ConversationSession>>(emptyMap())

    fun get(conversationId: Uuid): ConversationSession? = sessions.value[conversationId]

    /** A read must neither create a draft nor return a stale row if a session opened during IO. */
    internal suspend fun readCommitted(id: Uuid, readRow: suspend () -> Conversation?): Conversation? {
        fun active() = get(id)?.takeIf { it.isInitialized }?.committed?.value
        active()?.let { return it }
        val row = readRow()
        return active() ?: row
    }

    fun snapshot(): List<ConversationSession> = sessions.value.values.toList()

    fun getOrCreate(conversationId: Uuid): ConversationSession = synchronized(lock) {
        get(conversationId)?.let { return it }
        lateinit var session: ConversationSession
        session = ConversationSession(
            id = conversationId,
            initial = createInitialConversation(conversationId),
            scope = scope,
            store = store,
            configuration = configuration,
            onIdle = { removeIfIdle(session) },
            onHistoryChange = onHistoryChange,
            onGenerationFinished = { id, cause ->
                if (get(id) === session) onGenerationFinished(session, cause)
            },
        )
        // Publish the actual registry, so collectors never observe a version before insertion.
        sessions.value = sessions.value + (conversationId to session)
        session
    }

    fun acquire(conversationId: Uuid): ConversationSession = synchronized(lock) {
        getOrCreate(conversationId).also { it.acquire() }
    }

    fun release(conversationId: Uuid) {
        get(conversationId)?.release()
    }

    suspend fun <T> withSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> T,
    ): T {
        val session = acquire(conversationId)
        try {
            return block(session)
        } finally {
            session.release()
        }
    }

    fun launchWithSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> Unit,
    ): Job = scope.launch { withSession(conversationId, block) }

    internal fun removeIfIdle(session: ConversationSession) {
        val removed = synchronized(lock) {
            if (get(session.id) !== session || session.isInUse) return
            sessions.value = sessions.value - session.id
            session
        }
        // Job completion can call back into the registry; never hold its lock during cleanup.
        removed.cleanup()
        onSessionRemoved(removed.id)
    }

    /** The slot is installed before the lazy job starts. Only its owner may acquire a lease. */
    internal fun generationJob(
        id: Uuid,
        keepAlive: Boolean,
        activity: SessionActivity,
        host: GenerationHost,
        block: suspend () -> Unit,
    ) = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
        val execution = if (keepAlive) get(id)?.executionIdFor(checkNotNull(coroutineContext[Job])) else null
        val lease = execution?.let { host.acquire(id, it, activity) }
        try {
            block()
        } finally {
            lease?.close()
        }
    }

    fun cleanup() {
        val removed = synchronized(lock) {
            snapshot().also { sessions.value = emptyMap() }
        }
        removed.forEach { it.cleanup() }
    }

    fun observeCommitted(conversationId: Uuid): StateFlow<Conversation> =
        getOrCreate(conversationId).committed

    fun observePreview(conversationId: Uuid): StateFlow<TurnPreview?> =
        getOrCreate(conversationId).preview

    fun observeDisplay(conversationId: Uuid): Flow<ConversationDisplay> =
        getOrCreate(conversationId).observeDisplay()

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        getOrCreate(conversationId).processingStatus

    internal fun getLiveSupplementStepFlow(conversationId: Uuid): StateFlow<LiveSupplementStep?> =
        getOrCreate(conversationId).liveSupplementStep

    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        getOrCreate(conversationId).replyMessageId

    fun getGenerationFailureFlow(conversationId: Uuid): StateFlow<ExecutionFailure?> =
        getOrCreate(conversationId).generationFailure

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        getOrCreate(conversationId).inbox.state

    /** Follow session replacement without retaining or recreating a conversation for an off-screen card. */
    internal fun observeSubagentTask(conversationId: Uuid, parentId: Uuid, index: Int): Flow<SubagentTask?> =
        sessions.map { it[conversationId] }.distinctUntilChanged().flatMapLatest { session ->
            if (session == null) return@flatMapLatest flowOf(null)
            combine(session.committed, session.replyMessageId, session.subagents.state) { _, _, activities ->
                synchronized(session) {
                    val reply = session.committed.value.messageNodes
                        .lastOrNull { it.currentMessage.id == parentId }?.currentMessage ?: return@synchronized null
                    val call = reply.parts.getOrNull(index) as? UIMessagePart.Tool ?: return@synchronized null
                    val ownership = session.subagentOwnership(parentId, call)
                    val runId = call.delegation?.runId
                    reply.subagentTask(index, runId?.let(activities::get), ownership)
                }
            }
        }.distinctUntilChanged()

    internal fun stopSubagent(conversationId: Uuid, parentId: Uuid, runId: Uuid): Boolean {
        val session = get(conversationId) ?: return false
        val owned = synchronized(session) {
            val reply = session.committed.value.messageNodes
                .lastOrNull { it.currentMessage.id == parentId }?.currentMessage ?: return@synchronized false
            val index = reply.parts.indexOfFirst { it is UIMessagePart.Tool && it.delegation?.runId == runId }
            val call = reply.parts.getOrNull(index) as? UIMessagePart.Tool ?: return@synchronized false
            val ownership = session.subagentOwnership(parentId, call)
            ownership == SubagentOwnership.RUNNING &&
                reply.subagentTask(index, session.subagents.state.value[runId], ownership)?.canStop == true
        }
        if (!owned) return false
        return session.subagents.stop(parentId, runId)
    }

    fun observeExecution(conversationId: Uuid): Flow<RunningExecution?> =
        sessions.map { it[conversationId] }.distinctUntilChanged().flatMapLatest { session ->
            session?.execution ?: flowOf(null)
        }

    fun observeRunningIds(): Flow<Set<Uuid>> = sessions.flatMapLatest { current ->
        if (current.isEmpty()) flowOf(emptySet())
        else combine(current.values.map { session ->
            session.execution.map { run -> run?.let { session.id } }
        }) { ids -> ids.filterNotNullTo(linkedSetOf()) }
    }.distinctUntilChanged()
}
