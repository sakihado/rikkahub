package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val PREVIEW_MAX_LENGTH = 100

// 摘要里不需要的 Markdown 标记：代码围栏、行内代码、粗体/删除线、标题和引用的前缀、链接和图片
private val PreviewMarkdownNoise =
    Regex("""```[\w-]*|`|\*\*|__|~~|^\s{0,3}#{1,6}\s+|^\s{0,3}>\s?|!?\[([^\]]*)]\([^)]*\)""", RegexOption.MULTILINE)
private val PreviewWhitespace = Regex("""\s+""")

/**
 * 会话列表显示的最后一条消息摘要：从最新的消息往前，取第一条有文字的用户或助手消息，
 * 去掉常见的 Markdown 标记并压成一行。还在思考、只有工具调用或图片的消息会被跳过。
 */
fun conversationPreview(messagesNewestFirst: Sequence<UIMessage>): String = messagesNewestFirst
    .filter { (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT) }
    .map { it.toText().toPreviewLine() }
    .firstOrNull { it.isNotEmpty() }
    .orEmpty()

/** 按当前选中的分支算出的最后一条消息摘要 */
fun Conversation.computePreview(): String = messageNodes.asReversed().asSequence().mapNotNull { node ->
    val selected = node.candidates?.get(node.selectIndex)
    if (selected == null) {
        node.messages.getOrNull(node.selectIndex)?.takeIf { it.role == MessageRole.ASSISTANT || it.role == MessageRole.USER }
            ?.toText()?.toPreviewLine()
    } else {
        // A header write must not assemble an entire answer, its calls or unselected candidates.
        selected.originals.asReversed().asSequence().mapNotNull { item ->
            val parts = when (item) {
                is AuthoredText -> item.parts
                is ImportedMaterial -> item.parts
                is RemoteObservation -> item.changes.values.toList()
                is ExecutionEnd -> item.interruptedText?.let { listOf(UIMessagePart.Text(it)) }
                is HistoryInput -> item.parts.takeUnless { selected.isAnswer }
                is ModelResponse -> item.blocks.mapNotNull { (it as? ResponseBlock.Content)?.part }
                else -> null
            }
            parts?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text }?.toPreviewLine()
        }.firstOrNull { it.isNotEmpty() }
    }
}.firstOrNull { it.isNotEmpty() }.orEmpty()

private fun String.toPreviewLine(): String = take(PREVIEW_MAX_LENGTH * 20)
    .replace(PreviewMarkdownNoise) { it.groupValues[1] }
    .replace(PreviewWhitespace, " ")
    .trim()
    .take(PREVIEW_MAX_LENGTH)

/** Keep a failure ledger addressable for diagnostics, but don't render an empty answer
 * toolbar or export a fictitious utterance. Keep sibling controls for a failed regeneration. */
internal val MessageNode.attemptOnly: Boolean get() {
    val candidate = candidates?.singleOrNull() ?: return false
    return candidate.execution != null && candidate.settlement != null &&
        candidate.originals.none { it is ModelResponse } && currentMessage.parts.isEmpty()
}
