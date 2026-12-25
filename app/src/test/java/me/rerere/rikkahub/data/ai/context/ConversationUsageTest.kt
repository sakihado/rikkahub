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
}
