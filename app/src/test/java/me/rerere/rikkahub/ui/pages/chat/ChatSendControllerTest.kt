package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AcpConfig
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatSendControllerTest {
    private val model = Model(modelId = "gpt-4o", displayName = "GPT-4o")
    private val textParts = listOf(UIMessagePart.Text("hello"))

    @Test fun `only the explicit new input may send with paused functions`() {
        fun decide(mode: ChatSubmitMode, editing: Uuid? = null, empty: Boolean = false) =
            ChatSendController.decide(mode, if (empty) emptyList() else textParts, editing, true, model, null)
        assertEquals(ChatSendDecision.SendMessage(textParts, true, true), decide(ChatSubmitMode.SEARCH_ONLY))
        assertEquals(ChatSendDecision.SendMessage(textParts, true), decide(ChatSubmitMode.SEND))
        val invalid = ChatSendDecision.Rejected(ChatSendRejection.INVALID_SEARCH_INPUT)
        assertEquals(invalid, decide(ChatSubmitMode.SEARCH_ONLY, Uuid.random()))
        assertEquals(invalid, decide(ChatSubmitMode.SEARCH_ONLY, empty = true)) // never stop another turn
    }

    @Test
    fun `normal send with model dispatches SendMessage with answer true`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = textParts,
            editingMessageId = null,
            loading = false,
            chatModel = model,
            acp = null,
        )
        assertEquals(ChatSendDecision.SendMessage(textParts, answer = true), decision)
    }

    @Test
    fun `append only mode allows missing model and sets answer false`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.APPEND_ONLY,
            contents = textParts,
            editingMessageId = null,
            loading = false,
            chatModel = null,
            acp = null,
        )
        assertEquals(ChatSendDecision.SendMessage(textParts, answer = false), decision)
    }

    @Test
    fun `append only mode still rejects empty input`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.APPEND_ONLY,
            contents = listOf(UIMessagePart.Text("   ")),
            editingMessageId = null,
            loading = false,
            chatModel = model,
            acp = null,
        )
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.EMPTY_INPUT), decision)
    }

    @Test
    fun `editing historical message dispatches EditMessage without requiring model`() {
        val targetId = Uuid.random()
        val parts = listOf(UIMessagePart.Text("updated"), UIMessagePart.Image("file:///tmp/a.png"))
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = parts,
            editingMessageId = targetId,
            loading = false,
            chatModel = null,
            acp = AcpConfig(needsReset = true),
        )
        assertEquals(ChatSendDecision.EditMessage(targetId, parts), decision)
    }

    @Test
    fun `empty input while idle rejects with EMPTY_INPUT`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = emptyList(),
            editingMessageId = null,
            loading = false,
            chatModel = model,
            acp = null,
        )
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.EMPTY_INPUT), decision)
    }

    @Test
    fun `empty input while loading cancels generation`() {
        val normalCancel = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = emptyList(),
            editingMessageId = null,
            loading = true,
            chatModel = model,
            acp = null,
        )
        val longPressCancel = ChatSendController.decide(
            mode = ChatSubmitMode.APPEND_ONLY,
            contents = emptyList(),
            editingMessageId = null,
            loading = true,
            chatModel = null,
            acp = null,
        )
        assertEquals(ChatSendDecision.CancelGeneration, normalCancel)
        assertEquals(ChatSendDecision.CancelGeneration, longPressCancel)
    }

    @Test
    fun `empty input while editing and loading rejects with EMPTY_INPUT instead of canceling`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = emptyList(),
            editingMessageId = Uuid.random(),
            loading = true,
            chatModel = model,
            acp = null,
        )
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.EMPTY_INPUT), decision)
    }

    @Test
    fun `normal send without model or acp rejects with MISSING_MODEL`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = textParts,
            editingMessageId = null,
            loading = false,
            chatModel = null,
            acp = null,
        )
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.MISSING_MODEL), decision)
    }

    @Test
    fun `acp session allows send without local chatModel`() {
        val decision = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = textParts,
            editingMessageId = null,
            loading = false,
            chatModel = null,
            acp = AcpConfig(),
        )
        assertEquals(ChatSendDecision.SendMessage(textParts, answer = true), decision)
    }

    @Test
    fun `acp session rejects image or document attachments`() {
        val imageAttempt = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = listOf(UIMessagePart.Text("look"), UIMessagePart.Image("file:///img.png")),
            editingMessageId = null,
            loading = false,
            chatModel = model,
            acp = AcpConfig(),
        )
        val docAttempt = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = listOf(UIMessagePart.Document("file:///a.pdf", "a.pdf", "application/pdf")),
            editingMessageId = null,
            loading = false,
            chatModel = model,
            acp = AcpConfig(),
        )
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.ACP_NON_TEXT_UNSUPPORTED), imageAttempt)
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.ACP_NON_TEXT_UNSUPPORTED), docAttempt)
    }

    @Test
    fun `acp needsReset blocks when idle but allows queueing while loading`() {
        val idleBlocked = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = textParts,
            editingMessageId = null,
            loading = false,
            chatModel = null,
            acp = AcpConfig(needsReset = true),
        )
        val loadingAllowed = ChatSendController.decide(
            mode = ChatSubmitMode.SEND,
            contents = textParts,
            editingMessageId = null,
            loading = true,
            chatModel = null,
            acp = AcpConfig(needsReset = true),
        )
        assertEquals(ChatSendDecision.Rejected(ChatSendRejection.ACP_NEEDS_RESET), idleBlocked)
        assertEquals(ChatSendDecision.SendMessage(textParts, answer = true), loadingAllowed)
    }
}
