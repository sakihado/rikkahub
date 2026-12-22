package me.rerere.rikkahub.data.ai.history

import java.io.IOException
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import kotlin.uuid.Uuid

private const val REF_PREFIX = "history://message/"
private const val MAX_READ_CHARS = 16_000
private const val MAX_SEARCH_RESULTS = 20
private const val SEARCH_SNIPPET_RADIUS = 240

internal fun historyRef(messageId: Uuid, toolCallId: String, partIndex: Int): String =
    if (toolCallId.isBlank()) "${REF_PREFIX}$messageId/part/$partIndex"
    else "${REF_PREFIX}$messageId/tool/$toolCallId"

internal fun UIMessagePart.Tool.archive() = output.asSequence()
    .filterIsInstance<UIMessagePart.Text>()
    .mapNotNull { it.metadataAs<ToolOutputArchiveMetadata>() }
    .firstOrNull { it.archiveId != null && it.totalChars != null }

class ConversationHistoryReader(
    private val toolOutputStore: ToolOutputStore,
    private val conversationId: Uuid,
    private val currentMessages: () -> List<UIMessage>,
) {
    suspend fun search(query: String, limit: Int = 10): List<ConversationHistoryHit> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        require(needle.length <= 512) { "Use a shorter search phrase (max 512 characters)" }
        val results = mutableListOf<ConversationHistoryHit>()
        val cap = limit.coerceIn(1, MAX_SEARCH_RESULTS)
        for (message in currentMessages().asReversed()) {
            val text = message.toText()
            val index = text.indexOf(needle, ignoreCase = true)
            if (index >= 0) {
                results += ConversationHistoryHit("$REF_PREFIX${message.id}", message.id, message.role.name,
                    null, snippet(text, index, needle.length), (index - SEARCH_SNIPPET_RADIUS).coerceAtLeast(0))
                if (results.size >= cap) break
            }
            for ((i, part) in message.parts.withIndex()) {
                val name = when (part) {
                    is UIMessagePart.Tool -> part.toolName
                    is UIMessagePart.ServerTool -> part.toolName
                    else -> continue
                }
                // Previous recall responses duplicate original content and crowd out real hits.
                if (name == "conversation_history") continue
                var ref = partRef(message.id, i)
                val tool = part as? UIMessagePart.Tool
                val archiveId = tool?.archive()?.archiveId
                val content = if (archiveId != null) toolPrefix(tool) else formatToolPart(part)
                val position = content.indexOf(needle, ignoreCase = true)
                val hit = if (position >= 0) {
                    ToolOutputSearchHit((position - SEARCH_SNIPPET_RADIUS).coerceAtLeast(0), snippet(content, position, needle.length))
                } else if (archiveId != null) {
                    ref = "history://archive/$archiveId"
                    try {
                        toolOutputStore.search(conversationId, archiveId, needle)
                    } catch (_: IOException) {
                        null
                    }
                } else null
                if (hit != null) {
                    results += ConversationHistoryHit(
                        ref, message.id, message.role.name, name, hit.snippet, hit.offset, tool?.owner,
                    )
                    if (results.size >= cap) return results
                }
            }
        }
        return results
    }

    suspend fun read(
        ref: String,
        offset: Int = 0,
        limit: Int = 8_000,
    ): ConversationHistoryRead {
        val messages = currentMessages()
        val archiveId = parseArchiveRef(ref)
        if (archiveId != null) {
            val (owner, archive) = messages
                .asSequence()
                .flatMap { it.parts.asSequence() }
                .filterIsInstance<UIMessagePart.Tool>()
                .flatMap { tool ->
                    tool.output.asSequence().filterIsInstance<UIMessagePart.Text>()
                        .mapNotNull { it.metadataAs<ToolOutputArchiveMetadata>() }
                        .map { tool.owner to it }
                }
                .firstOrNull { (_, metadata) -> metadata.archiveId == archiveId }
                ?: error("Tool output archive is not on the current conversation branch")
            val totalChars = archive.totalChars ?: error("Tool output archive metadata is incomplete")
            val pageLimit = limit.coerceIn(1, MAX_READ_CHARS)
            val start = offset.coerceAtLeast(0).coerceAtMost(totalChars)
            val content = toolOutputStore.read(conversationId, archiveId, start, pageLimit)
            return ConversationHistoryRead(
                ref = ref,
                totalChars = totalChars,
                offset = start,
                content = content,
                hasMore = start + content.length < totalChars,
                owner = owner,
            )
        }
        require(ref.startsWith(REF_PREFIX)) { "Invalid history ref" }
        val messageId = Uuid.parse(ref.removePrefix(REF_PREFIX).substringBefore('/'))
        val message = messages.firstOrNull { it.id == messageId }
            ?: error("History message is not on the current conversation branch")
        if (ref == "$REF_PREFIX$messageId") return page(ref, message.toText(), offset, limit)
        val part = message.parts.withIndex().firstOrNull { (i, candidate) ->
            val id = when (candidate) {
                is UIMessagePart.Tool -> candidate.toolCallId
                is UIMessagePart.ServerTool -> candidate.toolCallId
                else -> return@firstOrNull false
            }
            ref == partRef(message.id, i) || ref == historyRef(message.id, id, i)
        }?.value ?: error("History tool call not found")
        if (part is UIMessagePart.Tool) {
            part.archive()?.let { return readArchivedToolPage(ref, part, it, offset, limit) }
        }
        return page(ref, formatToolPart(part), offset, limit).copy(owner = (part as? UIMessagePart.Tool)?.owner)
    }

    private fun toolPrefix(tool: UIMessagePart.Tool) = "tool: ${tool.toolName}\ninput: ${tool.input}\noutput:\n"

    private suspend fun readArchivedToolPage(
        ref: String,
        tool: UIMessagePart.Tool,
        archive: ToolOutputArchiveMetadata,
        offset: Int,
        limit: Int,
    ): ConversationHistoryRead {
        val archiveId = requireNotNull(archive.archiveId)
        val prefix = toolPrefix(tool)
        val totalChars = prefix.length + requireNotNull(archive.totalChars)
        val pageLimit = limit.coerceIn(1, MAX_READ_CHARS)
        val start = offset.coerceAtLeast(0).coerceAtMost(totalChars)
        val content = if (start < prefix.length) {
            val prefixPart = prefix.substring(start, (start + pageLimit).coerceAtMost(prefix.length))
            val remaining = pageLimit - prefixPart.length
            if (remaining > 0) {
                prefixPart + toolOutputStore.read(
                    conversationId = conversationId,
                    archiveId = archiveId,
                    offset = 0,
                    limit = remaining,
                )
            } else {
                prefixPart
            }
        } else {
            toolOutputStore.read(
                conversationId = conversationId,
                archiveId = archiveId,
                offset = start - prefix.length,
                limit = pageLimit,
            )
        }
        return ConversationHistoryRead(
            ref = ref,
            totalChars = totalChars,
            offset = start,
            content = content,
            hasMore = start + content.length < totalChars,
            owner = tool.owner,
        )
    }

    private fun formatToolPart(part: UIMessagePart): String = when (part) {
        is UIMessagePart.Tool -> toolPrefix(part) + part.output.joinToString("\n") { output ->
            when (output) {
                is UIMessagePart.Text -> output.text
                is UIMessagePart.Document -> "[document: ${output.fileName}]"
                else -> "[non-text output]"
            }
        }
        is UIMessagePart.ServerTool -> "tool: ${part.toolName}\ninput: ${part.input ?: ""}\noutput: ${part.output ?: ""}"
        else -> error("Unsupported history part")
    }

    private fun page(ref: String, content: String, offset: Int, limit: Int): ConversationHistoryRead {
        val start = offset.coerceAtLeast(0).coerceAtMost(content.length)
        val end = (start + limit.coerceIn(1, MAX_READ_CHARS)).coerceAtMost(content.length)
        return ConversationHistoryRead(
            ref = ref,
            totalChars = content.length,
            offset = start,
            content = content.substring(start, end),
            hasMore = end < content.length,
        )
    }

    private fun snippet(text: String, index: Int, queryLength: Int): String {
        val start = (index - SEARCH_SNIPPET_RADIUS).coerceAtLeast(0)
        val end = (index + queryLength + SEARCH_SNIPPET_RADIUS).coerceAtMost(text.length)
        return text.substring(start, end)
    }

    private fun parseArchiveRef(ref: String): String? {
        val prefix = "history://archive/"
        if (!ref.startsWith(prefix)) return null
        return ref.removePrefix(prefix)
            .takeIf { it.isNotBlank() && it.all { char -> char.isLetterOrDigit() || char == '-' || char == '_' } }
    }
}

data class ConversationHistoryHit(
    val ref: String,
    val messageId: Uuid,
    val role: String,
    val toolName: String?,
    val snippet: String,
    val offset: Int,
    val owner: ToolExecutionOwner? = null,
)

data class ConversationHistoryRead(
    val ref: String,
    val totalChars: Int,
    val offset: Int,
    val content: String,
    val hasMore: Boolean,
    val owner: ToolExecutionOwner? = null,
)
