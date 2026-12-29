package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.contextMaterials
import me.rerere.rikkahub.data.ai.startOriginalTurn
import me.rerere.rikkahub.data.model.*

/** Synthetic C01 inputs only, NOT a v1 importer. Every C01 call has an explicit step;
 * parallel declarations share that response. Trailing conclusions are separate responses. */
internal fun Conversation.originalWorkload(): Conversation {
    val time = ContextBaselineWorkloads.fixedInstant
    val fallback = ContextBaselineWorkloads.defaultResponsesProvider().executionSource(ContextBaselineWorkloads.defaultModel())
    var chat = copy(messageNodes = emptyList(), contextState = ConversationContext())
    val slots = mutableMapOf<Pair<Uuid, Int>, Pair<Uuid, Int>>()
    for (node in messageNodes) {
        val row = node.currentMessage
        var seed = 0L
        fun id() = row.id.toLongs { hi, lo -> Uuid.fromLongs(hi + ++seed, lo) }
        val candidate = if (row.role == MessageRole.USER) {
            HistoryCandidate.input(HistoryInput(InputOrigin.User, row.parts, row.id, time))
        } else {
            val source = row.executionSegments.singleOrNull()?.source ?: fallback
            val run = chat.startOriginalTurn(node.id, null, source, approval = false, breakpoint = false)
                .second.run.copy(id = id(), at = time)
            val facts = mutableListOf<HistoryOriginal>(run)
            var start = 0
            while (start < row.parts.size) {
                val first = (start until row.parts.size).firstOrNull { row.parts[it] is UIMessagePart.Tool }
                val end = if (first == null) row.parts.size else {
                    val group = checkNotNull((row.parts[first] as UIMessagePart.Tool).stepIndex)
                    (first until row.parts.size).firstOrNull { (row.parts[it] as? UIMessagePart.Tool)?.stepIndex != group }
                        ?: row.parts.size
                }
                val step = ModelStep(run.id, source, id = id(), at = time)
                val attempt = ModelAttempt(step.id, id(), time)
                val response = id()
                val receipts = mutableListOf<HistoryOriginal>()
                val blocks = (start until end).map { index ->
                    slots[row.id to index] = response to index - start
                    val part = row.parts[index]
                    if (part !is UIMessagePart.Tool) return@map ResponseBlock.Content(part)
                    val call = id()
                    val decision = part.approvalState != ToolApprovalState.Auto
                    if (decision) receipts += CallDecision(call, part.approvalState, id(), time)
                    else receipts += CallDispatch(run.id, call, id = id(), at = time)
                    receipts += LocalResult(call, LocalResult.Outcome.SUCCESS, part.output, id(), time)
                    ResponseBlock.Call(part.toolCallId, part.toolName, part.input, decision,
                        part.metadata, call, part.executionScope, part.materialSource)
                }
                facts += step
                facts += attempt
                facts += ModelResponse(step.id, blocks, attemptId = attempt.id, id = response, at = time)
                facts += receipts
                start = end
            }
            facts += ExecutionEnd(run.id, checkNotNull(row.stopReason), id = id(), at = time)
            HistoryCandidate(row.id, chat.messageNodes.last().selectedId, facts)
        }
        chat = chat.copy(messageNodes = chat.messageNodes + MessageNode(listOf(candidate), node.id))
    }
    val rows = chat.messageNodes.contextMaterials()
    val byId = rows.associateBy { it.id }
    val state = contextState.copy(
        trimmed = contextState.trimmed.mapTo(mutableSetOf()) { ref ->
            val (id, index) = slots[ref.messageId to ref.partIndex] ?: return@mapTo ref
            ref.copy(messageId = id, partIndex = index, version = byId.getValue(id).blockVersion(index))
        },
        pins = contextState.pins.mapTo(mutableSetOf()) { pin ->
            rows.single { it.id == pin.messageId || it.answerOrInput == pin.messageId }.bodySource()
        },
        work = contextState.work.map { note ->
            val (id, index) = slots.getValue(note.branch.last() to note.throughParts - 1)
            val prefix = rows.take(rows.indexOf(byId.getValue(id)) + 1)
            WorkChange(prefix.map { it.id }, index + 1, checkNotNull(WorkSources(prefix, emptySet()).version(index + 1)), note.patch)
        },
    )
    return chat.copy(contextState = state)
}

internal fun originalWorkload(messages: List<UIMessage>, state: ConversationContext): ContextHistory = ContextHistory(
    Conversation(assistantId = ContextBaselineWorkloads.fixedUuid(9910),
        messageNodes = messages.map { it.toMessageNode() }, contextState = state).originalWorkload(),
)
