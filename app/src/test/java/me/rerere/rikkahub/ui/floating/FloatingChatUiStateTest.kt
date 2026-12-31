package me.rerere.rikkahub.ui.floating

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.commitExecution
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.TurnFailure
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.uuid.Uuid

class FloatingChatUiStateTest {
    private fun state(conversation: Conversation, replyMessageId: Uuid?, generating: Boolean = false) =
        buildFloatingChatUiState(
            conversation = conversation,
            replyMessageId = replyMessageId,
            generating = generating,
            processingStatus = null,
            queue = InboxState(),
            failure = null,
        )

    private fun pendingToolReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "1",
                toolName = "shell",
                input = "{}",
                approvalState = ToolApprovalState.Pending
            )
        ),
    )

    // 重新生成较早的助手消息：回复写回那个节点的新分支，后面的节点保留
    private fun regenerated(newBranch: UIMessage, selectIndex: Int = 1): Conversation {
        val node =
            MessageNode(messages = listOf(UIMessage.assistant("old answer"), newBranch), selectIndex = selectIndex)
        return Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                UIMessage.user("first").toMessageNode(),
                node,
                UIMessage.user("second").toMessageNode(),
                UIMessage.assistant("tail answer").toMessageNode(),
            )
        )
    }

    @Test
    fun `a warning or recovered retry must not replace a completed reply or an approval`() {
        val answer = UIMessage.assistant("ok")
        val chat = regenerated(answer)
        val warning = ChatError(IllegalStateException("tools unavailable"), conversationId = chat.id)
        val done = buildFloatingChatUiState(chat, answer.id, false, null, InboxState(), warning.failure)
        assertTrue(done.hasReply)
        assertFalse(done.failed)
        assertFalse(buildFloatingChatUiState(chat, answer.id, true, "retrying", InboxState(), warning.failure).failed)
        val failed = ChatError(IllegalStateException("terminal"), conversationId = chat.id,
            failure = TurnFailure("turn", "model", answer.id, false))
        assertTrue(buildFloatingChatUiState(chat, answer.id, false, null, InboxState(), failed.failure).failed)
        val tool = pendingToolReply().copy(stopReason = AssistantStopReason.AWAITING_APPROVAL, committedPartCount = 1)
        val history = regenerated(tool)
        val waiting = history.commitExecution(history.messageNodes[1].id, tool)
        val approval = buildFloatingChatUiState(waiting, tool.id, false, null, InboxState(), warning.failure)
        assertFalse(approval.failed)
        assertEquals(1, approval.pendingTools.size)
        assertFalse(approval.copy(failure = failed.failure).failed)
    }

    @Test
    fun `a preview supplies text but cannot advertise an unconfirmed approval`() {
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(UIMessage.user("q").toMessageNode()))
        val pending = pendingToolReply()
        val overlay = pending.copy(parts = listOf(UIMessagePart.Text("live")) + pending.parts)
        val state = buildFloatingChatUiState(chat, overlay.id, true, null, InboxState(), null, preview = overlay)
        assertEquals("live", state.preview)
        assertEquals(emptyList<UIMessagePart.Tool>(), state.pendingTools)
        val successor = buildFloatingChatUiState(chat, Uuid.random(), true, null, InboxState(), null, preview = overlay)
        assertFalse(successor.hasReply)
    }

    @Test
    fun `regenerating an earlier reply previews that reply instead of the tail`() {
        val reply = UIMessage.assistant("new answer")
        val state = state(regenerated(reply), reply.id, generating = true)
        assertEquals("new answer", state.preview)
        assertEquals(GenerationPhase.Writing("new answer"), state.phase)
    }

    @Test
    fun `switching the node back to the old branch keeps previewing the generating reply`() {
        val reply = UIMessage.assistant("new answer")
        val state = state(regenerated(reply, selectIndex = 0), reply.id, generating = true)
        assertEquals("new answer", state.preview)
    }

    @Test
    fun `pending approval in an earlier node is reported`() {
        val reply = pendingToolReply().copy(stopReason = AssistantStopReason.AWAITING_APPROVAL, committedPartCount = 1)
        val history = regenerated(reply)
        assertEquals(0, state(history, reply.id).pendingTools.size)
        val conversation = history.commitExecution(history.messageNodes[1].id, reply)
        assertEquals(listOf("1"), state(conversation, reply.id).pendingTools.map { it.toolCallId })
        // 即使不知道本轮写的是哪条消息，审批也不能漏
        assertEquals(1, state(conversation, replyMessageId = null).pendingTools.size)
    }

    @Test
    fun `new turn without output yet does not show the previous reply`() {
        val state = state(regenerated(UIMessage.assistant("new answer")), replyMessageId = null, generating = true)
        assertFalse(state.hasReply)
        assertEquals("", state.preview)
    }
}
