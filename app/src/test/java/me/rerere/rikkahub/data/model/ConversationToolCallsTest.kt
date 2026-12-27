package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationToolCallsTest {
    @Test
    fun `abandoning a stale batch preserves the selected reply and siblings`() {
        val user = UIMessage.user("run it")
        val answered = toolReply(ToolApprovalState.Pending)
        val stale = toolReply(ToolApprovalState.Pending)
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                user.toMessageNode(),
                MessageNode(messages = listOf(answered, stale), selectIndex = 1),
            )
        )

        val cleaned = conversation.closeAbandonedCalls()

        assertEquals(listOf(user.id, stale.id), cleaned.currentMessages.map { it.id })
        assertEquals(answered, cleaned.messageNodes[1].messages.first())
        assertTrue(cleaned.currentMessages.last().getTools().single().retired)
        assertFalse(cleaned.isAwaitingToolApproval)
    }

    @Test
    fun `regenerating a reply that waits for approval keeps it as a branch`() {
        val user = UIMessage.user("run it")
        val earlierStale = toolReply(ToolApprovalState.Pending)
        val pending = toolReply(ToolApprovalState.Pending)
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(earlierStale.toMessageNode(), user.toMessageNode(), pending.toMessageNode())
        )

        // Close only abandoned calls before the regeneration target.
        val cleaned = conversation.closeAbandonedCalls(untilNode = 2)

        assertEquals(listOf(earlierStale.id, user.id, pending.id), cleaned.currentMessages.map { it.id })
        assertTrue(cleaned.currentMessages.first().getTools().single().retired)
        assertEquals(pending, cleaned.currentMessages.last())
    }

    @Test
    fun `approved tools and finished replies are kept`() {
        val approved = toolReply(ToolApprovalState.Approved)
        val executed = UIMessage.assistant("done")
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(executed.toMessageNode(), approved.toMessageNode())
        )

        assertTrue(conversation.closeAbandonedCalls() === conversation)
    }

    @Test
    fun `a call without an output cannot erase earlier results and usage`() {
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(UIMessage.user("hi").toMessageNode(), toolReply(ToolApprovalState.Auto).toMessageNode())
        )

        val done = UIMessagePart.Tool("done", "write", "{}", output = listOf(UIMessagePart.Text("receipt")))
        val usage = me.rerere.ai.core.TokenUsage(5, 7)
        val reply = conversation.currentMessages.last()
        val withReceipt = conversation.updateMessageById(reply.id) { it.copy(parts = listOf(done) + it.parts, usage = usage) }
        val kept = withReceipt.closeAbandonedCalls().currentMessages.last()
        assertEquals(reply.id, kept.id)
        assertEquals(done, kept.parts.first())
        assertEquals(usage, kept.usage)
        assertTrue(kept.getTools().last().retired)
    }

    @Test
    fun `awaiting approval only looks at the selected branch`() {
        val pending = toolReply(ToolApprovalState.Pending)
        val other = UIMessage.assistant("other branch")
        val selectingPending = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode(messages = listOf(other, pending), selectIndex = 1))
        )

        assertTrue(selectingPending.isAwaitingToolApproval)
        assertFalse(
            selectingPending.copy(messageNodes = listOf(selectingPending.messageNodes.single().copy(selectIndex = 0)))
                .isAwaitingToolApproval
        )
    }

    private fun toolReply(approvalState: ToolApprovalState) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = Uuid.random().toString(),
                toolName = "workspace_shell",
                input = "{}",
                approvalState = approvalState,
            )
        ),
    )
}
