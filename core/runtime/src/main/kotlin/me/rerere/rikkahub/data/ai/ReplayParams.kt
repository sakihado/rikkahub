package me.rerere.rikkahub.data.ai
import me.rerere.rikkahub.data.model.Conversation

fun LocalExecutionTarget?.replayParams(chat: Conversation) = this?.let {
    LocalTurnBinding(chat, it, DataAccess()).params()
}
