package me.rerere.rikkahub.data.ai.history

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.executionFacts
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.ai.context.bodySource
import me.rerere.rikkahub.data.ai.context.callId
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.ai.context.isSettledInterruptedText
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.model.mapLocalFileUrls
import kotlin.uuid.Uuid

// Aliases are derived from originals, never from a projected position, a filename or the current chat ID.
private fun alias(kind: String, identity: String) = "$kind:${fingerprint(identity).take(20)}"
internal fun UIMessage.bodyRef() = alias("m", "$id:${bodySource().version}")
internal fun archiveRef(id: String) = alias("a", id)

internal fun historyRef(messageId: Uuid, part: UIMessagePart): String {
    // A fork copies local attachments to different URLs. Those private paths aren't part of the readable text.
    val original = if (part is UIMessagePart.Tool && part.output.any { it !is UIMessagePart.Text }) {
        part.mapLocalFileUrls { "file://" }
    } else part
    return alias("t", "$messageId:${original.version()}")
}

private const val MESSAGE_PREFIX = "history://message/"
internal fun partRef(id: Uuid, index: Int) = "$MESSAGE_PREFIX$id/part/$index"
internal fun historyRef(messageId: Uuid, toolCallId: String, partIndex: Int): String =
    if (toolCallId.isBlank()) partRef(messageId, partIndex) else "$MESSAGE_PREFIX$messageId/tool/$toolCallId"

internal fun UIMessagePart.Tool.archive() = output.asSequence()
    .filterIsInstance<UIMessagePart.Text>()
    .mapNotNull { it.metadataAs<ToolOutputArchiveMetadata>() }
    .singleOrNull { it.archiveId != null && it.totalChars != null }

/** Coordinates and reported facts, not a copy of the (possibly very large) arguments or output. */
data class HistorySource(
    val messageId: Uuid,
    val role: String,
    val partIndex: Int?,
    val toolName: String?,
    val callId: String?,
    val stepIndex: Int?,
    val owner: ToolExecutionOwner?,
    val state: String?,
    val reported: String?,
    val path: String?,
    val callRef: String?,
    val outputRef: String?,
)

internal class HistoryEvidence(private val message: UIMessage, private val index: Int? = null) {
    private val part = index?.let { message.parts[it] }
    private val call = part as? UIMessagePart.Tool
    private val server = part as? UIMessagePart.ServerTool
    val name = call?.toolName ?: server?.toolName
    val archive by lazy { call?.archive() }
    val ref by lazy { if (part == null) message.bodyRef() else historyRef(message.id, part) }
    val outputRef by lazy { archive?.archiveId?.let(::archiveRef) }
    val path by lazy {
        val args = (call?.inputAsJson() ?: server?.input) as? JsonObject
        listOf("path", "file_path", "source_path", "cwd").firstNotNullOfOrNull { key ->
            (args?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
    }

    fun matches(ref: String): Boolean = when {
        ref.startsWith("a:") -> outputRef == ref
        ref.startsWith("history://archive/") -> ref.removePrefix("history://archive/") == archive?.archiveId
        ref.startsWith(MESSAGE_PREFIX) -> when {
            index == null -> ref == "$MESSAGE_PREFIX${message.id}"
            else -> ref == partRef(message.id, index) || ref == historyRef(message.id, requireNotNull(part?.callId), index)
        }
        ref.startsWith(if (index == null) "m:" else "t:") -> this.ref == ref
        else -> false
    }

    fun source() = HistorySource(
        messageId = message.id,
        role = message.role.name,
        partIndex = index,
        toolName = name,
        callId = part?.callId?.takeIf { it.isNotBlank() }?.take(128),
        stepIndex = call?.stepIndex,
        owner = call?.owner,
        state = part?.executionState(),
        reported = part?.executionFacts()?.take(512),
        path = path?.take(512),
        callRef = if (part == null) null else ref,
        outputRef = outputRef,
    )

    // Preserve the legacy character coordinates: archive refs point at raw output, tool refs include arguments.
    fun text(): String = when {
        call != null -> "tool: ${call.toolName}\ninput: ${call.input}\noutput:\n" + if (archive != null) "" else {
            call.output.joinToString("\n") { output ->
                when (output) {
                    is UIMessagePart.Text -> output.text
                    is UIMessagePart.Document -> "[document: ${output.fileName}]"
                    else -> "[non-text output]"
                }
            }
        }
        server != null -> "tool: ${server.toolName}\ninput: ${server.input ?: ""}\noutput: ${server.output ?: ""}"
        else -> message.toText()
    }
}

/** Bind handoff references and exact reads to the same committed parts, never a streaming preview. */
internal fun UIMessage.committedForRecall(): UIMessage? {
    val count = committedPartCount ?: return this
    if (count == parts.size || isSettledInterruptedText && parts.all { it is UIMessagePart.Text }) return this
    if (count !in 1..parts.size) return null
    return copy(parts = parts.take(count))
}

/** Input is already scoped to the live branch, regeneration prefix and both sets of exclusions. */
internal fun List<UIMessage>.evidence(): Sequence<HistoryEvidence> = sequence {
    for (message in asReversed()) {
        if (message.isSynthetic || message.role == MessageRole.SYSTEM) continue
        val original = message.committedForRecall() ?: continue
        yield(HistoryEvidence(original))
        for ((index, part) in original.parts.withIndex()) {
            if (part is UIMessagePart.Tool && part.toolName == SESSION_STATE) continue
            if (part.callId != null) yield(HistoryEvidence(original, index))
        }
    }
}
