package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationUsageTest {
    @Test
    fun `last request, loop and branch are disjoint and changing siblings replaces rather than adds`() {
        fun answer(tokens: Int, last: Int) = UIMessage.assistant("$tokens").copy(
            usage = TokenUsage(tokens, 5, totalTokens = tokens + 5),
            lastUsage = TokenUsage(last, 2, totalTokens = last + 2),
        )
        val siblings = MessageNode(messages = listOf(answer(90, 45), answer(30, 20)))
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(
            UIMessage.user("one").toMessageNode(), answer(10, 10).toMessageNode(),
            UIMessage.user("two").toMessageNode(), siblings,
        ))
        val first = chat.usageSummary(128)
        assertTrue(first.reported)
        assertEquals(47, first.window)
        assertEquals(95, first.turn?.totalTokens)
        assertEquals(110, first.branch?.totalTokens)
        val other = chat.copy(messageNodes = chat.messageNodes.dropLast(1) + siblings.copy(selectIndex = 1))
        assertEquals(50, other.usageSummary(128).branch?.totalTokens)
        val changed = other.copy(contextState = chat.contextState.copy(excludedMessages = setOf(siblings.messages[1].id)))
        assertFalse(changed.usageSummary(128).reported)
        assertEquals(50, changed.usageSummary(128).branch?.totalTokens)
    }

    @Test
    fun `measured input follows the actual prepared branch and missing final report estimates only fresh output`() {
        val first = UIMessage.user("one")
        val alt = UIMessage.user("alternate")
        val node = MessageNode(messages = listOf(first, alt))
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val key = ContextHistory(chat).windowKey(chat)
        val reply = UIMessage.assistant("done").copy(
            usage = TokenUsage(200, 10, totalTokens = 210, partial = true), stepCount = 2,
            windowKey = key, estimatedInput = 150, parts = listOf(
                me.rerere.ai.ui.UIMessagePart.Text("old".repeat(50)), me.rerere.ai.ui.UIMessagePart.Text("done"),
            ), outputStart = 1,
        )
        fun withAnswer(message: UIMessage) = chat.copy(messageNodes = listOf(node, message.toMessageNode()))
        val estimate = withAnswer(reply).usageSummary(256)
        assertFalse(estimate.reported)
        assertEquals(151, estimate.window)
        assertEquals(210, estimate.branch?.totalTokens)
        val measured = withAnswer(reply.copy(lastUsage = TokenUsage(152, 3)))
        assertTrue(measured.usageSummary(256).reported)
        val changed = measured.copy(messageNodes = listOf(node.copy(selectIndex = 1), measured.messageNodes.last()))
        assertFalse(changed.usageSummary(256).reported)
        assertEquals(ContextProjection(ContextHistory(changed)).historyTokens(), changed.usageSummary(256).window)
        val next = measured.copy(messageNodes = measured.messageNodes + UIMessage.user("next").toMessageNode())
        assertEquals(null, next.usageSummary(256).turn)
        assertFalse(next.usageSummary(256).reported)
    }
}
