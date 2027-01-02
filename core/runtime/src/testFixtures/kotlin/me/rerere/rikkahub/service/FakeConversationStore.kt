package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation

/** 记录每次落库的内存实现；[beforeWrite] 可以让测试在写入前挂起 */
class FakeConversationStore(var persisted: Conversation? = null) : ConversationStore {
    val writes = mutableListOf<Pair<Conversation?, Conversation>>()
    var prepare: (Conversation) -> Conversation = { it }
    var maintenanceComplete = true
    var afterCommit: suspend () -> Unit = {}
    var beforeWrite: suspend () -> Unit = {}

    override suspend fun read(id: kotlin.uuid.Uuid) = persisted?.takeIf { it.id == id }
    override suspend fun saveConfiguration(current: Conversation) { persisted = current }

    override suspend fun write(request: ConversationWrite): Conversation {
        val current = request.current
        val previous = request.previous
        request.beforeCommit?.invoke()
        beforeWrite()
        writes.add(previous to current)
        persisted = current
        return current
    }

    override suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences): Boolean {
        afterCommit()
        return maintenanceComplete
    }
}
