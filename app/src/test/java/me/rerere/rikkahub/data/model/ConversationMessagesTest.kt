package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.prepareForResume
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationMessagesTest {
    @Test
    fun `deleting the only message of a node removes the node`() {
        val user = UIMessage.user("hi")
        val reply = UIMessage.assistant("hello")
        val conversation = conversationOf(user.toMessageNode(), reply.toMessageNode())

        val updated = conversation.deleteMessage(reply.id)!!

        assertEquals(listOf(user.id), updated.currentMessages.map { it.id })
    }

    @Test
    fun `deleting the selected last branch selects the previous one`() {
        val first = UIMessage.assistant("first")
        val second = UIMessage.assistant("second")
        val conversation = conversationOf(MessageNode(messages = listOf(first, second), selectIndex = 1))

        val updated = conversation.deleteMessage(second.id)!!

        assertEquals(listOf(first.id), updated.currentMessages.map { it.id })
    }

    @Test
    fun `deleting a missing message returns null`() {
        assertNull(conversationOf(UIMessage.user("hi").toMessageNode()).deleteMessage(Uuid.random()))
    }

    @Test
    fun `editing a message adds a branch that keeps its model`() {
        val modelId = Uuid.random()
        val reply = UIMessage.assistant("old").copy(legacyModelId = modelId)
        val conversation = conversationOf(reply.toMessageNode())

        val node = conversation.editMessage(reply.id, listOf(UIMessagePart.Text("new"))).messageNodes.single()

        assertEquals(2, node.messages.size)
        assertEquals(1, node.selectIndex)
        assertNotEquals(reply.id, node.currentMessage.id)
        assertEquals("new", node.currentMessage.toText())
        assertEquals(MessageRole.ASSISTANT, node.currentMessage.role)
        assertEquals(modelId, node.currentMessage.modelId)
    }

    @Test
    fun `editing text cannot replace the owner or approval of a mirrored call`() {
        val tool = UIMessagePart.Tool("mirror", "write", "{}", owner = ToolExecutionOwner.ACP_REMOTE_AGENT)
        val reply = UIMessage.assistant("old").copy(parts = listOf(tool, UIMessagePart.Text("old")))
        val conversation = conversationOf(reply.toMessageNode())
        val newText = UIMessagePart.Text("new")
        assertThrows(ToolPartEditException::class.java) {
            conversation.editMessage(reply.id, listOf(tool.copy(owner = ToolExecutionOwner.RIKKAHUB_LOCAL), newText))
        }
        assertThrows(ToolPartEditException::class.java) {
            conversation.editMessage(reply.id, listOf(tool.copy(approvalState = ToolApprovalState.Approved), newText))
        }
        val edited = conversation.editMessage(reply.id, listOf(tool, newText))
        assertEquals(listOf(tool), edited.currentMessages.single().getTools())
        assertEquals("new", edited.currentMessages.single().toText())
    }

    @Test
    fun `translation is set on the matching message without switching branches`() {
        val first = UIMessage.assistant("first")
        val second = UIMessage.assistant("second")
        val conversation = conversationOf(MessageNode(messages = listOf(first, second), selectIndex = 1))

        val node = conversation.withTranslation(first.id, "翻译").messageNodes.single()

        assertEquals(1, node.selectIndex)
        assertEquals("翻译", node.messages[0].translation)
        assertNull(node.messages[1].translation)
    }

    @Test
    fun `approval is recorded on the pending tool`() {
        val reply = toolReply(ToolApprovalState.Pending)
        val toolCallId = reply.getTools().single().toolCallId
        val conversation = conversationOf(reply.toMessageNode())

        val updated = conversation.withToolApproval(toolCallId, ToolApprovalState.Approved)!!

        assertEquals(ToolApprovalState.Approved, updated.currentMessages.single().getTools().single().approvalState)
    }

    @Test
    fun `approval for a tool that is no longer pending is ignored`() {
        val reply = toolReply(ToolApprovalState.Approved)
        val toolCallId = reply.getTools().single().toolCallId
        val conversation = conversationOf(reply.toMessageNode())

        assertNull(conversation.withToolApproval(toolCallId, ToolApprovalState.Denied("no")))
    }

    @Test
    fun `approval for a tool on an unselected branch is ignored`() {
        val pending = toolReply(ToolApprovalState.Pending)
        val toolCallId = pending.getTools().single().toolCallId
        val conversation = conversationOf(
            MessageNode(messages = listOf(pending, UIMessage.assistant("other")), selectIndex = 1)
        )

        assertNull(conversation.withToolApproval(toolCallId, ToolApprovalState.Approved))
    }

    @Test
    fun `interrupted tools on the last message get a cancelled result`() {
        val conversation = conversationOf(
            UIMessage.user("run it").toMessageNode(),
            toolReply(ToolApprovalState.Approved).toMessageNode(),
        )

        val tool = conversation.cancelInterruptedTools()!!.currentMessages.last().getTools().single()

        assertTrue(tool.isExecuted)
        assertTrue((tool.output.single() as UIMessagePart.Text).text.contains("cancelled"))
    }

    @Test
    fun `nothing to cancel returns null`() {
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode(), UIMessage.assistant("done").toMessageNode())

        assertNull(conversation.cancelInterruptedTools())
        assertNull(Conversation.ofId(Uuid.random()).cancelInterruptedTools())
    }

    @Test
    fun `cold start or stop never silently retry unknown Auto or Approved effects`() {
        for (state in listOf(ToolApprovalState.Auto, ToolApprovalState.Approved)) {
            val finished = UIMessagePart.Tool("a", "write", "{}", output = listOf(UIMessagePart.Text("ok")))
            val started = UIMessagePart.Tool("b", "write", "{}", approvalState = state, outcomeUnknown = true)
            val original = UIMessage.assistant("").copy(parts = listOf(finished, started),
                committedPartCount = 2, stopReason = AssistantStopReason.RUNNING)
            val cold = conversationOf(original.toMessageNode()).recoverInterruptedTurn().currentMessages.single()
            val stopped = conversationOf(original.copy(stopReason = AssistantStopReason.CANCELLED).toMessageNode())
                .cancelInterruptedTools()!!.currentMessages.single()
            for (message in listOf(cold, stopped)) {
                val prepared = checkNotNull(message.prepareForResume())
                assertEquals(finished, prepared.parts.first())
                val uncertain = prepared.getTools().last()
                assertTrue(uncertain.isPending && uncertain.outcomeUnknown)
                val conversation = conversationOf(prepared.toMessageNode())
                assertEquals(conversation, conversation.recoverInterruptedTurn())
                val skipped = conversation.withToolApproval(uncertain.approvalId, ToolApprovalState.Denied("verify"))!!
                assertEquals(ToolApprovalState.Denied("verify"), skipped.currentMessages.single().getTools().last().approvalState)
            }
        }
    }

    @Test
    fun `legacy history and completed replies never become resume targets`() {
        val old = toolReply(ToolApprovalState.Approved)
        assertNull(old.copy(stopReason = AssistantStopReason.ERROR).prepareForResume())
        assertNull(old.copy(committedPartCount = 1, stopReason = AssistantStopReason.COMPLETED).prepareForResume())
    }

    private fun conversationOf(vararg nodes: MessageNode) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = nodes.toList())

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
