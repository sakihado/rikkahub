package me.rerere.rikkahub.data.ai.history

import me.rerere.ai.ui.executionSegmentAt
import me.rerere.rikkahub.data.ai.context.blockVersion
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.executionFacts
import me.rerere.ai.util.executionState
import me.rerere.ai.util.readableResult
import me.rerere.ai.ui.committedAnnotations
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.ai.context.bodySource
import me.rerere.rikkahub.data.ai.context.callId
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.ai.context.isSettledInterruptedText
import me.rerere.rikkahub.data.ai.context.lacksFinalResult
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.model.CoveredSlice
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

internal fun UIMessage.historyRef(index: Int): String {
    val part = parts[index]
    val site = originalSite ?: return historyRef(id, part)
    val block = executionSegmentAt(index)?.originalIndex(index) ?: index
    val version = historyRef(id, part)
    return alias("t", "${site.candidateId}:$id:$block:${site.receipts[block]}:$version")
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
    val location get() = message.id to index

    // An answer can be durable before a sibling is approved. Only an actual local
    // ask_user decision is user evidence, never tool output or a diagnostic receipt.
    val userAnswer: String? get() {
        val tool = call ?: return null
        if (message.role != MessageRole.ASSISTANT || !tool.isLocallyOwned || tool.toolName != ASK_USER_TOOL_NAME) return null
        // A stored human decision is distinct from the status or absence of a tool receipt.
        if (message.originalSite?.imported == true) return (tool.approvalState as? ToolApprovalState.Answered)?.answer
        // A copied call in an authored or remote transcript is not a human answer.
        if (message.originalSite?.let { index !in it.receipts } == true) return null
        if (tool.retired) {
            if (tool.outcomeUnknown || tool.startedAt != null) return null
        } else if (tool.lacksFinalResult) return null
        return (tool.approvalState as? ToolApprovalState.Answered)?.answer
    }

    val archive by lazy { call?.archive() }
    val ref by lazy {
        when (part) {
            null -> message.bodyRef()
            is UIMessagePart.Text -> alias("p", "${message.id}:$index:${message.blockVersion(checkNotNull(index))}")
            else -> message.historyRef(checkNotNull(index))
        }
    }
    val outputRef by lazy { archive?.archiveId?.let(::archiveRef) }
    val path by lazy {
        val args = call?.inputAsJson() as? JsonObject
        listOf("path", "file_path", "source_path", "cwd").firstNotNullOfOrNull { key ->
            (args?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
    }

    fun matches(ref: String): Boolean = when {
        ref.startsWith("p:") -> part is UIMessagePart.Text && this.ref == ref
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
        state = if (name == null) null else part?.executionState(),
        reported = if (name == null) null else part?.executionFacts()?.take(512),
        path = path?.take(512),
        callRef = if (part?.callId == null) null else ref,
        outputRef = outputRef,
    )

    // Preserve the legacy character coordinates: archive refs point at raw output, tool refs include arguments.
    fun text(): String = when {
        call != null && (call.retired || message.originalSite?.imported == true) && userAnswer != null ->
            "tool: ${call.toolName}\ninput: ${call.input}\nUser answer:\n$userAnswer"
        call != null -> "tool: ${call.toolName}\ninput: ${call.input}\noutput:\n" + if (archive != null) "" else {
            call.output.joinToString("\n") { output ->
                when (output) {
                    is UIMessagePart.Text -> output.text
                    is UIMessagePart.Document -> "[document: ${output.fileName}]"
                    else -> "[non-text output]"
                }
            }
        }
        server != null -> "tool: ${server.toolName}\noutput: ${server.readableResult()}"
        part is UIMessagePart.Text -> part.text
        else -> message.toText()
    }
}

/** Bind handoff references and exact reads to the same committed parts, never a streaming preview. */
internal fun UIMessage.committedForRecall(): UIMessage? {
    val count = committedPartCount ?: return this
    // A settled first response can include thinking alongside its final text. Only text is searchable.
    if (count == parts.size || isSettledInterruptedText && parts.all {
            it is UIMessagePart.Text || it is UIMessagePart.Reasoning
        }) return this
    if (count !in 1..parts.size) return null
    return copy(parts = parts.take(count), annotations = committedAnnotations(),
        executionSegments = executionSegments.filter { it.endExclusive <= count })
}

/** Input is already scoped to the live branch, regeneration prefix and both sets of exclusions. */
internal fun List<UIMessage>.evidence(
    stage: List<CoveredSlice>? = null,
    textParts: Boolean = false,
): Sequence<HistoryEvidence> = sequence {
    val scope = stage?.associate { it.messageId to it.parts.toSet() }
    for (message in asReversed()) {
        val selected = scope?.get(message.id)
        if (scope != null && selected == null) continue
        if (message.isSynthetic || message.role == MessageRole.SYSTEM) continue
        val original = message.committedForRecall() ?: continue
        // A batch may own only part of a growing body. Never return a whole-message hit (or a
        // snippet from the next batch) for a stage-local fragment.
        val whole = selected == null || selected.size == original.parts.size
        if (original.originalSite != null && original.parts.isEmpty()) continue
        if (whole && (selected == null || original.toText().isNotBlank())) yield(HistoryEvidence(original))
        for ((index, part) in original.parts.withIndex()) {
            if (selected != null && index !in selected) continue
            if (part.isDerivedReceipt) continue
            if (part.callId != null || part is UIMessagePart.Text && (textParts || !whole)) yield(HistoryEvidence(original, index))
        }
    }
}
