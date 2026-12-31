package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation

/** 记录每次落库的内存实现；[beforeWrite] 可以让测试在写入前挂起 */
class FakeConversationStore(var persisted: Conversation? = null) : ConversationStore {
    val writes = mutableListOf<Pair<Conversation?, Conversation>>()
    var prepare: (Conversation) -> Conversation = { it }
    var maintenanceComplete = true
    var afterCommit: suspend () -> Unit = {}
    var beforeWrite: suspend () -> Unit = {}

    override suspend fun prepareWrite(): (Conversation) -> Conversation = prepare

    override suspend fun writeInput(
        previous: Conversation?, current: Conversation, input: me.rerere.rikkahub.data.model.QueuedInput,
    ): Conversation = write(previous, current, ConversationWriteReason.CHECKPOINT)

    override suspend fun write(
        previous: Conversation?,
        current: Conversation,
        reason: ConversationWriteReason,
    ): Conversation {
        beforeWrite()
        writes.add(previous to current)
        persisted = current
        return current
    }

    override suspend fun afterWrite(previous: Conversation?, current: Conversation, reason: ConversationWriteReason): Boolean {
        afterCommit()
        return maintenanceComplete
    }
}
