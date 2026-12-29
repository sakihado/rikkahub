package me.rerere.ai.agent

import me.rerere.ai.ui.ReplayQuestion
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts
import kotlin.uuid.Uuid

/**
 * 把消息里的 [UIMessagePart.Notice] 在所在位置拆成 user 消息，组装请求时在最后调用。
 *
 * 助手消息里的 Notice 是这一轮中途取走的，只会出现在开头或一批工具执行完之后，拆开后和模型看到的轮次一致：
 * `[Tool, Notice, Text]` 变成 助手(tool_use) → user(tool_result) → user(notice) → 助手(text)。
 * 开始新的一轮时取走的 Notice 单独存成 user 消息（见 [UIMessage.isNoticeOnly]）。
 *
 * 由调用方在组装请求时调用，不放进 agent 循环：压缩这类不经过 [runAgent] 的请求也要用，否则请求前缀不一致。
 */
fun List<UIMessage>.expandNotices(): List<UIMessage> = flatMap { message ->
    if (message.parts.none { it is UIMessagePart.Notice }) {
        return@flatMap listOf(message)
    }
    buildList {
        var from = 0
        fun flush(end: Int) {
            if (end > from) add(message.projectParts(message.parts.subList(from, end)) { from + it })
            from = end + 1
        }
        message.parts.forEachIndexed { index, part ->
            if (part is UIMessagePart.Notice) {
                flush(index)
                add(message.requestNote("notice:$index", part.text))
            }
        }
        flush(message.parts.size)
    }
}

/** Stable, request-only identity. Never allocate a conversation node for generated context. */
fun UIMessage.requestNote(kind: String, text: String, role: MessageRole = MessageRole.USER): UIMessage =
    UIMessage(
        id = id.toLongs { high, low -> Uuid.fromLongs(high xor kind.hashCode().toLong(), low) },
        role = role,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = createdAt,
        isSynthetic = true,
    )

/** Protocol anchor, not "last personal input" or the beginning of the current question.
 * A delegated prompt is a real protocol input; a notification, workspace note or summary isn't. */
val UIMessage.isReplayInput: Boolean
    get() = role == MessageRole.USER && !isSynthetic && !isNoticeOnly

/** Shared by adoption, replay, trim sizing and handoff slices. */
fun UIMessage.advanceQuestion(previous: ReplayQuestion?): ReplayQuestion? {
    if (!isReplayInput) return previous
    val site = originalSite
    return ReplayQuestion.input(id, previous.takeIf { site?.supplement == true }, site?.inputView)
}
