package me.rerere.rikkahub.service

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.startOriginalTurn
import me.rerere.rikkahub.data.model.*
import kotlin.uuid.Uuid

/** Put a committed model response on the selected branch, not an executable-looking display card. */
internal fun Conversation.withTestResponse(
    source: ExecutionSource,
    blocks: List<ResponseBlock>,
    reason: AssistantStopReason = AssistantStopReason.AWAITING_APPROVAL,
    question: List<UIMessagePart> = listOf(UIMessagePart.Text("question")),
): Conversation {
    val chat = addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.User, question)))
    val (started, reply) = chat.startOriginalTurn(Uuid.random(), null, source, approval = false, breakpoint = false)
    val step = ModelStep(reply.run.id, source)
    val attempt = ModelAttempt(step.id)
    return started.appendOriginals(reply.nodeId, reply.replyId, step, attempt,
        ModelResponse(step.id, blocks, attemptId = attempt.id), ExecutionEnd(reply.run.id, reason))
}
